# Lịch sử thay đổi

## Android sau 1205: tin nhắn làm sáng màn hình

- Tin nhắn đến khi màn hình tắt thì kêu, rung và yêu cầu bật sáng màn hình khoảng 5 giây; đang dùng máy thì hiện thông báo nổi. Không bật sáng khi đang gọi hoặc bật Không làm phiền; tin đến dồn thì tối đa một lần mỗi 10 giây.
- Android 14 trở lên có quyền riêng cho việc này: **Cài đặt → Quyền ứng dụng → Bật sáng màn hình khi có tin nhắn**.

## VoIP Server 0.3.4

- **Sửa tốn CPU ở 0.3.3:** Asterisk và add-on cùng tra lại tên miền mỗi 60 giây; khi trùng lúc, một luồng của Asterisk chạy liên tục không nghỉ. Nay chỉ add-on tra lại. Cuộc gọi không bị ảnh hưởng, nhưng máy đang chạy 0.3.3 nên cập nhật.

## VoIP Server 0.3.3 và chọn người nhận tin từ danh bạ (Android)

Đã thử tự động với Asterisk thật và ứng dụng trên Android ảo. Trên hai máy thật: gọi hai chiều qua Wi-Fi và 4G, chọn người nhận và gửi tin đều đạt; chưa thử đổi IP WAN thật.

- **Sửa mất tiếng sau khi nhà mạng đổi IP:** tổng đài phân giải lại tên miền mỗi 60 giây. Trước đây phải khởi động lại add-on, nếu không thì nghe máy được nhưng không có tiếng và bị ngắt sau 20 giây.
- **Tin nhắn mới** cho chọn người từ danh bạ, tìm theo tên không cần gõ dấu hoặc theo số. Số không có trong danh bạ được báo rõ và phải chạm mới mở.

## Chat nhanh, gửi ảnh và tệp: Android sau 1197, Danh bạ 0.5.0, VoIP Server 0.3.2

Đã thử tự động với Asterisk thật, add-on danh bạ thật và ứng dụng thật trên Android ảo. **Chưa thử trên điện thoại thật.** Cập nhật hai add-on trước, ứng dụng sau.

- **Tin nhắn nhanh:** hai máy cùng mở ứng dụng thì tin đi thẳng qua danh bạ, không vòng qua SIP và FCM. Khi mở đoạn chat, kết nối SIP được nối sẵn và giữ lại; trước đây tin đầu tiên hoặc tin sau 15 giây nghỉ phải nối lại từ đầu, đo được 1,1–5,1 giây.
- **Gửi ảnh và tệp** bằng nút Đính kèm: tối đa 10 mục mỗi lần, mỗi tệp tối đa 200 MB. Ảnh được thu còn 2560 điểm ảnh và bỏ vị trí GPS; mục Tệp gửi nguyên bản. Nhấn giữ để lưu vào máy, chia sẻ hoặc xóa.
- **Không lưu gì trên máy chủ:** tệp được mã hóa trên máy gửi, đi qua RAM của danh bạ theo từng mảnh, và chỉ nằm lại trên hai điện thoại. Hai máy phải cùng có mạng trong lúc chuyển; đứt giữa chừng thì tải tiếp.
- **Sửa lỗi mất tin:** tin có dấu `)` rồi sau đó có `:` (ví dụ "vui :) hẹn 8:30 nhé") và tin dài hơn khoảng 767 byte từng bị mất hoặc cắt mà máy gửi vẫn báo đã gửi.
- Tin đi cả hai đường không còn hiện hai lần (cần VoIP Server 0.3.2).

## Android sau 1196 và VoIP Server 0.3.1: giữ cuộc gọi khi đổi mạng và mất mạng

Đã thử ứng dụng trên điện thoại thật với tổng đài 0.2.7. Tổng đài 0.3.1 đã chạy trên máy Home Assistant cùng danh bạ 0.4.0: đăng nhập, trạng thái và đánh thức máy kia đổ chuông đều được; chưa thử đổi mạng giữa cuộc gọi với bản này.

- **Đổi Wi-Fi ↔ 4G giữa cuộc gọi:** nối lại sau 2–5 giây, hình tự trở lại sau khoảng 7–15 giây, kể cả khi đang dùng 4G. Trên 4G hình tự giảm còn khoảng 370 kbps (trước đây có lúc vẫn gửi 2,5 Mbps).
- **Mất mạng hẳn:** hiện "Đang kết nối lại…"; có mạng lại trong 15 giây thì nói tiếp, quá 15 giây thì kết thúc. Máy còn mạng cũng tự kết thúc, không treo tới gần một phút.
- **Tổng đài 0.3.1:** cuộc gọi không còn bị ngắt khoảng 33 giây sau khi đổi mạng (mã 408); cắt cuộc gọi sau 20 giây không có tiếng, hình đứng không làm cắt cuộc gọi. Nên cập nhật cùng ứng dụng mới.
- Nút **Kết thúc** luôn nằm trong màn hình khi chỉ máy này bật camera.
- Không còn hiện nhầm "Đăng ký SIP thất bại" khi đổi mạng giữa cuộc gọi.

