package vn.vietphuong.voip;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

public final class SquarePortrait extends FrameLayout {
    public SquarePortrait(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY));
    }
}
