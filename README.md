# VoIP Server cho Home Assistant OS

Tổng đài `0.2.4`, danh bạ `0.3.0`, ứng dụng Android `0.2.0` (1176) ([lịch sử thay đổi](CHANGELOG.md), [tài liệu bảo trì và xử lý lỗi](docs/bao-tri.md)). Add-on triển khai nền tảng tổng đài nội bộ bằng Asterisk 22 LTS và PJSIP. Add-on hỗ trợ cấu hình các máy lẻ qua mục Cấu hình của Home Assistant. Mục tiêu kiểm thử đầu tiên là hai điện thoại gọi được cho nhau trong cùng mạng LAN khi đường truyền FPT bị ngắt.

## Cài từ cửa hàng Home Assistant

[![Thêm kho VoIP Server vào Home Assistant](https://my.home-assistant.io/badges/supervisor_add_addon_repository.svg)](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fphuongtrangpt%2Fhaos-voip-server)

Mở nút trên, chọn Home Assistant của bạn rồi xác nhận thêm kho. Trong cửa hàng, chọn **VoIP Server → Install**. Sau khi cài, cấu hình IP LAN và máy lẻ theo mẫu bên dưới trước khi bấm **Start**.

## Kiến trúc

Android/Linphone → Wi-Fi LAN của RB3011 → Raspberry Pi/HAOS → Asterisk.

Add-on dùng mạng của host để SIP và RTP đi trực tiếp trong LAN. SIP UDP cổng 5060 chỉ bind vào IPv4 LAN đã chọn. PJSIP kiểm tra địa chỉ nguồn theo subnet LAN, yêu cầu SIP Digest và chỉ định tuyến đến các số máy lẻ đã tạo. RTP dùng UDP 10000–10100. Bản này dùng UDP và RTP thuần trong mạng nội bộ, vì vậy giữ nguyên firewall WAN và không chuyển tiếp các cổng này từ Internet. AMI, ARI và HTTP tích hợp của Asterisk đều tắt. Web quản trị (8098) chỉ mở qua Ingress; API nội bộ (8200, 8101) chỉ dùng trong mạng Supervisor. Không chuyển tiếp các cổng này ra Internet.

Để ứng dụng tự đăng ký Push token và hiển thị trạng thái, đặt cùng một `internal_secret` cho hai add-on ([tổng đài](voip_server/DOCS.md), [danh bạ](family_directory/DOCS.md)).

Image lấy Asterisk từ Alpine 3.24. CI được cấu hình để build và chạy bài thử cuộc gọi trên AMD64 và ARM64. HAOS lưu tùy chọn máy lẻ trong dữ liệu add-on. Các file Asterisk được tạo lại lúc khởi động, nên không cần sửa file cấu hình tổng đài bằng tay.

## Cài thử nội bộ trên Home Assistant OS

1. Kiểm tra HAOS đang dùng kiến trúc `aarch64` hoặc `amd64`. Xác định IP LAN của Pi và subnet Wi-Fi mà các điện thoại sử dụng. Nên giữ IP Pi cố định bằng DHCP lease.
2. Để cài bản nguồn cục bộ, chép thư mục `voip_server` vào thư mục add-on cục bộ `/addons/` của HAOS. Vào **Cài đặt → Apps/Add-ons → Store**, tải lại danh sách rồi chọn **VoIP Server** ở mục cục bộ. Khi repo đã được xuất bản, có thể thêm URL repo vào Store để cài cùng add-on.
3. Cài add-on. Trong **Cấu hình**, nhập IP và subnet thực tế, tạo hai mật khẩu khác nhau rồi lưu. Ví dụ cấu trúc:

   ```yaml
   lan_ip: 192.168.88.10
   lan_subnet: 192.168.88.0/24
   extensions:
     - number: "101"
       password: "THAY_BANG_MAT_KHAU_RIENG_101"
     - number: "102"
       password: "THAY_BANG_MAT_KHAU_RIENG_102"
   ```

   Mật khẩu từ 20 đến 96 ký tự, gồm chữ cái Latin, số, gạch ngang hoặc gạch dưới. Có thể tạo ngẫu nhiên bằng trình quản lý mật khẩu. Giữ kín bản sao lưu có chứa cấu hình thuê bao.
4. Khởi động add-on và xem tab nhật ký. Mỗi điện thoại thêm một tài khoản SIP bên thứ ba trong Linphone. Dùng số máy lẻ làm tên người dùng, mật khẩu tương ứng, IP Pi làm máy chủ, cổng `5060`, vận chuyển `UDP`. Nếu cần điền proxy, dùng `sip:IP_CUA_PI:5060;transport=udp`. Tổng đài ưu tiên Opus, sau đó G.722, PCMA, PCMU; softphone chỉ có G.722/PCMA/PCMU vẫn gọi được với máy dùng Opus.
5. Gọi `102` từ `101`, xác nhận hai đầu nghe được và gọi chiều ngược lại. Sau đó thử trong LAN khi WAN bị gián đoạn vào thời điểm phù hợp.

Nếu không đăng ký được, kiểm tra IP Pi, subnet, mật khẩu, mạng Wi-Fi khách có cô lập thiết bị hay không, và cổng 5060 có đang được dịch vụ khác dùng không. Nếu gọi được nhưng không có tiếng, kiểm tra đường UDP RTP giữa điện thoại và Pi.

## Điều kiện để thử kết nối ngoài nhà

- **FPT và RB3011.** Xác định IP WAN/PPPoE của router rồi đối chiếu với IP công cộng từ bên ngoài và thông tin IP Cloud. Nếu WAN nhận địa chỉ riêng hoặc dải CGNAT, cần xác định modem đang NAT hay nhà mạng giữ IP công cộng. DDNS chỉ cung cấp tên trỏ tới IP. Việc đi từ 4G/5G vào tổng đài còn phụ thuộc đường NAT và firewall thực tế.
- **Tên và chứng chỉ.** Kiểm tra khả năng xác thực ACME cho tên IP Cloud trước. Phương án dự phòng là dùng `sip.vietphuong.io.vn` dạng CNAME DNS Only trỏ về IP Cloud, cấp chứng chỉ cho `sip.vietphuong.io.vn` bằng DNS-01 và dùng đúng tên trên điện thoại. Hạn chế quyền token DNS, xác minh gia hạn và nạp lại chứng chỉ trước khi công khai SIP TLS/SRTP.
- **Android.** [FAQ Linphone](https://www.linphone.org/en/faq/) xác nhận Push trên di động chỉ dành cho tài khoản Linphone. Thử đăng ký nền với tài khoản Asterisk trên bản Linphone thực tế. Trên Xiaomi cần kiểm tra tự khởi động, giới hạn pin, thông báo và hiển thị khi khóa. Ghi kết quả ở các mốc 5 phút, 30 phút, 2 giờ, qua đêm, trên Wi-Fi và 4G/5G. Nếu chạy nền không ổn định, so sánh app khác và phương án ứng dụng riêng trước khi chọn kiến trúc Push.
- **Tài liệu tham chiếu.** [Cấu hình App HAOS](https://contributors.home-assistant.io/apps/reference/configuration/) · [Ví dụ PJSIP](https://docs.asterisk.org/Configuration/Channel-Drivers/SIP/Configuring-res_pjsip/res_pjsip-Configuration-Examples/) · [ACME DNS-01](https://letsencrypt.org/docs/challenge-types/).

## Kiểm thử

Chạy `python3 -m unittest discover -s tests` để kiểm tra trình tạo cấu hình. Với Docker, build bằng `docker build -t voip-server-test voip_server` rồi chạy `bash tests/test-container.sh`. Bài thử dựng hai đầu cuối SIP mô phỏng và kiểm tra xác thực, đăng ký, cuộc gọi và tải RTP hai chiều.

Giấy phép mã nguồn nền tảng là GPL-2.0-only. Asterisk và các gói Alpine giữ giấy phép riêng theo bản phân phối.

## Android Push thử nghiệm

[Xem cách thiết lập APK nhận cuộc gọi](android/README.md).


## Danh bạ đồng bộ cho Call Gia đình

Ứng dụng Android dùng add-on **Call Gia đình - Danh bạ**. Cài thêm add-on này từ cùng kho ứng dụng Home Assistant. Quản lý nhóm, ảnh và quyền đồng bộ trong giao diện add-on. [Hướng dẫn cấu hình](family_directory/DOCS.md).
