# Call Gia đình cho Home Assistant

Gọi thoại, gọi video và nhắn tin trong gia đình, chạy trên Home Assistant OS của chính bạn. Gồm add-on tổng đài (Asterisk 22), add-on danh bạ và ứng dụng Android.

## Cần có

- Home Assistant OS trên máy `aarch64` hoặc `amd64`, có IP LAN cố định (đặt DHCP lease trên router).
- Điện thoại Android 10 trở lên, có Google Play services và Internet để nhận thông báo cuộc gọi.

Để gọi trong nhà, bạn **không** cần tạo dự án Firebase, tên miền, chứng chỉ hay mở cổng router.

## Cài đặt

[![Thêm kho vào Home Assistant](https://my.home-assistant.io/badges/supervisor_add_addon_repository.svg)](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fphuongtrangpt%2Fhaos-voip-server)

1. Bấm nút trên để thêm kho. Trong cửa hàng add-on, cài và khởi động **Call Gia đình - Danh bạ**, rồi **VoIP Server**. Tổng đài được dựng ngay trên máy bạn nên lần đầu có thể mất nhiều phút.
2. Mở **Danh bạ** trên thanh bên, thêm từng người trong nhà. Máy lẻ và mật khẩu được tạo tự động.
3. Trên mỗi điện thoại, tải APK từ [bản phát hành mới nhất](https://github.com/phuongtrangpt/haos-voip-server/releases/latest) và cài.
4. Trong ứng dụng, bấm **Quét mã QR thiết lập** và quét mã của người đó trong trang Danh bạ.
5. Cấp các quyền ứng dụng yêu cầu. Trên Xiaomi và một số hãng khác cần bật thêm **Tự khởi động**.

Mã QR chứa mật khẩu của máy lẻ: không chụp gửi qua mạng xã hội.

## Gọi từ bên ngoài nhà

Mặc định chỉ gọi được khi điện thoại ở cùng mạng LAN với Home Assistant. Muốn gọi qua 4G/5G thì dùng VPN về nhà, hoặc bật chế độ Internet: cần tên miền, chứng chỉ, IP công cộng và chuyển tiếp cổng. Xem [hướng dẫn](docs/internet.md).

**Không bao giờ mở cổng 5060, 8100, 8098, 8099, 8101 hay 8200 ra Internet.**

## Quyền riêng tư

- Âm thanh và hình ảnh đi giữa điện thoại và máy Home Assistant của bạn, không qua máy chủ của dự án.
- Android chỉ được đánh thức qua Google (FCM). Tổng đài gửi tín hiệu đó qua một cầu nối của dự án. Nội dung được mã hóa trước khi rời nhà bạn; cầu nối và Google không đọc được số máy hay tin nhắn. Họ vẫn thấy mã thiết bị, thời điểm và kích thước gói; cầu nối còn thấy IP nhà bạn.
- Cầu nối ngừng chạy hoặc nhà mất Internet thì điện thoại không đổ chuông. Có thể [tự chạy cầu nối](relay/README.md), hoặc dùng Firebase riêng bằng cách tự dựng APK.

## Tài liệu

- [Tổng đài](voip_server/DOCS.md) · [Danh bạ](family_directory/DOCS.md) · [Ứng dụng Android](android/README.md)
- [Gọi qua Internet](docs/internet.md) · [Bảo trì và xử lý lỗi](docs/bao-tri.md) · [Lịch sử thay đổi](CHANGELOG.md)
- Lập trình viên: [kiến trúc và kiểm thử](CLAUDE.md), [hợp đồng cầu nối](docs/cau-noi-push.md)

Giấy phép: add-on và cầu nối GPL-2.0-only; ứng dụng Android GPL-3.0-only do dùng Linphone SDK. Asterisk và các gói Alpine giữ giấy phép riêng.
