package vn.vietphuong.voip;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import androidx.core.content.FileProvider;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Kho tệp riêng của chat: chat-files/&lt;mã tệp&gt;/&lt;tên&gt;. Mọi đường dẫn đều dựng từ mã đã kiểm tra và tên đã làm
 * sạch, rồi kiểm tra lại là nằm đúng trong thư mục của tệp. Các hàm đọc ghi chỉ gọi từ luồng nền.
 */
final class FileStore {
    /** Chừa lại để điện thoại không hết sạch bộ nhớ. */
    static final long SPARE_BYTES = 50L * 1024 * 1024;
    private static final String PART = ".part";
    private static final int MAX_EDGE = 2560;
    private static final int QUALITY = 88;
    private static final String FOLDER = "Call Gia đình";

    /** Lỗi có lời giải thích hiện được cho người dùng. */
    static final class Problem extends IOException {
        Problem(String message) {
            super(message);
        }
    }

    static final class Prepared {
        final File file;
        final String name;
        final String mime;

        Prepared(File file, String name, String mime) {
            this.file = file;
            this.name = name;
            this.mime = mime;
        }
    }

    private FileStore() {
    }

    private static File folder(Context context, String id) throws IOException {
        if (!FileOffer.validId(id)) throw new IOException("Mã tệp sai dạng");
        return new File(new File(context.getFilesDir(), "chat-files"), id);
    }

