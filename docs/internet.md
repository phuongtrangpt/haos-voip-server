# Gọi qua Internet bằng TLS và SRTP

Cập nhật Add-on lên 0.1.0-alpha.7 và các máy dùng app VoIP Server lên 0.1.0-alpha.9. Cấu hình Internet là tùy chọn. Khi bật, tổng đài chuyển sang TLS và SRTP cho mọi máy lẻ. Điện thoại đang dùng UDP hoặc Linphone phải đổi cấu hình tương ứng.

1. Dùng tên miền riêng, ví dụ `sip.example.com`. Nếu dùng DDNS MikroTik, tạo CNAME DNS Only từ tên miền riêng tới DDNS. Xác nhận tên miền trả IPv4 công cộng truy cập được qua modem và RB3011. Add-on cần phân giải tên này thành IP công cộng khi khởi động. Sau khi IP WAN thay đổi, chờ DDNS cập nhật và khởi động lại Add-on để Asterisk lấy IP mới.
2. Cấp chứng chỉ được Android tin cậy cho đúng tên miền, chẳng hạn bằng ACME DNS-01. Chép full chain vào `/ssl/voip-fullchain.pem` và khóa riêng tương ứng vào `/ssl/voip-privkey.pem`. Nạp lại hai file và khởi động lại Add-on khi gia hạn. Giữ khóa riêng trên HAOS. File khóa Firebase vẫn là `/ssl/voip-firebase.json`.
3. Đổi các mật khẩu SIP cũ sang mật khẩu ngẫu nhiên riêng cho từng máy lẻ. Chế độ Internet yêu cầu ít nhất 24 ký tự có chữ và số. Dùng chữ, số, gạch dưới hoặc gạch ngang. Giữ IP LAN, subnet và các mã Push đang hoạt động. Thêm vào cấu hình:

   ```yaml
   internet_host: "sip.example.com"
   ```

4. Lưu và khởi động lại Add-on. Trên RB3011, chuyển tiếp **TCP 5061** và **UDP 10000–10100** về **IP LAN của Home Assistant** với cùng số cổng. Giữ SIP UDP 5060 trong LAN cũ ở trạng thái đóng trên WAN. Cấu hình NAT hairpin nếu muốn dùng cùng tên miền khi ở Wi‑Fi nhà và DNS vẫn trả IP WAN.
5. Trong app, thay IP tổng đài bằng tên miền trên, bật **Kết nối Internet (TLS + SRTP)**, nhập mật khẩu SIP mới rồi lưu. Từ 4G/5G, tắt VPN, gọi cả hai chiều và kiểm tra Push, đàm thoại hai chiều và Từ chối.
6. Để quay về cấu hình cũ, tắt hai rule NAT của VoIP, để trống `internet_host`, khởi động lại Add-on, rồi tắt chế độ Internet và nhập lại IP LAN của Pi trong app.

Bản thử yêu cầu cấu hình DNS, chứng chỉ và NAT trên hệ thống thật. Kiểm tra quyền của thư mục khóa và hạn chế truy cập giao diện quản trị HAOS. Nếu kiểm thử thất bại, giữ VPN làm đường gọi từ xa trong khi xem log SIP và trạng thái Push.

## Chứng chỉ: tự gia hạn, không có loại 10 năm

Các tổ chức được Android tin cậy chỉ cấp chứng chỉ ngắn hạn (Let's Encrypt: 90 ngày hoặc ngắn hơn). Chứng chỉ tự ký 10 năm sẽ bị điện thoại từ chối. Cách dùng lâu dài là để add-on **Let's Encrypt** chính thức tự gia hạn:

1. Cài add-on Let's Encrypt, chọn thử thách DNS của nhà cung cấp tên miền. Đặt `certfile: voip-fullchain.pem` và `keyfile: voip-privkey.pem`.
2. Tạo tự động hóa khởi động add-on này mỗi ngày; nó chỉ xin chứng chỉ mới khi sắp hết hạn.
3. Từ 0.3.0, tổng đài tự dùng chứng chỉ mới lúc không có cuộc gọi và cảnh báo khi còn dưới 21 ngày.

## Mạng có hai lớp router (modem nhà mạng, phía sau là router riêng)

Nếu máy HAOS nằm sau router riêng (ví dụ RB3011) và router này lại nằm sau modem nhà mạng:

- Ở chế độ mạng nội bộ (`internet_host` để trống), điện thoại bắt Wi-Fi của modem **không** tới được tổng đài vì khác lớp mạng. Điện thoại bắt Wi-Fi phía sau router riêng thì gọi được.
- Tổng đài chỉ chạy một chế độ tại một thời điểm, nên ứng dụng không tự chuyển giữa nội bộ và Internet. Muốn dùng ở mọi mạng thì bật chế độ Internet (TLS + SRTP) cho tất cả máy.
- Chuyển tiếp **TCP 5061** và **UDP 10000–10100** trên **cả hai** thiết bị: modem → router riêng, router riêng → HAOS. Không mở cổng 5060.
- Nếu địa chỉ WAN trên trang quản trị modem khác địa chỉ công cộng của bạn (thường thuộc dải `100.64.0.0/10` hoặc dải riêng) thì nhà mạng đang dùng CGNAT: chuyển tiếp cổng không có tác dụng. Yêu cầu nhà mạng cấp IP công cộng, hoặc dùng VPN.
- Máy bắt Wi-Fi của modem hoặc router phía trong mà gọi bằng tên miền cần modem hỗ trợ NAT hairpin. Modem không hỗ trợ thì bắt Wi-Fi phía sau router riêng và thêm bản ghi DNS tĩnh trên router đó trỏ tên miền về IP LAN của HAOS.

## Tên miền có bản ghi IPv6 (AAAA)

Tổng đài chỉ nghe IPv4. Một số dịch vụ DDNS (ví dụ `*.sn.mynetname.net` của MikroTik) trả cả bản ghi AAAA. Điện thoại có IPv6 (4G/5G, nhiều Wi-Fi nhà mạng) sẽ thử IPv6 trước, nên đăng ký SIP chậm hàng chục giây hoặc báo hết thời gian chờ, và tổng đài không có log. Ứng dụng từ bản sau 1166 chỉ dùng IPv4. Với phần mềm SIP khác, dùng tên miền chỉ có bản ghi A.
