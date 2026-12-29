# CineVault Transfer — Hệ thống Mã hóa, Đóng gói & Truyền tải Phim Phân tán

**CineVault Transfer** là ứng dụng Web Java (Apache NetBeans · Maven WAR · Jakarta EE 11 / Payara Micro · Docker Compose) tích hợp đầy đủ **6 Module Đề Chẵn** và **Tab thực nghiệm Chủ đề 5**, bám sát tài liệu đặc tả [CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf](CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf).

> **Lưu ý học thuật:** Phép biến đổi XOR với khóa demo `SECRET_KEY` chỉ phục vụ minh họa thao tác luồng byte nhị phân theo yêu cầu đồ án, không phải mã hóa bảo mật dùng cho môi trường sản xuất.

---

## 1. Bắt đầu nhanh (Docker Compose)

Yêu cầu: **Docker Desktop** đang chạy.

```powershell
# Build và khởi chạy toàn bộ dịch vụ (db, phpmyadmin, rmi-server, web)
docker compose up --build -d

# Kiểm tra trạng thái container và log
docker compose ps
docker compose logs -f rmi-server web
```

Mở Web Dashboard tại **`http://localhost:3060`**.

### Cập nhật web 24/24 để dùng với appnhom5

Mã cấp key và nhận yêu cầu từ app đã nằm trong `src/main/java`. Khi cập nhật bằng Git, bạn không cần giải nén `CapNhatWeb.zip`.

1. Đưa commit có `MovieTcpBridgeServlet.java` vào nhánh dùng để triển khai. Trên máy chủ, mở thư mục `webnhoms5` chứa `compose.yaml`. Nếu repo đang theo dõi nhánh triển khai, chạy `git pull --ff-only`.
2. Khi các dịch vụ phụ thuộc, gồm cả `rmi-server`, đang chạy, chỉ cần build và khởi động lại dịch vụ `web`. Web có thể gián đoạn ngắn khi container được thay thế. Các lệnh này giữ nguyên thư mục phim `shared_data`.

   ```sh
   docker compose build web
   docker compose up -d --no-deps web
   docker compose ps web
   ```