## Cài là dùng: VoIP Server 0.3.0, Danh bạ 0.4.0, Android 0.3.0

Đã thử trên một điện thoại Xiaomi (Android 16) với tổng đài không có khóa Firebase: quét mã QR, nhận tin nhắn, đổ chuông khi ứng dụng đã tắt hẳn (khoảng 7 giây), hủy và đàm thoại hai chiều. Chưa thử gọi video và gọi nhỡ qua cầu nối. Hệ thống đang chạy với `/ssl/voip-firebase.json` vẫn gửi thẳng FCM như cũ.

- **Tự cấu hình:** để trống IP LAN thì tổng đài tự dò; lần chạy đầu tự tạo máy 101 và 102 với mật khẩu ngẫu nhiên. Tổng đài và danh bạ tự ghép với nhau, không cần chép `internal_secret`.
- **Mã QR thiết lập:** trang Danh bạ tạo mã cho từng người; ứng dụng quét một lần là có tài khoản, danh bạ và đăng ký nhận cuộc gọi. Thêm người mới thì máy lẻ được tạo theo.
- **Cầu nối push:** không có khóa Firebase thì tổng đài gửi gói đã mã hóa qua cầu nối (`push_relay`, để trống là tắt). Cầu nối phải được triển khai trước thì đường này mới chạy, xem [relay/README.md](relay/README.md).
- **Chứng chỉ TLS:** tổng đài tự nạp chứng chỉ mới lúc không có cuộc gọi và cảnh báo khi còn dưới 21 ngày.
- Ứng dụng nhận địa chỉ danh bạ `http://` khi là IP mạng nội bộ; mọi địa chỉ khác vẫn bắt buộc HTTPS. Các ô địa chỉ không còn giá trị điền sẵn.

## VoIP Server 0.2.7: hết mất gói khi hình phát dồn

Đã thử với hai điện thoại thật qua máy Home Assistant: gọi video 720p hai chiều hơn 2 phút, đổi camera 4 lần, các lần đo đều không mất gói, hình không đứng và không phải hạ mức.

- Tăng bộ đệm nhận của luồng tiếng và hình lên 2 MB. Trước đây một khung hình lớn ở 720p làm tràn bộ đệm mặc định, hệ điều hành bỏ gói và hình đứng. Thử phát dồn 300–1000 gói: bản 0.2.6 mất 25–48%, bản này không mất gói nào.
- Log add-on ghi một dòng `RTP: bộ đệm nhận UDP … thực nhận N byte` ở cuộc gọi đầu tiên.

## Android 1193: đứng hình, đổi mạng, cửa sổ thu nhỏ và nguồn tiếng

Đã thử trên hai điện thoại thật: đổi camera 6 lần không văng và không treo; Wi-Fi → 4G → Wi-Fi giữa cuộc gọi video thì hình tự trở lại sau 4,5–6 giây; tắt màn hình 30 giây rồi máy kia cúp vẫn kết thúc đúng. Với tổng đài 0.2.6, hình 720p vẫn có thể đứng khoảng 10 giây ở đầu cuộc gọi rồi tự hạ mức; dùng tổng đài 0.2.7 thì không còn gặp.

- Đổi Wi-Fi hoặc chuyển qua lại 4G giữa cuộc gọi không còn làm cuộc gọi treo. Không nối lại được thì báo "Mất kết nối, hãy gọi lại" rồi kết thúc.
- Lệnh bật camera hoặc đổi chất lượng bị từ chối thì tự thử lại, không mất ý muốn bật camera.

