package vn.vietphuong.voip;

import android.content.Context;
import android.util.AttributeSet;
import android.util.Size;
import org.linphone.mediastream.video.capture.CaptureTextureView;

/**
 * Khung xem trước camera của mình. SDK gọi setAspectRatio mỗi khi kích thước hình chụp đổi (đổi mức, đổi camera,
 * xoay), nên lớp này báo lại để khung nhỏ tính lại tỉ lệ ngay, không chờ lần render sau.
 */
public class PreviewTextureView extends CaptureTextureView {
    private Runnable sizeListener;

    public PreviewTextureView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    /** Đăng ký hàm được gọi trên luồng giao diện khi kích thước hình chụp thật sự đổi. */
    void setSizeListener(Runnable listener) {
        sizeListener = listener;
    }

    @Override
    public void setAspectRatio(int width, int height) {
        Size before = getPreviewVideoSize();
        super.setAspectRatio(width, height);
        Size after = getPreviewVideoSize();
        boolean changed = before.getWidth() != after.getWidth() || before.getHeight() != after.getHeight();
        // SDK có thể gọi từ luồng khác: đưa về luồng giao diện.
        if (changed && sizeListener != null) post(sizeListener);
    }
}
