package vn.vietphuong.voip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Kiểm tra nguyên nhân khi cuộc gọi đi hết thời gian chờ.
 * Chạy trên luồng nền, trả kết quả trên luồng chính. Không ghi host, IP, số máy hay mật khẩu ra log.
 */
final class ConnectionCheck {
    private ConnectionCheck() {
    }

    /** Cổng SIP TLS của tổng đài. */
    static final int TLS_PORT = 5061;
    /** Hạn mỗi bước kết nối và bắt tay TLS. */
    static final int STEP_TIMEOUT_MS = 4_000;

    /** Mã kết quả và câu thông báo hiển thị cho người dùng. */
    enum Result {
        DNS("Không phân giải được tên miền tổng đài. Kiểm tra DNS hoặc DDNS."),
        PORT("Từ mạng này không mở được cổng 5061 của tổng đài. Kiểm tra chuyển tiếp cổng trên tất cả router."),
        TLS("Bắt tay TLS thất bại. Kiểm tra chứng chỉ và tên miền của tổng đài."),
        OK("Đã tới được tổng đài nhưng chưa đăng ký SIP được. Kiểm tra máy lẻ và mật khẩu."),
        SUBNET("Điện thoại không cùng mạng với tổng đài. Hãy bắt Wi-Fi của router chứa tổng đài, "
                + "hoặc dùng chế độ Internet (TLS + SRTP)."),
        TIMEOUT("Hết thời gian chờ. Kiểm tra mạng và gọi lại.");

        final String message;

        Result(String message) {
            this.message = message;
        }
    }

    /** Nhận kết quả trên luồng chính. */
    interface Callback {
        void onResult(Result result);
    }

    /** Chạy kiểm tra nền rồi gọi callback trên luồng chính. */
    static void run(Context context, boolean tls, String host, Callback callback) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        Thread thread = new Thread(() -> {
            Result result;
            try {
                result = tls ? checkTls(host) : checkLan(app, host);
            } catch (RuntimeException error) {
                result = Result.TIMEOUT;
            }
            final Result done = result;
            main.post(() -> callback.onResult(done));
        }, "conn-check");
        thread.setDaemon(true);
        thread.start();
    }

    /** Chế độ TLS: DNS -> cổng 5061 -> bắt tay TLS có kiểm tra tên máy chủ. */
    static Result checkTls(String host) {
        // Tổng đài chỉ nghe IPv4: bỏ qua bản ghi AAAA, chỉ chọn địa chỉ IPv4 đầu tiên.
        InetAddress address = null;
        try {
            for (InetAddress candidate : InetAddress.getAllByName(host)) {
                if (candidate instanceof Inet4Address) {
                    address = candidate;
                    break;
                }
            }
        } catch (UnknownHostException | SecurityException error) {
            return Result.DNS;
        }
        if (address == null) return Result.DNS;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(address, TLS_PORT), STEP_TIMEOUT_MS);
        } catch (IOException error) {
            closeQuietly(socket);
            return Result.PORT;
        }
        SSLSocket tlsSocket = null;
        try {
            socket.setSoTimeout(STEP_TIMEOUT_MS);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            tlsSocket = (SSLSocket) factory.createSocket(socket, host, TLS_PORT, true);
            tlsSocket.setSoTimeout(STEP_TIMEOUT_MS);
            SSLParameters parameters = tlsSocket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tlsSocket.setSSLParameters(parameters);
            tlsSocket.startHandshake();
            return Result.OK;
        } catch (IOException error) {
            return Result.TLS;
        } finally {
            if (tlsSocket != null) closeQuietly(tlsSocket);
            closeQuietly(socket);
        }
    }

    /**
     * Chế độ LAN (UDP 5060): không thăm dò được cổng từ xa, chỉ so subnet IPv4 của điện thoại với tổng đài.
     * Không đủ dữ liệu (host không phải IPv4 hoặc không đọc được địa chỉ mạng) thì giữ câu hết thời gian chờ.
     */
    static Result checkLan(Context context, String host) {
        byte[] target = parseIPv4(host);
        if (target == null) return Result.TIMEOUT;
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return Result.TIMEOUT;
        Network network = manager.getActiveNetwork();
        if (network == null) return Result.TIMEOUT;
        LinkProperties properties = manager.getLinkProperties(network);
        if (properties == null) return Result.TIMEOUT;
        List<byte[]> addresses = new ArrayList<>();
        List<Integer> prefixes = new ArrayList<>();
        for (LinkAddress link : properties.getLinkAddresses()) {
            InetAddress inet = link.getAddress();
            if (inet instanceof Inet4Address) {
                addresses.add(inet.getAddress());
                prefixes.add(link.getPrefixLength());
            }
        }
        if (addresses.isEmpty()) return Result.TIMEOUT;
        byte[][] addressArray = addresses.toArray(new byte[0][]);
        int[] prefixArray = new int[prefixes.size()];
        for (int i = 0; i < prefixArray.length; i++) prefixArray[i] = prefixes.get(i);
        return hostInSubnets(target, addressArray, prefixArray) ? Result.TIMEOUT : Result.SUBNET;
    }

    /** Đúng khi host nằm trong ít nhất một subnet IPv4 của điện thoại. */
    static boolean hostInSubnets(byte[] host, byte[][] addresses, int[] prefixes) {
        if (host == null || addresses == null || prefixes == null || addresses.length != prefixes.length) {
            return false;
        }
        for (int i = 0; i < addresses.length; i++) {
            if (sameSubnet(host, addresses[i], prefixes[i])) return true;
        }
        return false;
    }

    /**
     * Hai địa chỉ có cùng tiền tố {@code prefixLength} bit hay không.
     * Hàm thuần Java để kiểm thử đơn vị. Độ dài hai mảng phải bằng nhau (4 byte cho IPv4).
     */
    static boolean sameSubnet(byte[] address, byte[] network, int prefixLength) {
        if (address == null || network == null || address.length != network.length) return false;
        int bits = address.length * 8;
        if (prefixLength < 0 || prefixLength > bits) return false;
        int full = prefixLength / 8;
        int rest = prefixLength % 8;
        for (int i = 0; i < full; i++) {
            if (address[i] != network[i]) return false;
        }
        if (rest == 0) return true;
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (address[full] & mask) == (network[full] & mask);
    }

    /** Đổi chuỗi IPv4 dạng số (không tra DNS) thành 4 byte; null nếu không hợp lệ. */
    static byte[] parseIPv4(String text) {
        if (text == null || !text.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return null;
        String[] parts = text.split("\\.");
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            int value = Integer.parseInt(parts[i]);
            if (value > 255) return null;
            out[i] = (byte) value;
        }
        return out;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Đã đóng hoặc đang lỗi: không cần xử lý thêm.
        }
    }
}
