"""Kênh trực tiếp giữa hai máy: tin chat và mảnh tệp chỉ nằm trong RAM (docs/chat-truc-tiep.md, mục 1).

Không phụ thuộc Flask, không ghi đĩa, không ghi log. Mọi trạng thái nằm dưới một khóa duy nhất.
Đồng hồ và thời hạn được truyền vào để kiểm thử nhanh.
"""
import time
from collections import deque
from contextlib import contextmanager
from dataclasses import dataclass
from threading import Condition, Timer


@dataclass(frozen=True)
class Limits:
    poll: float = 25  # giây giữ một lời gọi chờ
    polls_each: int = 6  # lời gọi chờ cùng lúc của một máy lẻ
    polls_total: int = 18
    deliver: float = 1.5  # giây chờ máy nhận xác nhận tin
    deliver_total: int = 4  # lời gọi gửi tin được chờ cùng lúc, để còn luồng cho danh bạ
    reader_grace: float = 3  # máy nhận tin vẫn tính là có mặt sau khi lời gọi chờ kết thúc
    rate: int = 120  # tin mỗi rate_window của một máy gửi
    rate_window: float = 60
    queue: int = 50  # tin đang chờ của một máy nhận
    window: int = 4  # mảnh giữ cho mỗi lượt chuyển
    memory: int = 16 * 1024 * 1024  # tổng byte mảnh, kể cả chỗ đã giữ trước
    room: float = 20  # giây một PUT chờ có chỗ
    receiver_grace: float = 10  # máy nhận tệp vẫn tính là có mặt sau lời gọi cuối
    parts_idle: float = 60
    state_idle: float = 600
    transfers: int = 512  # số lượt chuyển được nhớ
    sweep: float = 15  # chu kỳ dọn khi còn lượt chuyển


class Busy(Exception):
    """Vượt giới hạn lời gọi chờ hoặc tốc độ gửi (429)."""


class Full(Exception):
    """Hết thời gian chờ chỗ trong RAM (503)."""


class Message:
    __slots__ = ("id", "sender", "body", "time", "served", "acked", "waiters")

    def __init__(self, ident, sender, body, when):
        self.id, self.sender, self.body, self.time = ident, sender, body, when
        self.served = self.acked = False
        self.waiters = 0


class Transfer:
    __slots__ = ("next", "told", "parts", "reserved", "done", "calls", "touched", "receivers", "seen")

    def __init__(self, now):
        self.next = None  # mảnh máy nhận đang cần; None khi máy nhận chưa từng gọi
        self.told = None  # giá trị next gần nhất đã báo cho máy gửi
        self.parts = {}
        self.reserved = set()  # mảnh đã giữ chỗ nhưng chưa đọc xong thân
        self.done = False
        self.calls = 0  # lời gọi đang mở của cả hai bên
        self.touched = now
        self.receivers = 0  # lời gọi GET mảnh đang mở
        self.seen = None  # lúc lời gọi GET mảnh cuối kết thúc


class Slot:
    """Một chỗ trong giới hạn lời gọi chờ; chỉ chiếm khi thật sự phải chờ."""

    def __init__(self, live, number):
        self.live, self.number, self.held = live, number, False

    def take(self):
        if self.held:
            return
        polls, limits = self.live.polls, self.live.limits
        if polls.get(self.number, 0) >= limits.polls_each or sum(polls.values()) >= limits.polls_total:
            raise Busy
        polls[self.number] = polls.get(self.number, 0) + 1
        self.held = True

    def free(self):
        if self.held:
            self.held = False
            self.live.polls[self.number] -= 1
            if not self.live.polls[self.number]:
                del self.live.polls[self.number]


