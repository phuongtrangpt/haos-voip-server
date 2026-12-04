## Call Gia đình 0.1.0-alpha.33

- Cài đặt có mục **Chẩn đoán đăng ký SIP**, mặc định tắt. Khi bật, log `SIP_DIAG` ghi riêng các mốc DNS, kết nối, TLS và giao dịch REGISTER mà Linphone quan sát được.
- Log chẩn đoán chỉ ghi tên sự kiện, mốc thời gian, mã trạng thái SIP và Call-ID của REGISTER. App không xuất nội dung gói SIP hoặc ghi file log SDK.
- Mỗi phiên chẩn đoán kết thúc khi đăng ký thành công, thất bại, đóng Core hoặc sau 20 giây.
- Giữ thời điểm khởi tạo Core và cấu hình kết nối hiện tại để đo mốc chuẩn. Cài đè từ alpha.32 bằng khóa ký hiện tại.
