# Bật Elasticsearch cho CinemaStar trên VPS

Image `dangbahien/film-service:2026-12-06-v1.0-snapshot-search.1` dành cho Linux amd64. Chạy các khối theo thứ tự trong cùng phiên Bash đã SSH vào VPS. Các lệnh giả định project đang chạy trong `/cinestar` và container hiện tại tên `cinestar-film-service-1`.

## 1. Kiểm tra VPS và pull image

```bash
cd /cinestar
uname -m
free -h
df -h /var/lib/docker
docker ps --filter name=cinestar-film-service-1 --filter name=cinestar-kafka-1
docker pull dangbahien/film-service:2026-12-06-v1.0-snapshot-search.1
```

`uname -m` cần hiện `x86_64`. Elasticsearch có giới hạn 1 GiB RAM với heap 512 MiB. Xem cột `available` trong `free -h` để giữ đủ RAM cho node mới và các container đang chạy. Nếu registry yêu cầu đăng nhập, chạy `docker login` trên VPS rồi pull lại.

## 2. Khởi động Elasticsearch

Khối này tạo Elasticsearch với volume riêng và xác thực API key. Giao tiếp HTTP nằm trong một mạng Docker nội bộ dành cho `film-service` và Elasticsearch.

```bash
printf 'vm.max_map_count=1048576\n' > /etc/sysctl.d/99-cinestar-elasticsearch.conf
sysctl -p /etc/sysctl.d/99-cinestar-elasticsearch.conf

docker network inspect cinestar-film-search >/dev/null 2>&1 || \
  docker network create --internal cinestar-film-search
docker volume create cinestar-elasticsearch-data

if [ ! -s .elasticsearch-password ]; then
  (umask 027; openssl rand -hex 32 > .elasticsearch-password)
fi
chown root:root .elasticsearch-password
chmod 640 .elasticsearch-password

docker pull docker.elastic.co/elasticsearch/elasticsearch:8.19.26
docker run -d --name cinestar-elasticsearch --restart unless-stopped \
  --network cinestar-film-search --network-alias elasticsearch \
  --memory 1g --ulimit nofile=65535:65535 \
  --mount type=volume,source=cinestar-elasticsearch-data,target=/usr/share/elasticsearch/data \
  --mount "type=bind,source=$PWD/.elasticsearch-password,target=/run/secrets/elastic_password,readonly" \
  -e ELASTIC_PASSWORD_FILE=/run/secrets/elastic_password \
  -e 'ES_JAVA_OPTS=-Xms512m -Xmx512m' \
  -e discovery.type=single-node \
  -e xpack.security.enabled=true \
  -e xpack.security.autoconfiguration.enabled=false \
  -e xpack.security.http.ssl.enabled=false \
  -e xpack.security.transport.ssl.enabled=false \
  -e xpack.ml.enabled=false \
  docker.elastic.co/elasticsearch/elasticsearch:8.19.26

docker exec cinestar-elasticsearch curl -fsS --retry 20 --retry-connrefused --retry-delay 2 \
  -u "elastic:$(cat .elasticsearch-password)" \
  'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=3s&pretty'
```

Chờ phản hồi có `status` là `yellow` hoặc `green`. Nếu container dừng, xem `docker logs --tail 80 cinestar-elasticsearch`. Nếu container đã tồn tại từ lần chạy trước, dùng `docker start cinestar-elasticsearch` rồi kiểm tra health.

## 3. Tạo API key và cấu hình cập nhật riêng film-service

```bash
set -o pipefail
if [ ! -s .film-search.env ]; then
  ES_API_KEY=$(docker exec cinestar-elasticsearch curl -fsS \
    -u "elastic:$(cat .elasticsearch-password)" \
    -H 'Content-Type: application/json' \
    --data '{"name":"cinestar-film-service","role_descriptors":{"film_search":{"cluster":[],"indices":[{"names":["cinestar-films-*"],"privileges":["manage","read","write"]}]}}}' \
    http://127.0.0.1:9200/_security/api_key | \
    python3 -c 'import json,sys; print(json.load(sys.stdin)["encoded"])') && \
  (umask 077; printf '%s\n' \
    "FILM_SEARCH_API_KEY=$ES_API_KEY" \
    "FILM_SEARCH_CURSOR_KEY=$(openssl rand -base64 32)" \
    'FILM_SEARCH_READ_ENABLED=false' > .film-search.env)
  unset ES_API_KEY
fi
test -s .film-search.env && chmod 600 .film-search.env
```

