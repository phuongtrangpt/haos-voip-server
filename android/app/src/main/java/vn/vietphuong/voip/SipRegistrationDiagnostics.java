package vn.vietphuong.voip;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.linphone.core.Factory;
import org.linphone.core.LogLevel;
import org.linphone.core.LoggingService;
import org.linphone.core.LoggingServiceListener;

final class SipRegistrationDiagnostics implements LoggingServiceListener {
    static final String PREFERENCE = "sip_registration_diagnostics";
    static final String DNS_OVERRIDE_PREFERENCE = "sip_registration_dns_override";
    private static final Pattern CONNECT_TARGET = Pattern.compile(
            "(?i)^Trying to connect to \\[\\w+://(.+):[0-9]+]\\s*$");
    private static final Pattern RESOLVED_ADDRESS = Pattern.compile("(?i)^\\S+ resolved to \\[?([0-9a-f:.]+)]?\\s*$");
    private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[a-f0-9.]*:[a-f0-9.:]+", Pattern.CASE_INSENSITIVE);
    private static final int TIMEOUT_MS = 20_000;
    private static final int MAX_EVENTS = 80;
    private static final Pattern REGISTER = Pattern.compile("^REGISTER[ \\t]+\\S+[ \\t]+SIP/2\\.0$");
    private static final Pattern RESPONSE = Pattern.compile("^SIP/2\\.0[ \\t]+([1-6][0-9]{2})(?:[ \\t].*)?$");
    private static final Pattern REGISTER_CSEQ = Pattern.compile("(?im)^CSeq:[ \\t]*[0-9]+[ \\t]+REGISTER[ \\t]*\\r?$");
    private static final Pattern CALL_ID = Pattern.compile("(?im)^(?:Call-ID|i):[ \\t]*([a-z0-9._+@%!=~-]{1,128})[ \\t]*\\r?$");
    private static final Pattern AUTH = Pattern.compile("(?im)^(?:Proxy-)?Authorization[ \\t]*:");

    // The native logger is shared by all Linphone Core instances in this process.
    // Session ownership and teardown run on the Android main thread.
    private static SipRegistrationDiagnostics active;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> finish("timeout");
    private final LoggingService service;
    private final int previousMask;
    private final String call;
    private final long started = SystemClock.elapsedRealtime();
    private final AtomicInteger emitted = new AtomicInteger();
    private volatile boolean stopped;

    private SipRegistrationDiagnostics(Factory factory, String call) {
        this.call = call;
        service = factory.getLoggingService();
        previousMask = service.getLogLevelMask();
        // Read SDK events through the listener. Keep raw SIP messages out of logcat and disk.
        factory.enableLogcatLogs(false);
        service.addListener(this);
        emit("begin");
        service.setLogLevel(LogLevel.Message);
        handler.postDelayed(timeout, TIMEOUT_MS);
    }

    static SipRegistrationDiagnostics start(Factory factory, String call) {
        if (active != null) active.finish("replaced");
        active = new SipRegistrationDiagnostics(factory, call);
        return active;
    }

    void finish(String reason) {
        if (stopped) return;
        stopped = true;
        handler.removeCallbacks(timeout);
        service.setLogLevelMask(previousMask);
        // Cuộc gọi có hình còn đang chạy thì vẫn cần mức Message cho SdkVideoLog.
        SdkVideoLog.keepLevel(service);
        service.removeListener(this);
        if (active == this) active = null;
        emit("end result=" + reason);
    }

    @Override public void onLogMessageWritten(LoggingService logger, String domain, LogLevel level, String message) {
        if (stopped || emitted.get() >= MAX_EVENTS || !"belle-sip".equalsIgnoreCase(domain)) return;
        String event = registrationEvent(message);
        if (event != null && emitted.incrementAndGet() <= MAX_EVENTS && !stopped) emit(event);
    }

    void recordDnsPolicy(boolean override) {
        emit(override ? "dns_policy mode=app_override server=1.1.1.1" : "dns_policy mode=system");
    }

    private void emit(String event) {
        Log.i("CallGiaDinh", "SIP_DIAG call=" + call + " elapsedMs="
                + (SystemClock.elapsedRealtime() - started) + " event=" + event);
    }

    static String registrationEvent(String message) {
        int newline = message.indexOf('\n');
        String summary = (newline < 0 ? message : message.substring(0, newline)).toLowerCase(Locale.ROOT);
        if (summary.contains("starting resolution of")) return "dns_start";
        if (summary.contains("dns resolution failed")) return "dns_failed";
        if (summary.contains("dns resolution returned")) return "dns_result";
        if (summary.contains("starting srv timer")) return "dns_address_fallback";
        if (summary.contains("starting aaaa timeout since a response is received")) return "dns_waiting_for_aaaa A=received";
        if (summary.startsWith("srv ") && summary.contains(" resolved to ")) return "dns_srv_result";
        if (summary.contains("using application supplied dns server list")
                || summary.contains("dns servers have been overriden by app")) return "dns_override_active";
        if (summary.startsWith("trying to connect to")) {
            Matcher target = CONNECT_TARGET.matcher(summary);
            return "transport_connect_start family=" + (target.matches() ? addressFamily(target.group(1)) : "unknown");
        }
        Matcher address = RESOLVED_ADDRESS.matcher(summary);
        if (address.matches()) {
            return "dns_address_result family=" + addressFamily(address.group(1));
        }
        if (summary.contains("connected at tcp level") || summary.contains("connected to http proxy")) {
            return "tls_handshake_start";
        }
        if (summary.contains("ssl handshake finished")) return "tls_handshake_done";
        if (summary.contains("ssl handshake failed") || summary.contains("ssl handshake took too much time")) {
            return "tls_handshake_failed";
        }
        if (newline < 0) return null;
        boolean sent = summary.contains("]: message sent to [");
        boolean received = summary.contains("]: received [") && summary.contains("new bytes from [");
        if (!sent && !received) return null;

        // Inspect only the first SIP message's start line and headers, never the body.
        int firstLineEnd = message.indexOf('\n', newline + 1);
        if (firstLineEnd < 0) return null;
        String firstLine = message.substring(newline + 1, firstLineEnd).trim();
        int headersEnd = message.indexOf("\r\n\r\n", firstLineEnd);
        if (headersEnd < 0) headersEnd = message.indexOf("\n\n", firstLineEnd);
        if (headersEnd < 0) return null;
        String headers = message.substring(firstLineEnd, headersEnd);
        String event;
        if (sent && REGISTER.matcher(firstLine).matches()) {
            event = AUTH.matcher(headers).find() ? "register_sent auth=yes" : "register_sent auth=no";
        } else if (received && REGISTER_CSEQ.matcher(headers).find()) {
            Matcher response = RESPONSE.matcher(firstLine);
            if (!response.matches()) return null;
            event = "register_response status=" + response.group(1);
        } else {
            return null;
        }
        Matcher id = CALL_ID.matcher(headers);
        if (id.find()) event += " registerId=" + id.group(1);
        return event;
    }

    private static String addressFamily(String address) {
        if (address.startsWith("[") && address.endsWith("]")) {
            address = address.substring(1, address.length() - 1);
        }
        int scope = address.indexOf('%');
        if (scope >= 0) address = address.substring(0, scope);
        if (IPV4.matcher(address).matches() || address.startsWith("::ffff:")) return "ipv4";
        if (IPV6.matcher(address).matches()) return "ipv6";
        return "unknown";
    }
}
