# Danh bạ Call Gia đình

## Home Assistant

1. Làm mới kho ứng dụng **VoIP Server** trong Home Assistant và cài **Call Gia đình - Danh bạ**. Bật ứng dụng rồi mở **Giao diện web** từ Home Assistant.
2. Tạo máy lẻ SIP trong add-on **VoIP Server** như hiện tại. Trong trang danh bạ, tạo nhóm và hồ sơ với cùng số máy lẻ, chọn tên, nhóm và ảnh. Ảnh được cắt vuông từ giữa, thu về tối đa 160 x 160 điểm ảnh và nén JPEG (chất lượng 75) khi lưu.
3. Mở **Quản lý nhóm** để tạo các nhóm trước, rồi chọn một hoặc nhiều nhóm khi tạo hoặc sửa hồ sơ. Người dùng thấy các thành viên có nhóm chung. Nhóm **Admin** xem toàn bộ danh bạ; các tài khoản thường chỉ thấy người thuộc Admin nếu có nhóm chung. Khi nâng cấp từ 0.1.0, mã đồng bộ và ảnh được giữ lại, nhóm cũ được chuyển sang danh sách nhóm và quyền riêng từng liên hệ được thay bằng quy tắc nhóm. Nhóm cũ tên Admin được đổi thành **Admin (cũ)** để quản trị viên chọn rõ tài khoản nào được cấp quyền Admin mới.
4. Trong Cloudflare Tunnel hiện có, tạo hostname HTTPS riêng, ví dụ `danhba.vietphuong.io.vn`, trỏ dịch vụ HTTP tới `http://192.168.12.116:8100`. Dùng đúng IP LAN và cổng API đã xuất bản của Home Assistant. Hostname dành cho API Android nên dùng xác thực mã máy lẻ trong ứng dụng, không yêu cầu đăng nhập tương tác qua Cloudflare Access. Đặt quy tắc bỏ qua bộ nhớ đệm nếu tunnel đang có quy tắc cache tùy chỉnh.
5. Giao diện quản lý mở qua Home Assistant Ingress. Dùng địa chỉ Home Assistant hiện có để quản lý từ xa. Cổng 8100 chỉ cung cấp API danh bạ và ảnh có xác thực.

## Android

1. Cài **Call Gia đình alpha.21** trở lên và thiết lập máy lẻ cùng mật khẩu SIP. Từ alpha.22, app điền sẵn `sip.vietphuong.io.vn` với TLS/SRTP và địa chỉ đồng bộ `https://danhba.vietphuong.io.vn` cho lần thiết lập mới. Các địa chỉ vẫn sửa được.
2. Mở **Cài đặt → Đồng bộ danh bạ**, nhập địa chỉ HTTPS vừa cấu hình và mã dành riêng cho đúng máy lẻ. Bấm **Lưu và đồng bộ**.
3. Danh bạ và thẻ gia đình hiển thị dữ liệu từ lần đồng bộ gần nhất. App kiểm tra thay đổi khi quay lại ứng dụng và chỉ tải ảnh mới. Khi mất mạng, app giữ danh bạ đã tải. Đổi mã hoặc sửa quyền trên trang quản lý có hiệu lực trên máy ở lần đồng bộ tiếp theo.
4. Danh bạ nhập tay từ phiên bản cũ không xuất hiện trong danh bạ đồng bộ. Khi nâng cấp tại chỗ, dữ liệu cũ được giữ trong cơ sở dữ liệu ứng dụng. Gỡ cài đặt Android sẽ xóa dữ liệu cục bộ. Các APK kiểm thử từ GitHub Actions có thể dùng chữ ký khác nhau giữa các lần dựng.

## Tiết kiệm băng thông (từ 0.3.0)

