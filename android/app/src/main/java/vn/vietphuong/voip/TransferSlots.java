package vn.vietphuong.voip;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Giới hạn số tệp chuyển cùng lúc theo một chiều, vì máy chủ chỉ cho mỗi máy lẻ 6 lời gọi chờ. Hai máy đều xếp theo
 * thứ tự tạo nên thường phục vụ cùng một tệp; tệp chưa gặp máy kia nhường lượt và xuống cuối hàng.
 */
final class TransferSlots {
    private final int limit;
    private final Set<String> holding = new HashSet<>();
    private final Set<String> urgent = new HashSet<>();
    private final Map<String, long[]> waiting = new HashMap<>();

    TransferSlots(int limit) {
        this.limit = limit;
    }

    /** Chờ tới lượt; trả false khi stop báo dừng. */
    synchronized boolean acquire(String id, int rotations, long created, BooleanSupplier stop)
            throws InterruptedException {
        waiting.put(id, new long[]{rotations, created});
        try {
            while (true) {
                if (stop.getAsBoolean()) return false;
                if (holding.size() < limit && id.equals(first())) {
                    holding.add(id);
                    urgent.remove(id);
                    return true;
                }
                wait(500);
            }
        } finally {
            waiting.remove(id);
            notifyAll();
        }
    }

    synchronized void release(String id) {
        if (holding.remove(id)) notifyAll();
    }

    synchronized boolean hasWaiting() {
        return !waiting.isEmpty();
    }

    /** Máy kia vừa xin tệp này: cho đi trước ở lượt kế tiếp. */
    synchronized void promote(String id) {
        if (holding.contains(id)) return;
        urgent.add(id);
        notifyAll();
    }

    private String first() {
        String best = null;
        long[] bestRank = null;
        for (Map.Entry<String, long[]> entry : waiting.entrySet()) {
            long[] rank = {urgent.contains(entry.getKey()) ? -1 : entry.getValue()[0], entry.getValue()[1]};
            if (best == null || rank[0] < bestRank[0] || (rank[0] == bestRank[0] && (rank[1] < bestRank[1]
                    || (rank[1] == bestRank[1] && entry.getKey().compareTo(best) < 0)))) {
                best = entry.getKey();
                bestRank = rank;
            }
        }
        return best;
    }
}
