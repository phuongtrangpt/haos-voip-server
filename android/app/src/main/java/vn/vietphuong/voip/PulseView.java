package vn.vietphuong.voip;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** Sóng tỏa quanh avatar khi đang kết nối hoặc đổ chuông. */
public final class PulseView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
    private boolean pulsing;

    public PulseView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setColor(context.getColor(R.color.app_primary));
        animator.setDuration(1800);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> invalidate());
    }

    void setPulsing(boolean active) {
        if (pulsing == active) return;
        pulsing = active;
        update();
    }

    private void update() {
        if (pulsing && isShown()) {
            if (!animator.isStarted()) animator.start();
        } else {
            animator.cancel();
        }
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        update();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        update();
    }

    @Override protected void onDetachedFromWindow() {
        animator.cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (!pulsing) return;
        float outer = Math.min(getWidth(), getHeight()) / 2f;
        float inner = outer * 0.72f;
        float phase = (Float) animator.getAnimatedValue();
        for (int ring = 0; ring < 3; ring++) {
            float progress = (phase + ring / 3f) % 1f;
            paint.setAlpha((int) (90 * (1f - progress)));
            canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, inner + (outer - inner) * progress, paint);
        }
    }
}
