package vn.vietphuong.voip;

import android.os.SystemClock;
import android.util.Log;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.linphone.core.Factory;
import org.linphone.core.LogLevel;
import org.linphone.core.LoggingService;
import org.linphone.core.LoggingServiceListenerStub;

/**
 * Chép các dòng log video của Linphone liên quan đến khung khóa, PLI/FIR/VFU và xem trước camera sang logcat với tag
 * CallGiaDinh. Mục đích: đối chiếu trên máy thật xem yêu cầu khung khóa có tới bộ mã hóa không.
 *
 * Mức Message chỉ bật trong cuộc gọi có hình (hold/release, đếm số lượt). Logcat thô của SDK bị tắt để không lộ SIP.
 * Không ghi địa chỉ (IPv4/IPv6), tài khoản hay nội dung SIP; số dòng SDK_VIDEO mỗi giây bị giới hạn.
 */
final class SdkVideoLog {
    static final String TAG = "CallGiaDinh";
    /** Số dòng SDK_VIDEO tối đa mỗi giây, để một đợt log dày không làm nghẽn logcat. */
    static final int LINES_PER_SECOND = 20;
    private static final int DETAIL_MAX = 120;
    /** Địa chỉ IPv4, và địa chỉ IPv6 (nhóm hex có dấu hai chấm). */
    private static final Pattern ADDRESS = Pattern.compile(
            "\\b\\d{1,3}(\\.\\d{1,3}){3}\\b|\\b[0-9a-fA-F]{1,4}(:[0-9a-fA-F]{0,4}){2,}\\b");

    private static boolean installed;
    private static LoggingService service;
    private static int holds;
    private static int savedMask;
    private static final Budget budget = new Budget();
    /** Nhãn của dòng SDK báo luồng video khởi động lại do đổi kiểu hiển thị (bằng chứng của cách đổi mức một bước). */
    static final String DISPLAY_RESTART = "DISPLAY_RESTART";
    /** Số lần SDK báo khởi động lại luồng do đổi kiểu hiển thị, đếm từ lúc tiến trình có listener. */
    private static final AtomicInteger displayRestarts = new AtomicInteger();
    /** Số lần SDK đã gửi yêu cầu khung khóa (SIP INFO FIR hoặc RTCP), gồm cả yêu cầu của ứng dụng và của SDK. */
    private static final AtomicInteger vfuSent = new AtomicInteger();
    private static volatile long lastVfuAt = -1;

    private SdkVideoLog() {
    }

    /** Gắn listener một lần cho cả tiến trình (dịch vụ log của SDK là toàn cục). Tắt logcat thô của SDK. */
    static synchronized void install(Factory factory) {
        if (installed || factory == null) return;
        installed = true;
        try {
            factory.enableLogcatLogs(false);
            service = factory.getLoggingService();
            service.addListener(newListener());
        } catch (RuntimeException | LinkageError e) {
            // Thư viện native chưa sẵn sàng: bỏ qua, không làm hỏng cuộc gọi.
            service = null;
            installed = false;
            Log.w(TAG, "SDK_VIDEO_UNAVAILABLE " + e.getClass().getSimpleName());
        }
    }

    private static LoggingServiceListenerStub newListener() {
        return new LoggingServiceListenerStub() {
            @Override
            public void onLogMessageWritten(LoggingService logService, String domain, LogLevel level, String message) {
                String tag = classify(message);
                // Đếm trước khi giới hạn số dòng: bằng chứng khởi động lại không được mất vì ngân sách log.
                if (DISPLAY_RESTART.equals(tag)) displayRestarts.incrementAndGet();
                if ("VFU_TX".equals(tag)) {
                    vfuSent.incrementAndGet();
                    lastVfuAt = SystemClock.elapsedRealtime();
                }
                if (tag == null || !budget.take(SystemClock.elapsedRealtime())) return;
                String detail = safeDetail(message);
                Log.i(TAG, "SDK_VIDEO " + tag + " level=" + level + (detail == null ? "" : " msg=" + detail));
            }
        };
    }

    /** Thời điểm (elapsedRealtime) SDK gửi yêu cầu khung khóa gần nhất, -1 nếu chưa có. */
    static long lastVfuAt() {
        return lastVfuAt;
    }

    static int vfuSent() {
        return vfuSent.get();
    }

