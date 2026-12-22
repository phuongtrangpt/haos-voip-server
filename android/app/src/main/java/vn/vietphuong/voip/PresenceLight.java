package vn.vietphuong.voip;

/** Bốn trạng thái presence của hợp đồng; giá trị lạ thì không hiển thị. */
enum PresenceLight {
    BUSY("busy", "Đang bận", R.color.presence_busy),
    ONLINE("online", "Đang hoạt động", R.color.presence_online),
    PUSH_READY("push_ready", "Sẵn sàng nhận cuộc gọi", R.color.presence_push_ready),
    OFFLINE("offline", "Không khả dụng", R.color.presence_offline);

    private final String status;
    final String label;
    final int color;

    PresenceLight(String status, String label, int color) {
        this.status = status;
        this.label = label;
        this.color = color;
    }

    static PresenceLight of(String status) {
        for (PresenceLight light : values()) if (light.status.equals(status)) return light;
        return null;
    }
}