3. Mở [đường dẫn kiểm tra của app](https://www.manage365.click/movie-tcp). Phản hồi phải bắt đầu bằng `ACK|LIST` và kết thúc bằng `END`. Nếu nhận 404, kiểm tra bản web đã triển khai và đường dẫn chuyển tiếp của tên miền. Nếu nhận 502, xem `docker compose logs --tail=80 web` và kiểm tra kết nối tới M4.
4. Trên máy người xem, mở **ChayApp.bat** trong `appnhom5`, giữ địa chỉ `https://www.manage365.click/`, chọn phim và bấm **Gửi yêu cầu xem phim**. Lấy key 6 chữ số trong **Hộp thư**, nhập vào ô **Nhập key** rồi bấm **Xem phim**. Không cần chạy `ChayServer.bat` khi dùng web 24/24.

### Lệnh quản lý dịch vụ

Nếu mã của cả web và RMI cùng thay đổi, build lại hai dịch vụ bằng lệnh sau.

```powershell
docker compose up --build -d web rmi-server
```

Dùng lệnh sau khi cần dừng toàn bộ hệ thống.

```powershell
docker compose down
```

---

## 2. Lộ trình 6 bước khép kín

Trên giao diện có **Thanh lộ trình 6 bước** ngay dưới thanh tab (`1 → 6`), bấm vào từng bước để chuyển nhanh và tự đánh dấu `✓` khi hoàn thành. Các pill trạng thái trên header (`TCP :9999`, `Multicast 230.0.0.1:4446`, `RMI :1099`, `server_log.txt`) cũng bấm mở trực tiếp được.

1. **Bước 1 (`M2` — Nhân sự CSV):** Nhập nhân sự qua form (hoặc mở khung **Nhập nhiều dòng thô bằng `Scanner`**), ghi nối UTF-8 kèm BOM (`EF BB BF`) vào `shared_data/employee.csv`.
2. **Bước 2 (`M1` — Mã hóa `.vault`):** Tải tệp lên ngay đầu khung **Mã hóa & Đóng gói** (tự chọn tệp và tự chuyển chế độ `pack`/`binary`/`decode`), chia khối `100` byte và xuất `<tên>.vault` (hoặc `reconstructed_<tên>` ở chế độ nguyên trạng).
3. **Bước 3 (`M4` — TCP Key & Checksum):** Tự động gửi tên tệp `.vault`, khóa, kích thước, `MD5` & `CRC32` qua TCP `:9999` khi đóng gói ở `M1` (hoặc gửi thủ công ở tab `M4`), ghi log vào `shared_data/server_log.txt` và trả về `ACK`/`NACK`.
4. **Bước 4 (`M5` — Multicast Alert):** Tự động phát `1` gói `DatagramPacket` duy nhất tới nhóm `230.0.0.1:4446` để `Node-01`, `Node-02`, `Node-03` nhận đồng thời (hoặc phát tay ở tab `M5`).
5. **Bước 5 (`M3` — Suất tải Sync):** Mô phỏng `50` yêu cầu tranh chấp `10` suất tải (`availableSlots`), đối chiếu trực quan **Không `synchronized`** vs **Có `synchronized`** và `Thread` vs `CompletableFuture`.
6. **Bước 6 (`M6` → `M1` — Java RMI & Giải mã):** Xác thực từ xa `CopyrightService.sayHello()` (trả về `"Server đã được gọi từ xa"`), sau đó giải mã ngược `.vault` → `decoded_<tên>.mp4` và phát trực tiếp trên trình duyệt (HTTP `Range` `206`).

---

## 3. Tệp sau khi mã hóa / giải mã nằm ở đâu?

Tất cả tệp đầu vào và đầu ra đều nằm trong thư mục **`shared_data/`** của dự án:

| Tình huống chạy | Tệp mã hóa (`.vault`) | Tệp giải mã (`.mp4`) | Tệp chia/ghép nguyên trạng |
| --- | --- | --- | --- |
| **Docker Compose** (mount `./shared_data:/app/shared_data`) | Trên máy bạn: `shared_data/<tên>.vault` *(trong container: `/app/shared_data/<tên>.vault`)* | `shared_data/decoded_<tên>.mp4` *(container: `/app/shared_data/decoded_<tên>.mp4`)* | `shared_data/reconstructed_<tên>` |
| **Chạy local (NetBeans / Maven / CLI)** | `<đường_dẫn_dự_án>\shared_data\<tên>.vault` | `<đường_dẫn_dự_án>\shared_data\decoded_<tên>.mp4` | `<đường_dẫn_dự_án>\shared_data\reconstructed_<tên>` |

- **Trên Web Dashboard (`M1`):** Ngay sau khi tải lên, mã hóa hoặc giải mã xong, giao diện hiển thị **Thẻ vị trí tệp đã lưu** với đầy đủ tên tệp, đường dẫn trên máy bạn, đường dẫn đầy đủ trong container/server, nút **Chép** một chạm (có thông báo xác nhận) và nút **Tải về máy**.
- **Hiển thị đường dẫn tuyệt đối trên máy host khi chạy Docker (tùy chọn):** Đặt biến môi trường `HOST_SHARED_DATA_DIR` trong `compose.yaml` hoặc shell (ví dụ đường dẫn tới thư mục `shared_data/` trên máy bạn) để UI hiện đúng đường dẫn đầy đủ.
- **Trên CLI (`VideoCipherService`):** Sau khi chạy `binary`, `pack`, `decode` hoặc `roundtrip-video`, chương trình luôn in dòng `[SAVED]` kèm đường dẫn tuyệt đối của tệp đầu ra.
- **Dọn tệp tạm `.partN`:** Nếu từng chạy chế độ tạo mảnh vật lý và còn sót thư mục tạm trong `shared_data/tmp/`, bảng **Kho tệp dùng chung** trên `M1` sẽ tự cảnh báo và cung cấp nút **Dọn thư mục tạm** (gọi `DELETE /resources/cipher/temp`).

---

## 4. Chức năng chi tiết từng module

### Module 1 (`M1`): Mã hóa & Giải mã Video Phim (`.mp4` ↔ `.vault`)
- **Lớp xử lý:** `com.cinevault.core.VideoCipherService`, `com.cinevault.core.HevcVideoService` (hỗ trợ chuyển mã H.265 qua FFmpeg nếu đặt `CINEVAULT_FFMPEG`).
- **Luồng tối giản & tự động liên thông:**
  - Upload tệp trực tiếp trong thẻ **Mã hóa & Đóng gói** (buffer `64 KB`, tối đa `100 MB`); upload xong tự chọn sẵn tệp và tự gợi ý chế độ (`pack` cho video, `binary` cho PNG/JPG/PDF, `decode` cho `.vault`).
  - Tự động vô hiệu hóa ô gửi TCP / Multicast khi ở chế độ `binary` để tránh hiểu nhầm.
  - Các tùy chọn ít dùng (`Tên tệp đầu ra`, `Chiến lược xử lý khối 100 byte`, raw log kỹ thuật) được thu gọn trong **Tùy chọn nâng cao**.
  - Mã hóa xong `.vault` sẽ tự điền sẵn tệp đó và đồng bộ khóa sang cột **Giải mã**, cập nhật ngay trạng thái TCP (`M4`) và Multicast (`M5`), đồng thời hiển thị dải tiến trình ngắn và nút **Giải mã ngay tệp này →**.
- **Chiến lược khối `100` byte (`chunkStrategy`):**
  - `auto` *(mặc định)*: tệp `≤ 256 KB` tạo mảnh `.part1..partN` vật lý; tệp `> 256 KB` tự chuyển sang **`STREAMING_100B`** (buffer `64 KB`, vẫn xử lý đúng từng khối `byte[100]`, không tạo hàng trăm nghìn file `.partN` lẻ).
  - `streaming`: luôn dùng đường streaming 100 byte (tối ưu cho clip 10 MB+).
  - `physical`: luôn tạo mảnh `.partN` vật lý để minh họa (giao diện sẽ cảnh báo nếu chọn cho tệp `> 512 KB`).
  - **Tương thích Docker Desktop Windows:** `VideoCipherService.validateManagedDirectoryIdentity` ưu tiên đối chiếu `fileKey` (inode) khi có sẵn và chỉ fallback sang `creationTime` khi `fileKey == null`, khắc phục lỗi `creationTime mismatch` trên bind-mount khi dọn thư mục tạm `.partN`.
  - **Hiệu năng đo thực tế (`VideoCipherPerformanceTest`, 10 MiB = `104.858` khối `100` byte):** đóng gói khoảng `~60–96 ms` (`> 100 MB/s`), giải mã khoảng `~31–134 ms`, khớp 100% từng byte (`Files.mismatch == -1`).
- **Kho tệp dùng chung (`shared_data/`):** lọc theo loại, tìm nhanh theo tên, rút gọn tên dài tránh tràn bảng, kèm nút **Mã hóa / Giải mã / Phát / Chép path / Tải / Xóa** (chặn xóa `employee.csv` và `server_log.txt`).

### Module 2 (`M2`): Quản lý Nhân sự Kho Phim (CSV)
- **Lớp xử lý:** `com.cinevault.core.EmployeeCsvService`.
- Nhập từ form có kiểm tra hợp lệ (`Mã NV`, `Họ tên`, `Vai trò` ∈ `{Biên tập, Kỹ thuật, Kiểm duyệt}`, `Ca trực`) hoặc mở khung thu gọn **Nhập nhiều dòng thô bằng `Scanner`** (phân tách bằng `,`, `;` hoặc `|`).
- Ghi nối an toàn đa luồng bằng `PrintWriter` + `OutputStreamWriter` UTF-8 kèm BOM (`EF BB BF`) và thoát RFC 4180 vào `shared_data/employee.csv`.
- Có nút **Chép path** cho `employee.csv` và tải trực tiếp 4 định dạng: **`employee.csv`**, **bản Excel VN (`;`)**, **JSON**, **XML**.

### Module 3 (`M3`): Cấp phát Suất tải Giới hạn (Synchronization)
- **Lớp xử lý:** `com.cinevault.core.DownloadSlotSyncService`.
- Tùy chỉnh `availableSlots` (`10`), số yêu cầu đồng thời (`50`), độ trễ mô phỏng (`5 ms`), kích thước thread pool (`16`).
- Nút chính **So sánh toàn diện (4 kịch bản)** (`Thread` & `CompletableFuture`, bật/tắt `synchronized`), kèm 2 nút chạy đơn và bảng nhật ký chi tiết từng luồng. Cách đọc nhanh: **Còn lại = `0`** là an toàn; **`< 0`** là Race Condition (cấp vượt).

### Module 4 (`M4`): Gửi Key Giải mã & Checksum qua TCP + Live Log
- **Lớp xử lý:** `com.cinevault.net.TcpKeyLogServer`, `com.cinevault.net.TcpKeyLogClient`.
- Tự khởi chạy tại cổng TCP `9999` (bật/tắt qua `TCP_LOG_AUTOSTART`).
- Tự chọn sẵn tệp `.vault` thật mới đóng gói (hoặc `sample_cinevault.vault`) trong `shared_data/` để server tự tính `MD5`/`CRC32`; khung nhập thủ công chỉ tự mở khi bạn chọn nhập tay hoặc đọc tệp từ máy cục bộ.
- Có checkbox **Giả lập lỗi bit** để kiểm thử phản hồi `NACK`, khung **Live Log `server_log.txt`** tự làm mới mỗi 2 giây và tô màu theo trạng thái (`[VERIFIED_OK]`, `[CHECKSUM_MISMATCH]`, `[RAW_MESSAGE]`), kèm nút **Chép path**.

### Module 5 (`M5`): Phát Thông báo Ra mắt Phim (MulticastSocket)
- **Lớp xử lý:** `com.cinevault.net.MulticastAlertService` (điều khiển qua `M56TcpControlServer :9095` và bridge `/m56-tcp`).
- Quản lý 3 node lắng nghe (`Node-01`, `Node-02`, `Node-03`) trên nhóm IP lớp D `230.0.0.1:4446`, tự điền tên tệp `.vault` mới đóng gói vào nội dung thông báo mẫu.
- Phát **1 gói `DatagramPacket` duy nhất** và theo dõi trực tiếp số bản tin/byte nhận được trên từng node.

### Module 6 (`M6`): Xác thực Bản quyền Từ xa & Hash Phân tán (Java RMI)
- **Lớp xử lý:** `com.cinevault.net.CopyrightRemoteService`, `com.cinevault.net.RmiCopyrightServer`.
- Đăng ký dịch vụ `CopyrightService` trên `LocateRegistry` cổng `1099`; hàm `sayHello()` in và trả về chính xác `"Server đã được gọi từ xa"`.
- Hàm `verifyVideoHash(byte[] chunk)` chia nhỏ tệp trong `shared_data/` và kiểm chứng SHA-256 song song qua thread pool (Chủ đề 5 · Mục 5).
- Khung **Console lệnh TCP thô (`:9095`)** được thu gọn gọn gàng, kèm nút **Quay lại M1 giải mã →** để tiếp tục Bước 6.

### Tab 7 (`CĐ5`): Thực nghiệm Đo đạc Chủ đề 5
- **Chương 1 (CSV vs JSON vs XML):** chạy trực tiếp `FormatBenchmark` trên JVM hiện tại và vẽ biểu đồ dung lượng (KB) / trung vị thời gian parse (ms).
- **Chương 6 (GZIP & Batch I/O):** chạy `GzipBatchBenchmark` trên tệp `.vault` chọn từ `shared_data/`, so sánh nén GZIP và `FileOutputStream` vs `BufferedOutputStream` (`8.192` B) trên khối `100` byte.
- **Chương 4 (UDP Multicast vs TCP Unicast):** bộ tính băng thông tương tác theo số máy trạm `N` và kích thước thông điệp.

---

## 5. Cấu trúc dự án

```text
Webnhoms5/
├── src/main/java/
│   ├── com/cinevault/
│   │   ├── core/          # VideoCipherService, HevcVideoService, EmployeeCsvService, DownloadSlotSyncService
│   │   ├── net/           # TcpKeyLogServer/Client, MulticastAlertService, M56TcpControlServer/Client,
│   │   │                  # CopyrightRemoteService, RmiCopyrightServer, VaultTransfer/Protocol/Notifier,
│   │   │                  # MovieRequestService, MovieTcpBridge
│   │   └── benchmark/     # FormatBenchmark (C1), GzipBatchBenchmark (C6)
│   └── com/mycompany/webnhoms5/
│       ├── lifecycle/     # TcpLogServerLifecycleListener (:9999), CineVaultM56LifecycleListener (MC/RMI/:9095)
│       ├── resources/     # VideoCipherResource, EmployeeCsvResource, DownloadSlotResource,
│       │                  # TcpKeyLogResource, BenchmarkResource, DbHealthResource, JakartaEE11Resource
│       └── web/           # M56TcpBridgeServlet (/m56-tcp), MovieTcpBridgeServlet (/movie-tcp)
├── src/main/webapp/       # Giao diện Web Dashboard 7 Tab (index.html, css/cinevault.css, js/cinevault.js)
├── src/test/java/         # Bộ kiểm thử JUnit 5 (106 test; 3 test FFmpeg tự bỏ qua nếu chưa cài FFmpeg)
├── shared_data/           # Thư mục dữ liệu dùng chung (.mp4, .vault, decoded_*, employee.csv, server_log.txt)
├── docs/                  # Số liệu benchmark CSV gốc và ảnh minh họa của TV1 (xem TV1_SUMMARY.md)
├── Dockerfile             # Multi-stage: build (Maven JDK 17), rmi (JRE 17), web (Payara Micro)
├── compose.yaml           # db (MySQL 8), phpmyadmin, rmi-server, web
└── pom.xml                # Jakarta EE 11.0.0-M1, MySQL Connector/J 9.3.0, Gson 2.11.0, JUnit 5.11.4
```

*(Chi tiết bàn giao và số liệu nền của Thành viên 1 xem tại [TV1_SUMMARY.md](TV1_SUMMARY.md).)*

---

## 6. Cổng dịch vụ & biến môi trường (`compose.yaml`)

| Dịch vụ | Cổng host | Biến môi trường chính | Vai trò |
| --- | --- | --- | --- |
| `web` (Payara Micro) | `3060` | `DB_*`, `SHARED_DATA_DIR=/app/shared_data`, `HOST_SHARED_DATA_DIR` *(tùy chọn)* | Web Dashboard 7 Tab (`http://localhost:3060`) |
| `web` (`TcpKeyLogServer`) | `9999/tcp` | `TCP_LOG_AUTOSTART`, `TCP_LOG_HOST`, `TCP_LOG_PORT` | Ghi log M4, cấp key và truyền phim cho app |
| `web` (`M56TcpControlServer`) | `9095/tcp` | `M56_TCP_AUTOSTART`, `M56_TCP_PORT` | Kênh TCP điều khiển Multicast & RMI |
| `web` (`MulticastAlertService`) | `4446/udp` | `MULTICAST_GROUP=230.0.0.1`, `MULTICAST_PORT=4446`, `MULTICAST_TTL=1` | Phát/nhận Multicast cho `Node-01..03` |
| `rmi-server` (`RmiCopyrightServer`) | `1099/tcp` | `RMI_HOST=rmi-server`, `RMI_PORT=1099`, `RMI_AUTO_START=false` | Máy chủ RMI `CopyrightService` độc lập |
| `db` (MySQL 8.0) | `3308` | `DB_NAME`, `DB_USER`, `DB_PASSWORD`, `DB_ROOT_PASSWORD` | Cơ sở dữ liệu nhóm |
| `phpmyadmin` | `8082` | `PMA_HOST=db`, `PMA_PORT=3306` | Quản trị MySQL |

---

## 7. Build & kiểm thử bằng Maven (Apache NetBeans / CLI)

```powershell
# Dùng Maven đi kèm Apache NetBeans trên Windows
& "C:\Program Files\Apache NetBeans\java\maven\bin\mvn.cmd" -B -ntp clean verify
```

- Biên dịch `--release 17`, chạy **106** test JUnit 5 (kể cả benchmark đóng gói/giải mã 10 MiB) và đóng gói `target/Webnhoms5-1.0-SNAPSHOT.war`.
- 3 test tích hợp FFmpeg trong `HevcVideoServiceTest` sẽ tự bỏ qua nếu chưa đặt biến môi trường `CINEVAULT_FFMPEG`.

---

## 8. Tham chiếu API, giao thức TCP & CLI

### REST API (prefix `/resources`)

| Nhóm | Method & Đường dẫn | Chức năng |
| --- | --- | --- |
| `cipher` | `GET /cipher/files` | Liệt kê tệp trong `shared_data/` kèm `relativePath`, `fullPath`, `storageMode`, `tempDirCount` |
| `cipher` | `POST /cipher/upload?fileName=...` | Upload nhị phân (`application/octet-stream`, tối đa `100 MB`), trả về vị trí tệp & `suggestedMode` |
| `cipher` | `POST /cipher/pack` | Đóng gói `.vault` / chia-ghép binary (`mode`, `chunkStrategy`, `sendTcpLog`, `broadcastMulticast`) |
| `cipher` | `POST /cipher/decode` | Xác thực RMI `sayHello()` (khi `requireRmi=true`) rồi giải mã `.vault` → `.mp4` |
| `cipher` | `GET /cipher/stream/{fileName}` | Phát video hỗ trợ tua (HTTP `Range` `206 Partial Content`) |
| `cipher` | `GET /cipher/download/{fileName}` | Tải tệp từ `shared_data/` |
| `cipher` | `DELETE /cipher/files/{fileName}` | Xóa tệp trong `shared_data/` (chặn xóa `employee.csv` và `server_log.txt`) |
| `cipher` | `DELETE /cipher/temp` | Dọn các thư mục mảnh tạm `.partN` còn sót trong `shared_data/tmp/` |
| `employees` | `GET /employees` | Đọc `employee.csv` và kiểm tra UTF-8 BOM |
| `employees` | `POST /employees` | Thêm nhân sự qua form JSON hoặc `rawLine` duyệt bằng `Scanner` |
| `employees` | `GET /employees/export/{csv\|excel-vn\|json\|xml}` | Xuất dữ liệu nhân sự |
| `slots` | `GET /slots/info`, `POST /slots/simulate`, `POST /slots/compare` | Mô phỏng tranh chấp suất tải & `Thread` vs `CompletableFuture` |
| `tcp-log` | `GET /tcp-log/status`, `POST /tcp-log/send`, `GET/DELETE /tcp-log/logs` | Trạng thái TCP `:9999`, gửi Key + checksum, đọc/xóa `server_log.txt` |
| `benchmarks` | `GET /benchmarks/samples`, `POST /benchmarks/format`, `POST /benchmarks/gzip-batch` | Chạy benchmark Chương 1 & Chương 6 |
| khác | `GET /db`, `GET /jakartaee11` | Kiểm tra kết nối MySQL & Jakarta EE |

### Kết nối appnhom5 qua `/movie-tcp`

`MovieTcpBridgeServlet` nhận yêu cầu HTTPS tại đường dẫn gốc `/movie-tcp`. `MovieTcpBridge` mở Socket tới `TcpKeyLogServer` trong web. Máy người xem chỉ cần truy cập tên miền qua HTTPS.

| Yêu cầu | Phản hồi |
| --- | --- |
| `GET /movie-tcp` hoặc lệnh `MOVIE\|LIST` | Danh sách tên và dung lượng các tệp `.vault` |
| `MOVIE\|REQUEST\|tên.vault` | Mã yêu cầu và key 6 chữ số cho thư tương ứng |
| `MOVIE\|WATCH\|tên.vault\|mã yêu cầu\|key` | Khi đúng phim và key, server gọi RMI rồi gửi gói phim kèm CRC32. Nếu từ chối, server trả `NACK`. |

App gửi mỗi lệnh trên bằng một lần `POST /movie-tcp`, nội dung UTF-8, kiểu `application/octet-stream`. Key nằm trong nội dung yêu cầu. Server giữ tối đa 1.000 key gần nhất trong bộ nhớ. Sau khi khởi động lại web, người xem cần xin key mới.

### Giao thức TCP điều khiển (`M56TcpControlServer :9095` hoặc `/m56-tcp?cmd=...`)

`PING` · `HELP` · `MC_START` · `MC_STOP` · `MC_STATUS` · `MC_SEND|<message>` · `MC_LOGS` · `MC_CLEAR` · `RMI_STATUS` · `RMI_HELLO` · `RMI_VERIFY|<fileName>|<chunkSize>` · `RMI_LOGS` · `RMI_CLEAR` · `QUIT`

### CLI Java thuần (sau khi biên dịch `target/classes`)

```powershell
# Đóng gói / giải mã video (tự in dòng [SAVED] kèm đường dẫn đầy đủ)
java -cp target\classes com.cinevault.core.VideoCipherService pack shared_data\sample_cinevault.mp4
java -cp target\classes com.cinevault.core.VideoCipherService decode shared_data\sample_cinevault.vault

# Chia/ghép nguyên trạng tệp nhị phân hoặc chạy vòng lặp pack + decode
java -cp target\classes com.cinevault.core.VideoCipherService binary shared_data\sample_poster.png
java -cp target\classes com.cinevault.core.VideoCipherService roundtrip-video shared_data\sample_cinevault.mp4

# Nhập nhân sự tương tác bằng Scanner & xuất employee.csv
java -cp target\classes com.cinevault.core.EmployeeCsvService
```

---

## 9. Xử lý sự cố thường gặp

- **Không biết file `.vault` hoặc `decoded_*.mp4` vừa tạo nằm ở đâu:** Xem thẻ **Vị trí tệp đã lưu** ngay dưới nút Mã hóa/Giải mã ở `M1`; nếu chạy Docker, `/app/shared_data/<tên>` nằm trực tiếp tại thư mục `shared_data/<tên>` của dự án trên máy bạn.
- **Đóng gói video lớn bị chậm hoặc tạo nhiều file lẻ:** Rebuild lại container `web` (`docker compose up --build -d web`) và chọn chiến lược **Tự động** hoặc **Streaming 100 byte siêu tốc**. Nếu còn thư mục tạm cũ trong `shared_data/tmp/`, bấm **Dọn thư mục tạm** ở đầu bảng kho tệp `M1`.
- **Lỗi `Xác thực bản quyền RMI thất bại` khi giải mã:** Kiểm tra container `rmi-server` đang chạy (`docker compose ps`, cổng `1099`), hoặc tạm bỏ chọn *Bắt buộc xác thực từ xa* nếu chỉ thử offline.
- **Mở `employee.csv` bằng Excel trên Windows bị dồn vào 1 cột:** Dùng nút **Tải bản Excel VN (;)** (định dạng dấu `;` + UTF-8 BOM phù hợp vùng `vi-VN`).

---

## 10. Lịch sử gộp nhánh

Nhánh **`main`** đã gộp đầy đủ công việc từ cả 3 nhánh thành viên (giữ nguyên toàn bộ lịch sử commit):
- `origin/duc` (`a2c70cf`) — TV1: Core I/O, H.265, TCP/UDP transfer, CSV, benchmarks và unit tests.
- `origin/quynh` (`665d19f`) — Module 5 (Multicast Alert) và Module 6 (Java RMI).
- `huy` (`f90b604`) — Module 3, 4, đồng bộ đặc tả PDF, tối ưu streaming 100B, tối ưu giao diện 6 bước, hiển thị vị trí tệp & sửa lỗi bind-mount Docker Desktop.
