# Tìm kiếm danh mục phim bằng Elasticsearch

Ngày 2026-12-06 · Thiết kế đề xuất cho CinemaStar

## Quyết định

`film-service` dùng Elasticsearch cho tìm kiếm danh mục. Một document cho mỗi phim chứa các trường để lọc, sắp xếp và dựng thẻ phim. Request thông thường lấy danh sách từ index, bỏ lượt truy vấn `film_db` để tải lại từng kết quả. PostgreSQL là nguồn dữ liệu gốc cho ghi, chi tiết phim và các truy vấn quản trị còn dùng Criteria API.

Giữ nguyên hai endpoint `QUERY /api/films/search` và `QUERY /api/films/customer/search`, cấu trúc request và response, cũng như ràng buộc quyền hiện tại. Trong mã hiện tại, `FilmController` gọi `FilmServiceImpl`, nơi chuẩn bị bộ lọc trước khi `FilmRepositoryImpl` truy vấn PostgreSQL. FE gửi `TITLE LIKE` và thường sắp theo `TIME_CREATED ASC`. Màn bán vé sử dụng thêm phạm vi rạp và suất chiếu.

```mermaid
flowchart LR
    FE[Frontend] --> E[Envoy]
    E --> F[film-service]
    F -->|Tìm danh mục| ES[(Elasticsearch)]
    F -->|Xác định rạp và phim có suất khi cần| G[Cinema và Showtime gRPC]
    F -->|Ghi, chi tiết và fallback có giới hạn| PG[(PostgreSQL)]
    PG -->|Outbox| K[Kafka]
    K --> W[Worker lập chỉ mục]
    W --> ES
```

## Hợp đồng đọc

| Hạng mục | Hành vi |
| --- | --- |
| Document | `_id` là UUID phim. Lưu tiêu đề gốc, tiêu đề chuẩn hóa, poster, đạo diễn, thể loại, diễn viên, ngày phát hành, trạng thái, thời lượng, nhãn độ tuổi và các trường còn lại cần cho `FilmResponse`. Mapping tách trường dùng để lọc và sắp xếp khỏi văn bản hiển thị. |
| Tìm theo tên | Dùng cùng quy tắc chuẩn hóa không phân biệt dấu và hoa thường của backend. Giai đoạn đầu giữ hành vi khớp chuỗi con của `TITLE LIKE` cho tìm theo tên thông thường. Kiểm tra `ma xo` và `ma x` với `MA XÓ`, dấu cách, dấu câu và chuỗi nằm giữa một từ. Chỉ đưa request sang index khi bộ lọc và thứ tự đã có kết quả tương đương. |
| Sắp xếp và phân trang | Giữ các thứ tự phổ biến `TIME_CREATED ASC` và mặc định `RELEASE_DATE DESC`, thêm `ID ASC` để kết quả ổn định khi trùng giá trị. Đọc `size + 1` để tính `hasNext`. Cursor có phiên bản, được ký và gắn với truy vấn, người dùng và phạm vi khi có. Cursor Elasticsearch lưu giá trị sort và PIT. Hỗ trợ `prevCursor` bằng tìm ngược thứ tự trên cùng PIT rồi đảo lại kết quả. Giữ cursor cũ trên đường PostgreSQL. |
| Rạp và suất chiếu | `film-service` xác định phạm vi theo quyền, ngày và rạp qua luồng Cinema/Showtime hiện có. Thêm tập `filmId` đủ điều kiện vào bộ lọc Elasticsearch. Tập rỗng trả danh sách rỗng. Khi dịch vụ xác định phạm vi lỗi, trả lỗi theo chính sách hiện có. Xác nhận suất và ghế tại dịch vụ sở hữu dữ liệu khi đặt vé. |
| Điểm đánh giá | Giữ gọi Review gRPC theo trang như hiện nay để khớp dữ liệu hiển thị. Đo riêng tải của Review và Showtime. Có thể lập chỉ mục điểm tổng hợp sau khi có luồng đồng bộ riêng cho đánh giá. |
| Fallback | Truy vấn nâng cao hoặc chưa tương đương đi qua PostgreSQL. Khi index thiếu, bị trễ quá ngưỡng hoặc truy vấn hết thời gian, đường PostgreSQL phục vụ trang đầu trong giới hạn tải đã cấu hình, dùng đủ bộ lọc và phạm vi gốc. Kết quả Elasticsearch rỗng hợp lệ kết thúc tại đó. Khi PIT hết hạn hoặc không thể tiếp tục, FE tải lại trang đầu và nhận cursor mới. |