- Hình nhận bị đứng sau khi luồng mới bắt đầu thì xin khung hình mới mỗi 2 giây, tối đa 5 lần. Trong lúc đứng, ứng dụng không hạ chất lượng dồn dập như trước.
- Khung xem trước của mình theo đúng tỉ lệ hình đang gửi và không đè lên ảnh đại diện.
- Cửa sổ thu nhỏ đổi dọc hoặc ngang ngay khi bên kia xoay máy.
- Nút nguồn tiếng ghi đúng nguồn đang dùng: Bluetooth, Tai nghe, Loa ngoài hoặc Loa trong.
- Các nút khi gọi video được căn giữa và cùng một kiểu màu. Biểu tượng mic thể hiện đúng trạng thái.
- Giữ điện thoại thức trong lúc gọi, kể cả khi tắt màn hình.
- Sửa lỗi hình đứng tới hết cuộc gọi sau khi bên kia tự đổi chất lượng: máy kia chỉ nhận được lệnh ngưng hình mà không nhận được lệnh gửi lại. Nay ứng dụng tự nhận ra và mở lại hình.
- Đổi chất lượng hình giữa cuộc gọi nay chỉ cần một lệnh và không ngưng hình, nên máy kia không còn bị kẹt vì mất lệnh thứ hai. Cách cũ được giữ làm dự phòng.
- Hình bị hỏng lặp lại nhiều lần trong một phút thì máy nhận tự xin mức hình thấp hơn trong 5 phút. Trước đây máy cứ xin lại khung hình lớn, khung này lại bị rơi và hình đứng tiếp.
- Ghi lý do kết thúc cuộc gọi vào log (`CALL_ENDED`).
- Camera chậm vì thiếu sáng không còn làm hạ chất lượng hình khi mạng vẫn tốt.
- **Không dùng bản 1179**: bản này văng ngay khi mở màn hình cuộc gọi, đã thu hồi sau khoảng 5 phút. Bản kế tiếp sửa lỗi này.
- Kiểm thử tự động nay mở màn hình cuộc gọi, xoay máy, ra nền rồi quay lại. Bản mới được phát hành dạng bản thử và chỉ mời các máy cập nhật sau khi đã thử trên điện thoại thật.

## Android (sau bản 1177): màn hình gọi video và tai nghe

Đã thử trên hai điện thoại thật: tai nghe Bluetooth tự nhận, hình bên kia đúng chiều, mỗi máy chỉ một màn hình cuộc gọi. Còn lỗi ở khung xem trước, tỉ lệ cửa sổ thu nhỏ và đứng hình; xem mục sau bản 1178.

- Sửa lỗi nhiều màn hình cuộc gọi cùng mở, làm máy nhận được hình mà không hiện, nút camera bị khóa và camera không bật.
- Khung xem trước của mình đổi dọc hoặc ngang theo hình, không còn bị méo.
- Khi thu nhỏ cuộc gọi video, cửa sổ chỉ hiện hình bên kia, không còn tên và đồng hồ che kín. Tỉ lệ cửa sổ theo hình bên kia.
- Có tai nghe dây hoặc Bluetooth thì tự dùng ngay khi bắt đầu nói chuyện, và khi nối giữa cuộc gọi. Rút tai nghe thì về loa của máy. Không nối được thì báo rõ.
- Biểu tượng nguồn âm thanh theo nguồn thật: loa trong, loa ngoài, Bluetooth, tai nghe dây. Có tai nghe thì nút này mở bảng chọn, đánh dấu mục đang dùng.
- Nút khi gọi video tròn và đều nhau, biểu tượng đúng tâm. Biểu tượng camera thể hiện đúng trạng thái đang bật hay tắt.
- Thêm mức hình 480x360 cho 4G trước khi hạ xuống 320x240. Ở 720p, dưới 12 hình/giây trong 15 giây thì tự về 480p và giữ ít nhất 5 phút.
- Hình nhận bị đứng hoặc mất nhiều gói thì ứng dụng tự xin khung hình mới.

## VoIP Server 0.2.6: giới hạn yêu cầu khung hình

Gồm cả thay đổi của 0.2.5; có thể cập nhật thẳng từ 0.2.4 lên 0.2.6.

- Khi mạng xấu, máy nhận có thể xin khung hình mới dồn dập. Tổng đài nay chuyển tối đa một yêu cầu mỗi giây cho mỗi máy, để không làm tăng thêm băng thông.
- Kiểm thử tự động xác nhận yêu cầu khung hình đi qua tổng đài đúng máy ở cả hai chiều khi không mã hóa. Chưa đo với cuộc gọi mã hóa qua Internet và trên điện thoại thật.

## VoIP Server 0.2.5: đổi mạng giữa cuộc gọi

- Sửa lỗi mất tiếng và hình cả hai chiều khi đang gọi mà điện thoại chuyển từ Wi-Fi sang 4G. Tổng đài nhận lại luồng từ địa chỉ mới khi địa chỉ cũ đã im 2 giây. Trong kiểm thử tự động, tiếng và hình trở lại sau khoảng 0,1 giây; chưa thử trên điện thoại thật.
- Việc biên dịch add-on tự thử lại khi GitHub tạm lỗi, vẫn kiểm tra SHA-256 của mã nguồn.
- Cập nhật add-on lần này lâu hơn bình thường vì phải biên dịch.

