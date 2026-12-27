# Danh bạ Call Gia đình

Add-on này lưu danh bạ gia đình (tên, ảnh, nhóm) và phục vụ ứng dụng Android đồng bộ về máy. Trang quản trị mở qua Home Assistant (Ingress). Các ví dụ dưới đây dùng địa chỉ mẫu `192.168.1.10` và `example.com`; thay bằng địa chỉ thật của bạn.

## Cài đặt mới trong mạng LAN

Làm theo thứ tự. Cách này không cần tên miền, không cần Internet.

1. Cài add-on **VoIP Server** trước và khởi động. Lần chạy đầu, nó tự tạo hai máy lẻ **101** và **102** với mật khẩu ngẫu nhiên, và tự ghép với danh bạ khi danh bạ đã cài.
2. Cài add-on **Call Gia đình - Danh bạ** rồi khởi động. Không cần điền tùy chọn nào: mã nội bộ được tạo và ghép tự động qua cổng 8101 trong mạng nội bộ của Home Assistant.
3. Mở **Giao diện web** của add-on danh bạ từ Home Assistant. Mục **Ghép với tổng đài** phải ghi "Đã ghép với tổng đài". Nếu ghi "Chưa ghép", kiểm tra add-on VoIP Server đang chạy rồi chờ tới chu kỳ thử lại của nó.
4. Trang quản trị đang trống thì có gợi ý thêm máy **101** và **102**. Ô **Số máy lẻ** đã điền sẵn 101.
   - Nhóm **Gia đình** được tạo sẵn và được chọn mặc định khi thêm thành viên. Thêm nhóm khác trong **Quản lý nhóm** nếu cần.
   - Khi lưu thành viên có số chưa có trong tổng đài, add-on tự tạo máy lẻ đó trong VoIP Server với mật khẩu ngẫu nhiên. Nếu tổng đài không trả lời, hồ sơ vẫn được lưu và trang hiện cảnh báo; khi đó thử lại sau hoặc tạo máy trong VoIP Server.
5. Với mỗi thành viên, bấm **Tạo mã QR thiết lập**. Trang mới hiện mã QR (nền trắng, có viền trắng quanh). Mã này chứa mật khẩu SIP của máy lẻ và mã đồng bộ, nên chỉ mở khi đứng trước người được cấp máy.
6. Trên điện thoại Android đã cài ứng dụng **Call Gia đình**, dùng chức năng thiết lập bằng mã QR và quét mã này. Điện thoại sẽ nhận máy lẻ, địa chỉ tổng đài và địa chỉ đồng bộ danh bạ.

Nếu không quét được, nhập tay trong ứng dụng: địa chỉ đồng bộ `http://192.168.1.10:8100`, mã đồng bộ trong trang quản trị (ô **Mã của máy ...**), và máy lẻ cùng mật khẩu SIP trong phần cài đặt tổng đài.

Ứng dụng chỉ chấp nhận địa chỉ `http://` khi là IP mạng riêng (ví dụ 192.168.x.x). Mọi địa chỉ khác phải là `https://`.

## Đưa ra Internet sau khi LAN đã chạy

Chỉ làm khi cần dùng ngoài nhà. Nguyên tắc: không mở SIP 5060 hay RTP ra Internet; chỉ đưa danh bạ qua HTTPS.

1. Tạo một hostname HTTPS, ví dụ `danhba.example.com`, trỏ tới `http://192.168.1.10:8100` (cổng API đã công bố của add-on này). Dùng reverse proxy hoặc tunnel có HTTPS. Chỉ công bố cổng **8100**; cổng 8101 và 8099 không bao giờ được chuyển tiếp ra ngoài.
2. Trong add-on **Call Gia đình - Danh bạ**, đặt tùy chọn **public_url** = `https://danhba.example.com` rồi khởi động lại add-on. Chỉ nhận gốc `https://tên-miền` hoặc `https://tên-miền:cổng` (cổng 1-65535), không kèm đường dẫn như `/danhba`; sai thì trang quản trị báo lỗi và QR dùng địa chỉ LAN.
3. Trong add-on **VoIP Server**, bật truy cập Internet theo `docs/internet.md` của kho dự án (SIP TLS 5061, SRTP bắt buộc) và đặt tùy chọn **internet_host** = `sip.example.com`.
4. Tạo lại mã QR cho từng thành viên. Khi tổng đài bật TLS mà chưa có **public_url**, trang QR sẽ báo thiếu địa chỉ thay vì tạo mã sai.

