# Call Gia đình cho Windows

Bản thử nghiệm alpha.1 dùng Windows 10 x64 từ bản 1809 hoặc Windows 11. Giải nén toàn bộ ZIP vào một thư mục và mở `CallGiaDinh.exe`. Giữ ứng dụng đang chạy để nhận cuộc gọi.

1. Trên add-on HAOS, bật `windows: true` trong máy lẻ cần dùng hai thiết bị.
2. Nhập địa chỉ tổng đài, số máy lẻ và cùng mật khẩu SIP với điện thoại. Ví dụ máy lẻ `101`, app tự chọn định danh SIP cho Windows.
3. Chọn **SIP TLS + SRTP** nếu add-on chạy qua tên miền Internet và có chứng chỉ TLS được Windows tin cậy. Với add-on chạy LAN, bỏ chọn TLS và dùng IPv4 LAN của Pi.
4. Bấm **Đăng nhập**. Gọi một máy lẻ khác hoặc chờ cuộc gọi đến. Khi một thiết bị bắt máy, Asterisk hủy lượt đổ chuông còn lại.

Ví dụ giữ nguyên cấu hình push hiện tại rồi thêm trường Windows.

```yaml
extensions:
  - number: "101"
    password: "MAT_KHAU_SIP_DANG_DUNG"
    push_token: "MA_FCM_DIEN_THOAI_DANG_DUNG"
    windows: true
```

Mật khẩu nhập lại mỗi khi mở ứng dụng. Bản thử nghiệm tập trung vào gọi thoại. Danh bạ, chat và thông báo Windows khi ứng dụng đã thoát sẽ cần triển khai riêng.
