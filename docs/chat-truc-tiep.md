# Hợp đồng: chat trực tiếp và gửi tệp

Ghi ngày 28/12/2026. Hợp đồng giữa `family_directory` (từ 0.5.0), `voip_server` (từ 0.3.2) và ứng dụng Android.

## Nguyên tắc

- **Máy chủ không lưu gì.** Tin và mảnh tệp chỉ nằm trong RAM tới khi máy nhận xác nhận hoặc hết hạn. Không ghi SQLite, không ghi tệp tạm, không ghi log nội dung, tên tệp hay khóa.
- Tệp được máy gửi mã hóa trước; danh bạ và Cloudflare chỉ thấy dữ liệu đã mã hóa. Khóa đi trong tin chat báo tệp, nên tổng đài (và FCM khi không dùng cầu nối) có thể thấy khóa nhưng không thấy tệp.
- Kênh trực tiếp chỉ là đường nhanh. Không dùng được (máy chủ cũ, máy kia không mở ứng dụng) thì tin vẫn đi đường cũ: SIP MESSAGE → tổng đài → FCM.
- Thà trùng tin còn hơn mất tin; trùng được lọc bằng mã tin.

## 1. API thiết bị (cổng 8100, qua `public_url`)

Mọi đường dưới `/v1/live/` xác thực như `/v1/device/`: `Authorization: Bearer <mã>` và `X-Family-Extension` khớp máy lẻ. Lỗi trả JSON `{"error":{"code","message"}}`.

Mã tin và mã tệp: 32 ký tự `[a-f0-9]`. Hai máy được trao đổi khi ít nhất một bên thấy bên kia theo quy tắc nhóm của danh bạ; không thì `403`. **`404` chỉ dành cho máy chủ cũ chưa có tính năng**, máy chủ mới không trả 404 cho các đường hợp lệ dưới đây.

Lời gọi chờ (long poll) giữ tối đa 25 giây. Mỗi máy lẻ tối đa 6 lời gọi chờ cùng lúc, toàn máy chủ tối đa 18; vượt thì `429` ngay, máy khách nghỉ 2 giây rồi thử lại.

### 1.1 Gửi tin: `POST /v1/live/messages`

`{"to":"102","id":"<32 hex>","body":"..."}`; `body` 1–1000 byte UTF-8.

- `200 {"delivered":true}`: máy nhận đã **lưu và xác nhận**.
- `200 {"delivered":false}`: trả ngay nếu máy nhận không có lời gọi chờ nào đang mở hoặc vừa kết thúc trong 3 giây; hoặc sau 1,5 giây không có xác nhận. Khi đó tin bị xóa khỏi RAM và máy gửi phải gửi bằng SIP.

Gửi lại cùng mã khi tin còn chờ thì không tạo bản thứ hai. Tối đa 120 tin/phút mỗi máy (`429`), hàng đợi tối đa 50 tin mỗi máy nhận.

### 1.2 Nhận tin: `GET /v1/live/messages?ack=<id>,<id>`

`ack` (tùy chọn, tối đa 50 mã) xác nhận các tin đã lưu, đánh thức máy gửi ngay. Trả `200 {"messages":[{"id","from","body","time"}]}` ngay khi có tin (`time` là mili giây epoch), hoặc danh sách rỗng khi hết hạn chờ. Tin được trả lại ở lần gọi sau cho tới khi được xác nhận. Khi máy khách gửi `wait=0` thì chỉ xác nhận và trả ngay, không chờ.

### 1.3 Chuyển tệp

Lượt chuyển được nhận diện bằng bộ ba (máy gửi, máy nhận, mã tệp), nên máy khác không thể chen vào. Mảnh dài tối đa 512 KiB dữ liệu gốc (524304 byte sau mã hóa), đánh số từ 0. Máy chủ giữ tối đa 4 mảnh mỗi lượt và 16 MiB tổng cộng.

