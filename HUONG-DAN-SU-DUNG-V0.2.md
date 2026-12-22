# Hướng dẫn sử dụng Call Gia đình v0.2

Cập nhật ngày 23/12/2026.

## A. Tải APK

- **Tải trực tiếp (bản 1165, khoảng 102 MB):**
  https://github.com/phuongtrangpt/haos-voip-server/releases/download/v0.2.0-build.1165/Call-Gia-Dinh-0.2.0-1165.apk
- **Trang bản mới nhất (dùng lâu dài):** https://github.com/phuongtrangpt/haos-voip-server/releases/latest
- **SHA-256 của bản 1165:** `37dd5013c16e011d3297fdb46678a7e3c8c62a6ff4a0b699acf6361401b0114b`

Điện thoại của bạn **đã cài bản 1165**, không cần làm gì thêm. Các máy khác trong nhà cài tay một lần từ đường link trên (cài đè, **không gỡ** bản cũ), từ sau đó cập nhật ngay trong ứng dụng.

## B. Cập nhật add-on trên Home Assistant OS

Thứ tự bắt buộc: **Danh bạ → Tổng đài**. Ứng dụng mới vẫn chạy được với add-on cũ, chỉ chưa có đèn trạng thái.

### B1. Chuẩn bị

1. **Sao lưu** cả hai add-on: Cài đặt → Hệ thống → Sao lưu. Ảnh đại diện sẽ được thu nhỏ còn 160x160 và **không hoàn tác được** nếu không có bản sao lưu.
2. Mở cấu hình VoIP Server và **chép lại ra chỗ riêng** toàn bộ tùy chọn hiện tại, gồm `push_extension` và `push_device_token` nếu có. Hai tùy chọn này đã bị bỏ.
3. Tạo `internal_secret` (32–256 ký tự, không khoảng trắng). Chạy một trong hai lệnh:

   ```bash
   openssl rand -hex 32
   ```

   ```bash
   python -c "import secrets; print(secrets.token_hex(32))"
   ```

   Giữ mã này như mật khẩu. Không gửi qua chat, không đưa lên GitHub.

### B2. Danh bạ 0.3.0

1. Cài đặt → Add-on → Cửa hàng add-on → menu ⋮ → **Kiểm tra cập nhật**.
2. Mở **Call Gia đình - Danh bạ** → **Cập nhật**.
3. Tab **Cấu hình**: dán mã vào `internal_secret`. Giữ `voip_url` mặc định `http://172.30.32.1:8200`.
4. Lưu, khởi động lại, mở tab **Nhật ký** xem có lỗi không.
5. Không thêm cổng 8101 vào Cloudflare Tunnel hay router. Tunnel chỉ trỏ tới 8100.

### B3. Đăng ký Push token (làm trước khi nâng tổng đài)

Trên mỗi điện thoại đã cài 0.2.0: **Cài đặt → Đồng bộ danh bạ → Lưu và đồng bộ**. Sau đó mở giao diện web danh bạ và kiểm tra từng máy hiện **Đã đăng ký push**.

Máy nào chưa thể cập nhật ứng dụng: chép token cũ của máy đó vào `extensions[].push_token` trong cấu hình tổng đài.

### B4. Tổng đài 0.2.0

1. Mở **VoIP Server** → **Cập nhật**. Bước này cần Internet và lâu hơn thường lệ vì phải tải và biên dịch hai mô-đun Opus.
2. Tab **Cấu hình**:
   - dán **đúng mã đó** vào `internal_secret`;
   - xóa `push_extension`, `push_device_token` nếu còn (chế độ sửa YAML);
   - để trống `directory_url` (tự dò);
   - giữ nguyên `lan_ip`, `lan_subnet`, `internet_host`, `extensions`.
3. Lưu, khởi động lại, xem **Nhật ký**.
4. Khóa Firebase vẫn đặt ở `/ssl/voip-firebase.json` như cũ.

Nếu sau 1–2 phút đèn trạng thái không hiện hoặc đều xám: vào trang thông tin add-on Danh bạ, lấy **Hostname**, rồi điền `directory_url: http://<hostname>:8101` cho tổng đài và khởi động lại.

### Quay lui

Để trống `internal_secret` để tắt liên thông, hoặc khôi phục bản sao lưu ở bước B1.

## C. Cài đặt trên điện thoại Android / Xiaomi

### Cài lần đầu

1. Tải APK, mở tệp, cho phép "Cài ứng dụng không rõ nguồn" cho trình duyệt.
2. Mở ứng dụng → **Cài đặt**, nhập máy lẻ, mật khẩu, máy chủ (bật TLS khi dùng ngoài nhà).
3. **Cài đặt → Đồng bộ danh bạ**: nhập địa chỉ HTTPS và mã đồng bộ của đúng máy lẻ.

Khi **tắt TLS**, ứng dụng chỉ chấp nhận máy chủ có địa chỉ IP nội bộ.

### Quyền cần bật (quan trọng nhất trên Xiaomi/HyperOS)

Trong ứng dụng: **Cài đặt → Quyền ứng dụng** và **Cài đặt → Nhận cuộc gọi ổn định**. Trong cài đặt hệ thống (tên mục có thể hơi khác theo bản HyperOS):

