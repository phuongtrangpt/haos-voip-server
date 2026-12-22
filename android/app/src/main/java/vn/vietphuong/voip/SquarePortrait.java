package vn.vietphuong.voip;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** Khung ảnh chân dung vuông: centerCrop không cắt mất đầu người như khung dải ngang. */
public final class SquarePortrait extends FrameLayout {
    public SquarePortrait(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        // Màn hình ngang hoặc thấp: thu nhỏ khung để tên và nút Gọi vẫn thấy được.
        int limit = Math.round(getResources().getDisplayMetrics().heightPixels * 0.35f);
        int side = Math.min(MeasureSpec.getSize(widthSpec), limit);
        int square = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
        super.onMeasure(square, square);
    }
}
