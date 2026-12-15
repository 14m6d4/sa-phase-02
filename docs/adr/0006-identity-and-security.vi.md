# Identity token RS256, refresh family có trạng thái và rate limiting nhiều tầng

[English](0006-identity-and-security.md) | Tiếng Việt

Phase 1 (`phase-01-baseline`) có chín lỗi bảo mật: S1 đến S7 từ đợt audit
([`phase-1-findings.md`](../phase-1-findings.md)), S8 và S9 từ đợt kiểm chứng
([`phase-1-verification.md`](../phase-1-verification.md)).

| ID | Lỗi ở phase 1 |
| --- | --- |
| S1 | Một HS256 secret bị commit cho phép bất kỳ ai giả mạo token `ADMIN` |
| S2 | Refresh token là JWT stateless 7 ngày, không có kho lưu và không phát hiện tái sử dụng; logout không làm gì cả |
| S3 | Login và registration không có rate limit, trong khi BCrypt làm monolith cạn tài nguyên |
| S4 | `size` của trang không có giới hạn |
| S5 | Container chạy bằng root với credential hard-code |
| S6 | Lỗi làm lộ id nội bộ; quy tắc mật khẩu là 6 ký tự |
| S7 | Token không có `tokenType` vẫn được chấp nhận |
| S8 | `GET /api/v1/admin/events` che một `500` sau một `401` của `/error` |
| S9 | `/tickets/my` làm lộ một exception của Hibernate |

