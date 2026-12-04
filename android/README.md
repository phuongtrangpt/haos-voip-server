# VoIP Server Android — cài đặt trên nhiều máy

Bản `0.1.0-alpha.6` hỗ trợ gọi đi, nghe cuộc gọi tới và gửi từ chối cho tổng đài. Yêu cầu Android 10 trở lên và Google Play services. Thiết bị dùng Wi-Fi LAN hoặc VPN để kết nối tổng đài. Push cần Internet.

1. **Firebase.** Dùng cùng dự án đã thiết lập và cùng ba mục Firebase Project ID, App ID, API key trên các điện thoại Android. Giữ khóa Service Account hiện tại tại `/ssl/voip-firebase.json` trên Pi.
2. **Máy lẻ.** Trên mỗi thiết bị cài cùng APK, nhập IP tổng đài, số máy lẻ và mật khẩu của thiết bị đó. Cấp quyền thông báo và micro. Bấm **Lưu và sao chép mã thiết bị**.
3. **Home Assistant.** Cập nhật Add-on lên `0.1.0-alpha.6`. Dán mã thiết bị vào `push_token` của đúng máy lẻ trong danh sách `extensions`. Cấu hình cũ dùng `push_extension` và `push_device_token` vẫn chạy. Nếu một máy lẻ có cả hai cách cấu hình, `extensions[].push_token` được ưu tiên.

```yaml
extensions:
  - number: "101"
    password: "MAT_KHAU_SIP_RIENG_CUA_101"
    push_token: "MA_THIET_BI_XIAOMI_101"
  - number: "102"
    password: "MAT_KHAU_SIP_RIENG_CUA_102"
    push_token: "MA_THIET_BI_MAY_TINH_BANG_102"
```

Giữ `lan_ip` và `lan_subnet` hiện có. Lưu cấu hình và khởi động lại Add-on sau khi thêm mã. Mỗi máy lẻ dùng một thiết bị Push. Nếu thiết bị đang dùng Linphone với cùng máy lẻ, đăng xuất tài khoản Linphone trước khi chuyển sang app VoIP Server.

4. **Thử gọi.** Cuộc gọi chờ khoảng 60 giây. Android phát nhạc chuông mặc định và rung theo cài đặt của kênh **Nhạc chuông cuộc gọi đến**. Từ máy 102, nhập 101 và bấm **Gọi**. Trên 101, thử **Nghe** và kiểm tra âm thanh hai chiều. Gọi lại, bấm **Từ chối** và kiểm tra 102 ngừng reo. Để gửi tín hiệu từ chối khi ở ngoài nhà, máy nhận cũng cần đường VPN tới Pi. Khi Firebase hiển thị thông báo kiểu hệ thống lúc app ở nền, chạm thông báo để nghe.
5. **Cập nhật APK.** Mở APK ký cố định mới và chọn **Cập nhật**. Nếu Android báo chữ ký không khớp, giữ bản đang dùng và kiểm tra lại bản tải.

Phần Android dùng SDK Linphone theo GPL-3.0-only. Mã Add-on dùng GPL-2.0-only.


## Ký APK để cập nhật tại chỗ

Các bản phân phối dùng cùng khóa ký. Trong GitHub Actions, đặt secret
`VOIP_ANDROID_SIGNING_JSON` với nội dung tệp cấp cho quản trị viên. Secret này gồm
keystore PKCS12 dạng Base64 và mật khẩu. Giữ bản sao riêng để khôi phục khóa ký.
Quy trình trên nhánh `main` kiểm tra chứng chỉ và tạo artifact `Call-Gia-Dinh-alpha.29-signed-firebase`
khi hai cấu hình ký và Firebase đã có. Artifact có chữ `debug` dành cho kiểm thử.

Cài đè cần cùng package `vn.vietphuong.voip`, cùng khóa ký và bản mới có
`versionCode` cao hơn. Trình cài đặt Android hoặc `adb install -r` giữ dữ liệu ứng
dụng, gồm máy lẻ và mật khẩu SIP, cấu hình Firebase, mã đồng bộ danh bạ, danh bạ,
tin nhắn và lịch sử cuộc gọi. Android quản lý nhạc chuông, rung và quyền đã cấp
theo ứng dụng. Các tùy chọn này được giữ khi cài đè với cùng kênh thông báo và quyền
hiện có. Google vẫn có thể đổi mã FCM theo vòng đời riêng của thiết bị.

CI cài bản mới đè lên alpha.28 và kiểm tra cấu hình, quyền micro và thông báo,
kênh cuộc gọi đến và lịch sử tin nhắn. Các bản ký phát hành kiểm tra với cùng
chứng chỉ trước khi xuất APK.
