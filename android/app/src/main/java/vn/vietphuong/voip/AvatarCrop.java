package vn.vietphuong.voip;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

final class AvatarCrop extends View {
    private static final int OUTPUT_SIZE = 512;
    private final Bitmap image;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private float zoom = 1;
    private float offsetX;
    private float offsetY;
    private float lastX;
    private float lastY;

    private AvatarCrop(Context context, Bitmap image) {
        super(context);
        this.image = image;
        setContentDescription("Ảnh cắt vuông. Kéo ảnh để chọn vùng hiển thị.");
    }

    static void open(Activity activity, Uri uri, Consumer<Bitmap> onCrop) {
        ImageDecoder.Source source = ImageDecoder.createSource(activity.getContentResolver(), uri);
        CompletableFuture.supplyAsync(() -> {
            try {
                return ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
                    int longest = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                    decoder.setTargetSampleSize(Math.max(1, (longest + 2047) / 2048));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            } catch (IOException | SecurityException | IllegalArgumentException error) {
                return null;
            }
        }).thenAccept(image -> activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (image == null) {
                Toast.makeText(activity, "Không đọc được ảnh này.", Toast.LENGTH_SHORT).show();
                return;
            }
            AvatarCrop crop = new AvatarCrop(activity, image);
            LinearLayout controls = new LinearLayout(activity);
            controls.setOrientation(LinearLayout.VERTICAL);
            controls.setGravity(Gravity.CENTER_HORIZONTAL);
            controls.addView(crop, new LinearLayout.LayoutParams(-1, -2));
            SeekBar zoomControl = new SeekBar(activity);
            zoomControl.setContentDescription("Phóng to ảnh");
            zoomControl.setMax(100);
            zoomControl.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    crop.zoom = 1f + progress * 0.03f;
                    crop.clampOffsets();
                    crop.invalidate();
                }

                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
            controls.addView(zoomControl, new LinearLayout.LayoutParams(-1, -2));
            new AlertDialog.Builder(activity)
                    .setTitle("Cắt ảnh đại diện")
                    .setView(controls)
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Dùng ảnh", (dialog, button) -> onCrop.accept(crop.render()))
                    .show();
        }));
    }

    static File save(Context context, Bitmap bitmap) throws IOException {
        File directory = new File(context.getFilesDir(), "avatars");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create avatar directory");
        }
        File photo = File.createTempFile("avatar-", ".jpg", directory);
        try (FileOutputStream output = new FileOutputStream(photo)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 93, output)) {
                throw new IOException("Cannot encode avatar");
            }
        } catch (IOException error) {
            photo.delete();
            throw error;
        }
        return photo;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int maxHeight = getResources().getDisplayMetrics().heightPixels / 2;
        int side = Math.min(MeasureSpec.getSize(widthSpec), maxHeight);
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), side);
    }

    @Override protected void onDraw(Canvas canvas) {
        int side = getHeight();
        float left = (getWidth() - side) / 2f;
        canvas.save();
        canvas.clipRect(left, 0, left + side, side);
        canvas.translate(left, 0);
        drawPhoto(canvas, side);
        canvas.restore();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                lastX = x;
                lastY = y;
                return true;
            case MotionEvent.ACTION_MOVE:
                float side = Math.max(1, getHeight());
                offsetX += (x - lastX) / side;
                offsetY += (y - lastY) / side;
                lastX = x;
                lastY = y;
                clampOffsets();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                performClick();
                return true;
            default:
                return true;
        }
    }

    @Override public boolean performClick() {
        return super.performClick();
    }

    private void clampOffsets() {
        float scale = zoom / Math.min(image.getWidth(), image.getHeight());
        float maxX = (image.getWidth() * scale - 1) / 2f;
        float maxY = (image.getHeight() * scale - 1) / 2f;
        offsetX = Math.max(-maxX, Math.min(offsetX, maxX));
        offsetY = Math.max(-maxY, Math.min(offsetY, maxY));
    }

    private Bitmap render() {
        Bitmap result = Bitmap.createBitmap(OUTPUT_SIZE, OUTPUT_SIZE, Bitmap.Config.ARGB_8888);
        drawPhoto(new Canvas(result), OUTPUT_SIZE);
        return result;
    }

    private void drawPhoto(Canvas canvas, int side) {
        float scale = side * zoom / Math.min(image.getWidth(), image.getHeight());
        float width = image.getWidth() * scale;
        float height = image.getHeight() * scale;
        float x = (side - width) / 2 + offsetX * side;
        float y = (side - height) / 2 + offsetY * side;
        canvas.drawColor(Color.BLACK);
        canvas.drawBitmap(image, null, new RectF(x, y, x + width, y + height), paint);
    }
}
