package vn.vietphuong.voip;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cổng cho bên kia có thể đang đứt/đổi mạng, đo ở máy KHÔNG đổi mạng (vòng 10).
 *
 * <p>Đo trên Xiaomi (bản 1000006): máy kia đổi mạng lúc 08:05:14–18, và máy này gửi SIP MESSAGE cap định kỳ lúc
 * 08:05:15,97 trong khi hộp thoại đã gãy. Tổng đài chuyển tiếp tin trong hộp thoại tới kết nối cũ, không ai trả lời,
 * 32 giây sau PJSIP coi là hộp thoại chết (408) và cắt cuộc gọi. Vì vậy việc gửi tin trong hộp thoại (cap, VFU của
 * ứng dụng, re-INVITE đổi mức/video, hold) bị hoãn khi gói tiếng nhận tụt, và tự gửi lại khi tiếng ổn định.
 *
 * <p>Quy tắc:
 * <ul>
 *   <li>Đo tốc độ gói tiếng nhận trong cửa sổ {@link #WINDOW_MS} (trượt, lấy mẫu mỗi nhịp 500 ms). Dưới
 *       {@link #MIN_PACKETS_PER_WINDOW} gói là "đứt": keepalive 0,5 gói/giây không đạt, Opus DTX (2–3 gói/giây) đạt.</li>
 *   <li>Khi đứt: bắt đầu hoãn. Hết đứt và có tiếng liên tục {@link #STABLE_MS} thì thả hết việc đã hoãn.</li>
 *   <li>Không bao giờ hoãn quá {@link #MAX_HOLD_MS} kể từ lúc bắt đầu đứt, kể cả khi bên kia vẫn im (giữ máy, bên kia
 *       tắt hết tiếng). Không có số đếm gói thì không hoãn gì.</li>
 *   <li>BYE và DTMF không đi qua cổng này.</li>
 * </ul>
 * Khe hở còn lại: tin gửi trong vài trăm ms trước khi tiếng đứt được phát hiện vẫn đi. SDK cũng tự gửi SIP INFO FIR
 * (đo v9-xia-full.log, không kèm VFU của ứng dụng); phần đó không đi qua cổng này (vòng 11, chưa xử lý). Lớp thuần Java.
 */
final class PeerGate {

    /** Cửa sổ đo tốc độ gói. */
    static final long WINDOW_MS = 1_000;
    /** Gói tối thiểu trong một cửa sổ để tính là có tiếng (tương đương 2 gói/giây; keepalive không đạt). */
    static final int MIN_PACKETS_PER_WINDOW = 2;
    /** Tiếng phải về liên tục khoảng này mới thả việc đã hoãn. */
    static final long STABLE_MS = 1_500;
    /** Hạn hoãn tối đa tính từ lúc bắt đầu đứt (việc khác ngoài tin cap). */
    static final long MAX_HOLD_MS = 10_000;
    /** Tin cap: sau re-INVITE của bên kia (đã về StreamsRunning) chờ thêm khoảng này mới được gửi (vòng 18). */
    static final long CAP_AFTER_REINVITE_MS = 500;
    /** Tin cap: không có re-INVITE nào thì chờ khoảng này kể từ lúc tiếng ổn định (vòng 18). */
    static final long CAP_NO_REINVITE_MS = 8_000;
    /** Khóa của tin cap trong hàng hoãn. */
    static final String KEY_CAP = "cap";

    /** Sự kiện của bước cập nhật, để ghi log. */
    enum Event { NONE, BEGIN, END }

    /** Số mẫu giữ lại: 4 giây với nhịp 500 ms, đủ cho cửa sổ 1 giây. */
    private static final int KEEP = 9;
    private final long[] at = new long[KEEP];
    private final long[] pk = new long[KEEP];
    private int size;
    private long quietSince = -1;
    private long stableSince = -1;
    private final Map<String, Runnable> deferred = new LinkedHashMap<>();
    // Mốc cho tin cap (vòng 18): đầu đợt đứt gần nhất, lúc ổn định gần nhất, re-INVITE gần nhất của bên kia và lúc
    // về StreamsRunning sau re-INVITE đó. Không đặt lại khi hết đứt, để quy tắc theo sau việc bên kia sửa hộp thoại.
    private long episodeAt = -1;
    private long stableAt = -1;
    private long reinviteAt = -1;
    private long streamAt = -1;

    /**
     * Cập nhật bằng một mẫu gói tiếng nhận (tích lũy), gọi khoảng 500 ms.
     *
     * @param packets số đếm gói RTP nhận, -1 nếu chưa có số liệu (khi đó không hoãn gì)
     */
    Event update(long now, long packets) {
        if (packets < 0) {
            return reset(now);
        }
        if (size > 0 && packets < pk[size - 1]) {
            // Bộ đếm bị đặt lại (re-INVITE): bắt đầu lại từ đầu, không tính âm.
            return reset(now);
        }
        if (size == KEEP) {
            System.arraycopy(at, 1, at, 0, KEEP - 1);
            System.arraycopy(pk, 1, pk, 0, KEEP - 1);
            size--;
        }
        at[size] = now;
        pk[size] = packets;
        size++;
        int base = baseIndex(now - WINDOW_MS);
        if (base < 0) return Event.NONE;
        boolean audio = packets - pk[base] >= MIN_PACKETS_PER_WINDOW;
        if (!audio) {
            stableSince = -1;
            if (quietSince < 0) {
                quietSince = now;
                episodeAt = now;
                stableAt = -1;
                return Event.BEGIN;
            }
            return Event.NONE;
        }
        if (quietSince < 0) return Event.NONE;
        if (stableSince < 0) stableSince = now;
        if (now - stableSince >= STABLE_MS) {
            long quietMs = now - quietSince;
            quietSince = -1;
            stableSince = -1;
            stableAt = now;
            return quietMs >= 0 ? Event.END : Event.NONE;
        }
        return Event.NONE;
    }

    /** Chỉ số của mẫu mới nhất có thời điểm không sau {@code limit}, -1 nếu chưa có. */
    private int baseIndex(long limit) {
        int found = -1;
        for (int i = 0; i < size; i++) {
            if (at[i] <= limit) found = i;
        }
        return found;
    }

    private Event reset(long now) {
        size = 0;
        stableSince = -1;
        boolean wasQuiet = quietSince >= 0;
        quietSince = -1;
        if (wasQuiet) stableAt = now;
        return wasQuiet ? Event.END : Event.NONE;
    }

    /** Đang hoãn việc gửi lúc này: bên kia đứt và chưa quá hạn {@link #MAX_HOLD_MS}. */
    boolean hold(long now) {
        return quietSince >= 0 && now - quietSince < MAX_HOLD_MS;
    }

    /** Tin cap có đang phải chờ theo quy tắc vòng 18 (xem {@link #capAllowed}). */
    boolean capBlocked(long now) {
        return !capAllowed(now);
    }

    /**
     * Tin cap được đi khi: bên kia không còn đứt, VÀ (đã nhận re-INVITE của bên kia SAU đợt đứt và cuộc gọi đã về
     * StreamsRunning thêm {@link #CAP_AFTER_REINVITE_MS}, HOẶC đã {@link #CAP_NO_REINVITE_MS} kể từ lúc tiếng ổn định
     * mà không có re-INVITE nào). Tiếng về KHÔNG có nghĩa hộp thoại đã sửa (rtp_symmetric), nên không dựa vào nó.
     */
    boolean capAllowed(long now) {
        if (quietSince >= 0) return false;
        if (episodeAt < 0) return true;
        if (reinviteAt >= episodeAt) {
            return streamAt >= reinviteAt && now - streamAt >= CAP_AFTER_REINVITE_MS;
        }
        return stableAt >= 0 && now - stableAt >= CAP_NO_REINVITE_MS;
    }

    /** Bên kia gửi re-INVITE tại {@code now} (mốc để quy tắc tin cap). */
    void onPeerReinvite(long now) {
        reinviteAt = now;
        streamAt = -1;
    }

    /** Cuộc gọi đang StreamsRunning tại {@code now}: ghi mốc sau re-INVITE gần nhất (một lần). */
    void onStreaming(long now, boolean streaming) {
        if (streaming && reinviteAt >= 0 && streamAt < reinviteAt) streamAt = now;
    }

    /**
     * Nếu đang hoãn, xếp việc vào hàng và trả true (người gọi không gửi). Cùng khóa thì bản sau thay bản trước.
     * Tin cap theo quy tắc {@link #capAllowed}; việc khác theo {@link #hold}.
     */
    boolean defer(String key, Runnable send, long now) {
        boolean blocked = KEY_CAP.equals(key) ? capBlocked(now) : hold(now);
        if (!blocked) return false;
        deferred.remove(key);
        deferred.put(key, send);
        return true;
    }

    /** Lấy việc đã hoãn khi không còn đang hoãn (theo thứ tự xếp hàng); khi còn hoãn trả danh sách rỗng. */
    List<Runnable> drain(long now) {
        List<Runnable> out = new ArrayList<>();
        if (deferred.isEmpty()) return out;
        java.util.Iterator<Map.Entry<String, Runnable>> it = deferred.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Runnable> e = it.next();
            boolean blocked = KEY_CAP.equals(e.getKey()) ? capBlocked(now) : hold(now);
            if (!blocked) {
                out.add(e.getValue());
                it.remove();
            }
        }
        return out;
    }

    /** Số việc đang chờ (dùng cho log và để bỏ qua khi rỗng). */
    int pending() {
        return deferred.size();
    }

    /**
     * Bên kia đang đứt (không giới hạn thời gian như {@link #hold}). Dùng để không BẮT ĐẦU đổi mức hình trong lúc đứt
     * (vòng 15). Việc đã hoãn vẫn thả theo {@link #hold}/{@link #drain}.
     */
    boolean quiet() {
        return quietSince >= 0;
    }

    /** Mốc bắt đầu đứt gần nhất, -1 nếu không đứt. Dùng cho log. */
    long quietSince() {
        return quietSince;
    }
}
