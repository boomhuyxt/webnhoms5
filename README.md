# CineVault Transfer — Web Dashboard & Dịch vụ Máy chủ (Nhóm 5)

**CineVault Transfer** là hệ thống mã hóa, đóng gói và truyền tải phim phân tán phát triển bằng **Java 17 (Maven · JDK `HttpServer` · Socket TCP · UDP Multicast · Java RMI · MySQL 8 · Docker Compose)**, đáp ứng trọn vẹn **6 câu thực hành Đề Chẵn**, **ứng dụng khách Desktop Swing (`appnhom5`)** và **bộ thực nghiệm đo hiệu năng Chủ đề 5**.

> **Lưu ý học thuật:** Phép biến đổi XOR với khóa `SECRET_KEY` chỉ phục vụ minh họa thao tác trên luồng byte nhị phân theo yêu cầu đồ án. Chỉ sử dụng cấu hình hiện tại trong môi trường học tập cục bộ.

![Giao diện CineVault Transfer - Đóng gói và giải mã phim](docs/assets/xem-phim.png)

---

**Tìm nhanh** · [Sáu thư mục và lệnh chạy từng câu trên console](#3-mỗi-câu-một-thư-mục) · [Mở mã nguồn](src/main/java/com/cinevault/)

## 1. Cấu trúc dịch vụ & Bắt đầu nhanh (Docker Compose)

Yêu cầu: **Docker Desktop** đang chạy và có tệp `.env` hợp lệ tại thư mục `webnhoms5/` (tạo từ `.env.example`, không đưa `.env` vào Git).

```powershell
# 1. Sao chép cấu hình môi trường (nếu chạy lần đầu trên máy mới) và điền mật khẩu
Copy-Item .env.example .env

# 2. Biên dịch, chạy JUnit 5 và đóng gói JAR
& 'C:\netbeans\java\maven\bin\mvn.cmd' -B -ntp clean verify

# 3. Dựng image Java dùng chung và khởi chạy toàn bộ 7 container
docker compose build web
docker compose up -d --no-build
docker compose ps
```

Mở giao diện và kiểm tra kết nối:
- **Web Dashboard:** `http://localhost:3060/`
- **Kiểm tra MySQL:** `http://localhost:3060/resources/db` → `{"database":"nhom5","status":"connected"}`
- **phpMyAdmin:** `http://localhost:8082/`

> **Bảo toàn dữ liệu MySQL:** Khi dừng hệ thống, chỉ dùng `docker compose down` (tuyệt đối **không** dùng `-v` nếu cần giữ lại volume `webnhoms5_mysql_data`, bảng `nhom5.taikhoan` và tài khoản hiện có).

### Bảng cổng dịch vụ (`docker-compose.yml`)

| Dịch vụ | Cổng host → container | Lớp chính | Vai trò |
| --- | --- | --- | --- |
| `web` | `127.0.0.1:3060 → 8080/tcp`, `4446/udp` | `com.cinevault.web.MainWebServer` | Web Dashboard (6 câu + đo đạc), REST API, cầu `/movie-tcp`, Multicast 3 nút |
| `tcp-server` | `127.0.0.1:9999 → 9999/tcp` | `com.cinevault.cau4.TcpKeyLogServer` | Nhật ký TCP (`KEYLOG\|`, `TEXT\|`), đăng nhập app, chat hai chiều, cấp mã 6 số & truyền `.vault` |
| `rmi-server` | `127.0.0.1:1099 → 1099/tcp` | `com.cinevault.cau6.RmiCopyrightServer` | Dịch vụ RMI `CopyrightService` (`sayHello()`, `verifyVideoHash()`) |
| `worker-1`, `worker-2` | Nội bộ `cinevault-net:1099` | `com.cinevault.cau6.RmiWorker` | 2 nút Worker RMI kiểm tra SHA-256 phân tán song song |
| `db` | `127.0.0.1:3308 → 3306/tcp` | `mysql:8.0` | CSDL `nhom5` chứa bảng `taikhoan` (`username`, `salt`, `password`) |
| `phpmyadmin` | `127.0.0.1:8082 → 80/tcp` | `phpmyadmin/phpmyadmin` | Quản trị MySQL qua trình duyệt |

*(Cổng 8080 trong Docker được ánh xạ ra 3060 trên máy host để tránh xung đột dịch vụ khác.)*

---

## 2. Sáu module Đề Chẵn & Thực nghiệm Chủ đề 5

1. **Câu 1 — Đóng gói & giải mã phim (`VideoCipherService`, `MovieFiles`):**
   - Chia tệp theo khối `100` byte (`PHYSICAL_PARTS` tạo mảnh `.part1..N` cho tệp ≤ 5 MiB; `STREAMING_100B` cho tệp > 5 MiB), mã hóa XOR `.mp4`/`.mkv` → `.vault` hoặc chia/ghép nguyên trạng (`binary`) cho PNG, JPG, PDF, TXT.
   - Giải mã `.vault` bắt buộc gọi RMI `sayHello()` trước, kiểm tra chữ ký định dạng (`ftyp` / EBML), từ chối khóa sai với HTTP 400 và phát trực tiếp video trên trình duyệt (hỗ trợ HTTP `Range`).
2. **Câu 2 — Nhân sự CSV & Cấp tài khoản Excel (`EmployeeCsvService`, `AccountExcel`, `NhanSu`):**
   - Đọc bằng `Scanner`, kiểm tra hợp lệ và ghi nối bằng `PrintWriter` (UTF-8 BOM `EF BB BF`, chuẩn RFC 4180) vào `shared_data/employee.csv`; hỗ trợ tải bản **Excel VN (`;`)**, **CSV dấu phẩy**, **JSON** và **XML**.
   - Cấp tài khoản Client cho app từ tệp Excel `.xlsx`/`.xls` (`web/mau-tai-khoan.xlsx`, hai cột `username` và `password` từ dòng 2, tối đa 100 dòng / 2 MiB) yêu cầu xác thực mật khẩu quản trị `root` và lưu riêng vào MySQL `nhom5.taikhoan`.
3. **Câu 3 — Đồng bộ hóa suất tải (`DownloadSlotSyncService`):**
   - Mô phỏng 50 yêu cầu tranh chấp 10 suất tải (`delay = 5 ms`), đối chiếu trực quan **Tắt `synchronized`** vs **Bật `synchronized`** trên cả hai mô hình **`Thread`** (50 luồng) và **`CompletableFuture`** (pool 16 luồng).
4. **Câu 4 — Chat hai chiều, Socket TCP, Checksum MD5/CRC32 & Văn bản (`TcpKeyLogServer`, `TcpKeyLogClient`):**
   - Lắng nghe cổng `9999`, xác thực toàn vẹn 2 lớp (`vaultMd5`/`vaultCrc32` và `msgMd5`/`msgCrc32`) trả `ACK`/`NACK`, hỗ trợ giả lập lỗi bit kiểm thử `NACK`, và khung **gửi văn bản từ bàn phím** (`TEXT|...`) giữ nguyên tiếng Việt, dấu phẩy `,` và dấu `|`, ghi nối vào `shared_data/server_log.txt`.
   - Mở **Chat với Client** dưới **Nhật ký TCP** để trò chuyện riêng với từng tài khoản đã đăng nhập vào ứng dụng Swing.
5. **Câu 5 — UDP Multicast (`MulticastAlertService`):**
   - Khởi chạy 3 nút nhận giả lập (`Node-01`, `Node-02`, `Node-03`) tham gia nhóm IP lớp D `230.0.0.1:4446`, phát 1 gói `DatagramPacket` duy nhất để cả 3 nút nhận đồng thời.
6. **Câu 6 — Java RMI & Kiểm tra Hash phân tán (`CopyrightRemoteService`, `RmiCopyrightClient`, `RmiCopyrightServer`, `RmiWorker`):**
   - Đăng ký `CopyrightService` trên cổng `1099`; gọi `sayHello()` in chính xác `"Server đã được gọi từ xa"`; dừng RMI sẽ chặn giải mã (HTTP 503) và giữ nguyên tệp cũ.
   - Gọi `verifyVideoHash(byte[] chunk)` chia tệp `.vault` gửi song song tới `worker-1` và `worker-2` đối chiếu SHA-256 từng khối.
7. **Tab Đo hiệu năng — Chủ đề 5 (`FormatBenchmark`, `GzipBatchBenchmark`):**
   - So sánh kích thước và tốc độ parse giữa CSV, JSON (Gson) và XML (StAX).
   - So sánh nén/giải nén `GZIPOutputStream` và ghi khối 100 byte giữa `FileOutputStream` trực tiếp vs `BufferedOutputStream` (`64 KiB`).
   - Bộ tính trực quan lượng dữ liệu phía gửi TCP Unicast $O(N)$ so với UDP Multicast $O(1)$.

---

### Chat giữa Server và Client

1. Trên web Server, mở [Chat với Client](http://localhost:3060/#chat) và dùng mật khẩu của tài khoản **root trong CineVault** để mở phòng chat.
2. Bên Client, chạy bản mới của ứng dụng **appnhom5**. Đăng nhập vào cùng máy chủ rồi bấm **Chat với Server** trên thanh trên cùng. App có thể dùng TCP trực tiếp qua `127.0.0.1:9999` hoặc địa chỉ web `http://localhost:3060/`.
3. Tên và mã tài khoản xuất hiện trên web ngay khi app đăng nhập. Chọn đúng người, nhập tin và nhấn **Enter** hoặc bấm **Gửi**. Cả hai bên đều có thể gửi trước. Chấm vàng báo có tin mới từ Client.
4. Bấm **Đăng xuất chat** để đóng phiên quản trị. Sau 30 phút không thao tác, phiên hết hạn. Việc kiểm tra tin mới tự động không gia hạn phiên.

![Server chọn từng Client và trả lời tin nhắn](docs/assets/chat-server.png)

Mỗi tin dài tối đa 500 ký tự trên một dòng. Máy chủ TCP giữ 100 tin mới nhất cho mỗi cuộc trò chuyện trong tối đa 512 cuộc trò chuyện gần đây. Lịch sử nằm trong RAM và mất khi dịch vụ TCP khởi động lại. Tin nhắn không ghi vào `server_log.txt`. Trạng thái trực tuyến dựa vào lần liên lạc trong 10 giây gần nhất.

Nếu dùng phiên bản cũ, cần cập nhật cả web, dịch vụ TCP và app. Với cơ sở dữ liệu cũ, hãy sao lưu trước khi nâng cấp. Mã Câu 2 sẽ tự chuyển khóa chính của bảng tài khoản sang cột `stt` khi web khởi động.

## 3. Mỗi câu một thư mục

Trong NetBeans, mở dự án Maven `webnhoms5`, chọn **Source Packages** rồi mở `com.cinevault.cau1` đến `com.cinevault.cau6`. Trong File Explorer, mở [src/main/java/com/cinevault](src/main/java/com/cinevault/). Mỗi thư mục chứa mã Java, giao diện HTML và JavaScript của cùng một câu.

| Thư mục | Nội dung và file Java nên đọc trước | Giao diện |
| --- | --- | --- |
| [cau1](src/main/java/com/cinevault/cau1/) | **Chia và ghép tệp 100 byte**. Xem [VideoCipherService.java](src/main/java/com/cinevault/cau1/VideoCipherService.java) và `MovieFiles.java`. | `phim.html`, `phim.js` |
| [cau2](src/main/java/com/cinevault/cau2/) | **Nhập nhân viên, ghi CSV**. Xem [EmployeeCsvService.java](src/main/java/com/cinevault/cau2/EmployeeCsvService.java) và `NhanSu.java`. `AccountExcel.java` và `DBAccess.java` xử lý tài khoản. | `nhan-su.html`, `nhan-su.js` |
| [cau3](src/main/java/com/cinevault/cau3/) | **Đồng bộ hóa**. So sánh hai cách cấp suất tải trong [DownloadSlotSyncService.java](src/main/java/com/cinevault/cau3/DownloadSlotSyncService.java). | `suat-tai.html`, `suat-tai.js` |
| [cau4](src/main/java/com/cinevault/cau4/) | **TCP**. Xem [TcpKeyLogClient.java](src/main/java/com/cinevault/cau4/TcpKeyLogClient.java) và [TcpKeyLogServer.java](src/main/java/com/cinevault/cau4/TcpKeyLogServer.java). [ChatService.java](src/main/java/com/cinevault/cau4/ChatService.java) xử lý chat cho app và web. | `tcp.html`, `tcp.js`, `chat.html`, `chat.js`, `chat.css` |
| [cau5](src/main/java/com/cinevault/cau5/) | **UDP Multicast**. Xem [MulticastAlertService.java](src/main/java/com/cinevault/cau5/MulticastAlertService.java) để tìm bên phát và ba nút nhận. | `multicast.html`, `multicast.js` |
| [cau6](src/main/java/com/cinevault/cau6/) | **Java RMI**. Xem `CopyrightRemoteService.java`, [RmiCopyrightServer.java](src/main/java/com/cinevault/cau6/RmiCopyrightServer.java) và [RmiCopyrightClient.java](src/main/java/com/cinevault/cau6/RmiCopyrightClient.java). `RmiWorker.java` xử lý phần kiểm tra song song. | `rmi.html`, `rmi.js` |

### Chạy từng câu trên console, không cần Web API

Mở PowerShell tại `webnhoms5`. Sau khi build Maven, chạy dòng của câu cần học. Câu 4 và 6 cần hai cửa sổ PowerShell cùng ở thư mục này. Mở server trước, giữ cửa sổ đó chạy rồi mở client trong cửa sổ thứ hai. Nếu cổng 9999 hoặc 1099 đã có server tương ứng, chỉ cần chạy client.

```powershell
# Build một lần sau khi đổi mã
& 'C:\netbeans\java\maven\bin\mvn.cmd' -B -ntp clean verify

# Câu 1. Chia và ghép ảnh mẫu
java -cp target/classes com.cinevault.cau1.VideoCipherService binary shared_data/sample_poster.png --data-dir target/demo

# Câu 2. Nhập bốn trường, lưu tại target/demo/employee.csv
java -cp target/classes com.cinevault.cau2.EmployeeCsvService prompt --data-dir target/demo

# Câu 3. So sánh có và không có synchronized
java -cp target/classes com.cinevault.cau3.DownloadSlotSyncService

# Câu 4. Cửa sổ 1 chạy server, cửa sổ 2 chạy client rồi nhập văn bản
java -cp target/classes com.cinevault.cau4.TcpKeyLogServer --host 127.0.0.1 --log target/demo/server_log.txt
java -cp target/classes com.cinevault.cau4.TcpKeyLogClient --text

# Câu 5. Phát một gói và xem số gói của ba nút nhận
java -cp target/classes com.cinevault.cau5.MulticastAlertService

# Câu 6. Cửa sổ 1 chạy server, cửa sổ 2 gọi sayHello()
java -cp target/classes com.cinevault.cau6.RmiCopyrightServer
java -cp target/classes com.cinevault.cau6.RmiCopyrightClient
```

Dừng server thử bằng `Ctrl+C`. Các lệnh trên ghi kết quả thử vào `target/demo/`, thư mục này sẽ được dọn khi chạy `mvn clean`. Dữ liệu web chính nằm ở `shared_data/`.

### Phần dùng chung

- [web/MainWebServer.java](src/main/java/com/cinevault/web/MainWebServer.java) nhận yêu cầu từ trình duyệt và gọi mã của từng câu. [HttpIO.java](src/main/java/com/cinevault/web/HttpIO.java) ghép sáu phần HTML vào [web/index.html](web/index.html) khi khởi động. Để xem đầy đủ giao diện, mở trang qua máy chủ Java.
- [web/js/cinevault.js](web/js/cinevault.js) điều hướng giữa các câu. `web/js/common.js` và `web/css/cinevault.css` dùng chung cho toàn bộ trang. Maven chỉ đưa các tệp `.html` và `.js` từ sáu thư mục vào phần tài nguyên web của JAR.
- [benchmark/](src/main/java/com/cinevault/benchmark/) và [do-dac.js](web/js/do-dac.js) phục vụ phần đo hiệu năng của Chủ đề 5.
- [src/test/java/com/cinevault/](src/test/java/com/cinevault/) chứa các lớp kiểm thử JUnit theo gói Java. [docs/](docs/) chứa hình minh họa và số liệu.
- `pom.xml` cấu hình Maven và Java 17. `Dockerfile` và `docker-compose.yml` cấu hình các dịch vụ. `taikhoan.sql` khởi tạo bảng tài khoản.

---

## 4. Tham chiếu REST API & Giao thức TCP

### REST API (`MainWebServer`)

| Method & Đường dẫn | Chức năng |
| --- | --- |
| `GET /resources/db` | Kiểm tra kết nối MySQL (`nhom5`) |
| `GET /resources/cipher/files` | Liệt kê tệp trong `shared_data/` |
| `POST /resources/cipher/upload?fileName=...` | Tải tệp lên kho (tối đa 512 MiB) |
| `POST /resources/cipher/pack` | Đóng gói `.vault` (XOR 100B + gửi TCP + phát Multicast) hoặc `mode=binary` |
| `POST /resources/cipher/decode` | Gọi RMI `sayHello()` rồi giải mã `.vault` → `decoded_*.mp4/.mkv` |
| `GET /resources/cipher/stream/{name}` · `.../download/{name}` | Phát video (hỗ trợ `Range`) hoặc tải tệp |
| `GET/POST /resources/employees` · `GET /resources/employees/export/{excel-vn\|csv\|json\|xml}` | Đọc, thêm (`Scanner`/`PrintWriter`) và xuất nhân sự |
| `POST /resources/accounts/import?fileName=...` | Nhập tài khoản Client từ Excel vào MySQL (Basic Auth `root`) |
| `POST /resources/slots/compare` | Chạy đối chiếu 4 kịch bản `Thread` & `CompletableFuture` (bật/tắt `synchronized`) |
| `POST /resources/tcp-log/send` · `POST /resources/tcp-log/text` · `GET /resources/tcp-log/logs` | Gửi `KEYLOG` (có tùy chọn giả lập sai checksum), gửi văn bản `TEXT`, xem 100 dòng log mới nhất |
| `GET /resources/multicast` · `POST /resources/multicast/{start\|stop\|send}` | Quản lý 3 nút nghe và phát thông báo `230.0.0.1:4446` |
| `GET /resources/rmi` · `POST /resources/rmi/{hello\|verify}` | Xem log RMI, gọi `sayHello()`, kiểm tra SHA-256 song song trên 2 Worker |
| `POST /resources/benchmarks/{format\|gzip-batch}` | Chạy đo hiệu năng CSV/JSON/XML và GZIP/Batch I/O |
| `GET/POST /movie-tcp` | Cầu nối HTTP cho ứng dụng Desktop `appnhom5` tới `tcp-server:9999` |

### Giao thức TCP cổng `9999` (`TcpKeyLogServer`)
- `KEYLOG|fileName=...|key=...|sizeBytes=...|status=...|vaultMd5=...|vaultCrc32=...|msgMd5=...|msgCrc32=...` → `ACK|status=SAVED|checksum=OK|...` hoặc `NACK|status=REJECTED|checksum=MISMATCH|...`
- `TEXT|<nội dung UTF-8>` → `ACK|status=SAVED|crc32=...`
- `MOVIE|LOGIN|<b64-user>|<b64-pass>`, `MOVIE|LIST|<token>`, `MOVIE|REQUEST|<token>|<file.vault>`, `MOVIE|WATCH|<token>|<file.vault>|<id>|<6-so>`, `MOVIE|LOGOUT|<token>`

### Lệnh chat của Câu 4

Các lệnh dùng tiền tố `MOVIE|` và phiên đăng nhập hiện có. Trình duyệt chuyển tiếp lệnh qua `/movie-tcp`. App có thể dùng Socket trực tiếp. Tên và nội dung dùng Base64 của UTF-8 để giữ được cả dấu `|` trong tin nhắn. Chỉ dùng TCP trực tiếp trong mạng tin cậy.

- Client dùng `CHAT|token|sauId` và `SEND|token|noidung64`. Máy chủ lấy mã tài khoản từ phiên.
- Server dùng `PEERS|token`, `THREAD|token|stt|sauId` và `REPLY|token|stt|noidung64`. Chỉ phiên root mới có quyền này.
- Lần đầu dùng `sauId = 0`. Lần kế tiếp dùng mã tin cuối đã nhận để tránh hiển thị trùng tin.

## 5. Kiểm thử tự động

```powershell
& 'C:\netbeans\java\maven\bin\mvn.cmd' -B -ntp clean verify
```

**73/73 bài kiểm thử JUnit 5 đạt** (0 lỗi, 0 bỏ qua), gồm `FormatBenchmarkTest` (4), `GzipBatchBenchmarkTest` (7), `AccountExcelTest` (7), `DownloadSlotSyncServiceTest` (6), `EmployeeCsvServiceTest` (13), `VideoCipherPerformanceTest` (2), `VideoCipherServiceTest` (23), `MovieLoginTest` (2), `RmiCopyrightTest` (1), `TcpKeyLogTest` (7) và `DashboardTest` (1).

Để kiểm tra chat, đăng nhập bằng hai tài khoản Client khác nhau. Gửi tin riêng từ Server cho từng tài khoản và kiểm tra tin trả lời ở đúng cuộc trò chuyện.