| Lời gọi | Bên | Ý nghĩa |
|---|---|---|
| `GET /v1/live/files/<id>/next?to=<số>` | gửi | Chờ máy nhận. `200 {"next":k}`: máy nhận đang cần từ mảnh k. `200 {"done":true}`: máy nhận đã xong. `204`: hết hạn chờ, chưa có máy nhận |
| `PUT /v1/live/files/<id>/<i>?to=<số>` | gửi | Thân là mảnh đã mã hóa (`application/octet-stream`). `200 {"next":k}` khi đã nhận vào RAM. Hết chỗ thì chờ tối đa 20 giây rồi `503`. Mảnh ngoài `[k, k+4)` hoặc không có máy nhận: `409 {"next":k}` (hoặc `{"next":null}`) |
| `GET /v1/live/files/<id>/<i>?from=<số>` | nhận | Xác nhận đã ghi chắc mọi mảnh nhỏ hơn i (giải phóng RAM) và chờ mảnh i. `200` thân mảnh, hoặc `204` khi hết hạn chờ. Đặt lại `next = i`, kể cả lùi (tải tiếp hoặc tải lại) |
| `POST /v1/live/files/<id>/done?from=<số>` | nhận | Đã ghép đủ và kiểm tra. `204`. Máy gửi nhận `done` ở lần gọi `next` hoặc `PUT` kế tiếp |

Máy nhận được coi là "đang có mặt" khi có lời gọi `GET` mảnh đang mở hoặc vừa kết thúc trong 10 giây. Sau 60 giây không ai gọi thì bỏ các mảnh; sau 10 phút bỏ cả trạng thái.

## 2. Tin báo tệp

Đi như tin chat thường (kênh trực tiếp hoặc SIP), **mã tin bằng mã tệp**. Thân tin gồm hai dòng, tổng tối đa 1000 byte:

```
📎 anh.jpg, 2,3 MB. Cập nhật ứng dụng để nhận tệp.
#cgd-file:1:<base64url không đệm của JSON UTF-8>
```

Dấu ngoặc tròn trong tên được thay bằng ngoặc vuông ở dòng đầu, vì tổng đài trước 0.3.2 làm mất tin có `)` rồi `:`.

JSON phẳng: `{"id":"<32 hex>","k":"<khóa 32 byte, base64url không đệm>","n":"<tên>","s":"<số byte, chuỗi>","m":"<mime>"}`. Tên tối đa 120 byte UTF-8 (cắt nhưng giữ phần mở rộng). Dòng đầu chỉ để ứng dụng cũ hiện được. Mã trong JSON là mã chuẩn, vì tổng đài trước 0.3.2 tự đặt mã khác cho tin.

Tin điều khiển, không hiện ra màn hình: `#cgd-need:1:<mã tệp>` là máy nhận nhờ máy gửi bật lại lượt gửi (khi máy gửi đã ngừng chờ). Gửi tối đa một lần mỗi 10 phút cho một tệp. Máy gửi chỉ phản hồi nếu mã đó đúng là tệp nó đã gửi cho chính máy đang hỏi.

## 3. Mã hóa mảnh

AES-256-GCM, thẻ 16 byte nối sau bản mã. Khóa ngẫu nhiên riêng cho mỗi tệp.

- Nonce 12 byte: 8 byte 0 rồi số thứ tự mảnh (uint32 big-endian). An toàn vì mỗi khóa chỉ dùng cho một tệp không đổi: máy gửi phải chép tệp vào kho riêng trước khi gửi.
- AAD: UTF-8 của `call-gia-dinh/file/v1|<mã tệp>|<số byte cả tệp>|<số thứ tự mảnh, thập phân>`.
- Tổng số mảnh = ceil(số byte / 524288); không cho gửi tệp 0 byte. Giới hạn 200 MB, do ứng dụng kiểm tra ở cả hai phía.

## 4. Mã tin qua tổng đài

Ứng dụng gửi header `X-VoIP-Chat-ID: <32 hex>` trong SIP MESSAGE. Từ 0.3.2, tổng đài dùng mã đó làm `id` trong payload FCM `chat_message`, để tin đi cả hai đường không hiện hai lần. Thiếu hoặc sai dạng thì tự sinh mã như trước. AGI: `push.py chat <máy gửi> <máy nhận>`, đọc thêm biến `VOIP_CHAT_ID`.

Thân tin: dialplan đổi `~` thành `~0` và `)` thành `~1` rồi mới mã hóa base64, `push.py` đổi ngược lại. AGI đọc bằng `GET FULL VARIABLE ${VOIP_CHAT_BODY}` vì `GET VARIABLE` cắt ở 1023 ký tự. Thân không đọc được thì log có `VoIP chat push failed: BODY_UNREADABLE`.