## VoIP Server 0.2.4 và Android 1176: gọi video

Cập nhật theo thứ tự **tổng đài → ứng dụng**.

- Gọi video: đang đàm thoại bấm **Bật camera** để gửi hình, có nút đổi camera trước/sau. Cuộc gọi luôn bắt đầu bằng thoại; camera chỉ mở khi chính người dùng bấm. Đã thử trên hai điện thoại thật qua Wi-Fi, chưa thử qua 4G.
- Máy kia dùng bản ứng dụng cũ thì cuộc gọi vẫn là thoại bình thường, nhưng ứng dụng không biết chắc bên kia có xem được hình hay không.
- Ứng dụng (sau bản 1170): sửa lỗi máy chỉ xem hình lại hiện "Tắt camera" và không tắt được; camera chỉ bật khi chính người dùng bấm, kể cả khi đổi mạng.
- Ứng dụng (sau bản 1171): khi đang xem hình, các nút thu gọn thành một hàng ở đáy và tự ẩn sau vài giây; chạm màn hình để hiện lại.
- Ứng dụng (sau bản 1171): chất lượng hình tự điều chỉnh. Hai máy cùng dùng Wi-Fi tốt thì gửi 720p; máy nhận tự báo mức phù hợp với mạng của nó để máy gửi giảm hoặc tăng. Mạng di động hoặc mạng tính phí giới hạn 480p, khoảng 400 kbps mỗi chiều. Cả hai máy cần bản mới; với bản cũ hình giữ ở 480p.
- Ứng dụng (sau bản 1174): máy nhận không còn kẹt ở "Đang kết nối cuộc gọi…" khi bỏ lỡ tín hiệu đã nối; ứng dụng tự đọc lại trạng thái sau 2 giây.
- Ứng dụng (sau bản 1173): video chỉ dùng H.264, giữ tốc độ gửi đúng mức. Cần cập nhật mọi máy: gọi video giữa bản cũ và bản mới có thể không có hình.
- Ứng dụng (sau bản 1173): máy gửi nhận được yêu cầu chất lượng của máy nhận.
- Ứng dụng (sau bản 1173): máy gọi hiện "Đang kết nối tới máy kia…" cho tới khi tổng đài báo máy kia đổ chuông, và nói rõ khi máy kia chưa hề đổ chuông. Chỉ đúng khi tổng đài cũng đã bỏ chuông báo sớm.
- Ứng dụng (sau bản 1175): sửa lỗi ứng dụng bị sập khi đang gọi mà máy kia bật camera.
- Ứng dụng (sau bản 1176): báo rõ "Mạng di động không có Internet, kiểm tra gói data" thay cho lỗi TLS; đang đàm thoại mà mất tiếng thì hiện "Mất kết nối, đang chờ mạng…".
- Ứng dụng (sau bản 1176): đổi giữa 4G và Wi-Fi khi gọi video không còn làm đứng hình hoặc tự tắt camera.
- Ứng dụng (sau bản 1176): trên 4G, nếu hình gửi đi tốn data quá mức thì tự hạ xuống 320x240.
- Tổng đài 0.2.4: sửa lỗi máy chỉ xem hình bị đen khi ở mạng khác (sau NAT). Tổng đài học địa chỉ thật từ gói STUN của ứng dụng; dùng mô-đun RTP của Asterisk 22.9.0 dựng lại với một bản vá nhỏ. Cập nhật add-on lần này lâu hơn vì phải biên dịch.
- Tổng đài 0.2.4: máy gọi chỉ nghe chuông khi máy kia thật sự đổ chuông. Trước đây chuông phát ngay cả khi không đánh thức được máy kia.
- Tổng đài: cho phép video VP8 và H.264, chỉ chuyển tiếp chứ không chuyển mã.
- Tổng đài: tự kết thúc cuộc gọi khi một máy mất kết nối quá 60 giây (giữ máy: 10 phút). Trước đây cuộc gọi treo có thể khiến máy lẻ bị báo bận sai trong nhiều phút.
- Tổng đài: ghi vào log máy nào đang giữ đường dây mỗi khi báo bận.
- Ứng dụng: khi kết thúc cuộc gọi, chờ tín hiệu tắt máy được xử lý xong (tối đa 10 giây) rồi mới dừng kết nối.

## VoIP Server 0.2.1 và bản Android tiếp theo

