# Cầu nối push

Cloudflare Worker giữ khóa Firebase và chuyển gói đã niêm phong từ tổng đài tới FCM. Giao thức: [docs/cau-noi-push.md](../docs/cau-noi-push.md).

## Triển khai

Cần tài khoản Cloudflare đang quản lý tên miền trong `wrangler.toml` và khóa service account của đúng dự án Firebase được nhúng trong APK. Nên tạo service account riêng cho cầu nối, chỉ có quyền gửi FCM (`cloudmessaging.messages.create`).

```bash
cd relay
npx wrangler@4 login
npx wrangler@4 deploy
npx wrangler@4 secret put FIREBASE_SERVICE_ACCOUNT < duong-dan/khoa.json
curl https://push.vietphuong.io.vn/health
```

Không chép khóa vào thư mục này. Muốn tự chạy: đổi `pattern` trong `wrangler.toml`, tự dựng APK với Firebase của bạn và đặt `push_relay` trong add-on VoIP Server.

Hạn mức gần đúng, tính theo từng điểm hiện diện của Cloudflare: 120 yêu cầu/phút mỗi IP, 40 yêu cầu/phút mỗi điện thoại. Kiểm thử: `npm test`.
