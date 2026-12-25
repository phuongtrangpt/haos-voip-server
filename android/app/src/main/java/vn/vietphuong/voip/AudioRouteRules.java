package vn.vietphuong.voip;

/**
 * Quy tắc chọn nguồn âm thanh của cuộc gọi, tách khỏi Android để kiểm thử đơn vị.
 *
 * Thứ tự ưu tiên khi bắt đầu đàm thoại: tai nghe dây/USB, rồi Bluetooth (SCO, BLE, máy trợ thính), rồi mới đến loa
 * trong (thoại) hoặc loa ngoài (khi có hình). Khi có cả hai loại tai nghe thì chọn dây trước vì ổn định hơn.
 * Tai nghe vừa nối vào giữa cuộc gọi thì chuyển sang ngay, kể cả khi người dùng đã tự chọn nguồn khác.
 * Tai nghe vừa ngắt khi đang dùng thì về loa trong (thoại) hoặc loa ngoài (có hình).
 */
final class AudioRouteRules {
    /** Số lần thử nối Bluetooth SCO/BLE trước khi bỏ cuộc và về nguồn thay thế. */
    static final int MAX_TRIES = 3;

    /** Nguồn âm thanh theo góc nhìn người dùng. */
    enum Kind { EARPIECE, SPEAKER, WIRED, BLUETOOTH, NONE }

    private AudioRouteRules() {
    }

    /** Có phải tai nghe riêng tư (dây hoặc Bluetooth), không phải loa. */
    static boolean isPrivate(Kind kind) {
        return kind == Kind.WIRED || kind == Kind.BLUETOOTH;
    }

    /** Nguồn khi bắt đầu đàm thoại, khi chưa có lựa chọn của người dùng. */
    static Kind pickOnStart(boolean hasWired, boolean hasBluetooth, boolean video) {
        if (hasWired) return Kind.WIRED;
        if (hasBluetooth) return Kind.BLUETOOTH;
        return video ? Kind.SPEAKER : Kind.EARPIECE;
    }

    /**
     * Thiết bị vừa nối vào giữa cuộc gọi. Tai nghe mới luôn được chuyển sang, kể cả khi người dùng đã tự chọn. Không
     * phải tai nghe thì không đổi (trả về NONE).
     */
    static Kind onAttach(Kind attached) {
        return isPrivate(attached) ? attached : Kind.NONE;
    }

    /**
     * Thiết bị vừa ngắt. Nếu đang dùng tai nghe ngắt đó thì về loa theo loại cuộc gọi; còn tai nghe khác đang
     * nối thì chuyển sang tai nghe đó; không liên quan thì không đổi.
     */
    static Kind onDetach(Kind detached, boolean currentIsDetached, Kind otherPrivate, boolean video) {
        if (!isPrivate(detached) || !currentIsDetached) return Kind.NONE;
        if (isPrivate(otherPrivate)) return otherPrivate;
        return video ? Kind.SPEAKER : Kind.EARPIECE;
    }

    /** Nút nguồn tiếng: có tai nghe thì mở bảng chọn, không thì bật/tắt loa ngoài như cũ. */
    static boolean opensPicker(boolean privateConnected) {
        return privateConnected;
    }

    /** Đã nối xong khi nguồn thực tế trùng nguồn yêu cầu. Chưa trùng là đang kết nối (SCO mở chậm). */
    static boolean routeMatches(Kind requested, Kind actual) {
        return requested != Kind.NONE && requested == actual;
    }

    /** Còn được thử lại không; hết lượt thì phải quay về nguồn thay thế và báo rõ. */
    static boolean mayRetry(int attemptsDone) {
        return attemptsDone < MAX_TRIES;
    }

    /**
     * Nguồn thay thế khi tai nghe không nối được hoặc vừa ngắt: có hình thì loa ngoài; thoại thì loa trong. Máy không
     * có loa trong (máy tính bảng) thì luôn loa ngoài, không báo lỗi.
     */
    static Kind fallbackAfterFailure(boolean video, boolean hasEarpiece) {
        if (video || !hasEarpiece) return Kind.SPEAKER;
        return Kind.EARPIECE;
    }

    /** Chỉ phản ứng với thiết bị thật sự mới. Lần gọi đầu liệt kê các thiết bị đã có lúc bắt đầu thì bỏ qua. */
    static boolean shouldReactTo(boolean knownBefore) {
        return !knownBefore;
    }

    /** Nguồn yêu cầu là tai nghe thì phải chờ nối xong; loa ngoài và loa trong thì không hiện trạng thái chờ. */
    static boolean waitsForConnect(Kind requested) {
        return isPrivate(requested);
    }

    /**
     * Lệch phía SIP (đường ra của cuộc gọi không khớp nguồn đã yêu cầu) cần sửa, khi nguồn đó không tự theo chính sách
     * hệ thống. Chỉ sửa một lần và ghi log; không coi là thất bại tuyến.
     */
    static boolean sipNeedsFix(boolean sipFollowsPolicy, boolean sipTypeMatches) {
        return !sipFollowsPolicy && !sipTypeMatches;
    }

    /** Chuỗi kiểm tra còn hiệu lực khi không có lựa chọn nguồn mới sau nó. */
    static boolean isCurrent(int requestGeneration, int currentGeneration) {
        return requestGeneration == currentGeneration;
    }

    /**
     * Chữ ngắn một dòng trên nút nguồn tiếng, theo nguồn thật: "Bluetooth", "Tai nghe", "Loa ngoài", "Loa trong".
     * Đang chờ tai nghe nối thì "Đang kết nối…".
     */
    static String shortLabel(Kind kind, boolean connecting) {
        if (connecting) return "Đang kết nối…";
        switch (kind) {
            case BLUETOOTH: return "Bluetooth";
            case WIRED: return "Tai nghe";
            case SPEAKER: return "Loa ngoài";
            case EARPIECE: return "Loa trong";
            default: return "Âm thanh";
        }
    }

    /** Nhãn hiện trên nút và bảng chọn. Đang chờ thì nói rõ là đang kết nối. */
    static String label(Kind kind, boolean connecting, String deviceName) {
        String name = deviceName == null || deviceName.isEmpty() ? "" : " · " + deviceName;
        if (connecting) {
            return kind == Kind.BLUETOOTH ? "Đang kết nối Bluetooth…" : "Đang kết nối tai nghe…";
        }
        switch (kind) {
            case SPEAKER: return "Loa ngoài";
            case WIRED: return "Tai nghe dây" + name;
            case BLUETOOTH: return "Bluetooth" + name;
            case EARPIECE: return "Loa trong";
            default: return "Tự động";
        }
    }
}
