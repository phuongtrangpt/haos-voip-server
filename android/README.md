# Call Gia đình (Android) — cài đặt trên nhiều máy

Bản `0.3.0`. Yêu cầu Android 10 trở lên và Google Play services. Trong nhà dùng Wi-Fi LAN hoặc VPN; bên ngoài dùng SIP TLS + SRTP. Push cần Internet.

Nên cập nhật theo thứ tự: **danh bạ → tổng đài → ứng dụng**. Ứng dụng vẫn gọi được với máy chủ cũ, nhưng không có đèn trạng thái và phải dán mã thiết bị thủ công.

## Cài mới

1. Cài APK, rồi mở **Cài đặt → Quyền ứng dụng** và bấm **Thiết lập tất cả quyền cần thiết**.
2. **Quét mã QR (khuyên dùng):** trên máy chủ, mở trang quản trị danh bạ (Ingress) và quét mã QR của thành viên bằng nút **Quét mã QR thiết lập** ở màn hình Gia đình khi chưa có tài khoản và danh bạ còn trống, hoặc trong **Cài đặt → Tài khoản** (luôn có). Ứng dụng hiện máy chủ và số máy để bạn xác nhận, rồi lưu tài khoản, tải danh bạ và đăng ký nhận cuộc gọi trong một bước. Trình quét dùng mô-đun của Google Play nên không cần quyền camera; nếu mô-đun chưa tải được, ứng dụng báo lỗi và bạn nhập tay như bước 3.
3. **Nhập tay (dự phòng):** **Cài đặt → Tài khoản:** nhập địa chỉ tổng đài, số máy lẻ, mật khẩu SIP rồi bấm **Lưu tài khoản**. Bản APK không nhúng khóa Firebase thì nhập thêm Project ID, App ID, API key.
4. **Cài đặt → Đồng bộ danh bạ** (nếu chưa làm bằng QR): nhập địa chỉ danh bạ và mã đồng bộ của máy lẻ rồi bấm **Lưu và đồng bộ**. Ứng dụng tự đăng ký Push token; không cần dán mã vào Home Assistant.
5. **Cài đặt → Nhận cuộc gọi ổn định:** làm theo các mục còn thiếu (toàn màn hình trên Android 14+, pin, và trên Xiaomi là Tự khởi động, Hiển thị trên màn hình khóa).

Các ô địa chỉ không có giá trị mặc định: nhập địa chỉ của chính hệ thống nhà bạn.

Địa chỉ danh bạ: **https://** với mọi tên miền; **http://** chỉ khi host là IP riêng dạng số (10.x, 172.16–31.x, 192.168.x, 169.254.x, 100.64–127.x), ví dụ `http://192.168.1.10:8100`. Ứng dụng không theo chuyển hướng.

Địa chỉ không mã hóa (tắt **Kết nối Internet**) chỉ nhận IP mạng nội bộ và không kết nối qua 4G/5G.

**Máy chủ danh bạ cũ:** vào **Tài khoản**, bấm **Sao chép mã thiết bị** và dán vào `extensions[].push_token` của đúng máy lẻ.

## Sử dụng

- Ba tab dưới: **Gia đình** (chạm thẻ để gọi), **Bàn phím số**, **Lịch sử**. **Chat** và **Cài đặt** nằm trên thanh trên cùng.
- Đèn trạng thái: đỏ *Đang bận*, xanh lá *Đang hoạt động* và *Sẵn sàng nhận cuộc gọi*, xám *Không khả dụng*. Đèn mờ là dữ liệu có thể đã cũ; không có đèn là máy chủ chưa cung cấp.
- Trong đoạn chat, nút **Đính kèm** gửi **Ảnh** (thu còn cạnh dài 2560, bỏ thông tin vị trí) hoặc **Tệp** (nguyên bản), tối đa 200 MB mỗi tệp và 10 tệp mỗi lần. Cần danh bạ từ 0.5.0. Tệp được mã hóa trên máy gửi và không lưu trên máy chủ, nên chỉ chuyển được khi cả hai điện thoại cùng có mạng; chưa xong thì tự chạy tiếp khi mở ứng dụng. Nhấn giữ một ảnh hoặc tệp để lưu vào máy, chia sẻ hoặc xóa.
- Trong cuộc gọi: Tắt mic, Loa ngoài, Giữ máy, chọn nguồn âm thanh (loa thoại, tai nghe, Bluetooth), Bàn phím DTMF, Thu nhỏ, Kết thúc. Cuộc gọi chạy trong dịch vụ nền nên vẫn tiếp tục khi màn hình bị đóng.

## Cập nhật trong ứng dụng

Ứng dụng tự kiểm tra GitHub Releases khi mở (tối đa 6 giờ một lần, không hỏi khi đang gọi). Cũng có thể bấm **Cài đặt → Kiểm tra cập nhật**. Lần đầu Android yêu cầu bật *Cho phép từ nguồn này*. Ứng dụng chỉ mở trình cài đặt khi tệp đúng dung lượng, mã kiểm tra, tên gói và chữ ký.

Cài đè giữ nguyên tài khoản, mã đồng bộ, danh bạ, tin nhắn và lịch sử.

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
Quy trình trên nhánh `main` kiểm tra chứng chỉ, tạo artifact `Call-Gia-Dinh-signed-firebase` và đăng GitHub Release
khi hai cấu hình ký và Firebase đã có. Artifact có chữ `debug` dành cho kiểm thử.

Cài đè cần cùng package `vn.vietphuong.voip`, cùng khóa ký và bản mới có
`versionCode` cao hơn. Trình cài đặt Android hoặc `adb install -r` giữ dữ liệu ứng
dụng, gồm máy lẻ và mật khẩu SIP, cấu hình Firebase, mã đồng bộ danh bạ, danh bạ,
tin nhắn và lịch sử cuộc gọi. Android quản lý nhạc chuông, rung và quyền đã cấp
theo ứng dụng. Các tùy chọn này được giữ khi cài đè với cùng kênh thông báo và quyền
hiện có. Google vẫn có thể đổi mã FCM theo vòng đời riêng của thiết bị.

CI cài bản mới đè lên alpha.34 và kiểm tra cấu hình, quyền micro và thông báo,
kênh cuộc gọi đến và lịch sử tin nhắn. Các bản ký phát hành kiểm tra với cùng
chứng chỉ trước khi xuất APK.