- Ứng dụng: chỉ dùng IPv4 cho SIP, sửa lỗi hết thời gian chờ hoặc kết nối chậm trên mạng có IPv6.
- Ứng dụng: khi cuộc gọi đi hết thời gian chờ, báo rõ hỏng ở DNS, cổng 5061, chứng chỉ TLS hay khác lớp mạng.
- Tổng đài: ghi chế độ mạng, cổng cần chuyển tiếp và cảnh báo IP riêng/CGNAT vào log khi khởi động.
- Tổng đài 0.2.2: hết giờ đổ chuông không ai nghe trả mã 480 (trước là 603), để ứng dụng báo "Không ai nghe máy".
- Ứng dụng: đèn "Sẵn sàng nhận cuộc gọi" đổi sang xanh lá.
- Ứng dụng: cuộc gọi không ai nghe báo "Không ai nghe máy" thay vì "Máy lẻ đang bận".
- Ứng dụng: thông báo cuộc gọi đến, gọi nhỡ, tin nhắn và lịch sử hiện tên trong danh bạ thay vì số máy lẻ.
- Ứng dụng: chuông cuộc gọi đến lặp ở loa ngoài tới khi nghe, từ chối hoặc cuộc gọi kết thúc; không còn tiếng chuông thứ hai ở loa trong (gặp trên Redmi).

## 0.2.0 (chưa phát hành)

Phiên bản: VoIP Server 0.2.0, Danh bạ 0.3.0, Android 0.2.0 (28). Cập nhật theo thứ tự **danh bạ → tổng đài → ứng dụng**.

**Cần làm khi nâng cấp**

- Đã xóa tùy chọn `push_extension` và `push_device_token`. Trước khi nâng cấp tổng đài, chuyển mã sang `extensions[].push_token`, hoặc cập nhật ứng dụng và đồng bộ danh bạ.
- Đặt cùng một `internal_secret` (32–256 ký tự ASCII, không khoảng trắng) ở cả hai add-on để bật liên thông.

**Thay đổi**

- Ứng dụng Android tự đăng ký Push token với danh bạ; tổng đài lấy token khi có cuộc gọi, có cache và phương án dự phòng.
- Đèn trạng thái `busy`, `online`, `push_ready`, `offline`.
- Giao diện Material 3 sáng/tối, 3 tab (Gia đình, Bàn phím số, Lịch sử); Chat và Cài đặt ở thanh trên.
- Cuộc gọi chạy trong foreground service, thêm Giữ máy và chỉ báo mạng.
- Web quản trị tổng đài qua Ingress: máy lẻ, trạng thái, lịch sử cuộc gọi.

**Cập nhật trong ứng dụng và hợp nhất bản alpha**

- Ứng dụng tự kiểm tra bản mới trên GitHub Releases và cài đè (Cài đặt → Kiểm tra cập nhật). CI tự phát hành APK đã ký khi đẩy lên `main`.
- Gộp toàn bộ alpha.29–34: Android 10/11, định tuyến loa và Bluetooth, nút cuộc gọi đến kiểu cũ, màn hình quyền, DNS SIP 1.1.1.1 thử nghiệm.
- Khi tắt TLS, ứng dụng chỉ chấp nhận máy chủ có IP nội bộ. Muốn dùng địa chỉ công cộng phải bật TLS.
- Giữ máy không còn làm bên kia mất gói RTP (tổng đài gửi gói giữ nhịp 2 giây).

**Tối ưu cho mạng yếu**

- Codec ưu tiên Opus (FEC, DTX, 24 kbps), dự phòng G.722, PCMA, PCMU; tổng đài chuyển mã được cho máy không có Opus.
- Add-on tổng đài biên dịch lại hai mô-đun Opus khi build, nên lúc cài cần truy cập được GitHub.
- Tổng đài thêm bộ đệm jitter thích ứng cho chân không dùng Opus, giữ FCM cuộc gọi 60 giây và làm nóng token FCM định kỳ.
- Ứng dụng kết nối SIP ngay khi nhận push (chỉ mở micro sau khi bấm Nghe), chuyển Wi-Fi ↔ di động nhanh hơn, khử vọng.
- Ảnh đại diện thu về tối đa 160x160 JPEG, có ETag và cache. Ảnh cũ được chuyển đổi một lần khi nâng cấp và **không hoàn tác được**: hãy sao lưu add-on danh bạ trước.
- API presence đổi sang dạng gọn `statuses`, chu kỳ hỏi 15 giây.

## 0.1.0-alpha.1

- Nền tảng HAOS cho AMD64 và ARM64.
- Máy lẻ PJSIP, vận chuyển SIP LAN và dialplan gọi nội bộ.
- Kiểm tra cấu hình đầu vào, build và kịch bản kiểm thử SIP/RTP.
