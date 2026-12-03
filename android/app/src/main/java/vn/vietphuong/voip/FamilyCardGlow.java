package vn.vietphuong.voip;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

public final class FamilyCardGlow extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    public FamilyCardGlow(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        paint.setStyle(Paint.Style.STROKE);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        paint.setShader(new LinearGradient(0, 0, Math.max(1, width), Math.max(1, height),
                new int[] {0xffe2afff, 0xff9c5dee, 0xffffd778},
                new float[] {0f, 0.48f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override protected void onDraw(Canvas canvas) {
        drawBorder(canvas, 7f, 32);
        drawBorder(canvas, 4f, 70);
        drawBorder(canvas, 1.4f, 245);
    }

    private void drawBorder(Canvas canvas, float widthDp, int alpha) {
        float width = widthDp * density;
        if (width >= Math.min(getWidth(), getHeight())) return;
        float inset = width / 2;
        float radius = 18 * density - inset;
        paint.setStrokeWidth(width);
        paint.setAlpha(alpha);
        canvas.drawRoundRect(inset, inset, getWidth() - inset, getHeight() - inset,
                radius, radius, paint);
    }
}
