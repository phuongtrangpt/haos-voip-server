package vn.vietphuong.voip;

/**
 * Tính cỡ ảnh đại diện trên màn hình cuộc gọi (vòng 13). Lớp thuần, không phụ thuộc Android.
 *
 * <p>Khi có thẻ xem trước phía trên, nội dung bị đẩy xuống; ảnh đại diện co lại để vừa phần chỗ còn trống, nhưng không
 * dưới {@code minPx}. Mọi số tính bằng pixel.
 */
final class AvatarFit {
    private AvatarFit() {
    }

    /**
     * @param viewportPx chiều cao vùng cuộn có thể dùng (đã trừ đệm trên/dưới)
     * @param otherPx    tổng chiều cao các phần khác trong cột (không tính ảnh và phần co giãn như khoảng trống)
     * @param maxPx      cỡ ảnh tối đa (232dp)
     * @param minPx      cỡ ảnh tối thiểu (96dp)
     */
    static int targetPx(int viewportPx, int otherPx, int maxPx, int minPx) {
        int room = viewportPx - otherPx;
        return Math.max(minPx, Math.min(maxPx, room));
    }

    /** Cỡ ảnh bên trong (ảnh và chữ cái) theo tỉ lệ với khung ngoài: khung tối đa {@code areaMaxPx} chứa {@code innerMaxPx}. */
    static int innerPx(int areaPx, int areaMaxPx, int innerMaxPx) {
        if (areaMaxPx <= 0) return innerMaxPx;
        return areaPx * innerMaxPx / areaMaxPx;
    }
}