Máy đã thiết lập theo LAN vẫn chạy như cũ. Muốn máy dùng địa chỉ `https://danhba.example.com` thì quét lại mã QR mới (mã mới có địa chỉ HTTPS) hoặc sửa địa chỉ đồng bộ trong ứng dụng.

## Tùy chọn

| Tùy chọn | Ý nghĩa |
|---|---|
| `internal_secret` | Mã nội bộ nhập tay, tối thiểu 32 ký tự, đặt **giống hệt** ở VoIP Server. Để trống thì add-on tự ghép (khuyến nghị). Khi có giá trị, mã nhập tay được ưu tiên và mục ghép không còn tác dụng. |
| `voip_url` | Địa chỉ API nội bộ của tổng đài. Mặc định `http://172.30.32.1:8200`. |
| `public_url` | Địa chỉ HTTPS công khai của danh bạ, dùng cho mã QR khi ra Internet. Để trống thì QR dùng `http://{địa chỉ LAN của tổng đài}:8100`. |

Sau khi đổi tùy chọn, khởi động lại add-on.

## Cổng và truy cập

- **8099**: giao diện quản trị, chỉ qua Home Assistant (Ingress). Có chống CSRF.
- **8100**: API đồng bộ cho ứng dụng Android, xác thực bằng mã của từng máy lẻ. Đây là cổng duy nhất được công bố. Mọi đường `/internal/` trả 404 ở đây.
- **8101**: API nội bộ cho VoIP Server, không công bố ra ngoài. Cổng này nhận yêu cầu ghép đôi chỉ từ `172.30.32.1` (tổng đài chạy mạng host). Mọi yêu cầu khác cần mã nội bộ, và khi chưa ghép thì trả 401.

## Ghép đôi và bỏ ghép

- Add-on danh bạ và tổng đài tự ghép một lần. Mã ghép lưu trong dữ liệu add-on (`/data`) và có hiệu lực ngay, không cần khởi động lại.
- Nếu tổng đài được cài sau, nó tự thử ghép lại theo chu kỳ, nên thứ tự cài không quan trọng.
- Nút **Bỏ ghép** trong trang quản trị chỉ xóa mã ghép phía danh bạ. Tổng đài sẽ thử ghép lại theo chu kỳ của nó; muốn ngắt hẳn thì cần thao tác thêm bên VoIP Server (xem tài liệu của add-on đó).

## Đồng bộ danh bạ trên ứng dụng

- Danh bạ và thẻ gia đình hiển thị dữ liệu từ lần đồng bộ gần nhất. Ứng dụng kiểm tra thay đổi khi quay lại ứng dụng và chỉ tải ảnh mới. Khi mất mạng, ứng dụng giữ danh bạ đã tải.
- Đổi mã hoặc sửa quyền trên trang quản trị có hiệu lực trên máy ở lần đồng bộ tiếp theo.
- Danh bạ nhập tay từ phiên bản cũ không xuất hiện trong danh bạ đồng bộ.

### Tiết kiệm băng thông

- **Ảnh đại diện:** ảnh cỡ lớn đã lưu từ bản cũ được chuyển đổi một lần khi add-on khởi động. Ảnh không đọc được thì giữ nguyên và có cảnh báo trong log. Việc chuyển đổi không hoàn tác được; muốn giữ ảnh cỡ cũ thì sao lưu add-on trước khi nâng cấp.
- `GET /v1/avatar/<digest>` trả `ETag` và `Cache-Control: private, max-age=31536000, immutable`, trả 304 khi `If-None-Match` khớp. Mã và quyền nhìn thấy vẫn được kiểm tra ở mọi yêu cầu.
- `GET /v1/directory` trả 304 khi danh bạ không đổi.
- `GET /v1/presence` trả JSON gọn:

  ```json
  {"version":1,"account":"101","max_age_seconds":15,"statuses":{"102":"online","103":"push_ready"}}
  ```

  `"stale":true` chỉ xuất hiện khi không lấy được trạng thái từ tổng đài.
