# VoIP Server

Tổng đài Asterisk cho cuộc gọi trong gia đình.

## Cấu hình

| Tùy chọn | Ý nghĩa |
|---|---|
| `lan_ip`, `lan_subnet` | Địa chỉ máy Home Assistant và mạng LAN |
| `internet_host` | Để trống: chỉ LAN (SIP/UDP 5060 có ACL). Đặt tên miền: SIP/TLS 5061 bắt buộc SRTP |
| `extensions` | Máy lẻ: `number`, `password`, `push_token` (dự phòng, không bắt buộc) |
| `internal_secret` | Mã dùng chung với add-on danh bạ, ít nhất 32 ký tự. Để trống thì tắt liên thông |
| `directory_url` | API nội bộ của danh bạ, ví dụ `http://local-family-directory:8101`. Để trống thì tự dò theo hostname của add-on |
| `api_bind` | Địa chỉ của API nội bộ 8200, mặc định `172.30.32.1` |
| `cdr_days` | Số ngày giữ lịch sử cuộc gọi, mặc định 90 |

## Đánh thức máy lẻ

Máy lẻ chỉ đi qua bước tra token khi đã bật liên thông (`internal_secret`) hoặc có `push_token`
dự phòng. Ngoài hai trường hợp đó, tổng đài gọi SIP thẳng và không thêm độ trễ. Gửi Push còn
cần khóa Firebase tại `/ssl/voip-firebase.json`; thiếu khóa thì gọi SIP thẳng.

## Web quản trị

Mở từ thanh bên Home Assistant (mục "Tổng đài"). Xem trạng thái đăng ký, thêm / sửa / xóa máy lẻ
và xem lịch sử cuộc gọi. Thay đổi máy lẻ áp dụng ngay, không ngắt cuộc đang gọi. Đổi địa chỉ
mạng, `internet_host` hay mã nội bộ thì phải khởi động lại add-on. Mật khẩu SIP và token chỉ
nhập vào được, không hiển thị lại.

## Nâng cấp từ bản 0.1

`push_extension` và `push_device_token` đã bị bỏ. Nếu đang dùng, hãy cập nhật ứng dụng Android
và đồng bộ danh bạ (đặt `internal_secret` giống nhau ở hai add-on), hoặc chép mã sang
`extensions[].push_token` của máy lẻ tương ứng. Cập nhật theo thứ tự: danh bạ, tổng đài, ứng dụng.

## Codec và mạng yếu

- Thứ tự ưu tiên: Opus, G.722, PCMA, PCMU. Máy không có Opus vẫn gọi được với máy có Opus, tổng đài tự chuyển mã.
- Tổng đài đề nghị Opus mono, gói 20 ms, `useinbandfec=1`, `usedtx=1`, `maxaveragebitrate=24000`. Khi hai máy cùng dùng Opus, âm thanh được chuyển thẳng, không mã hóa lại.
- Tổng đài không tự hạ bitrate theo chất lượng mạng; việc đó do ứng dụng trên điện thoại quyết định.
- Bộ đệm jitter thích ứng chỉ áp dụng cho chân không dùng Opus (thêm khoảng 40 ms). Với Opus, điện thoại tự đệm; bộ đệm của Asterisk làm mất thoại sau quãng im lặng.
- Khi một bên "Giữ máy" (không có nhạc chờ), tổng đài gửi gói comfort noise mỗi khoảng 2 giây cho bên kia để điện thoại không tưởng là mất kết nối.
- Phần cài đặt add-on tải ba tệp mã nguồn mô-đun Opus từ GitHub và biên dịch ngay trên máy, nên cần Internet và lâu hơn một chút.
