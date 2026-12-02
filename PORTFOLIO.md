# KOL Booking | Đồ án tốt nghiệp cá nhân

Một brand cần tìm người sáng tạo phù hợp với **ngân sách mỗi gói**, chứ không chỉ người có nhiều follower nhất. Tôi xây dựng KOL Booking để brand có thể tìm KOL, xem dịch vụ, gửi đề nghị hợp tác và theo dõi đơn từ lúc KOL chấp nhận đến lúc nghiệm thu. KOL quản lý hồ sơ, gói dịch vụ và sản phẩm bàn giao; quản trị viên duyệt hồ sơ và xử lý tranh chấp.

**[Xem video demo](https://github.com/dungmai1/kol-booking-frontend/blob/HEAD/demo-recording/kol-booking-demo.mp4)** · [Mã nguồn giao diện](https://github.com/dungmai1/kol-booking-frontend) · [Cách dựng demo trên VPS](deploy/vps/README.md)

### Phần tôi thực hiện

| Thành phần | Trách nhiệm |
|---|---|
| Next.js · React · TypeScript | Giao diện theo vai trò; client gọi API, xử lý phiên hết hạn và cập nhật thông báo qua SSE. |
| Java 21 · Spring Boot · PostgreSQL · Flyway | Quản lý quyền, trạng thái booking, bàn giao và sổ giao dịch. Backend là nơi quyết định đơn có được chuyển trạng thái hay không. |
| Python · FastAPI · Pydantic · Mistral | Chuyển câu tiếng Việt thành tiêu chí tìm kiếm có cấu trúc. Planner không giữ số dư, không tự tạo booking và không tự sinh danh sách KOL. |

### Hai quyết định kỹ thuật đáng xem

- **Tách hiểu ngôn ngữ khỏi chọn hồ sơ.** Với câu “Tìm KOL TikTok làm đẹp, mỗi gói dưới 8 triệu”, model chỉ diễn giải nền tảng, lĩnh vực và trần giá. [Backend kiểm tra kế hoạch](src/main/java/kolbooking/datn/ai/service/AiAssistantService.java), rồi [lọc và xếp hạng](src/main/java/kolbooking/datn/ai/service/AiKolSearchService.java) hồ sơ có trong hệ thống. Giới hạn hiện tại: điểm phù hợp được tính trên một tập ứng viên lấy trước, không phải toàn bộ danh mục.
- **Tách tiền khả dụng khỏi tiền đang giữ.** Khi một booking được nghiệm thu, [WalletService](src/main/java/kolbooking/datn/payment/service/WalletService.java) giảm khoản đang giữ của brand, tính phí nền tảng, cộng phần còn lại cho KOL và ghi bút toán. Luồng này minh họa transaction và cách xử lý số tiền thập phân, không phải dịch vụ giữ tiền thật.

**Nếu chỉ có vài phút:** xem luồng Brand tìm KOL → xem gói dịch vụ → tạo booking. Nếu muốn xem sâu về Backend, theo tiếp một booking qua bước bàn giao và nghiệm thu. Đây là bản trình diễn học thuật dùng dữ liệu mẫu và thanh toán mô phỏng/sandbox.
