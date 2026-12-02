# Dựng bản demo KOL Booking trên một VPS

Đây là stack cho **đồ án cá nhân**, dùng database riêng, dữ liệu mẫu và VNPay **sandbox**. Người xem CV có thể [xem video](../../PORTFOLIO.md) mà không cần vào VPS. Demo tương tác giới hạn IP vì migration của đồ án có tài khoản thử nghiệm; không mở `0.0.0.0/0`, không dùng dữ liệu hay tiền thật. Không cần Kubernetes, R2 hay một database thuê riêng.

## 1. Chuẩn bị

Cài Docker Engine và Docker Compose v2+ trên VPS Linux. Chuẩn bị đủ RAM/disk để build Next.js và Gradle; nếu VPS nhỏ, build lần lượt. Trỏ bản ghi DNS A (và AAAA **chỉ khi có IPv6 hoạt động**) về VPS, mở TCP 80/443, giữ SSH cho quản trị. Caddy cần truy cập trực tiếp từ Internet để cấp HTTPS; dùng DNS-only, **không đặt CDN/proxy** phía trước bộ lọc IP này. Nếu VPS đã có reverse proxy chiếm 80/443, không chạy gateway thứ hai trước khi điều chỉnh routing.

Đưa **đúng phiên bản của cả ba repo** lên VPS (clone bản đã push hoặc đồng bộ source), đặt cạnh nhau:

```text
/srv/kol/
├── kol-booking-backend/       # Dockerfile; deploy/vps/{compose.yaml,Caddyfile,...}
├── kol-booking-frontend/      # Dockerfile; pnpm-lock.yaml
└── kol-booking-ai-planner/    # Dockerfile; uv.lock
```

Không copy `.env` dev, `node_modules`, `.next`, `build`, `.venv`, khóa cá nhân hoặc database thật lên VPS. Compose này độc lập với `../../compose.prod.yaml` cũ (chỉ có Backend và Postgres). Không chạy hai file chồng lên nhau.

## 2. Tạo cấu hình riêng

```sh
cd /srv/kol/kol-booking-backend/deploy/vps
umask 077
cp -n demo.env.example .env
chmod 600 .env
```

Điền `.env` **trên VPS**. Không commit hay gửi file này cùng CV.

| Biến | Giá trị |
|---|---|
| `DEMO_DOMAIN` | Tên miền, ví dụ `kol-demo.example.org`, không có `https://` hay dấu `/`. Đổi domain phải build lại frontend vì Next đóng URL API vào bundle. |
| `DEMO_ALLOWED_IPS` | IP public của bạn và người được mời, ví dụ `"203.0.113.10/32 198.51.100.3/32"`. Thay IP minh họa bằng IP thật. |
| `APP_JWT_SECRET` | Base64 của ít nhất 32 byte ngẫu nhiên: `openssl rand -base64 32`. |
| `POSTGRES_PASSWORD`, `APP_AI_PLANNER_TOKEN`, `PAYMENT_MOCK_SECRET` | Chạy `openssl rand -hex 32` **riêng cho từng biến**. Token planner chỉ chia sẻ giữa Backend và Python. |
| `MISTRAL_API_KEY`, `MISTRAL_MODEL` | API key có quota; model mặc định `mistral-small-latest`. Nội dung yêu cầu AI được gửi tới Mistral, chỉ dùng dữ liệu demo. |
| `RESEND_API_KEY`, `APP_MAIL_FROM` | Tùy chọn. Để trống nếu dùng tài khoản demo đã xác minh; muốn đăng ký mới/reset mật khẩu qua email thì cần key và sender đã xác minh. |
| `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET` | Tùy chọn, từ merchant sandbox. FE chọn VNPay; nếu bỏ trống thì không trình diễn checkout thành công. Cấu hình browser return là `https://<domain>/api/v1/payments/vnpay/return`. IPN server-to-server bị giới hạn bởi allowlist; muốn test IPN, cho phép đúng IP sandbox được VNPay xác nhận, không mở cả site. |

## 3. Build và khởi động

Chạy từ thư mục `deploy/vps` (Compose tự đọc `.env` ở đây):

```sh
docker compose config --quiet       # kiểm tra cấu hình, không in secret
docker compose build planner
docker compose build backend
docker compose build frontend
docker compose up -d --wait --wait-timeout 300
docker compose ps
```

**Luồng request:** trình duyệt → Caddy (HTTPS) → `/api/v1/*`, `/uploads/*` tới Spring `backend:8080`; các route khác tới Next `frontend:3000`, kể cả `/api/tiktok-oembed`. Backend gọi `http://planner:8001` bằng service token và kết nối `postgres:5432`. Chỉ gateway publish port. File upload và PostgreSQL dùng named volume; Caddy giữ chứng chỉ trong volume riêng.

## 4. Kiểm tra trước khi gửi link

1. Từ **IP được phép**, mở `https://<domain>/` và `/api/v1/ai-assistant/health`. Từ IP ngoài danh sách phải nhận 403. Nếu mọi người đều nhận 403, kiểm tra IP egress/VPN và DNS proxy. Khi đổi danh sách IP, chạy `docker compose up -d gateway`.
2. Đăng nhập bằng tài khoản **Brand đã được duyệt**, mở `/ai-assistant`, gửi một yêu cầu mẫu và xác nhận có kết quả hoặc yêu cầu làm rõ. Endpoint health không thử quota/model thật; bước chat này mới kiểm được đường gọi provider (có thể tính phí).
3. Mở một hồ sơ KOL, tạo booking thử và kiểm tra từ phía KOL. Nếu demo upload, tải một ảnh mẫu rồi mở lại qua `/uploads/`. Chỉ thử thanh toán khi đã cấu hình VNPay sandbox.
4. Khi lỗi, xem `docker compose ps -a` và `docker compose logs --tail=100 backend planner frontend gateway`. Nếu Backend chưa healthy, kiểm tra migration/DB **trước** khi kiểm tra Caddy. Không chia sẻ log chứa thông tin phiên hoặc nội dung người dùng.

## 5. Cập nhật và giữ dữ liệu

Cập nhật ba source về các revision tương thích, sao lưu trước khi chạy Flyway. Ví dụ sao lưu DB: `docker compose exec -T postgres pg_dump -U kol_app -d kol_booking -Fc > kol-demo.dump` (lưu bản sao ngoài repo/VPS); sao lưu cả volume `uploads` nếu muốn giữ media. Chạy lại `docker compose build` và `docker compose up -d --wait`. `docker compose down` dừng dịch vụ nhưng giữ named volumes; **không dùng `down -v`** nếu cần dữ liệu. `POSTGRES_PASSWORD` chỉ khởi tạo user ở lần tạo volume đầu, đổi `.env` không tự đổi password trong DB đang tồn tại.