    private static File inside(File folder, String name) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Không tạo được thư mục tệp");
        File file = new File(folder, name);
        if (!folder.getCanonicalFile().equals(file.getCanonicalFile().getParentFile())) {
            throw new IOException("Đường dẫn tệp không hợp lệ");
        }
        return file;
    }

    static File target(Context context, String id, String name) throws IOException {
        return inside(folder(context, id), FileOffer.cleanName(name));
    }

    /** Tệp tạm khi đang nhận; tên đã làm sạch không bao giờ bắt đầu bằng dấu chấm nên không trùng. */
    static File partial(Context context, String id) throws IOException {
        return inside(folder(context, id), PART);
    }

    static boolean hasRoom(Context context, long bytes) {
        return context.getFilesDir().getUsableSpace() >= bytes + SPARE_BYTES;
    }

    static void delete(Context context, String id) {
        try {
            File folder = folder(context, id);
            File[] files = folder.listFiles();
            if (files != null) for (File file : files) file.delete();
            folder.delete();
        } catch (IOException error) {
            android.util.Log.w("CallGiaDinh", "Không xóa được tệp chat");
        }
    }

    static String displayName(Context context, Uri uri) {
        try (Cursor row = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) return FileOffer.cleanName(row.getString(0));
        } catch (RuntimeException error) {
            // Ứng dụng nguồn không cho biết tên: dùng tên chung.
        }
        return FileOffer.cleanName(null);
    }

    static String mimeOf(Context context, Uri uri, String name) {
        String mime = context.getContentResolver().getType(uri);
        if (mime == null || FileOffer.GENERIC.equals(mime)) mime = mimeByName(name);
        return FileOffer.cleanMime(mime);
    }

    private static String mimeByName(String name) {
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Chép nội dung người dùng chọn vào kho riêng, để tệp không đổi trong lúc mã hóa và gửi.
     *
     * @param photo true: ảnh chọn từ mục "Ảnh", được thu nhỏ và bỏ thông tin vị trí
     */
    static Prepared importFrom(Context context, String id, Uri uri, String name, String mime, boolean photo)
            throws IOException {
        if (photo && !animated(context, uri, mime)) {
            int dot = name.lastIndexOf('.');
            String jpeg = FileOffer.cleanName((dot > 0 ? name.substring(0, dot) : name) + ".jpg");
            File file = target(context, id, jpeg);
            shrink(context, uri, file);
            return new Prepared(file, jpeg, "image/jpeg");
        }
        File file = target(context, id, name);
        copy(context, uri, file);
        return new Prepared(file, name, mime);
    }

    private static void copy(Context context, Uri uri, File file) throws IOException {
        if (!hasRoom(context, 0)) throw new Problem("Điện thoại không đủ dung lượng trống");
        long total = 0;
        try (InputStream input = open(context, uri); FileOutputStream output = new FileOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1; ) {
                total += count;
                if (total > FileCrypto.MAX_SIZE) throw new Problem("Tệp lớn hơn 200 MB");
                output.write(buffer, 0, count);
                if (total % (4 * 1024 * 1024) < count && !hasRoom(context, 0)) {
                    throw new Problem("Điện thoại không đủ dung lượng trống");
                }
            }
            output.getFD().sync();
        }
        if (total == 0) throw new Problem("Tệp rỗng");
    }

    private static InputStream open(Context context, Uri uri) throws IOException {
        InputStream input;
        try {
            input = context.getContentResolver().openInputStream(uri);
        } catch (SecurityException error) {
            throw new Problem("Không còn quyền đọc tệp, hãy chọn lại");
        }
        if (input == null) throw new Problem("Không mở được tệp");
        return input;
    }

    /** GIF và WebP động phải gửi nguyên, vì chuyển sang JPEG sẽ mất chuyển động. */
    private static boolean animated(Context context, Uri uri, String mime) throws IOException {
        if ("image/gif".equals(mime)) return true;
        if (!"image/webp".equals(mime)) return false;
        byte[] head = new byte[21];
        int size = 0;
        try (InputStream input = new BufferedInputStream(open(context, uri))) {
            for (int count; size < head.length && (count = input.read(head, size, head.length - size)) != -1; ) {
                size += count;
            }
        }
        // Khối VP8X nằm ngay sau RIFF/WEBP; bit 0x02 của byte cờ là ảnh động.
        return size == head.length && head[12] == 'V' && head[13] == 'P' && head[14] == '8' && head[15] == 'X'
                && (head[20] & 0x02) != 0;
    }

    /**
     * Thu ảnh còn cạnh dài tối đa 2560 rồi ghi JPEG mới, nên không còn EXIF hay GPS. ImageDecoder tự xoay theo EXIF và
     * giải mã thẳng ở cỡ đích (tương đương inSampleSize), không mở cả ảnh gốc trong RAM.
     */
    private static void shrink(Context context, Uri uri, File file) throws IOException {
        if (!hasRoom(context, 0)) throw new Problem("Điện thoại không đủ dung lượng trống");
        Bitmap bitmap;
        try {
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.getContentResolver(), uri),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                        int width = info.getSize().getWidth();
                        int height = info.getSize().getHeight();
                        int edge = Math.max(width, height);
                        if (edge > MAX_EDGE) {
                            decoder.setTargetSize(Math.max(1, Math.round(width * (float) MAX_EDGE / edge)),
                                    Math.max(1, Math.round(height * (float) MAX_EDGE / edge)));
                        }
                    });
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            throw new Problem("Không đọc được ảnh");
        }
        try {
            if (bitmap.hasAlpha()) {
                // JPEG không có nền trong suốt: đặt lên nền trắng thay vì để thành đen.
                Bitmap flat = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(flat);
                canvas.drawColor(Color.WHITE);
                canvas.drawBitmap(bitmap, 0, 0, null);
                bitmap.recycle();
                bitmap = flat;
            }
            try (FileOutputStream output = new FileOutputStream(file)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, output)) {
                    throw new Problem("Không chuyển được ảnh");
                }
                output.getFD().sync();
            }
        } finally {
            bitmap.recycle();
        }
    }

    private static Uri share(Context context, PhoneBook.FileEntry entry) {
        return FileProvider.getUriForFile(context, context.getPackageName() + ".updates", new File(entry.path));
    }

    /** Loại tệp để chọn ứng dụng mở; máy kia không rõ thì đoán theo phần mở rộng. */
    private static String openMime(PhoneBook.FileEntry entry) {
        if (!FileOffer.GENERIC.equals(entry.mime)) return entry.mime;
        String guessed = mimeByName(entry.name);
        return guessed == null ? "*/*" : guessed;
    }

    static Intent viewIntent(Context context, PhoneBook.FileEntry entry) {
        return new Intent(Intent.ACTION_VIEW).setDataAndType(share(context, entry), openMime(entry))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    static Intent sendIntent(Context context, PhoneBook.FileEntry entry) {
        Uri uri = share(context, entry);
        Intent send = new Intent(Intent.ACTION_SEND).setType(openMime(entry)).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(android.content.ClipData.newRawUri(null, uri));
        return Intent.createChooser(send, "Chia sẻ");
    }

    /** Chép ra thư viện dùng chung qua MediaStore, không cần quyền bộ nhớ. Trả tên thư mục để báo người dùng. */
    static String saveToDevice(Context context, PhoneBook.FileEntry entry) throws IOException {
        boolean image = FileOffer.isImage(entry.mime);
        String place = (image ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS) + "/" + FOLDER;
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, entry.name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, entry.mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, place);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = null;
        boolean saved = false;
        try {
            uri = resolver.insert(image ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("MediaStore từ chối");
            try (InputStream input = new FileInputStream(entry.path);
                 OutputStream output = resolver.openOutputStream(uri)) {
                if (output == null) throw new IOException("MediaStore từ chối");
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1; ) output.write(buffer, 0, count);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, ready, null, null);
            saved = true;
            return place;
        } catch (RuntimeException error) {
            throw new IOException("MediaStore từ chối", error);
        } finally {
            if (!saved && uri != null) resolver.delete(uri, null, null);
        }
    }
}
