package vn.vietphuong.voip;

/**
 * Quy tắc hiện/ẩn và tỉ lệ khung khi thu nhỏ (PiP) cuộc gọi, tách khỏi Android để kiểm thử đơn vị.
 *
 * - PiP có hình bên kia: chỉ hiện hình. Tên, đồng hồ, nền mờ, avatar, khung camera và nút đều ẩn. Riêng khi mất
 *   luồng thoại thì hiện một dòng chữ nhỏ ở đáy, không che hình.
 * - PiP không có hình (chỉ thoại, hoặc bên kia tắt camera): giữ tên và đồng hồ, chữ vừa khung.
 * - Tỉ lệ khung: theo kích thước hình bên kia nhận được, kẹp trong giới hạn Android (1:2,39 đến 2,39:1).
 *   Không có hình thì 2:1 cho thoại và 3:4 khi có hình nhưng chưa biết kích thước.
 */
final class PipRules {
    /** Giới hạn tỉ lệ khung PiP do Android quy định (chiều rộng / chiều cao). */
    static final double MAX_ASPECT = 2.39;
    static final double MIN_ASPECT = 1 / 2.39;

    private PipRules() {
    }

    /** PiP có hình bên kia: chỉ hiện hình. */
    static boolean videoOnly(boolean pip, boolean remoteVideo) {
        return pip && remoteVideo;
    }

    /** Dòng mất kết nối được hiện trong PiP có hình (ở đáy). Ngoài chế độ này thì không dùng quy tắc này. */
    static boolean showMediaLostLine(boolean videoOnly, boolean mediaLost) {
        return videoOnly && mediaLost;
    }

    /**
     * Tỉ lệ khung {rộng, cao} cho PiP. remoteW/remoteH là kích thước hình bên kia (0 nếu chưa biết). Chỉ thoại thì
     * 2:1 như cũ. Kẹp trong [1/2,39; 2,39] để không vượt giới hạn của Android.
     */
    static int[] ratio(int remoteW, int remoteH, boolean remoteVideo) {
        if (!remoteVideo) return new int[]{2, 1};
        if (remoteW <= 0 || remoteH <= 0) return new int[]{3, 4};
        double a = (double) remoteW / remoteH;
        // Làm tròn vào trong giới hạn: Android từ chối tỉ lệ nằm ngoài [1/2,39; 2,39] (làm tròn ra ngoài sẽ lỗi).
        int den = 10000;
        int num;
        if (a >= MAX_ASPECT) {
            num = (int) Math.floor(MAX_ASPECT * den);
        } else if (a <= MIN_ASPECT) {
            num = (int) Math.ceil(MIN_ASPECT * den);
        } else {
            num = (int) Math.round(a * den);
        }
        return new int[]{num, den};
    }

    /**
     * Tỉ lệ cần đặt cho PiP, có nhớ tỉ lệ trước. Kích thước nhất thời 0x0 (đổi mức, mất gói) thì giữ tỉ lệ cũ,
     * không nhảy về 3:4. Chỉ khi chưa từng biết kích thước mới dùng 3:4.
     */
    static int[] keepRatio(int[] last, int remoteW, int remoteH, boolean remoteVideo) {
        if (!remoteVideo) return new int[]{2, 1};
        if (remoteW <= 0 || remoteH <= 0) return last != null ? last.clone() : new int[]{3, 4};
        return ratio(remoteW, remoteH, true);
    }

    /** Khóa so sánh tỉ lệ đã đặt cho PiP; đổi khi kích thước hình bên kia đổi. */
    static String ratioKey(boolean remoteVideo, int remoteW, int remoteH) {
        return remoteVideo ? remoteW + "x" + remoteH : "audio";
    }
}
