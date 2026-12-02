# VoIP Server Android — nhận cuộc gọi thử nghiệm

Dùng Linphone trên máy gọi 101, APK trên máy nhận 102. Yêu cầu Android 12 trở lên, có Google Play services và Internet để nhận FCM. Khi bấm Nghe, máy nhận phải tới được IP LAN của Pi bằng Wi-Fi nội bộ hoặc VPN. Để Linphone đăng xuất 102 trước khi thử.

1. Tạo dự án Firebase, đăng ký Android app với package `vn.vietphuong.voip`. Trong cấu hình Firebase Android, lấy Project ID, App ID và API key của Android app. Điền ba mục vào APK cùng IP Pi, máy lẻ 102 và mật khẩu SIP. Cấp thông báo và micro, bấm **Lưu và sao chép mã thiết bị**.
2. Bật Firebase Cloud Messaging API và tạo khóa JSON riêng cho service account được phép gửi FCM HTTP v1 trong dự án. Qua Samba, đặt JSON tại `ssl/voip-firebase.json` của HAOS. Giữ file này trên Pi và bảo vệ bản sao lưu.
3. Cập nhật add-on sang bản thử nghiệm `0.1.0-alpha.2`. Đặt `push_extension: "102"` và dán mã thiết bị vào `push_device_token`. Giữ cấu hình SIP cũ, lưu rồi khởi động lại. Bỏ trống cả hai mục để quay về định tuyến SIP trực tiếp.
4. Khóa điện thoại 102, gọi từ 101, bấm **Nghe** trên thông báo. So sánh thời gian đổ chuông, thoại hai chiều và kết thúc từ mỗi bên. Thử Wi-Fi và VPN. Nếu mã thiết bị thay đổi, mở app để sao chép lại và cập nhật HAOS.

APK dùng thông báo cuộc gọi của Android. Khả năng nổi trên màn hình khóa tùy quyền thông báo, chế độ Không làm phiền và thiết lập HyperOS. Android có thể cần anh mở lại app sau khi chọn **Buộc dừng**. Giai đoạn này app chỉ nhận một cuộc gọi cho một máy lẻ đánh thức, chờ khoảng 30 giây và không có màn hình gọi đi. Nên giữ màn hình đàm thoại mở trong bản thử này.

Build thử bằng GitHub Actions **Build Android VoIP APK**. Artifact là APK ký debug, không chứa cấu hình hay khóa Firebase của anh. Phần Android phát hành theo GPL-3.0-only khi dùng SDK Linphone. Mã add-on giữ giấy phép GPL-2.0-only.