class Live:
    def __init__(self, limits=None, clock=time.monotonic, wall=time.time):
        self.limits, self.clock, self.wall = limits or Limits(), clock, wall
        self.changed = Condition()
        self.polls = {}  # máy lẻ -> số lời gọi đang chờ
        self.queues = {}  # máy nhận -> {(máy gửi, mã): Message}
        self.readers = {}  # máy nhận -> số lời gọi nhận tin đang mở
        self.read_at = {}  # máy nhận -> lúc lời gọi nhận tin cuối kết thúc
        self.sent = {}  # máy gửi -> thời điểm các tin gần đây
        self.delivering = 0
        self.transfers = {}  # (máy gửi, máy nhận, mã tệp) -> Transfer
        self.used = 0  # byte của mọi mảnh đang giữ và chỗ đã giữ trước
        self.timer = None

    def pause(self, until):
        """Nhả khóa và chờ có thay đổi, lâu nhất tới thời điểm until."""
        self.changed.wait(max(0, until - self.clock()))

    @contextmanager
    def slot(self, number):
        slot = Slot(self, number)
        try:
            yield slot
        finally:
            slot.free()

    # ----- Tin chat -----

    def send(self, sender, receiver, ident, body):
        """Trả True chỉ khi máy nhận đã xác nhận đúng tin này. ValueError khi trùng mã mà khác nội dung."""
        limits = self.limits
        with self.changed:
            now = self.clock()
            recent = self.sent.setdefault(sender, deque())
            while recent and now - recent[0] >= limits.rate_window:
                recent.popleft()
            if len(recent) >= limits.rate:
                raise Busy
            recent.append(now)
            if not self.readers.get(receiver):
                ended = self.read_at.get(receiver)
                if ended is None or now - ended > limits.reader_grace:
                    return False
            queue = self.queues.get(receiver, {})
            message = queue.get((sender, ident))
            if message and message.body != body:
                raise ValueError("id")
            # Hết chỗ chờ thì trả ngay để máy gửi dùng SIP, không chiếm hết luồng của danh bạ.
            if self.delivering >= limits.deliver_total or not message and len(queue) >= limits.queue:
                return False
            if not message:
                message = Message(ident, sender, body, int(self.wall() * 1000))
                self.queues.setdefault(receiver, {})[sender, ident] = message
                self.changed.notify_all()
            message.waiters += 1
            self.delivering += 1
            deadline = now + limits.deliver
            try:
                while not message.acked and self.clock() < deadline:
                    self.pause(deadline)
                return message.acked
            finally:
                # Đọc acked và xóa tin nằm trong cùng một lần giữ khóa nên xác nhận muộn không chen được.
                self.delivering -= 1
                message.waiters -= 1
                if not message.waiters and not message.acked:
                    self.drop_message(receiver, message)

    def drop_message(self, receiver, message):
        queue = self.queues[receiver]
        del queue[message.sender, message.id]
        if not queue:
            del self.queues[receiver]

    def receive(self, receiver, acks=(), wait=True):
        """Xác nhận các tin đã lưu rồi trả danh sách tin đang chờ (rỗng khi hết hạn chờ)."""
        with self.changed:
            acks = set(acks)
            # Chỉ tin đã từng trả cho máy nhận mới xác nhận được.
            acked = [message for message in self.queues.get(receiver, {}).values()
                     if message.served and message.id in acks]
            for message in acked:
                message.acked = True
                self.drop_message(receiver, message)
            if acked:
                self.changed.notify_all()
            if not wait:
                return self.pending(receiver)
            with self.slot(receiver) as slot:
                deadline = self.clock() + self.limits.poll
                if not self.queues.get(receiver):
                    slot.take()  # quá giới hạn thì báo ngay, chưa tính là có mặt
                self.readers[receiver] = self.readers.get(receiver, 0) + 1
                try:
                    while not self.queues.get(receiver) and self.clock() < deadline:
                        slot.take()
                        self.pause(deadline)
                    return self.pending(receiver)
                finally:
                    self.readers[receiver] -= 1
                    self.read_at[receiver] = self.clock()

    def pending(self, receiver):
        messages = list(self.queues.get(receiver, {}).values())
        for message in messages:
            message.served = True
        return [{"id": message.id, "from": message.sender, "body": message.body, "time": message.time}
                for message in messages]

    # ----- Chuyển tệp -----

    @contextmanager
    def transfer(self, key, receiving=False):
        """Mở một lời gọi trên lượt chuyển; lượt đang có lời gọi mở không bao giờ bị dọn."""
        self.sweep()
        state = self.transfers.get(key)
        if state is None:
            if len(self.transfers) >= self.limits.transfers:
                self.evict()
            state = self.transfers[key] = Transfer(self.clock())
        state.calls += 1
        state.receivers += receiving
        self.arm()
        try:
            yield state
        finally:
            state.calls -= 1
            state.touched = self.clock()
            if receiving:
                state.receivers -= 1
                state.seen = state.touched

    def present(self, state):
        return state.receivers > 0 or (
            state.seen is not None and self.clock() - state.seen <= self.limits.receiver_grace)

    def drop_parts(self, state, keep=()):
        dropped = [index for index in state.parts if index not in keep]
        for index in dropped:
            self.used -= len(state.parts.pop(index))
        if dropped:
            self.changed.notify_all()

    def file_next(self, sender, receiver, ident):
        """Máy gửi chờ việc: {"next": k}, {"done": True} hoặc None khi hết hạn chờ.

        Khi mảnh k đã nằm trong RAM và máy gửi đã biết k thì chờ tiếp, để máy gửi không hỏi dồn dập.
        """
        with self.changed, self.slot(sender) as slot, self.transfer((sender, receiver, ident)) as state:
            deadline = self.clock() + self.limits.poll
            while True:
                if state.done:
                    return {"done": True}
                held = state.next in state.parts or state.next in state.reserved
                if self.present(state) and (not held or state.told != state.next):
                    state.told = state.next
                    return {"next": state.next}
                if self.clock() >= deadline:
                    return None
                slot.take()
                self.pause(deadline)

    def file_put(self, sender, receiver, ident, index, size, read):
        """Nhận mảnh từ máy gửi. Trả (đã nhận, nội dung trả lời); ném Full khi chờ mãi không có chỗ.

        Chỗ trong RAM được giữ dưới khóa trước khi read() đọc thân, nên tổng không bao giờ vượt giới hạn.
        """
        limits, key = self.limits, (sender, receiver, ident)
        with self.changed:
            if key not in self.transfers:
                return False, {"next": None}
        with self.changed, self.slot(sender) as slot, self.transfer(key) as state:
            deadline = self.clock() + limits.room
            while True:
                answer = self.refuse(state, index)
                if answer:
                    return answer
                if index in state.parts:  # gửi lại mảnh đã có
                    return self.accept(state)
                if index not in state.reserved and self.used + size <= limits.memory:
                    break
                if self.clock() >= deadline:
                    raise Full
                slot.take()
                gone = deadline if state.receivers else state.seen + limits.receiver_grace + 0.01
                self.pause(min(deadline, gone))
            slot.free()
            state.reserved.add(index)
            self.used += size
            stored = False
            try:
                self.changed.release()
                try:
                    data = read()
                finally:
                    self.changed.acquire()
                if len(data) != size:
                    raise ValueError("size")
                # Trong lúc đọc, máy nhận có thể đã đổi vị trí hoặc xong.
                answer = self.refuse(state, index)
                if answer:
                    return answer
                state.parts[index] = data
                stored = True
                return self.accept(state)
            finally:
                state.reserved.discard(index)
                if not stored:
                    self.used -= size
                self.changed.notify_all()

    def refuse(self, state, index):
        if state.done:
            return True, {"done": True}
        if not self.present(state):
            return False, {"next": None}
        if not state.next <= index < state.next + self.limits.window:
            state.told = state.next
            return False, {"next": state.next}
        return None

    @staticmethod
    def accept(state):
        state.told = state.next
        return True, {"next": state.next}

    def file_get(self, sender, receiver, ident, index):
        """Máy nhận đã ghi chắc mọi mảnh nhỏ hơn index và cần mảnh index. Trả bytes hoặc None."""
        with self.changed, self.slot(receiver) as slot, \
                self.transfer((sender, receiver, ident), receiving=True) as state:
            deadline = self.clock() + self.limits.poll
            state.done = False
            state.next = index
            self.drop_parts(state, range(index, index + self.limits.window))
            self.changed.notify_all()
            while index not in state.parts:
                if state.done or self.clock() >= deadline:
                    return None
                slot.take()
                self.pause(deadline)
            return state.parts[index]

    def file_done(self, sender, receiver, ident):
        with self.changed, self.transfer((sender, receiver, ident)) as state:
            state.done = True
            self.drop_parts(state)
            self.changed.notify_all()

    # ----- Dọn dẹp -----

    def sweep(self):
        """Gọi khi đang giữ khóa. Bỏ mảnh khi máy nhận vắng quá parts_idle, bỏ lượt khi không ai gọi."""
        now = self.clock()
        for key, state in list(self.transfers.items()):
            if state.parts and not state.receivers and now - state.seen > self.limits.parts_idle:
                self.drop_parts(state)
            if not state.calls and now - state.touched > self.limits.state_idle:
                self.drop_parts(state)
                del self.transfers[key]

    def evict(self):
        idle = [(bool(state.parts), state.touched, key) for key, state in self.transfers.items() if not state.calls]
        if not idle:
            raise Busy
        key = min(idle)[2]
        self.drop_parts(self.transfers[key])
        del self.transfers[key]

    def arm(self):
        """Hẹn giờ dọn chỉ tồn tại khi còn lượt chuyển, nên lúc rảnh không tốn luồng nào."""
        if self.timer is None and self.transfers:
            self.timer = Timer(self.limits.sweep, self.tick)
            self.timer.daemon = True
            self.timer.start()

    def tick(self):
        with self.changed:
            self.timer = None
            self.sweep()
            self.arm()
