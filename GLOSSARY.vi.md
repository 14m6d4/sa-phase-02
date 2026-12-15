# Event Ticketing

[English](GLOSSARY.md) | Tiếng Việt

Backend bán Seat cho các Event: Admin công bố Event, Customer mua Seat, trong đó trường hợp trọng tâm là một đợt mở bán nóng (hot on-sale: rất nhiều Customer tranh nhau cùng những Seat tại cùng một thời điểm).

## Thuật ngữ

### Danh mục

**Event**:
Một lần diễn ra của một chương trình tại một địa điểm, vào một giờ bắt đầu cụ thể, với các Seat riêng của nó.
_Tránh dùng_: Show, concert, performance

**Seat**:
Một vị trí cố định của một Event, có thể bán riêng lẻ.
_Tránh dùng_: Place, spot

**Upcoming**:
Một Event đã được công bố nhưng chưa On Sale.

**On Sale**:
Trạng thái mà trong đó các Seat của một Event có thể được đặt và thanh toán. Admin mở trạng thái này; việc bán tự dừng khi Event đã bắt đầu.

**Cancelled Event**:
Một Event bị Admin hủy. Đây là trạng thái cuối: các Order Pending của nó trở thành Cancelled; các Order Paid và Ticket của chúng vẫn hợp lệ, vì hoàn tiền không thuộc mô hình (#23).

### Mua vé

**Order**:
Quyền giữ (claim) của một Customer đối với một hoặc nhiều Seat của một Event duy nhất, được tạo trong một bước cho tất cả Seat của nó hoặc không cho Seat nào. Bắt đầu ở trạng thái Pending; trở thành Paid khi đã được thanh toán.
_Tránh dùng_: Booking, reservation, cart

**Hold**:
Quyền giữ có thời hạn mà một Order Pending có trên các Seat của nó; khi Hold hết hạn, các Seat lại được giải phóng. Customer không tự tạo Hold riêng: Hold chỉ tồn tại như một phần của Order.
_Tránh dùng_: Lock, reservation

**Pending**:
Một Order có Hold đang chạy và chưa được thanh toán. Mỗi Customer có tối đa một Order Pending cho mỗi Event.

**Expired**:
Một Order Pending có Hold đã hết hạn. Payment không thể bắt đầu nữa, và khi một khoảng ân hạn ngắn dành cho Payment đang diễn ra đã qua, Order không còn giữ các Seat của nó.

**Cancelled**:
Một Order Pending kết thúc mà không được thanh toán vì Customer từ bỏ nó hoặc Event của nó bị hủy; các Seat của nó lại được giải phóng. Customer không bao giờ hủy được một Order Paid.

**Paid**:
Một Order có Payment đã thành công. Các Seat của nó đã được bán và mỗi Seat có một Ticket.

**Payment**:
Việc thu tiền một Order Pending tại nhà cung cấp thanh toán, mỗi Order một lần. Khi Payment đã bắt đầu, Customer không thể hủy Order nữa; nếu Order không thể trở thành Paid, khoản thu sẽ bị void.

**Grace**:
Khoảng thời gian ngắn sau khi Hold hết hạn, trong đó một Payment đang diễn ra vẫn có thể làm Order thành Paid; các Seat của nó vẫn bị giữ cho tới khi Grace kết thúc. Grace dài hơn một lần gọi tới nhà cung cấp thanh toán.

**Orphan charge**:
Một khoản thu mà Order của nó đã qua Grace và chưa Paid. Khoản thu này bị void ở chế độ nền.

**Ticket**:
Bằng chứng một Customer sở hữu một Seat đã bán của một Event, được phát hành khi Order của nó thành Paid. Mỗi Seat có tối đa một Ticket hợp lệ. Ticket đã phát hành thì vẫn hợp lệ, kể cả khi Event của nó bị hủy.
_Tránh dùng_: Order item

**Seat Cap**:
Số Seat tối đa một Customer được sở hữu hoặc giữ trong một Event, tính cả Seat của các Order Paid và của Order Pending. Được đặt riêng cho từng Event.
_Tránh dùng_: Quota, limit

### Mở bán

**Seat Map**:
Góc nhìn về các Seat của một Event, cho biết Seat nào trông còn trống. Seat Map có thể trễ một chút: một Seat hiển thị là trống có thể đã bị giữ, và chỉ việc đặt Order mới quyết định.
_Tránh dùng_: Seat chart, availability

**Gated Event**:
Một Event mà các Seat của nó chỉ đặt được sau khi có Admission. Admin đánh dấu một Event là gated cho một đợt hot on-sale.

**Waiting Room**:
Hàng chờ mà Customer tham gia để mua Seat của một Gated Event. Những người tham gia trước khi mở bán nhận một vị trí ngẫu nhiên; những người đến sau xếp hàng theo thứ tự đến. Mỗi Customer có một vị trí cho mỗi Event, và mỗi địa chỉ client có một số vị trí giới hạn cho mỗi Event.
_Tránh dùng_: Queue, lobby

**Admission**:
Sự cho phép, được Waiting Room cấp ra theo nhịp cố định, để một Customer đặt một Order cho một Gated Event trong một khoảng thời gian ngắn.

### Đo lường

**Ceiling**:
Mức tải cao nhất của một kịch bản bậc thang mà tại đó mọi quy tắc service-level của phương pháp đánh giá vẫn được thỏa mãn. Ceiling thấp hơn cho biết các quy tắc đó bị vi phạm đầu tiên ở đâu, tự nó không có nghĩa là request chậm hơn.
_Tránh dùng_: Speed, capacity, max throughput

**Goodput**:
Số Order Paid mỗi giây của một đợt hot on-sale, tính cho tới khi các Seat được bán hết, hoặc trong toàn bộ đợt bán nếu chúng không bao giờ bán hết.
_Tránh dùng_: Throughput, speed

### Con người

**Customer**:
Một người đã đăng ký và mua Seat.
_Tránh dùng_: User, buyer, client

**Admin**:
Nhân viên quản lý các Event và mở bán cho chúng.
_Tránh dùng_: Organizer, operator
