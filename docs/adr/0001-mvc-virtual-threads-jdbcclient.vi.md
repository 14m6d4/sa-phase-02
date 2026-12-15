# Spring MVC trên virtual threads với JdbcClient, không dùng JPA

[English](0001-mvc-virtual-threads-jdbcclient.md) | Tiếng Việt

Mọi service đều là Spring Boot 4.1 trên Java 25: Spring MVC blocking với virtual threads được bật
(`spring.threads.virtual.enabled=true`). Truy cập dữ liệu dùng `JdbcClient` của Spring cùng Flyway.
Chúng tôi không dùng JPA/Hibernate, WebFlux hay R2DBC.

**Vì sao không dùng ORM.** Các quy tắc toàn vẹn của chúng tôi là SQL thuần, còn dirty checking và thứ tự flush của ORM
che giấu các câu lệnh này thay vì làm chúng dễ viết hơn:

- update có điều kiện như `UPDATE ... WHERE status = 'PENDING' AND expires_at > now()`
- partial unique index
- các sweeper `FOR UPDATE SKIP LOCKED`
- một outbox row được ghi trong cùng transaction

**Vì sao không dùng reactive I/O.** Nó không mang lại gì thêm khi giới hạn thực sự là connection pool của PostgreSQL.
Nó còn buộc phải viết lại trên R2DBC và bỏ Flyway JDBC.

## Các phương án đã cân nhắc

- **JPA/Hibernate, như ở phase 1**: bị loại vì các lý do trên. Các service JPA của phase 1 đọc
  một entity, kiểm tra trạng thái của nó trong Java rồi lưu lại, không có lock hay version. Chính pattern đó
  là nguyên nhân của các race I1, I2, I3 và I5 mà phase này sửa.
- **WebFlux + R2DBC**: bị loại. Phức tạp hơn mà không tăng throughput khi pool có kích thước cố định.
- **Quarkus / Micronaut / Helidon**: bị loại. Deployability không có target, và mọi thư viện trong
  stack đều tích hợp với Spring.

## Hệ quả

- Với virtual threads không có request thread pool nào giới hạn concurrency. Hikari pool
  (`maximumPoolSize`, `connectionTimeout` ~500 ms) mới là bulkhead thực sự và phải được định kích thước
  cho từng service.
- HikariCP được ghim ở 7.1.0 trở lên. Bản 7.0.2, phiên bản mà Boot 4.1.3 quản lý, có lỗi
  virtual thread yield spin trong `ConcurrentBag` dưới mức tranh chấp pool mà một hot sale gây ra.
- Mỗi persistence adapter map row bằng tay. Đó là cái giá để giữ mọi câu lệnh
  liên quan đến toàn vẹn hiển thị rõ trong code.