| Việc | Đường dẫn |
|---|---|
| Tự khởi động | Cài đặt → Ứng dụng → Call Gia đình → **Tự khởi động**: bật |
| Pin | cùng trang → Tiết kiệm pin → **Không hạn chế** |
| Màn hình khóa | Quyền khác → **Hiển thị trên màn hình khóa**, **Mở cửa sổ khi chạy nền**: bật |
| Thông báo | Thông báo: bật, gồm thông báo nổi, âm thanh, màn hình khóa |
| Toàn màn hình | Quyền truy cập đặc biệt → Thông báo toàn màn hình: bật |
| Micro, Bluetooth | Cho phép |
| Giữ trong đa nhiệm | Mở đa nhiệm, giữ lâu thẻ ứng dụng → khóa |

Đừng bấm **Buộc dừng**: sau đó máy không nhận được cuộc gọi cho tới khi mở lại ứng dụng.

### Cập nhật trong ứng dụng (OTA)

- Khi mở ứng dụng (tối đa 6 giờ một lần), nếu có bản mới sẽ hiện hộp thoại **Cập nhật ngay / Để sau**.
- Kiểm tra tay: **Cài đặt → Kiểm tra cập nhật**.
- Lần đầu, Android yêu cầu cho phép Call Gia đình cài ứng dụng: bật rồi quay lại.
- Mỗi lần tải khoảng 102 MB, nên dùng Wi-Fi.
- Mỗi lần mã Android được đẩy lên `main` và CI xanh, một bản mới được phát hành tự động.

## D. Kết quả kiểm thử

### Đã kiểm tra

| Nội dung | Kết quả |
|---|---|
| CI tổng đài (amd64 và arm64), danh bạ | Xanh |
| CI APK trên Android 10, 11, 15; cài đè từ alpha.34 | Xanh |
| Máy thật Redmi Note 13 Pro, Android 16: cài đè alpha.34 → 0.2.0 | Thành công, giữ cấu hình, danh bạ, lịch sử |
| Mở ứng dụng, theo dõi log 60 giây | Không crash, không ANR |
| Tab Gia đình, Lịch sử | Đúng (đã chụp màn hình) |
| Phát hiện bản mới qua OTA (1164 thấy 1165) | Hiện đúng hộp thoại |
| Lỗi ảnh thẻ Gia đình cắt mất đầu | Phát hiện trên máy thật, đã sửa trong 1165 |

Log có một cảnh báo `Default FirebaseApp failed to initialize`: vô hại vì ứng dụng tự khởi tạo Firebase từ cấu hình đã lưu, máy vẫn có token FCM.

### Chưa kiểm tra

- **Chưa có cuộc gọi thật nào**: tiếng hai chiều, Opus, khử vọng, loa ngoài, Bluetooth, bắt máy nhanh, chuyển Wi-Fi ↔ 4G.
- **Giữ máy lâu** với ứng dụng thật.
- Tab **Bàn phím số**, màn Chat, màn Cài đặt: Xiaomi chặn chạm qua ADB.
- **Bốn đèn trạng thái**: Home Assistant còn bản cũ nên chưa hiện.
- Bấm **Cập nhật ngay** (tải và cài qua OTA).
- Đăng ký Push token với danh bạ mới.
- Mọi thứ trên HAOS thật.

## Kịch bản kiểm thử nhanh 5 phút

Làm sau khi xong phần B. Cần hai điện thoại.

| Phút | Việc | Đạt khi |
|---|---|---|
| 1 | Mở ứng dụng trên cả hai máy, xem tab Gia đình | Máy kia hiện đèn xanh lá "Đang hoạt động" |
| 2 | Khóa máy B, đợi 30 giây, từ A gọi B. Bấm Nghe | B đổ chuông toàn màn hình, có tiếng trong khoảng 1 giây, hai chiều |
| 3 | Đang gọi: bấm Loa ngoài, rồi Giữ máy **hơn 60 giây**, rồi tiếp tục | Không rớt cuộc, tiếng trở lại |
| 4 | Gọi qua 4G (tắt Wi-Fi một máy), giữa cuộc bật lại Wi-Fi | Có tiếng lại trong 10 giây |
| 5 | Gọi rồi hủy trước khi bên kia nghe; gửi một tin chat | Chuông tắt, có báo gọi nhỡ, tin tới nơi |

**Thử OTA (tùy chọn):** GitHub → Actions → **Build Android VoIP APK** → **Run workflow** trên `main`. Đợi CI xanh, mở **Cài đặt → Kiểm tra cập nhật**, bấm **Cập nhật ngay**.

### Nếu có lỗi

- Không có tiếng khi Giữ máy xong hoặc bị rớt: ghi lại giờ, lấy log add-on VoIP.
- Đo độ trễ: `python3 tools/merge_call_timeline.py --server asterisk.log --caller caller.log --callee callee.log`
- Lấy log điện thoại: `adb logcat -d -v threadtime -s CallGiaDinh`

## Ghi chú thêm

- Máy của bạn vẫn đang bật tùy chọn thử nghiệm **Thử DNS SIP 1.1.1.1** (giữ nguyên từ alpha.34). Nếu không còn cần, tắt trong Cài đặt.
- Repo GitHub đang **công khai**, nên mã nguồn và APK ai cũng tải được.
