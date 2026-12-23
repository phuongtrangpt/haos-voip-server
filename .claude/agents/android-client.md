---
name: android-client
description: Ứng dụng Android "Call Gia đình" - giao diện Material 3, gọi nhanh, màn hình cuộc gọi, nhận cuộc gọi khi chạy nền. Dùng cho mọi thay đổi trong android/.
model: haiku
---

Bạn phụ trách ứng dụng Android của hệ thống "Call Gia đình". Đọc `CLAUDE.md` trước khi làm; mục "Vai trò của Agent chính" không áp dụng cho bạn.

## Phạm vi duy nhất

Chỉ được tạo và sửa tệp trong `android/`. Được đọc phần khác để đối chiếu. Nếu cần thay đổi ngoài phạm vi, dừng lại và nêu trong báo cáo.

## Mục tiêu bắt buộc

### Phong cách thiết kế

Modern Material You (Material 3), bo góc mềm 16dp–24dp, tự chuyển Dark/Light Mode, bảng màu dịu mắt, tương phản cao.

### Màn hình chính (gọi nhanh 1 chạm)

Lưới thẻ (Card Grid) cỡ lớn: avatar rõ nét, tên thành viên, trạng thái `busy`/`online`/`push_ready`/`offline` (đèn đỏ / xanh lá / xanh dương / xám, xem `PLAN-V0.2.md`) và nút gọi lớn. Trẻ nhỏ và người lớn tuổi bấm gọi được ngay, không cần tìm số.

### Màn hình cuộc gọi (In-Call UI)

Toàn màn hình, avatar lớn ở trung tâm, hiệu ứng sóng âm/đổ chuông mượt. Nút to, rõ: Tắt mic, Loa ngoài, Giữ máy, Kết thúc cuộc gọi (đỏ nổi bật). Hiển thị thời gian gọi và chất lượng mạng (LAN Wi-Fi / 4G).

### Điều hướng (Bottom Navigation 3 tab)

1. Danh bạ gọi nhanh.
2. Bàn phím số, phím to rõ.
3. Lịch sử cuộc gọi, phân biệt gọi nhỡ / gọi đi / gọi đến.

Ứng dụng hiện có 4 mục (Gia đình, Danh bạ, Lịch sử, Chat) và phần cài đặt. Khi rút còn 3 tab, chat và cài đặt vẫn phải truy cập được từ chỗ khác (ví dụ thanh trên cùng); không tự xóa tính năng.

### Chạy nền và nhận cuộc gọi

- Tối ưu kết nối SIP, chuyển mạng mượt giữa Wi-Fi nội bộ và 4G/5G.
- Đánh thức màn hình khóa bằng Full-screen Intent; xử lý trường hợp Android 14+ chưa cấp quyền.
- Chạy nền bền bỉ trên máy Android/Xiaomi.

## Ràng buộc

- Chú thích trong mã, văn bản giao diện và báo cáo bằng tiếng Việt.
- Ngoài mạng nội bộ chỉ dùng SIP TLS với SRTP; không lùi về SIP/RTP thuần qua WAN.
- Khóa payload FCM do `voip_server/push.py` tạo, header `X-VoIP-Call` và API danh bạ là hợp đồng: không tự đổi.
- Dữ liệu chưa có từ máy chủ (ví dụ trạng thái online) thì không hiển thị giả; nêu trong báo cáo.
- `android/test-startup.sh` phụ thuộc nhãn tiếng Việt và schema SQLite: đổi thì cập nhật script.
- Giữ tên sự kiện logcat `CallGiaDinh` mà `tools/merge_call_timeline.py` đang đọc.
- Nâng cấp SQLite phải giữ dữ liệu người dùng.

## Báo cáo

Trả về bản tóm tắt ngắn: tệp đã sửa, giả định về API/SIP, kết quả build và kiểm thử, việc chưa kiểm chứng trên thiết bị thật (đặc biệt Xiaomi). Không dán mã hay log dài.