    /** Số lần SDK đã báo khởi động lại luồng do đổi kiểu hiển thị. Dùng để so trước/sau một re-INVITE. */
    static int displayRestarts() {
        return displayRestarts.get();
    }

    /** Có listener log của SDK không. Không có thì không có bằng chứng khởi động lại (xem VideoQuality). */
    static synchronized boolean listenerActive() {
        return installed && service != null;
    }

    /** Bật mức Message cho cuộc gọi có hình. Gọi cặp với {@link #release()}. */
    static synchronized void hold() {
        if (service == null) return;
        try {
            if (holds++ == 0) savedMask = service.getLogLevelMask();
            service.setLogLevel(LogLevel.Message);
        } catch (RuntimeException | LinkageError e) {
            holds = Math.max(0, holds - 1);
        }
    }

    /** Trả lại mức cũ khi không còn cuộc gọi có hình nào giữ. */
    static synchronized void release() {
        if (service == null || holds == 0) return;
        try {
            if (--holds == 0) service.setLogLevelMask(savedMask);
        } catch (RuntimeException | LinkageError e) {
            holds = 0;
        }
    }

    /**
     * Gọi sau khi SipRegistrationDiagnostics khôi phục mức cũ: nếu còn cuộc gọi có hình thì giữ lại mức Message.
     */
    static synchronized void keepLevel(LoggingService logService) {
        if (holds == 0 || logService == null) return;
        try {
            logService.setLogLevel(LogLevel.Message);
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "SDK_VIDEO_UNAVAILABLE " + e.getClass().getSimpleName());
        }
    }

    /**
     * Phân loại một dòng log của SDK. Trả về nhãn ngắn, hoặc null nếu không liên quan đến video khung khóa/xem trước.
     */
    static String classify(String message) {
        if (message == null) return null;
        String lower = message.toLowerCase(Locale.ROOT);
        if (message.contains("Display mode changed")) return DISPLAY_RESTART;
        // Quyết định khi re-INVITE về luồng: giữ nguyên (không khởi động lại) hay đổi mô tả SDP (có khởi động lại).
        if (message.contains("Stream updated, no need to restart")) return "RENDER_UNCHANGED";
        // Từ chối re-INVITE: còn một lệnh 491 đang chờ thử lại, hoặc update() không được phép ở trạng thái hiện tại.
        if (message.contains("keeping this state until scheduled retry")) return "RETRY_491";
        if (message.contains("Unable to send reINVITE or UPDATE request right now")) return "UPDATE_BLOCKED";
        if (message.contains("stream description has changed")) return "SDP_CHANGED";
        if (message.contains("Got RTCP FIR")) return "FIR_RX";
        if (message.contains("Ignoring RTCP FIR")) return "FIR_IGNORED";
        if (message.contains("Got RTCP PLI")) return "PLI_RX";
        if (message.contains("Request SIP INFO FIR") || message.contains("Request Full Intra Request")) return "VFU_TX";
        if (message.contains("VFU requested") || message.contains("PLI requested") || message.contains("FIR requested")) {
            return "ENC_REQ";
        }
        if (message.contains("requesting I-frame to the encoder")) return "ENC_IFRAME";
        if (lower.contains("waiting for key frame") || lower.contains("waiting for parameter sets")) return "KEYFRAME_WAIT";
        if (message.contains("Capture TextureView")) return "CAPTURE_VIEW";
        if (message.contains("Resizing camera video preview") || message.contains("preview size changed")) return "RESIZE";
        return null;
    }

    /** Chi tiết an toàn để ghi: null nếu có địa chỉ (IPv4/IPv6), tài khoản hoặc SIP; còn lại thì cắt ngắn. */
    static String safeDetail(String message) {
        if (message == null || message.contains("@") || message.contains("sip:") || message.contains("sips:")
                || message.contains("::") || ADDRESS.matcher(message).find()) {
            return null;
        }
        return message.length() <= DETAIL_MAX ? message : message.substring(0, DETAIL_MAX);
    }

    /** Ngân sách số dòng mỗi giây: tối đa LINES_PER_SECOND, đặt lại theo từng giây. */
    static final class Budget {
        private long second = -1;
        private int used;

        synchronized boolean take(long nowMs) {
            long s = nowMs / 1000;
            if (s != second) {
                second = s;
                used = 0;
            }
            if (used >= LINES_PER_SECOND) return false;
            used++;
            return true;
        }
    }
}