Phase 2 chuyển authentication vào identity (ADR 0002) và quyết định những điều sau (#31, #32, #33, #34, #38, #51, #73,
#108).

**Access token RS256, được xác minh cục bộ (#31, #73).** identity ký access token 5 phút bằng một khóa RSA 2048-bit và chỉ
publish public key, tại `GET /.well-known/jwks.json`. Các claim là:

- `iss`: `http://identity:8080`
- `sub`: Customer id
- `role`: `CUSTOMER` hoặc `ADMIN`
- `tokenType`: `"ACCESS"`
- `sid`: UUID của refresh family

sales và waiting-room xác minh token bằng `AccessTokenSecurity` từ `common-security`. Class này:

- cache JWKS trong bộ nhớ
- trả `401` cho `iss` sai hoặc `tokenType` thiếu hay sai (S7)
- map `role` thành `ROLE_<role>`; `/api/v1/admin/**` cần `ROLE_ADMIN`
- cho các dispatch nội bộ `DispatcherType.ERROR` đi qua, nên một `400` hay `500` trên một request đã xác thực không bị che
  thành `401` (S8)
- giới hạn việc fetch lại cho một `kid` không xác định ở hai lần mỗi 30 s; vượt giới hạn thì danh sách khóa rỗng, nên câu
  trả lời là `401`, không bao giờ là `500`

**Admission token dùng cùng pattern (#38, #108).** waiting-room ký và sales xác minh token RS256 2 phút với
`tokenType: "ADMISSION"`. `AdmissionToken`, một class không phụ thuộc Spring trong `common-security`, là nơi duy nhất biết
các claim của chúng. Nó và `AccessTokenSecurity` giới hạn việc fetch lại JWKS qua một helper chung, `Jwks`.

**Một signing key ring dùng chung cho scale-out và rotation (#51).** `SigningKeys` nạp khóa mà không có giá trị mặc định nào
được commit, theo thứ tự:

1. `IDENTITY_SIGNING_JWKS` inline, cần `IDENTITY_SIGNING_ACTIVE_KEY_ID` khi nó chứa nhiều private key.
2. File dùng chung `IDENTITY_SIGNING_KEY_FILE` (Compose volume `identity-keys`, tại `/var/lib/identity/keys/jwks.json`).
   Trên mount read-only nó được đọc nguyên trạng. Nếu không, instance đầu tiên trong một lần khởi động nguội ghi nó một
   lần.
3. Một khóa 2048-bit tạm thời, cho test.

- **Ghi đúng một lần:** một `ReentrantLock` trong JVM và `FileChannel.lock()`, một temp file POSIX `0600`, `force(true)`,
  rồi một `Files.createLink` nguyên tử không bao giờ ghi đè.
- **Rotation:** identity chỉ publish public key, khóa đang active trước, rồi đến các khóa trước đó. Nó xác minh token được
  ký bởi bất kỳ khóa nào trong ring (kể cả khi bỏ qua thời hạn), nên một lần rotation sang `[newPrivate, previousPublic]`
  không từ chối các token 5 phút còn hiệu lực.
- **waiting-room** giữ khóa của nó theo cùng cách, với một hard link `0600` trên volume `waiting-room-keys`.

**Refresh token family có trạng thái với phát hiện tái sử dụng (#32).** Phần này đóng S2.

- **Token:** 32 byte từ `SecureRandom`, opaque và Base64URL. Chỉ SHA-256 hex digest của nó được lưu, trong
  `identity.refresh_families` và `identity.refresh_tokens`.
- **Thời gian sống:** một family sống tối đa 30 ngày (`identity.refresh-family-max-ttl=30d`); một token hết hạn tại
  `LEAST(now() + 7d, family.expires_at)`. Mọi kiểm tra hết hạn dùng `now()` của PostgreSQL.
- **`POST /api/v1/auth/refresh`** lock `FOR UPDATE OF f, t` với `SET LOCAL lock_timeout = '200ms'` và đọc role hiện tại của
  Customer từ PostgreSQL. Replay một token đã dùng sẽ thu hồi toàn bộ family, rồi trả `401`.
- **`POST /api/v1/auth/logout`** thu hồi family được chỉ định bởi refresh token, bởi `sid` của access token, hoặc cả hai.
  Nó chấp nhận access token đã hết hạn, nên logout hoạt động sau khi hết hạn.
- **`GET /api/v1/auth/me`** cần một family đang active.
- **Login** giữ BCrypt cost 10 và chạy một dummy hash cùng cost khi email không tồn tại, để thời gian của nó không tiết lộ
  email nào tồn tại.

**Rate limiting ở hai tầng (#32, #33, #38).** Tầng thứ nhất nằm trong identity, nơi login kiểm tra `RedisLoginRateLimiter`
trước BCrypt:

- Một Lua script nguyên tử giữ một sliding window trong một sorted set, tính giờ bằng `TIME` của Redis, theo tài khoản
  (`identity:login-failures:account:<normalizedEmail>`) và theo IP client (`identity:login-failures:ip:<clientIp>`).
- Khi một trong hai key có 10 lần thất bại trong 1 phút, mọi lần thử, kể cả với credential hợp lệ, nhận `429` với
  `Retry-After` cho đến khi window trượt qua. Login thành công không tiêu hao ngân sách.
- Khi Redis ngừng, login fail closed (`503`, `Retry-After: 1`). Connect timeout và command timeout của Redis là 500 ms.
- `management.health.redis.enabled=false` giữ cho JWKS, register, refresh, logout và `/me` vẫn chạy trong lúc đó.

Tầng thứ hai là gateway, áp dụng `limit_req` theo IP (`429`):

| Route | Rate | Burst |
| --- | --- | --- |
| `POST /api/v1/auth/register` | `10r/m` | `burst=5 nodelay` |
| `POST /api/v1/events/<id>/waiting-room` | `1r/s` | `burst=5 nodelay` |

Gateway cũng ghi đè `X-Forwarded-For` bằng `$remote_addr` (identity đặt `server.forward-headers-strategy=native`) và xóa
`X-Customer-Id`.

**Gia cố container, input và lỗi (#73):**

- **Image (S5):** chạy bằng `USER app` không phải root (`uid 10001`), là chủ sở hữu của các thư mục khóa `0700`.
- **Credential (S5):** mật khẩu database đến từ biến môi trường trong mọi `application.properties`, `docker-compose.yml` và
  `deploy/postgres/init.sql`.
- **Mật khẩu (S6):** `PasswordPolicy` yêu cầu từ 12 ký tự đến 72 byte UTF-8, với ít nhất hai loại ký tự.
- **Độ dài trường (A3):** một migration và `Accounts` giới hạn `email` ở 254 và `full_name` ở 255 ký tự.
- **Xung đột khi đăng ký (S6, A3):** `409` với detail chung chung `"registration could not be completed"`.
- **Phân trang (S4):** các endpoint phân trang chấp nhận `1 <= size <= 100`.
- **Lỗi (S6):** body `ProblemDetail` theo RFC 9457 không có id nội bộ hay stack trace.

**Vị trí trong code:**

- Token adapter của identity:
  [`identity/.../adapter/token/`](../../identity/src/main/java/com/example/ticket/identity/adapter/token/)
- Các verifier dùng chung: [`common-security`](../../common-security/src/main/java/com/example/ticket/security/)
- Bộ giới hạn login:
  [`RedisLoginRateLimiter.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/ratelimit/RedisLoginRateLimiter.java)
- Các giới hạn ở biên: [`gateway/nginx.conf`](../../gateway/nginx.conf)
- Image: [`Dockerfile`](../../Dockerfile)

## Các phương án đã cân nhắc

- **Giữ HS256 với secret trong biến môi trường**: bị loại. Mọi service xác minh (sales,
  waiting-room) sẽ giữ signing secret và có thể tạo token `ADMIN` nếu bị xâm nhập. RS256 giữ signing
  key trong identity.
- **Online token introspection** (sales gọi identity trên mọi request): bị loại. Nó đặt identity lên
  đường đi của hot sale và phá vỡ BCrypt bulkhead (ADR 0002).
- **Một Redis denylist các access token được mọi service kiểm tra**: bị loại. Nó thêm một lời gọi Redis vào mọi thao tác ghi
  của sales và gắn Seat claim với Redis. Thời gian sống token 5 phút, cộng với việc thu hồi family ngay lập tức trên
  `/auth/refresh` và `/auth/me`, giới hạn mức độ cũ của một token mà không đụng tới write path.
- **Refresh token JWT stateless với blocklist in-memory**: bị loại. Mất khi khởi động lại, khác nhau trên mỗi
  identity instance, và không thể phát hiện đáng tin cậy việc tái sử dụng một token đã được rotate.
- **Cho login đi qua khi Redis ngừng** (fail open): bị loại. Kẻ tấn công có thể vượt qua S3 bằng cách làm suy giảm
  Redis. Fail closed chỉ ở login vẫn bảo vệ tài khoản và giữ các session hiện có hoạt động.
- **Chỉ rate limit login trong Nginx** (theo IP): bị loại. Nó không thể giới hạn theo tài khoản trên nhiều IP, và nó
  không thể chỉ đếm các lần thử thất bại (`401`) mà không chặn luôn các lần login hợp lệ (`200`).
- **`202` hoặc `200` khi đăng ký trùng**, để che hoàn toàn việc một email có tồn tại hay không: bị loại cho
  phase 2. #73 (A3) và [`openapi.yaml`](../api/openapi.yaml) yêu cầu `409` khi trùng, kể cả khi chỉ khác
  nhau ở chữ hoa/thường, và `201` kèm token khi thành công. Một body `409` chung chung không lặp lại email, cộng với
  giới hạn `10r/m` của gateway, dung hòa S6 và A3 trong hợp đồng đó.

## Hệ quả

- **Một session đã bị thu hồi vẫn hoạt động tới 5 phút.** Một Customer đã logout, hoặc một Admin bị hạ quyền, vẫn có thể
  truy cập sales và waiting-room cho đến khi access token hiện tại hết hạn (phase 1: 30 phút). `/api/v1/auth/me`
  và `/api/v1/auth/refresh` của identity từ chối family đã bị thu hồi ngay lập tức.
- **Giới hạn fetch lại có cái giá trong lúc rotation.** Hai lần fetch lại mỗi 30 s ngăn các giá trị `kid` giả mạo
  khuếch đại tải lên identity. Với một lần rotation có kế hoạch, operator publish `[oldActive, nextPublic]` trước khi
  kích hoạt khóa mới, để các service không tiêu hết ngân sách fetch lại dưới lưu lượng giả mạo.
- **Redis chỉ ảnh hưởng đến login và Gated Event.** Khi Redis ngừng, các lần login mới và lời gọi Waiting Room nhận
  `503`; xác minh JWKS, refresh, logout, `browse` và các thao tác ghi của sales không bị gate vẫn chạy.
- **Nâng cấp volume cũ.** Một Compose stack có volume `identity-keys` hoặc `waiting-room-keys` được tạo bằng
  root phải được tạo lại (`docker compose down -v`), để `uid 10001` sở hữu các file khóa.
- **Phạm vi nằm ngoài ADR này.** S9 được loại bỏ tận gốc bằng cách bỏ JPA/Hibernate (ADR 0001).
  `GET /api/v1/orders/my` và `GET /api/v1/tickets/my` đã được xây dựng trong #124 với `size` có giới hạn.
  `GET /api/v1/admin/orders` của baseline không thuộc API của phase 2 ([`openapi.yaml`](../api/openapi.yaml)).

## Kết quả

- **S1, S2, S3 và S7** có các probe black-box trong
  [`loadtest/security_attacks.py`](../../loadtest/security_attacks.py), được chạy bởi
  [`deploy/security-tests.sh`](../../deploy/security-tests.sh). Các số liệu trước và sau nằm trong
  [`security-attack-results.md`](../security-attack-results.md). Job `security` của CI
  ([`ci.yml`](../../.github/workflows/ci.yml)) chạy script đó với `SKIP_BASELINE=1` trên các lần push lên `main` và trên
  `workflow_dispatch`.
- **S4, S5, S6, S8 và A3** có các kiểm tra được đưa vào trong PR #77 (`1ebff69`) và chạy trên mọi PR trong `preflight` và
  `verify` ([`security-qa-analysis.md`](../security-qa-analysis.md)).

**`login` trên homelab** (phiên cuối #43, ADR 0005; đo tại `5384cd7`): không có Ceiling ở run nào. Bậc
đầu tiên 10 it/s đã vỡ ở p95 634 và 255 ms, so với 60 it/s của baseline. BCrypt giữ CPU duy nhất của identity
ở mức 106 đến 109% của một core; backend của baseline có chín CPU.
