# Call Gia đình (Android) — cài đặt trên nhiều máy

Bản `0.2.0` (versionCode 28). Yêu cầu Android 12 trở lên và Google Play services. Trong nhà dùng Wi-Fi LAN hoặc VPN; bên ngoài dùng SIP TLS + SRTP. Push cần Internet.

Nên cập nhật theo thứ tự: **danh bạ → tổng đài → ứng dụng**. Ứng dụng vẫn gọi được với máy chủ cũ, nhưng không có đèn trạng thái và phải dán mã thiết bị thủ công.

## Cài mới

1. Cài APK, cấp quyền thông báo và micro.
2. **Cài đặt → Tài khoản:** nhập địa chỉ tổng đài, số máy lẻ, mật khẩu SIP rồi bấm **Lưu tài khoản**. Bản APK không nhúng khóa Firebase thì nhập thêm Project ID, App ID, API key.
3. **Cài đặt → Đồng bộ danh bạ:** nhập địa chỉ HTTPS và mã đồng bộ của máy lẻ rồi bấm **Lưu và đồng bộ**. Ứng dụng tự đăng ký Push token; không cần dán mã vào Home Assistant.
4. **Cài đặt → Nhận cuộc gọi ổn định:** làm theo các mục còn thiếu (toàn màn hình trên Android 14+, pin, và trên Xiaomi là Tự khởi động, Hiển thị trên màn hình khóa).

Địa chỉ không mã hóa (tắt **Kết nối Internet**) chỉ nhận IP mạng nội bộ (10.x, 172.16–31.x, 192.168.x, 169.254.x, 100.64–127.x) và không kết nối qua 4G/5G.

**Máy chủ danh bạ cũ:** vào **Tài khoản**, bấm **Sao chép mã thiết bị** và dán vào `extensions[].push_token` của đúng máy lẻ.

## Sử dụng

- Ba tab dưới: **Gia đình** (chạm thẻ để gọi), **Bàn phím số**, **Lịch sử**. **Chat** và **Cài đặt** nằm trên thanh trên cùng.
- Đèn trạng thái: đỏ *Đang bận*, xanh lá *Đang hoạt động*, xanh dương *Sẵn sàng nhận cuộc gọi*, xám *Không khả dụng*. Đèn mờ là dữ liệu có thể đã cũ; không có đèn là máy chủ chưa cung cấp.
- Trong cuộc gọi: Tắt mic, Loa ngoài, Giữ máy, Thu nhỏ, Kết thúc. Cuộc gọi chạy trong dịch vụ nền nên vẫn tiếp tục khi màn hình bị đóng.

## Mạng yếu và chất lượng thoại

- Codec ưu tiên: Opus (FEC, DTX, tối đa 24 kbps, ptime 20 ms), sau đó G.722, PCMA, PCMU; codec khác bị tắt.
- Bộ đệm jitter thích ứng và tự điều chỉnh bitrate theo báo cáo mạng.
- Khử vọng dùng phần cứng nếu máy có, nếu không thì dùng bộ phần mềm của Linphone. Lọc ồn và tự cân bằng âm lượng do đường thoại của Android đảm nhiệm, chất lượng tùy từng máy.
- Nhận Push là ứng dụng đăng ký SIP và nhận cuộc gọi ngay khi đang đổ chuông; micro chỉ mở sau khi bấm **Nghe**.
- Đổi Wi-Fi ↔ di động (chế độ Internet) hoặc mất luồng thoại quá 6 giây thì ứng dụng đăng ký lại và thương lượng lại đường thoại. Wi-Fi yếu nhưng còn kết nối thì việc chuyển sang di động do Android quyết định.

Dùng mỗi máy lẻ cho một thiết bị. Nếu thiết bị đang dùng Linphone với cùng máy lẻ, đăng xuất tài khoản Linphone trước.

Phần Android dùng SDK Linphone theo GPL-3.0-only. Mã Add-on dùng GPL-2.0-only.

## Ký APK để cập nhật tại chỗ

Các bản phân phối dùng cùng khóa ký. Trong GitHub Actions, đặt secret
`VOIP_ANDROID_SIGNING_JSON` với nội dung tệp cấp cho quản trị viên. Secret này gồm
keystore PKCS12 dạng Base64 và mật khẩu. Giữ bản sao riêng để khôi phục khóa ký.
Quy trình trên nhánh `main` kiểm tra chứng chỉ và tạo artifact `Call-Gia-Dinh-signed-firebase`
khi hai cấu hình ký và Firebase đã có. Artifact có chữ `debug` dành cho kiểm thử.

Khi chuyển từ APK debug có chữ ký khác sang bản ký cố định với cùng package,
Android yêu cầu gỡ và cài lại một lần. Nếu cùng khóa ký, các phiên bản sau có thể
cài đè bằng trình cài đặt Android hoặc `adb install -r`.
