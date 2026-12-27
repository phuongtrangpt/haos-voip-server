# Kế hoạch v0.3: máy chủ tập trung chạy ngoài Home Assistant

Trạng thái: **bản phân tích, chưa triển khai.** Cần chốt các câu hỏi ở mục 7 trước khi viết mã.

**Quyết định 25/12/2026: không làm ứng dụng iPhone.** Mục 4 và các phần APNs chỉ giữ lại để tra cứu, không triển khai.

## 1. Mục tiêu

1. Một máy chủ tập trung (tổng đài và danh bạ) cài được trên Linux hoặc Windows.
2. Add-on Home Assistant hiện có vẫn chạy, dùng chung mã nguồn.

## 2. Hiện trạng liên quan

| Phần | Hiện tại | Việc phải đổi |
|---|---|---|
| Cấu hình tổng đài | Đọc `/data/options.json` | Dùng lại được, chỉ cần gắn tệp vào container |
| Web quản trị tổng đài | Chỉ nhận IP Ingress; lưu tùy chọn qua Supervisor API | Thêm đăng nhập riêng và ghi thẳng tệp khi không có Supervisor |
| API nội bộ 8200 / 8101 | Giới hạn theo dải mạng Supervisor | Cho cấu hình dải mạng, mặc định vẫn đóng |
| Web quản trị danh bạ | Chỉ nhận IP Ingress | Thêm đăng nhập |
| Chứng chỉ TLS | Lấy từ `/ssl` của Home Assistant | Tự cấp và gia hạn Let's Encrypt |

## 3. Máy chủ tập trung

### Phương án

| Phương án | Mô tả | Đánh giá |
|---|---|---|
| **A (đề xuất)** | `docker compose` gồm hai container hiện có, thêm chế độ độc lập, một trang đăng nhập chung | Ít viết lại, giữ được kiểm thử và add-on HA |
| B | Gộp thành một ứng dụng, viết lại giao diện quản trị | Gọn hơn khi dùng, nhưng viết lại nhiều và phải duy trì hai nhánh mã |

Thành phần của phương án A:

- `deploy/docker-compose.yml`: tổng đài (mạng host), danh bạ, proxy HTTPS (ví dụ Caddy) cho API 8100 và web quản trị.
- Tệp cấu hình một chỗ: tên miền, mã nội bộ, khóa FCM.
- Script cài đặt: kiểm tra Docker, sinh mã bí mật, mở tường lửa (5061/TCP, 10000–10100/UDP, 443/TCP).
- Sao lưu, khôi phục dữ liệu và chuyển dữ liệu từ add-on HA sang.

Ràng buộc bảo mật giữ nguyên: ra Internet chỉ dùng SIP TLS 5061 với SRTP bắt buộc; không mở 5060 hay RTP thuần; web quản trị không mở ra Internet nếu không có đăng nhập và HTTPS.

### Linux và Windows

- **Linux (đề xuất):** Debian hoặc Ubuntu, amd64 hoặc aarch64, Docker Engine. Đây là môi trường chính được hỗ trợ.
- **Windows:** Asterisk không có bản Windows chính thức. Đề xuất chạy trong **máy ảo Linux (Hyper-V, card mạng bridge)** rồi cài như trên.
- **Docker Desktop trên Windows:** không đề xuất. Theo phản ánh trên diễn đàn, mạng host của Docker Desktop khác Linux và không giữ IP nguồn, dễ lỗi âm thanh. Chưa tự kiểm chứng; nếu bắt buộc dùng thì phải thử riêng trước.

## 4. Ứng dụng iOS (đã bỏ, chỉ để tra cứu)

### Điều kiện bắt buộc

- Tài khoản Apple Developer trả phí (99 USD/năm): không có thì không dùng được PushKit.
- Máy Mac để gỡ lỗi trên iPhone thật. GitHub Actions có runner macOS để build, nhưng gỡ lỗi cuộc gọi chỉ bằng CI là rất khó.

### Khác biệt so với Android

- Cuộc gọi đến khi app không chạy phải đi qua **PushKit + CallKit**. Mỗi VoIP push bắt buộc hiện ngay một cuộc gọi trên CallKit, nếu không iOS tắt app và có thể ngừng giao push.
- Vì vậy **không gửi `cancel_call`, `busy_missed`, `chat_message` bằng VoIP push**. Hủy cuộc gọi dùng SIP CANCEL; nếu app chưa đăng ký kịp thì tự đóng cuộc gọi khi hết hạn chờ. Gọi nhỡ và chat dùng thông báo đẩy thường.
- VoIP push gửi **thẳng tới APNs** (khóa `.p8`, `apns-push-type: voip`). Không tìm thấy tài liệu chính thức nào cho thấy FCM hỗ trợ loại này.
- Không có tự cập nhật trong app; phát hành qua kênh của Apple.

### Cách xây dựng

- Swift + SwiftUI, Linphone SDK (cùng dòng 5.4 với Android), đề xuất iOS 16 trở lên.
- Thư mục `ios/`, subagent riêng `ios-client`.
- Giữ nguyên hợp đồng: khóa payload, header `X-VoIP-Call`, API danh bạ, bốn trạng thái presence.

### Phân phối và giấy phép

Linphone SDK dùng GPL-3.0. Điều khoản của App Store (kể cả TestFlight) thường bị coi là xung đột với GPL. Đây không phải tư vấn pháp lý.

| Cách phát hành | Giới hạn | Ghi chú |
|---|---|---|
| **Ad Hoc (đề xuất)** | Tối đa 100 thiết bị, hồ sơ hết hạn sau khoảng 1 năm | Hợp với gia đình; phải lấy UDID từng máy |
| TestFlight | Mỗi bản hết hạn sau 90 ngày | Cài dễ, nhưng vướng vấn đề GPL nói trên |
| App Store | Phải qua duyệt | Cần giấy phép thương mại của Belledonne |

## 5. Hợp đồng mới phải chốt trước khi giao việc

- Bỏ dự phòng `extensions[].push_token` như đã dự kiến cho v0.3.

## 6. Giai đoạn triển khai

| Giai đoạn | Nội dung | Tiêu chí đạt |
|---|---|---|
| 1 | Máy chủ độc lập trên Linux | `test-container.sh` đạt; hai máy Android gọi nhau qua máy chủ mới; add-on HA vẫn đạt CI |
| 2 | Hướng dẫn và kiểm thử trên Windows (máy ảo Linux) | Cài theo hướng dẫn từ đầu, gọi được từ 4G |

## 7. Cần người dùng quyết định

1. Máy chủ mới thay Home Assistant hay chạy song song? Cài trên máy nào?
2. Trên Windows có chấp nhận dùng máy ảo Linux không?

## Nguồn tham khảo

- [CometChat: thông báo đẩy iOS](https://www.cometchat.com/docs/notifications/ios-fcm-push-notifications)
- [Azure: APNs VoIP](https://learn.microsoft.com/ms-my/azure/notification-hubs/voip-apns)
- [TestFlight](https://testflight.apple.com/)
- [Hướng dẫn phân phối iOS 2026](https://foresightmobile.com/blog/ios-app-distribution-guide-2026)
- [Linphone SDK](https://github.com/BelledonneCommunications/linphone-sdk)
- [Docker diễn đàn: mạng host trên Docker Desktop](https://forums.docker.com/t/host-networking-not-working-on-docker-desktop-in-wsl2-with-mirrored-mode/147994)
