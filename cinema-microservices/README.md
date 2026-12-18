# CinemaStar - Nền Tảng Đặt Vé Xem Phim Trực Tuyến

CinemaStar giúp người dùng xem lịch chiếu, chọn ghế, đặt vé và nhận thông báo nhanh chóng trong một hệ thống thống nhất.

## Mục Lục

1. [CinemaStar Dành Cho Ai?](#cinemastar-dành-cho-ai)
2. [CinemaStar Giải Quyết Vấn Đề Gì?](#cinemastar-giải-quyết-vấn-đề-gì)
3. [Bạn Có Thể Làm Gì Với CinemaStar?](#bạn-có-thể-làm-gì-với-cinemastar)
4. [Tính Năng Theo Từng Vai Trò](#tính-năng-theo-từng-vai-trò)
5. [Trải Nghiệm Đặt Vé Điển Hình](#trải-nghiệm-đặt-vé-điển-hình)
6. [Điểm Mạnh Người Dùng Nhận Được](#điểm-mạnh-người-dùng-nhận-được)
7. [Dùng Thử Nhanh (QA/Tester)](#dùng-thử-nhanh-qatester)
8. [Các Nhóm API Chính](#các-nhóm-api-chính)
9. [Câu Hỏi Thường Gặp](#câu-hỏi-thường-gặp)
10. [Xử Lý Sự Cố Nhanh](#xử-lý-sự-cố-nhanh)
11. [Hỗ Trợ](#hỗ-trợ)
12. [Tài Liệu Kỹ Thuật](#tài-liệu-kỹ-thuật)

## CinemaStar Dành Cho Ai?

- Khách hàng muốn đặt vé online nhanh, không phải xếp hàng.
- Quản lý rạp muốn quản lý phim, phòng chiếu, lịch chiếu và giá vé tập trung.
- Nhân viên rạp cần thao tác vận hành hằng ngày trên cùng một hệ thống.
- Đội QA/UAT cần môi trường test ổn định để kiểm thử luồng nghiệp vụ.

## CinemaStar Giải Quyết Vấn Đề Gì?

- Đặt vé thủ công dễ sai sót và khó kiểm soát số ghế trống theo thời gian thực.
- Quản lý lịch chiếu bằng file rời khiến khó phối hợp giữa các bộ phận.
- Thiếu hệ thống thông báo đồng bộ làm khách hàng bỏ lỡ thông tin quan trọng.
- Phân quyền không rõ ràng có thể gây rủi ro vận hành.

CinemaStar tập trung giải quyết các điểm này bằng một nền tảng tập trung, rõ trách nhiệm và dễ mở rộng.

## Bạn Có Thể Làm Gì Với CinemaStar?

- Đăng ký, đăng nhập an toàn bằng email và OTP.
- Xem danh sách phim và lịch chiếu theo từng rạp.
- Đặt tối đa `5 vé` trong một lượt booking (vượt quá sẽ trả lỗi nghiệp vụ).
- Quản lý phòng chiếu và sơ đồ ghế trực quan.
- Thiết lập chính sách giá vé theo từng rạp.
- Nhận email thông báo tự động cho các sự kiện quan trọng.
- Dùng bộ API nhất quán để tích hợp với web/app frontend.

## Tính Năng Theo Từng Vai Trò

### 1. Khách hàng

- Đăng ký tài khoản và xác thực OTP.
- Đăng nhập, làm mới phiên đăng nhập và đăng xuất an toàn.
- Xem phim, lịch chiếu, thông tin suất chiếu.

### 2. Quản lý rạp

- Quản lý danh sách phòng chiếu.
- Cập nhật bố cục ghế và trạng thái phòng chiếu.
- Quản lý chính sách giá vé theo ngữ cảnh rạp đang phụ trách.

### 3. Nhân viên vận hành

- Sử dụng thông tin lịch chiếu và trạng thái phòng để hỗ trợ vận hành.
- Phối hợp với quản lý trong các tình huống thay đổi lịch hoặc bảo trì.

### 4. QA/UAT

- Kiểm thử luồng đăng nhập/xác thực.
- Kiểm thử CRUD cho phim, suất chiếu, phòng chiếu.
- Kiểm thử rule nghiệp vụ (xung đột lịch, phạm vi dữ liệu theo cinema, phân quyền).

## Trải Nghiệm Đặt Vé Điển Hình

1. Người dùng đăng nhập tài khoản.
2. Chọn phim theo nhu cầu và thời gian phù hợp.
3. Chọn rạp, suất chiếu và vị trí ghế.
4. Xác nhận thông tin đặt chỗ.
5. Nhận phản hồi kết quả và thông báo tương ứng.

## Điểm Mạnh Người Dùng Nhận Được

- Nhanh: dữ liệu được xử lý theo kiến trúc dịch vụ chuyên biệt, phản hồi ổn định.
- An toàn: xác thực tập trung, phân quyền theo vai trò.
- Rõ ràng: lỗi nghiệp vụ được trả về nhất quán, dễ hiểu.
- Linh hoạt: core payment flow đã có sẵn (session + webhook + đối soát), còn mở rộng thêm khuyến mãi, loyalty và refund provider.
- Dễ tích hợp: API được tổ chức theo nhóm nghiệp vụ rõ ràng.

## Tình Trạng Dự Án

- Đây là backend microservices cho hệ thống CinemaStar.
- Frontend không nằm trong repository này.
- Trạng thái hiện tại: core lộ trình gần hoàn tất, phù hợp cho môi trường dev/test/UAT.
- Phần còn mở rộng: tách `product-service` riêng, tích hợp refund với cổng thanh toán thực tế, và các module loyalty/khuyến mãi nâng cao.
- Thời điểm cập nhật README: 25/05/2026.

## Dùng Thử Nhanh (QA/Tester)

### Cách 1: Chạy toàn bộ bằng Docker

```bash
docker compose -f compose.prod.yaml up -d
```

### Cách 2: Chế độ dev (service chạy local, gateway chạy Docker)

```bash
docker compose -f compose.prod.yaml -f compose.local.yaml up -d
```

Sau khi hệ thống chạy, API Gateway mặc định qua cổng `80`.

### Lệnh thường dùng khi test

```bash
docker compose -f compose.prod.yaml ps
```

```bash
docker compose -f compose.prod.yaml logs -f showtime-service
```

```bash
docker compose -f compose.prod.yaml down -v
```

## CI/CD Tự Động

Repo này có workflow GitHub Actions tại [`.github/workflows/ci-cd.yml`](.github/workflows/ci-cd.yml) với luồng:

1. Push lên `main`.
2. Chạy `./mvnw test`.
3. Build và push 12 Docker image lên Docker Hub (`dangbahien/<service>:<commit-sha>`).
4. Dùng `cloudflared access ssh` qua Cloudflare Access để vào VPS, cập nhật repo, pull đúng tag vừa build và chạy lại các service bằng Docker Compose.

Secrets cần cấu hình trên GitHub:

- `VPS_HOST`
- `VPS_USER`
- `VPS_SSH_KEY`
- `VPS_APP_DIR`
- `DOCKERHUB_USERNAME`
- `DOCKERHUB_TOKEN` (Docker Hub access token có quyền push, dùng ở bước build)
- `DOCKERHUB_READ_TOKEN` (token chỉ có quyền pull, dùng khi VPS đăng nhập)
- `CF_ACCESS_CLIENT_ID` và `CF_ACCESS_CLIENT_SECRET` (Cloudflare Access service token)
- `VPS_SSH_KNOWN_HOSTS` (dòng host key SSH đã xác minh của VPS)

Trên VPS, cần có sẵn:

- Docker và Docker Compose
- file env production chứa các biến như `JWT_SECRET`, `GOOGLE_CLIENT_IDS`, `GOOGLE_CLIENT_SECRET`, `GOOGLE_REDIRECT_URI`, `VIETQR_API_KEY`, `VNPAY_HASH_SECRET`, ...
- repo đã được clone tại `VPS_APP_DIR`, trên nhánh `main`, không có thay đổi chưa commit; GitHub Actions sẽ chạy `git pull --ff-only`
- các biến ứng dụng và secret production phải được giữ trong `.env` trên VPS; workflow chỉ truyền `IMAGE_REPO` và `IMAGE_TAG` cho lệnh Compose
- Cloudflare Access SSH app phải có policy `Service Auth` cho service token dùng bởi GitHub Actions
- VPS host key phải được xác minh trước và lưu vào `VPS_SSH_KNOWN_HOSTS`; không tắt `StrictHostKeyChecking`
- Docker Hub token chỉ đọc được truyền qua SSH để VPS đăng nhập trước khi pull image

## Các Nhóm API Chính

- `Identity`: đăng ký, đăng nhập, OTP, refresh token.
- `User`: thông tin hồ sơ người dùng.
- `Film`: quản lý phim và tìm kiếm phim.
- `Showtime`: quản lý suất chiếu và chính sách giá.
- `Cinema`: quản lý rạp, tọa độ, giờ mở/đóng cửa và staff mapping theo rạp.
- `Hall`: quản lý phòng chiếu và sơ đồ ghế.
- `Booking`: giữ chỗ ghế, booking và sản phẩm đi kèm.
- `Payment`: tạo session thanh toán, nhận thông báo VNPay và SePay, đối soát giao dịch.
- `Email`: gửi thông báo bất đồng bộ.

## Câu Hỏi Thường Gặp

### 1. Tôi là người dùng cuối, có cần hiểu microservices không?
Không. Bạn chỉ cần dùng ứng dụng/web tích hợp CinemaStar, hệ thống backend đã xử lý phần kỹ thuật phía sau.

### 2. Vì sao có nhiều service?
Để hệ thống ổn định hơn khi tải cao, tách rõ trách nhiệm và dễ nâng cấp từng phần mà không ảnh hưởng toàn bộ.

### 3. Nếu không nhận được OTP thì sao?
Kiểm tra email spam/rác, sau đó gửi lại OTP. Hệ thống có giới hạn số lần gửi để bảo mật.

### 4. Vì sao có lúc API trả về lỗi business dù request đúng format?
Do request có thể vi phạm rule nghiệp vụ thực tế, ví dụ xung đột lịch chiếu hoặc dữ liệu không thuộc phạm vi rạp hiện tại.

### 6. Có booking active thì có được hủy/sửa hall, cinema, showtime không?
Không. Nếu tồn tại booking active (`PENDING`, `RESERVED`, `CONFIRMED`) thì hệ thống chặn toàn bộ thao tác đổi trạng thái hoặc xóa ở `showtime`, `hall`, `cinema`.

### 5. Có thể dùng backend này cho mobile app không?
Có. Backend cung cấp API theo domain và có thể dùng cho web/mobile tùy frontend tích hợp.

## Xử Lý Sự Cố Nhanh

### 1. Gọi API qua gateway bị lỗi 404

- Kiểm tra container `envoy` đang chạy.
- Kiểm tra route path đúng prefix API.
- Kiểm tra service đích có đang chạy hay không.

### 2. Đăng nhập được nhưng API nghiệp vụ báo thiếu quyền

- Kiểm tra role tài khoản hiện tại.
- Kiểm tra header nội bộ được gateway forward đúng.
- Kiểm tra endpoint đó yêu cầu role gì.

### 3. Gửi OTP chậm hoặc không nhận được

- Kiểm tra cấu hình email service.
- Kiểm tra hàng đợi RabbitMQ.
- Kiểm tra log `email-service`.

### 4. Lỗi liên quan dữ liệu phòng chiếu/sơ đồ ghế

- Kiểm tra payload `layoutJson` đúng schema.
- Kiểm tra trạng thái phòng chiếu có đang bảo trì không.
- Kiểm tra rule trùng tên phòng trong cùng cinema.

### 5. Lỗi UTF-8/Mojibake (chuỗi hiển thị thành `MÃ£`, `Ã„`, ...)

- Nguyên nhân thường gặp: file Java bị lưu sai encoding hoặc bị chuyển mã nhiều lần.
- Chuẩn bắt buộc: lưu source dưới dạng `UTF-8` (không BOM).
- Với chuỗi tiếng Việt quan trọng cho UI/email, có thể dùng Unicode escape Java (`\uXXXX`) để tránh lỗi môi trường.
- Khi nghi ngờ file lỗi mã hóa, kiểm tra nhanh bằng cách tìm pattern bất thường như `MÃ`, `Ã„`, `Ã`.
- Sau khi sửa, luôn chạy compile để xác nhận:

```bash
mvn -pl identity-service -am -DskipTests test-compile
```

## Hỗ Trợ

Nếu bạn là người dùng nghiệp vụ (vận hành rạp/QA/UAT), hãy gửi thông tin sau khi báo lỗi:

- Thời điểm xảy ra lỗi.
- API hoặc màn hình đang thao tác.
- Request mẫu (ẩn dữ liệu nhạy cảm).
- Mã lỗi và nội dung thông báo trả về.
- Log liên quan (nếu có).

## Tài Liệu Kỹ Thuật

Nếu bạn là developer hoặc AI agent cần tài liệu kỹ thuật chi tiết hơn, xem tại:

- `TECHNICAL_AGENT_GUIDE.md`

---

## Nhật Ký Skill AI

- Quy ước: sau mỗi lần Codex chỉnh sửa code, cần nêu rõ tên skill đã dùng trong phần báo cáo.
- 11/04/2026:
  - Skills: `java-pro`, `backend-dev-guidelines`, `api-documentation`
  - Phạm vi áp dụng: `common-lib`, `hall-service`, `film-service`, `showtime-service`, `user-service`, `compose/pom`
  - Skills: `java-pro`, `backend-dev-guidelines`
  - Phạm vi áp dụng: sửa lỗi generic Criteria API (`Path<Comparable>`) tại `film-service`, đồng bộ `hall-service`, `showtime-service`
- 14/04/2026:
  - Skills: `architecture`
  - Phạm vi áp dụng: chuẩn hóa cấu hình production không dùng `env_file`, khai báo biến tập trung qua `environment` cho toàn bộ services trong `compose.prod.yaml`
- 17/04/2026:
  - Skills: `backend-dev-guidelines`
  - Phạm vi áp dụng: sửa lỗi UTF-8/mojibake và chuẩn hóa comment theo từng khối xử lý tại `identity-service/services/impl/UserServiceImpl.java`, bổ sung hướng dẫn xử lý encoding trong `README.md`
- 21/04/2026:
  - Skills: `architect-review`, `backend-dev-guidelines`, `api-documentation`
  - Phạm vi áp dụng: rà soát toàn bộ repo, đồng bộ lại lệnh chạy/build trong `README.md` và `TECHNICAL_AGENT_GUIDE.md` theo `compose.prod.yaml`/`compose.local.yaml`, cập nhật mapping cấu trúc Envoy/Compose/DB, dọn log debug `System.out.println` trong `identity-service/services/impl/UserServiceImpl.java`
  - Skills: `backend-dev-guidelines`, `api-documentation`, `architect-review`
  - Phạm vi áp dụng: bổ sung API `GET /api/users/me` tại `user-service` theo đúng cấu trúc `controller -> service -> repository`, cập nhật docs endpoint trong `TECHNICAL_AGENT_GUIDE.md`
  - Skills: `architect-review`, `backend-dev-guidelines`
  - Phạm vi áp dụng: rà soát toàn bộ phần phụ thuộc `cinema-service` (gRPC contract/config), chuẩn hóa `cinema-service/pom.xml` theo parent multi-module và thêm module `cinema-service` vào `pom.xml` gốc để sẵn sàng cho bước thêm entity
- 22/04/2026:
  - Skills: `backend-dev-guidelines`, `api-endpoint-builder`, `api-documentation`
  - Phạm vi áp dụng: bổ sung endpoint `PUT /api/cinemas/{id}/staffs` theo luồng `controller -> service -> serviceImpl`, cập nhật tài liệu API cho nhóm `Cinema`.
  - Skills: `backend-dev-guidelines`, `java-pro`, `api-documentation`
  - Phạm vi áp dụng: chuẩn hóa `cinema-service` sang MapStruct (`CinemaMapper` interface + cấu hình `mapstruct-processor`), đồng bộ fix Redis config tại `identity-service`, `user-service`, `film-service`, `showtime-service` (generic pool type + thay `GenericJackson2JsonRedisSerializer` bằng `GenericJacksonJsonRedisSerializer`).
- 08/05/2026:
  - Skills: `backend-dev-guidelines`, `api-documentation`
  - Phạm vi áp dụng: triển khai MVP `Product` trong `booking-service` (entity/repository/service/controller + MapStruct mapper), thêm gRPC `GetCinemaByUserId` để scope cinema theo account cho luồng operator, bổ sung API customer theo `cinemaId`, cập nhật tài liệu kỹ thuật vào `TECHNICAL_AGENT_GUIDE.md` theo hướng dùng file md chung.
  - Skills: `backend-dev-guidelines`, `api-documentation`
  - Phạm vi áp dụng: mở rộng booking core với `Booking`, `BookingSeatItem`, `BookingProductItem`, chuẩn hóa create booking theo **1 request payload** duy nhất cho frontend, bổ sung khóa ghế Redis TTL 5 phút trong lúc chờ thanh toán, thêm API booking cần thiết (`create/get/me/operator/status/cancel`) và cập nhật decision log chi tiết trong `TECHNICAL_AGENT_GUIDE.md`.
  - Skills: `backend-dev-guidelines`, `api-documentation`
  - Phạm vi áp dụng: bổ sung gRPC internal cho `booking-service` (`CheckShowtimeBooked`) để service khác (đặc biệt `showtime-service`) gọi kiểm tra trạng thái đã có booking, đồng thời cập nhật wiring vận hành (`compose.prod.yaml`, `envoy.prod.yaml`, `envoy.local.yaml`) để `booking-service` có thể được route/gọi đầy đủ trong môi trường Docker/local gateway.
  - Skills: `java-pro`, `backend-dev-guidelines`
  - Phạm vi áp dụng: kiểm tra lại end-to-end luồng gRPC `showtime-service -> booking-service` (proto/server/client/config), xác nhận compile thành công đa module bằng Maven Wrapper (`common-lib`, `showtime-service`, `booking-service`) và đồng bộ lại decision note trong `TECHNICAL_AGENT_GUIDE.md` để phản ánh đúng trạng thái hiện tại.

---

## Phụ Lục Thuật Ngữ

- OTP: Mã xác thực dùng một lần.
- API Gateway: lớp cổng vào, định tuyến và kiểm tra truy cập trước khi vào service đích.
- gRPC: giao thức gọi nội bộ giữa các service.
- Microservices: kiến trúc tách hệ thống thành nhiều dịch vụ nhỏ theo domain.
- UAT: kiểm thử chấp nhận người dùng trước khi triển khai thực tế.


## Thanh toán SePay qua VietQR

Checkout tạo phiên qua `POST /api/payments/sessions`. Đặt `PAYMENT_METHOD=SEPAY` hoặc `PAYMENT_METHOD=VNPAY` cho payment-service rồi khởi động lại service để chọn cổng duy nhất cho phiên mới. Mặc định là `SEPAY`. Frontend dùng cổng backend đã chọn. Nếu client gửi `paymentMethod`, mã phải khớp cấu hình backend. Giao dịch đã tạo dùng phương thức đã lưu để nhận kết quả, đối soát và hoàn tiền.

1. Cấu hình biến môi trường của `payment-service`: `SEPAY_BANK` là tên ngắn ngân hàng dùng để tạo VietQR, `SEPAY_ACCOUNT` là số tài khoản nhận (giữ nguyên số 0 ở đầu), và `SEPAY_WEBHOOK_API_KEY` là khóa webhook. Compose production đọc các biến này từ môi trường triển khai. Cả ba biến cần có giá trị để tạo VietQR.
2. Trong SePay, bật nhận diện mã thanh toán. Tạo cấu trúc tiền tố `CS`, hậu tố đúng 24 ký tự, loại **Số và chữ**. VietQR dùng mã này làm nội dung chuyển khoản.
3. Tạo webhook cho sự kiện **Có tiền vào** của tài khoản nhận. Dùng URL `https://<api-domain>/api/payments/webhooks`, nội dung JSON và xác thực **API Key**. Chọn khóa trùng với `SEPAY_WEBHOOK_API_KEY` và bật gửi lại khi máy chủ trả lỗi. Envoy chuyển đúng phương thức POST đến payment-service, nơi kiểm tra header `Authorization: Apikey <key>`.
4. Kiểm tra bằng một đơn SePay đang giữ ghế. Mô phỏng giao dịch đến đúng tài khoản, nhập mã `CS…` và đúng số tiền. Webhook trả HTTP 201 và màn kết quả tự cập nhật sau khi booking-service xác nhận vé. Gửi lại cùng giao dịch để kiểm tra xác nhận chỉ xảy ra một lần.

### Đối soát và hoàn tiền

- Đặt `SEPAY_API_TOKEN` và `SEPAY_BANK_ACCOUNT_ID` (UUID tài khoản trong API v2) để đối soát các phiên chưa thu tiền trong vòng 24 giờ kể từ lúc tạo phiên. Đặt `SEPAY_SANDBOX=true` khi dùng token Test mode. Hệ thống chỉ tự xử lý khi tìm được đúng một khoản tiền vào khớp tài khoản, mã đơn và số tiền. Các trường hợp có giao dịch nhưng không khớp hoặc có nhiều khoản khớp được ghi log để đối soát.
- Bật `SEPAY_REFUNDS_ENABLED=true` khi tài khoản VietinBank doanh nghiệp đã được SePay mở quyền hoàn tiền. Khoản đến muộn, từ phiên đã bị thay thế hoặc thu trên một phiên khác sau khi đơn đã được thanh toán sẽ được đưa vào hàng đợi hoàn. Khi cấu hình hoàn tiền tự động tắt, các khoản này chờ xử lý thủ công.
- Khách gửi yêu cầu qua `POST /api/payments/sessions/{bookingId}/refund`. Admin duyệt hoàn qua `POST /api/payments/sessions/{bookingId}/refund/complete`. HTTP 202 xác nhận yêu cầu đã được nhận. Chỉ trạng thái `succeeded` từ SePay mới cập nhật phiên sang `REFUNDED`. Tra mã hoàn tiền trong bảng hàng đợi chung `payment_refund_outbox` để xử lý các lệnh cần đối soát thủ công.
- Hai cổng dùng chung bảng đối soát `payment_reconciliation` và bảng chờ hoàn tiền `payment_refund_outbox`. Phiên bản mới đổi tên bảng VNPay cũ tại chỗ để giữ dữ liệu. Khi khởi động, phiên bản mới sao chép các lệnh từ `sepay_refund_outbox` nếu bảng đó tồn tại. Dừng phiên bản payment-service cũ trước khi nâng cấp vì worker mới sử dụng tên bảng chung.
- Múi giờ của payment-service và booking-service cần là giờ Việt Nam, như cấu hình Compose production.

- [Cấu trúc mã thanh toán SePay](https://developer.sepay.vn/vi/sepay-webhooks/cau-hinh-ma-thanh-toan)
- [Cấu hình webhook SePay](https://developer.sepay.vn/vi/sepay-webhooks/tao-webhook)
- [Đối soát giao dịch SePay](https://developer.sepay.vn/en/sepay-webhooks/doi-soat-giao-dich)
- [API hoàn tiền SePay](https://developer.sepay.vn/vi/sepay-api/v2/hoan-tien/hoan-tien-giao-dich)