Khối sau lấy danh sách file Compose từ container đang chạy, để giữ các override hiện tại của VPS. Kiểm tra dòng `config --images` có đúng tag mới trước khi chạy `up`.

```bash
cat > compose.film-search.yaml <<'YAML'
services:
  film-service:
    image: dangbahien/film-service:2026-12-06-v1.0-snapshot-search.1
    environment:
      FILM_SEARCH_ENABLED: "true"
      FILM_SEARCH_READ_ENABLED: ${FILM_SEARCH_READ_ENABLED:?Missing film search read setting}
      FILM_SEARCH_URL: http://elasticsearch:9200
      FILM_SEARCH_API_KEY: ${FILM_SEARCH_API_KEY:?Missing Elasticsearch API key}
      FILM_SEARCH_CURSOR_KEY: ${FILM_SEARCH_CURSOR_KEY:?Missing film search cursor key}
      FILM_SEARCH_KAFKA_BOOTSTRAP_SERVERS: kafka:29092
    networks:
      default: {}
      film_search: {}
networks:
  film_search:
    name: cinestar-film-search
    external: true
YAML

film_container=cinestar-film-service-1
project=$(docker inspect -f '{{ index .Config.Labels "com.docker.compose.project" }}' "$film_container")
base_files=$(docker inspect -f '{{ index .Config.Labels "com.docker.compose.project.config_files" }}' "$film_container")
printf 'Project=%s\nCompose=%s\n' "$project" "$base_files"
IFS=, read -r -a base_files <<< "$base_files"
compose_args=(-p "$project" --env-file .env)
if [ -f .postgres-restore.env ]; then compose_args+=(--env-file .postgres-restore.env); fi
compose_args+=(--env-file .film-search.env)
for file in "${base_files[@]}"; do
  if [[ "$file" != */compose.film-search.yaml ]]; then compose_args+=(-f "$file"); fi
done
compose_args+=(-f compose.film-search.yaml)
cs() { docker compose "${compose_args[@]}" "$@"; }

cs config --images film-service
```

## 4. Nạp index trước, sau đó bật đọc Elasticsearch

```bash
cs up -d --no-deps --pull never film-service
cs logs --tail 60 -f film-service
```

Khi log hiện `Film search alias ready`, nhấn `Ctrl+C` để thoát xem log. Đối chiếu số phim chưa xóa trong index trước khi bật đọc.

```bash
docker exec cinestar-elasticsearch curl -fsS -u "elastic:$(cat .elasticsearch-password)" \
  -H 'Content-Type: application/json' \
  --data '{"query":{"term":{"deleted":false}}}' \
  'http://127.0.0.1:9200/cinestar-films-read/_count?pretty'

sed -i 's/^FILM_SEARCH_READ_ENABLED=false$/FILM_SEARCH_READ_ENABLED=true/' .film-search.env
cs up -d --no-deps --pull never film-service
cs ps film-service
cs logs --tail 60 film-service
```

Thử tìm `ma xo` trên trang Phim. Nếu cần chuyển đường đọc về PostgreSQL, chạy hai lệnh sau trong cùng phiên Bash. Worker vẫn tiếp tục đồng bộ.

```bash
sed -i 's/^FILM_SEARCH_READ_ENABLED=true$/FILM_SEARCH_READ_ENABLED=false/' .film-search.env
cs up -d --no-deps --pull never film-service
```

[Tài liệu Elasticsearch 8.19 về chạy Docker](https://www.elastic.co/guide/en/elasticsearch/reference/8.19/docker.html)