- **Ảnh đại diện:** ảnh cỡ lớn đã lưu từ bản cũ được chuyển đổi một lần khi add-on khởi động; ứng dụng sẽ tải lại những ảnh này. Ảnh không đọc được thì giữ nguyên và có cảnh báo trong log. Việc chuyển đổi không hoàn tác được, muốn giữ ảnh cỡ cũ thì sao lưu add-on trước khi nâng cấp.
- `GET /v1/avatar/<digest>` trả `ETag` và `Cache-Control: private, max-age=31536000, immutable`, trả 304 khi `If-None-Match` khớp. Mã và quyền nhìn thấy vẫn được kiểm tra ở mọi yêu cầu.
- `GET /v1/directory` trả 304 khi danh bạ không đổi.
- `GET /v1/presence` trả JSON gọn:

  ```json
  {"version":1,"account":"101","max_age_seconds":15,"statuses":{"102":"online","103":"push_ready"}}
  ```

  `"stale":true` chỉ xuất hiện khi không lấy được trạng thái từ tổng đài. Thân câu trả lời dưới 500 byte (chưa tính header HTTP) khi một người thấy tối đa 22 liên hệ với số máy lẻ 3 chữ số, hoặc 19 liên hệ với số 6 chữ số; nhiều hơn thì có thể vượt, tùy trạng thái.
- `POST /v1/device/heartbeat` gửi `{"app_state":"foreground"}` hoặc `{"app_state":"background"}`, nhận 204 không có thân.

## Liên thông với tổng đài (từ 0.3.0)

Liên thông cho phép ứng dụng Android đăng ký Push Token tại danh bạ, tổng đài lấy token đó khi có cuộc gọi, và danh bạ hiển thị trạng thái của từng người.

| Tùy chọn | Ý nghĩa |
|---|---|
| `internal_secret` | Mã bí mật dùng chung, tối thiểu 32 ký tự, đặt **giống hệt** ở add-on danh bạ và add-on VoIP Server. Để trống hoặc ngắn hơn 32 ký tự thì tắt liên thông. |
| `voip_url` | Địa chỉ API nội bộ của tổng đài. Mặc định `http://172.30.32.1:8200`. |

Sau khi đổi tùy chọn, khởi động lại add-on. Phía VoIP Server cần phiên bản có hỗ trợ liên thông và địa chỉ trỏ về cổng 8101 của add-on danh bạ.

- Cổng 8101 là API nội bộ, không được công bố ra mạng LAN. **Không** thêm cổng này vào Cloudflare Tunnel hay chuyển tiếp trên router. Tunnel chỉ trỏ tới cổng 8100.
- Cổng 8100 trả 404 cho mọi đường dẫn `/internal/`.

### Trạng thái trên ứng dụng

| Trạng thái | Điều kiện (xét theo thứ tự) |
|---|---|
| Đang bận | Máy lẻ đang đổ chuông hoặc đang gọi |
| Đang hoạt động | Đang đăng ký SIP, hoặc ứng dụng đang mở (nhịp tim trong 75 giây) |
| Sẵn sàng nhận cuộc gọi | Đã đăng ký push và ứng dụng báo về trong 45 phút |
| Không khả dụng | Còn lại |

Khi không hỏi được tổng đài, ứng dụng nhận cờ `stale` và trạng thái chỉ dựa vào nhịp tim; máy đang bận hoặc chỉ đăng ký SIP sẽ không được nhận ra. Điện thoại đang ngủ bị mất mạng có thể vẫn hiện "Sẵn sàng" tối đa 45 phút. Ứng dụng phiên bản cũ không gửi nhịp tim nên hiện "Không khả dụng" khi không đăng ký SIP, dù vẫn có thể gọi được.

Trang quản lý cho biết máy nào **Đã đăng ký push** (không hiển thị token). Bấm **Đổi mã máy này** hoặc **Xóa khỏi danh bạ** sẽ xóa Push Token của máy đó; sau khi đổi mã, máy phải thiết lập lại đồng bộ mới nhận được cuộc gọi đánh thức.

Nâng cấp từ 0.2.0 thêm bảng mới và thu nhỏ ảnh đại diện cỡ lớn; hồ sơ, nhóm và mã đồng bộ giữ nguyên. Nên sao lưu add-on trước khi nâng cấp và cập nhật danh bạ trước tổng đài và ứng dụng.

## Lưu trữ

Home Assistant lưu hồ sơ, ảnh và mã đồng bộ cùng Push Token trong dữ liệu riêng của ứng dụng danh bạ trên Pi. Sao lưu add-on này nếu cần chuyển sang máy khác. Asterisk chạy trong add-on VoIP Server riêng.