- `POST /v1/device/heartbeat` gửi `{"app_state":"foreground"}` hoặc `{"app_state":"background"}`, nhận 204 không có thân.

### Chat trực tiếp và gửi tệp

- Khi cả hai ứng dụng đang mở, tin chat và tệp đi thẳng qua danh bạ (các đường `/v1/live/` trên cổng 8100) thay vì qua tổng đài. Máy kia không mở ứng dụng thì tin vẫn đi đường cũ qua tổng đài.
- Add-on không lưu tin hay tệp: mọi thứ chỉ nằm trong RAM tới khi máy nhận xác nhận hoặc hết hạn, tối đa 16 MiB mảnh tệp cho cả nhà. Khởi động lại add-on giữa lúc gửi thì máy gửi tự gửi tiếp.
- Tệp đã được điện thoại mã hóa trước khi gửi. Log không ghi nội dung, tên tệp hay khóa.
- Hai máy trao đổi được khi ít nhất một bên thấy bên kia trong danh bạ.
- Qua reverse proxy hoặc tunnel: proxy phải cho phép yêu cầu kéo dài ít nhất 30 giây và thân yêu cầu ít nhất 1 MB.

### Trạng thái trên ứng dụng

| Trạng thái | Điều kiện (xét theo thứ tự) |
|---|---|
| Đang bận | Máy lẻ đang đổ chuông hoặc đang gọi |
| Đang hoạt động | Đang đăng ký SIP, hoặc ứng dụng đang mở (nhịp tim trong 75 giây) |
| Sẵn sàng nhận cuộc gọi | Đã đăng ký push và ứng dụng báo về trong 45 phút |
| Không khả dụng | Còn lại |

Khi không hỏi được tổng đài, ứng dụng nhận cờ `stale` và trạng thái chỉ dựa vào nhịp tim; máy đang bận hoặc chỉ đăng ký SIP sẽ không được nhận ra. Điện thoại đang ngủ bị mất mạng có thể vẫn hiện "Sẵn sàng" tối đa 45 phút.

Trang quản lý cho biết máy nào **Đã đăng ký push** (không hiển thị token). Bấm **Đổi mã máy này** hoặc **Xóa khỏi danh bạ** sẽ xóa Push Token của máy đó; sau khi đổi mã, máy phải thiết lập lại đồng bộ mới nhận được cuộc gọi đánh thức.

## Nâng cấp

- Từ 0.4.0 lên 0.5.0: thêm chat trực tiếp và gửi tệp. Cơ sở dữ liệu không đổi; ứng dụng cũ dùng như trước.
- Từ 0.3.0 lên 0.4.0: thêm bảng ghép đôi và nhóm mặc định chỉ tạo cho cơ sở dữ liệu mới. Hồ sơ, nhóm, ảnh và mã đồng bộ giữ nguyên. Nên sao lưu add-on trước khi nâng cấp.
- Từ 0.2.0: thêm bảng mới và thu nhỏ ảnh đại diện cỡ lớn; hồ sơ, nhóm và mã đồng bộ giữ nguyên.
- Từ 0.1.0: mã đồng bộ và ảnh được giữ lại; nhóm cũ được chuyển sang danh sách nhóm và quyền riêng từng liên hệ được thay bằng quy tắc nhóm. Nhóm cũ tên Admin được đổi thành **Admin (cũ)** để quản trị viên chọn rõ tài khoản nào được cấp quyền Admin mới.
- Cập nhật danh bạ trước tổng đài và ứng dụng.

## Lưu trữ

Home Assistant lưu hồ sơ, ảnh, mã đồng bộ, mã ghép với tổng đài và Push Token trong dữ liệu riêng của add-on danh bạ. Sao lưu add-on này nếu cần chuyển sang máy khác. Asterisk chạy trong add-on VoIP Server riêng.
