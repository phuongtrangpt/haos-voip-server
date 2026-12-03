# Danh bạ Call Gia đình

## Home Assistant

1. Làm mới kho ứng dụng **VoIP Server** trong Home Assistant và cài **Call Gia đình - Danh bạ**. Bật ứng dụng rồi mở **Giao diện web** từ Home Assistant.
2. Tạo máy lẻ SIP trong add-on **VoIP Server** như hiện tại. Trong trang danh bạ, tạo nhóm và hồ sơ với cùng số máy lẻ, chọn tên, nhóm và ảnh. Ảnh được cắt vuông từ giữa khi lưu.
3. Mở **Quản lý nhóm** để tạo các nhóm trước, rồi chọn một hoặc nhiều nhóm khi tạo hoặc sửa hồ sơ. Người dùng thấy các thành viên có nhóm chung. Nhóm **Admin** xem toàn bộ danh bạ; các tài khoản thường chỉ thấy người thuộc Admin nếu có nhóm chung. Khi nâng cấp từ 0.1.0, mã đồng bộ và ảnh được giữ lại, nhóm cũ được chuyển sang danh sách nhóm và quyền riêng từng liên hệ được thay bằng quy tắc nhóm. Nhóm cũ tên Admin được đổi thành **Admin (cũ)** để quản trị viên chọn rõ tài khoản nào được cấp quyền Admin mới.
4. Trong Cloudflare Tunnel hiện có, tạo hostname HTTPS riêng, ví dụ `danhba.vietphuong.io.vn`, trỏ dịch vụ HTTP tới `http://192.168.12.116:8100`. Dùng đúng IP LAN và cổng API đã xuất bản của Home Assistant. Hostname dành cho API Android nên dùng xác thực mã máy lẻ trong ứng dụng, không yêu cầu đăng nhập tương tác qua Cloudflare Access. Đặt quy tắc bỏ qua bộ nhớ đệm nếu tunnel đang có quy tắc cache tùy chỉnh.
5. Giao diện quản lý mở qua Home Assistant Ingress. Dùng địa chỉ Home Assistant hiện có để quản lý từ xa. Cổng 8100 chỉ cung cấp API danh bạ và ảnh có xác thực.

## Android

1. Cài **Call Gia đình alpha.21** trở lên và thiết lập máy lẻ cùng mật khẩu SIP. Từ alpha.22, app điền sẵn `sip.vietphuong.io.vn` với TLS/SRTP và địa chỉ đồng bộ `https://danhba.vietphuong.io.vn` cho lần thiết lập mới. Các địa chỉ vẫn sửa được.
2. Mở **Cài đặt → Đồng bộ danh bạ**, nhập địa chỉ HTTPS vừa cấu hình và mã dành riêng cho đúng máy lẻ. Bấm **Lưu và đồng bộ**.
3. Danh bạ và thẻ gia đình hiển thị dữ liệu từ lần đồng bộ gần nhất. App kiểm tra thay đổi khi quay lại ứng dụng và chỉ tải ảnh mới. Khi mất mạng, app giữ danh bạ đã tải. Đổi mã hoặc sửa quyền trên trang quản lý có hiệu lực trên máy ở lần đồng bộ tiếp theo.
4. Danh bạ nhập tay từ phiên bản cũ không xuất hiện trong danh bạ đồng bộ. Khi nâng cấp tại chỗ, dữ liệu cũ được giữ trong cơ sở dữ liệu ứng dụng. Gỡ cài đặt Android sẽ xóa dữ liệu cục bộ. Các APK kiểm thử từ GitHub Actions có thể dùng chữ ký khác nhau giữa các lần dựng.

## Lưu trữ

Home Assistant lưu hồ sơ, ảnh và mã đồng bộ trong dữ liệu riêng của ứng dụng danh bạ trên Pi. Sao lưu add-on này nếu cần chuyển sang máy khác. Asterisk chạy trong add-on VoIP Server riêng.