`TITLE LIKE` cần trường khớp chuỗi con trên giá trị đã chuẩn hóa. Kiểm tra chi phí của wildcard với dữ liệu thực trước khi bật. Có thể thêm [`search_as_you_type`](https://www.elastic.co/docs/reference/elasticsearch/mapping-reference/search-as-you-type) cho gợi ý về sau. Quy trình PIT và `search_after` theo [tài liệu phân trang Elasticsearch](https://www.elastic.co/docs/reference/elasticsearch/rest-apis/paginate-search-results).

## Đồng bộ dữ liệu

1. Bổ sung bảng outbox trong `film_db`. Transaction tạo, sửa hoặc xóa mềm phim ghi thay đổi và sự kiện lập chỉ mục cùng lúc. Đổi tên hoặc xóa thể loại và diễn viên cũng tạo sự kiện cho các phim liên quan, kể cả khi `timeUpdated` của phim giữ nguyên.
2. Relay gửi sự kiện lên topic Kafka được khai báo trước, dùng `filmId` làm partition key. Worker dựng projection từ dữ liệu đã commit. Gắn revision tăng dần theo phim vào cùng snapshot của projection, gồm cả thay đổi thể loại và diễn viên. Xử lý lại sự kiện phải an toàn khi relay hoặc consumer khởi động lại.
3. Worker gửi bulk và kiểm tra từng item trước khi commit offset. Lỗi tạm thời được retry có backoff. Lỗi mapping cần được lưu cùng `filmId`, revision và lý do để sửa rồi phát lại. Index chỉ nhận revision mới hơn. Giữ document đánh dấu xóa và lọc nó khỏi kết quả để sự kiện cũ đến muộn không làm phim xuất hiện lại.
4. Tạo index versioned, bật thu nhận thay đổi trước khi backfill, rồi đọc PostgreSQL theo lô. Áp dụng cùng quy tắc revision cho backfill và cập nhật trực tuyến. Đợi index bắt kịp và đối chiếu phim còn hoạt động, phim đã xóa cùng các truy vấn mẫu trước khi chuyển alias đọc. Áp dụng cùng quy trình khi thay mapping hoặc dựng lại index.

## Kiểm chứng và chuyển lưu lượng

- Đo baseline trên luồng hiện tại cho tìm theo tên, lọc trạng thái, đổi bộ lọc nhanh và phân trang. Ghi p95, số truy vấn `film_db` cho mỗi request tìm kiếm và tỷ lệ lỗi. Chạy cùng bộ dữ liệu và mức đồng thời khi kiểm tra Elasticsearch. Tách số liệu trước và sau cache Envoy để thấy phần tải PostgreSQL thực sự giảm.
- Đối chiếu trên bản sao dữ liệu phim. Bao gồm tìm có dấu và không dấu, phim mới, đổi poster, xóa mềm, cập nhật thể loại và diễn viên, rạp chưa có suất, ngày không có suất, nhân viên ngoài phạm vi, cursor tới/lùi và sự kiện đến trễ. Kiểm tra lỗi index, backlog và giới hạn fallback.
- Bật qua cấu hình theo môi trường sau khi xác nhận hành vi. Đo độ trễ cập nhật index, p95 và tài nguyên hệ thống khi chạy đồng thời với các container hiện tại. VPS có khoảng 5,8 GiB RAM theo ảnh đo trước đó. Kiểm tra tải trên môi trường thử nghiệm trước khi quyết định đặt Elasticsearch chung VPS hay dùng node riêng. Chỉ `film-service` và worker cần kết nối nội bộ đến Elasticsearch.
- Nếu có lỗi khi chuyển lưu lượng, đưa tìm kiếm về PostgreSQL bằng cấu hình và giữ worker đồng bộ để có thể bật lại. Với thay đổi mapping, giữ index cũ cho đến khi index mới ổn định.

## Các phương án đã cân nhắc

| Phương án | Đánh đổi |
| --- | --- |
| Tiếp tục dùng PostgreSQL với `pg_trgm` | Vận hành đơn giản và dữ liệu hiển thị ngay sau commit. Tải tìm kiếm vẫn nằm trên `film_db`. |
| Elasticsearch tìm ID rồi PostgreSQL tải từng trang | Tách xử lý khớp văn bản nhưng giữ lượt đọc PostgreSQL trên mỗi trang. |
| Elasticsearch trả projection phim | Giảm lượt đọc `film_db` trên đường tìm kiếm phổ biến. Đổi lại cần đồng bộ dữ liệu, backfill, giám sát độ trễ và tài nguyên cho index. |
