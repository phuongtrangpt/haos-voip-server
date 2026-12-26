# Cầu nối push và cài đặt tự động: hợp đồng giữa các phân hệ

Mục tiêu: người khác cài hai add-on và APK phát hành là dùng được trong LAN, không cần tạo Firebase, không cần tên miền.
Hệ thống đang chạy (đã có `/ssl/voip-firebase.json`, đã điền tùy chọn) phải giữ nguyên hành vi.

## 1. Chọn đường gửi push (tổng đài)

1. Có `/ssl/voip-firebase.json`: gửi thẳng FCM như cũ, payload không đổi, không gọi cầu nối.
2. Không có khóa và `push_relay` khác rỗng: gửi gói niêm phong qua cầu nối.
3. Còn lại: gọi SIP thẳng như cũ.

`push_relay` mặc định là `https://push.vietphuong.io.vn`; để trống là tắt. Chỉ nhận `https://`.

## 2. API cầu nối

`POST {push_relay}/v1/push`, `Content-Type: application/json`:

```json
{"token": "<token FCM>", "box": "<base64url không đệm>", "ttl": 60}
```

- `token`: `[A-Za-z0-9_:-]{20,4096}`. `box`: `[A-Za-z0-9_-]{40,3400}`. `ttl`: đúng một trong 60, 3600, 86400. Không nhận khóa lạ.
- Trả lời: `200 {"version":1}`; `400` sai dạng; `410` token không còn dùng (tổng đài gọi `invalidate` như `UNREGISTERED`);
  `413` quá lớn; `429` quá nhiều; `502`/`503` FCM hoặc cấu hình lỗi. Thân lỗi: `{"error":{"code":"..."}}`.
- Bên gửi phải đặt `User-Agent` riêng (tổng đài dùng `CallGiaDinh-VoIP/1`): Cloudflare chặn tên mặc định của Python bằng `403 error code: 1010`.
- `GET /health` trả `200 {"version":1}`.

Cầu nối chuyển thành FCM data message, ưu tiên cao: `{"event":"sealed","v":"1","box":"..."}`.

## 3. Niêm phong

Cầu nối không đọc được số máy, nội dung chat hay loại sự kiện (chỉ thấy token, kích thước và TTL).

- Khóa: HKDF-SHA256, IKM = mật khẩu SIP của máy nhận (UTF-8), salt = `call-gia-dinh/push/v1`, info = số máy lẻ nhận, dài 32 byte.
- AES-256-GCM, nonce ngẫu nhiên 12 byte, tag 16 byte, AAD = `call-gia-dinh/push/v1`.
- `box` = base64url không đệm của `nonce || ciphertext || tag`.
- Bản rõ: JSON UTF-8 (`ensure_ascii=False`, không khoảng trắng) là đúng dict `data` của payload FCM trực tiếp
  (`event`, `extension`, `call`, `caller`, `deadline`, `id`, `sender`, `body`), mọi giá trị là chuỗi.
- Ứng dụng giải mã bằng mật khẩu và số máy đang lưu rồi xử lý như data message thường. Không giải được thì bỏ qua, không crash.
  `event` bên trong không được là `sealed`.

Vector kiểm thử (dùng ở cả Python và Java): mật khẩu `mat-khau-kiem-thu-0123456789`, máy `102`, nonce `000102030405060708090a0b`,
bản rõ `{"event":"chat_message","extension":"102","body":"Chào"}`, kết quả:

```
AAECAwQFBgcICQoLdSitfMvcsjcwvizA607BET-W8PZ2fM7nPe2v8ohU1u8xrbiJJA1llC5ZvKjlJzU3ceCi0WmMGylo2Q_99ticqf-S3iHN4sKxYg
```

## 4. Tự cấu hình

- **Tổng đài:** `lan_ip`/`lan_subnet` trống thì tự dò từ giao diện có đường mặc định. `extensions` trống ở lần chạy đầu thì
  tạo 101 và 102 với mật khẩu ngẫu nhiên và lưu qua Supervisor. `internal_secret` trống thì tự sinh và lưu trong `/data`.
- **Ghép đôi:** danh bạ không có `internal_secret` thì vẫn mở 8101. `POST /internal/v1/pair`
  `{"secret":"<43 ký tự base64url>"}` trả `204` khi chưa ghép hoặc trùng mã đã ghép, `409` khi đã ghép mã khác, `400` khi sai dạng.
  Chỉ nhận từ `172.30.32.1` (tổng đài dùng mạng host). Mã lưu trong `/data`. Trang quản trị danh bạ có nút bỏ ghép.
  Tùy chọn `internal_secret` nhập tay luôn được ưu tiên và khi đó `/pair` trả `409` nếu khác.
  Tổng đài thử lại định kỳ cho tới khi ghép được; danh bạ có thể cài sau.
- **API nội bộ 8200 của tổng đài** (Bearer như cũ):
  - `GET /internal/v1/provisioning/{number}` → `{"version":1,"number":"101","password":"...","host":"...","tls":false,"lan_ip":"..."}`;
    `host` là `internet_host` khi có, ngược lại là `lan_ip`. `404` khi không có máy lẻ.
  - `POST /internal/v1/extensions` `{"number":"103"}` → `201` tạo máy với mật khẩu ngẫu nhiên; `200` khi đã có; `400` khi số sai.

## 5. Mã QR thiết lập

Trang quản trị danh bạ (chỉ Ingress) hiện QR cho từng thành viên. Nội dung: `callgiadinh:` + base64url không đệm của JSON:

```json
{"v":1,"host":"192.168.1.10","tls":false,"ext":"101","pw":"...","dir":"http://192.168.1.10:8100","code":"<mã đồng bộ 43 ký tự>"}
```

- `dir` lấy từ tùy chọn `public_url` của danh bạ (HTTPS) nếu có, ngược lại `http://{lan_ip}:8100`.
- Khi `tls` là true mà không có `public_url` thì cảnh báo trên trang thay vì tạo QR hỏng.
- Ứng dụng kiểm tra như nhập tay. `http://` **chỉ** chấp nhận IP riêng dạng số (`NetworkStatus.privateAddress`); mọi địa chỉ khác bắt buộc HTTPS.
- QR chứa mật khẩu: không ghi log, chỉ hiện khi quản trị viên bấm mở.
