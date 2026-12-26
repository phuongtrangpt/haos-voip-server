package vn.vietphuong.voip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

/** Loại mạng hiện tại và quy tắc SIP không mã hóa chỉ được dùng trong mạng nội bộ. */
final class NetworkStatus {
    private NetworkStatus() {
    }

    static NetworkCapabilities current(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager.getActiveNetwork();
        return network == null ? null : manager.getNetworkCapabilities(network);
    }

    static String label(NetworkCapabilities network, boolean tls) {
        if (network == null) return "Mất mạng";
        if (network.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "VPN";
        if (network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "4G/5G";
        if (network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return tls ? "Wi-Fi" : "LAN Wi-Fi";
        if (network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Mạng dây";
        return "Mạng khác";
    }

    /** SIP/RTP thuần không được đi qua 4G/5G. */
    static boolean cellularOnly(NetworkCapabilities network) {
        return network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !network.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    /** Địa chỉ IPv4 riêng, link-local hoặc dải VPN 100.64/10. */
    static boolean privateAddress(String host) {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        String[] parts = host.split("\\.");
        int[] octet = new int[4];
        for (int i = 0; i < 4; i++) {
            octet[i] = Integer.parseInt(parts[i]);
            if (octet[i] > 255) return false;
        }
        return octet[0] == 10 || (octet[0] == 172 && octet[1] >= 16 && octet[1] <= 31)
                || (octet[0] == 192 && octet[1] == 168) || (octet[0] == 169 && octet[1] == 254)
                || (octet[0] == 100 && octet[1] >= 64 && octet[1] <= 127);
    }

    /**
     * Máy chủ tổng đài: với TLS là tên miền hợp lệ; không mã hóa chỉ là IP riêng trong mạng nội bộ.
     * Dùng chung cho nhập tay và mã QR.
     */
    static boolean validHost(String host, boolean tls) {
        if (host == null) return false;
        if (tls) {
            return host.matches("(?i)(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,62}");
        }
        return privateAddress(host);
    }

    /** Trả thông báo lỗi, hoặc null nếu được phép kết nối SIP theo chế độ đã lưu. */
    static String blockReason(Context context, String host, boolean tls) {
        if (tls) return null;
        if (!privateAddress(host)) {
            return "Địa chỉ ngoài mạng nội bộ cần bật Kết nối Internet (TLS + SRTP) trong Tài khoản.";
        }
        if (cellularOnly(current(context))) {
            return "Chế độ mạng nội bộ không dùng qua 4G/5G. Bật Wi-Fi nhà hoặc VPN.";
        }
        return null;
    }
}
