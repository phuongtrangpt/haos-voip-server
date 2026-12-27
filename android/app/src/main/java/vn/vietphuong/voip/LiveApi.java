package vn.vietphuong.voip;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/**
 * Lời gọi HTTPS tới /v1/live/ của danh bạ (docs/chat-truc-tiep.md mục 1). Khác DeviceSync.send ở chỗ giữ kết nối sống:
 * đọc hết thân trả lời và chỉ disconnect() khi lỗi, để lần sau không phải bắt tay TLS lại.
 */
final class LiveApi {
    /** Lời gọi chờ của máy chủ dài tối đa 25 giây. */
    static final int POLL_TIMEOUT_MS = 35_000;
    private static final int SLICE = 16 * 1024;
    private static final int MAX_JSON = 512 * 1024;
    private static final byte[] NOTHING = new byte[0];

    static final class Reply {
        final int code;
        final byte[] body;

        Reply(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Cho luồng khác cắt ngang lời gọi đang chờ. Không gọi cancel() trên luồng chính vì đóng TLS là thao tác mạng. */
    static final class Handle {
        private HttpURLConnection current;
        private boolean cancelled;

        private synchronized void begin(HttpURLConnection request) throws IOException {
            if (cancelled) throw new IOException("Đã hủy");
            current = request;
        }

        private synchronized void end() {
            current = null;
        }

        void cancel() {
            HttpURLConnection request;
            synchronized (this) {
                cancelled = true;
                request = current;
            }
            if (request != null) request.disconnect();
        }
    }

    private LiveApi() {
    }

    static Reply json(DeviceSync.Config config, String method, String path, String json, int connectMs, int readMs,
                      Handle handle) throws IOException {
        return call(config, method, path, json == null ? null : json.getBytes(StandardCharsets.UTF_8),
                "application/json", connectMs, readMs, MAX_JSON, handle, () -> false);
    }

    /**
     * @param abort được hỏi giữa các đoạn 16 KB của thân gửi/nhận; true thì bỏ dở (nhường băng thông cho cuộc gọi)
     */
    static Reply call(DeviceSync.Config config, String method, String path, byte[] body, String type,
                      int connectMs, int readMs, int limit, Handle handle, BooleanSupplier abort) throws IOException {
        HttpURLConnection request = DirectorySync.openConnection(config.url + path);
        boolean finished = false;
        handle.begin(request);
        try {
            request.setConnectTimeout(connectMs);
            request.setReadTimeout(readMs);
            request.setRequestMethod(method);
            request.setUseCaches(false);
            request.setRequestProperty("Authorization", "Bearer " + config.code);
            request.setRequestProperty("X-Family-Extension", config.extension);
            if (body != null) {
                request.setRequestProperty("Content-Type", type);
                request.setDoOutput(true);
                // Thân lớn ghi thẳng ra mạng để cắt ngang được; thân nhỏ để bộ đệm lo, kết nối cũ đã chết thì tự gửi lại.
                if (body.length > SLICE) request.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = request.getOutputStream()) {
                    for (int at = 0; at < body.length; at += SLICE) {
                        if (abort.getAsBoolean()) throw new IOException("Tạm dừng");
                        output.write(body, at, Math.min(SLICE, body.length - at));
                    }
                }
            }
            int code = request.getResponseCode();
            InputStream stream = code >= 400 ? request.getErrorStream() : request.getInputStream();
            byte[] answer = stream == null ? NOTHING : read(stream, limit, abort);
            finished = true;
            return new Reply(code, answer);
        } catch (RuntimeException error) {
            // Bị disconnect() giữa chừng, HttpURLConnection của Android đôi khi ném lỗi không phải IOException.
            throw new IOException("Kết nối bị ngắt", error);
        } finally {
            handle.end();
            if (!finished) request.disconnect();
        }
    }

    private static byte[] read(InputStream stream, int limit, BooleanSupplier abort) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[SLICE];
            for (int count; (count = input.read(buffer)) != -1; ) {
                if (output.size() + count > limit) throw new IOException("Trả lời quá lớn");
                if (abort.getAsBoolean()) throw new IOException("Tạm dừng");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }
}
