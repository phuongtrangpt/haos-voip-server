package vn.vietphuong.voip;

/**
 * Kích thước khung xem trước của máy (camera tự xem) theo đúng tỉ lệ khung hình đang chụp.
 *
 * Nguyên nhân méo: khung cố định 3:4 (dọc) trong khi khung chụp có thể 16:9 hoặc 4:3 ngang. Hàm này lấy kích thước
 * khung chụp đã theo chiều hiển thị (CaptureTextureView.getPreviewVideoSize) và giữ diện tích gần như cũ, nên khung
 * vừa đổi dọc/ngang theo hình, vừa không kéo giãn hình. Hàm thuần để kiểm thử đơn vị.
 */
final class PreviewFit {
    /** Diện tích khung dọc chuẩn 108x144 dp và khung gọn 96x128 dp. */
    static final int AREA_DP = 108 * 144;
    static final int AREA_COMPACT_DP = 96 * 128;
    /** Khung dọc mặc định khi chưa biết kích thước hình. */
    static final int DEFAULT_W_DP = 108;
    static final int DEFAULT_H_DP = 144;
    static final int DEFAULT_W_COMPACT_DP = 96;
    static final int DEFAULT_H_COMPACT_DP = 128;

    private PreviewFit() {
    }

    /**
     * Trả về {rộng, cao} của khung tính bằng dp. frameW/frameH là kích thước hình đã chụp (đã theo chiều hiển thị).
     * Chưa biết kích thước (0 hoặc âm) thì dùng khung dọc mặc định.
     */
    static int[] cardDp(boolean compact, int frameW, int frameH) {
        if (frameW <= 0 || frameH <= 0) {
            return compact ? new int[]{DEFAULT_W_COMPACT_DP, DEFAULT_H_COMPACT_DP}
                    : new int[]{DEFAULT_W_DP, DEFAULT_H_DP};
        }
        double area = compact ? AREA_COMPACT_DP : AREA_DP;
        double aspect = (double) frameW / frameH;
        int w = (int) Math.round(Math.sqrt(area * aspect));
        int h = (int) Math.round(Math.sqrt(area / aspect));
        return new int[]{Math.max(1, w), Math.max(1, h)};
    }

    /** Ngang khi hình rộng hơn cao. */
    static boolean landscape(int frameW, int frameH) {
        return frameW > 0 && frameH > 0 && frameW > frameH;
    }

    /**
     * Kích thước hình nguồn để đặt cho khung xem trước (không phụ thuộc việc SDK có gọi setAspectRatio hay không).
     * Ưu tiên kích thước đang gửi (đã theo chiều hiển thị). Chưa có (mới bật camera) thì suy từ mức hiện tại và
     * chiều cửa sổ: cửa sổ ngang thì rộng hơn, dọc thì cao hơn. Không biết gì thì trả {0, 0}.
     */
    static int[] sourceSize(int sentW, int sentH, int levelW, int levelH, boolean windowLandscape) {
        if (sentW > 0 && sentH > 0) return new int[]{sentW, sentH};
        if (levelW > 0 && levelH > 0) {
            int big = Math.max(levelW, levelH);
            int small = Math.min(levelW, levelH);
            return windowLandscape ? new int[]{big, small} : new int[]{small, big};
        }
        return new int[]{0, 0};
    }

    /**
     * Có nên gọi PreviewTextureView.setAspectRatio lúc này: Core đã tạo xong, camera đang bật, kích thước nguồn hợp lệ
     * và khác lần đặt trước. Thiếu điều kiện nào thì không gọi (setAspectRatio chạm Log native của Linphone).
     */
    static boolean shouldSetAspect(boolean previewReady, int srcW, int srcH, int appliedW, int appliedH) {
        if (!previewReady || srcW <= 0 || srcH <= 0) return false;
        return srcW != appliedW || srcH != appliedH;
    }
}
