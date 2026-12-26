# CineVault Transfer — Tổng hợp bàn giao Thành viên 1 (Leader / Core I/O)

Tài liệu này tổng hợp toàn bộ mã nguồn, bộ kiểm thử, tệp mẫu, hướng dẫn tích hợp với Thành viên 2 & Thành viên 3, kịch bản trình diễn và nội dung thực nghiệm Báo cáo Chủ đề 5 (Chương 1 & Chương 6) của **Thành viên 1** trên nhánh `duc`.

> **Nguyên tắc kiến trúc của phần TV1:**
> - Toàn bộ dịch vụ Core I/O và truyền tệp chạy bằng **Java 17 SE thuần** (`--release 17`) từ dòng lệnh — không phụ thuộc Jakarta EE, Payara, MySQL hay Docker (các lớp Jakarta/MySQL và cấu trúc WAR/NetBeans gốc của repo vẫn được giữ nguyên).
> - Truyền gói `.vault` và phản hồi `ACK` chạy **trực tiếp qua socket TCP** (`VaultTransfer`, cổng đề xuất `10001`); **UDP Multicast** (`230.0.0.1:4446`) **chỉ dùng phát thông báo sẵn sàng** (`VAULT_READY`), không gửi nội dung phim hay khóa giải mã qua UDP và không truyền tệp qua HTTP cổng Web `3060`/`8080`.
> - Chuyển mã **H.265/HEVC** (`libx265`) thực hiện cục bộ bằng FFmpeg trước khi chia mảnh 100 byte và đóng gói `.vault`.
> - Phép biến đổi XOR với khóa demo `SECRET_KEY` chỉ dùng minh họa thao tác luồng byte theo đặc tả học thuật, không phải mã hóa bảo mật thực tế.

---

## 1. Danh mục tệp đã triển khai & bàn giao

### 1.1. Cấu hình dự án (`pom.xml`)
- Cấu hình biên dịch Java 17 (`<maven.compiler.release>17</maven.compiler.release>`, `maven-compiler-plugin:3.12.1`), thêm `com.google.code.gson:gson:2.11.0`, `org.junit.jupiter:junit-jupiter:5.11.4` (`test`) và `maven-surefire-plugin:3.5.4` (`-Dfile.encoding=UTF-8`).
- Giữ nguyên Jakarta EE 11 API, `mysql-connector-j:9.3.0`, đóng gói WAR, `nb-configuration.xml`, `Dockerfile`, `compose.yaml` và `README.md`.

### 1.2. Mã nguồn chính (`src/main/java/com/cinevault/`)

| Tệp | Phạm vi | Mô tả chức năng chính |
|---|---|---|
| `src/main/java/com/cinevault/core/VideoCipherService.java` | Module 1 (Đề Chẵn) | Chia/ghép tệp theo khối cố định `100` byte (`FileInputStream`/`FileOutputStream`), giữ nguyên trạng cho ảnh/PDF (`binary`), đóng gói XOR khóa `SECRET_KEY` từ MP4 sang `<tên>.vault` (`pack`) và giải mã độc lập trực tiếp từ `.vault` về `decoded_<tên>.mp4` (`decode`). Cô lập thư mục tạm từng lượt dưới `<dataDir>/tmp/`, sắp xếp số `.part1..partN`, kiểm tra chặt kích thước từng mảnh & tổng byte, dùng tệp staging trước khi công bố, chặn ghi đè tệp nguồn/mảnh `.partN`, tách trạng thái công bố khỏi lỗi dọn mảnh, và bảo vệ thư mục tạm chống tráo đổi/junction/symlink. |
| `src/main/java/com/cinevault/core/HevcVideoService.java` | Mở rộng H.265 | Chuyển mã MP4 cục bộ sang H.265/HEVC (`libx265`, tag `hvc1`, `yuv420p`, AAC audio) qua FFmpeg (`CINEVAULT_FFMPEG` hoặc `PATH`), bật `-xerror` phát hiện nguồn hỏng/cắt cụt, ghi qua tệp tạm trước khi công bố, hỗ trợ `--verify` giải mã kiểm chứng toàn khung. |
| `src/main/java/com/cinevault/net/VaultTransfer.java` | Mở rộng TCP/UDP | Gửi/nhận gói `.vault` trực tiếp giữa 2 tiến trình Java qua TCP (`10001`) kèm CRC32, `flush()` → `shutdownOutput()` → `ACK` trên cùng socket; phía gửi dùng `SocketChannel` phi chặn + `Selector` để giới hạn thời gian chờ cả khi ghi/xả lẫn đọc ACK; phát thông báo sẵn sàng UDP Multicast `230.0.0.1:4446`; hỗ trợ lệnh `iface loopback` tra tên giao diện loopback của JVM. |
| `src/main/java/com/cinevault/net/VaultProtocol.java` | Mở rộng TCP | Định nghĩa khung giao thức nhị phân TCP (`CVT1` / `CVA1`), kiểm tra tên tệp hợp lệ, tính CRC32 và quy ước EOF nửa kết nối ghi. |
| `src/main/java/com/cinevault/net/VaultNotifier.java` | Mở rộng UDP | Gửi/nghe thông báo `VAULT_READY|file=...|bytes=...|crc32=...|time=...` qua `MulticastSocket` nhóm `230.0.0.1:4446`. |
| `src/main/java/com/cinevault/core/EmployeeCsvService.java` | Module 2 (Đề Chẵn) | Nhập nhân sự qua bàn phím bằng `Scanner` (tự loại BOM `U+FEFF` dòng đầu console), kiểm tra 4 trường (`Mã NV`, `Họ tên`, `Vai trò` ∈ `{Biên tập, Kỹ thuật, Kiểm duyệt}`, `Ca trực`, chặn trường trống và ký tự xuống dòng/NUL `\r`, `\n`, `U+0085`, `U+2028`, `U+2029`), ghi nối `shared_data/employee.csv` bằng `PrintWriter` bọc `OutputStreamWriter(UTF-8)` kèm 1 BOM `EF BB BF`, 1 tiêu đề, thoát RFC 4180 và kiểm tra `checkError()`. Đồng bộ khóa đa luồng toàn JVM kể cả qua hardlink (`fileKey` + `Files.isSameFile`), đọc lại bọc lỗi dòng hỏng trong `IOException`, và cung cấp `export-excel-vn` tạo bản `;` theo vùng `vi-VN` mà không sửa tệp dấu phẩy dùng chung. |
| `src/main/java/com/cinevault/benchmark/FormatBenchmark.java` | Chủ đề 5 · Chương 1 | Xuất cùng 10.000 bản ghi nhân sự tiếng Việt (có dấu phẩy, nháy kép, `&`, `<`, `>`) sang CSV, JSON (Gson), XML (StAX), tách pha sinh/xuất khỏi pha đo parse (tính nhất quán cả đọc đĩa UTF-8), 5 lượt warmup + 7 lượt đo xen kẽ, kiểm tra khớp 100% từng trường. |
| `src/main/java/com/cinevault/benchmark/GzipBatchBenchmark.java` | Chủ đề 5 · Chương 6 | Đo nén/giải nén `GZIPOutputStream`/`GZIPInputStream` trên `.vault` và so sánh `FileOutputStream` trực tiếp vs `BufferedOutputStream` (khối 100 byte, buffer 8192 byte) trên cùng ổ đĩa; kiểm tra `Files.mismatch == -1` ngoài khoảng đo; chặn trùng tệp nguồn/đích và trùng đường dẫn báo cáo với tệp đầu vào (kể cả hardlink); xử lý trung thực tệp 0 byte và dữ liệu tăng dung lượng sau nén. |

### 1.3. Bộ kiểm thử tự động JUnit 5 (`src/test/java/com/cinevault/` — **91/91 đạt**)

| Tệp kiểm thử | Số ca | Nội dung phủ kiểm thử |
|---|---:|---|
| `src/test/java/com/cinevault/core/VideoCipherServiceTest.java` | **23** | Ca biên `0, 1, 99, 100, 101, 200, 1001` byte, thứ tự số `.part2` trước `.part10`, log không nhân đôi byte (kể cả khi đường dẫn tạm chứa `case-2002`), thiếu mảnh giữa, ảnh PNG & PDF thật, đóng gói/giải mã `.vault` độc lập, lỗi dọn mảnh chỉ đọc (`A-06`), chống tráo thư mục tạm/junction `mklink /J` (`SEC-01`), chống ghi đè nguồn/mảnh & kiểm tra kích thước mảnh ở mọi nạp chồng `mergeParts` (`SEC-02`). |
| `src/test/java/com/cinevault/core/HevcVideoServiceTest.java` | **14** | Kiểm tra lệnh FFmpeg (`libx265`, `hvc1`, `yuv420p`, `-xerror`), chuyển mã thật giữ nguyên nguồn, phát hiện MP4 cắt cụt/hỏng (`H-02`) bảo toàn đích cũ & dọn tệp tạm, ghép đóng gói/giải mã `.vault`. |
| `src/test/java/com/cinevault/net/VaultTransferTest.java` | **30** | Truyền TCP thật giữa hai thư mục độc lập, kiểm tra CRC32 & ACK, từ chối gói sai CRC/byte thừa/thiếu EOF/ngắt sớm/tên sai, giới hạn thời gian ghi TCP khi phía nhận ngừng đọc (`T-02`), phát & nghe UDP Multicast nhiều node. |
| `src/test/java/com/cinevault/core/EmployeeCsvServiceTest.java` | **13** | 2 lượt nhập console, 1 BOM/1 tiêu đề/4 cột, dấu phẩy & nháy kép, nhập lại khi lỗi, kiểm `PrintWriter.checkError()`, ghi đồng thời 8 luồng/8 đối tượng cùng JVM, ghi đồng thời qua hardlink NTFS (`SEC-03`), chặn `U+2028`/`U+2029`/`U+0085` & lọc BOM console, bọc `IOException` khi đọc dòng hỏng (`B-03`), xuất `export-excel-vn` (`CSV-03`). |
| `src/test/java/com/cinevault/benchmark/FormatBenchmarkTest.java` | **4** | Đối chiếu 100% bản ghi CSV/JSON/XML, xử lý ký tự đặc biệt XML/CSV, ghi đủ tham số & bọc nháy PowerShell (`C-01`). |
| `src/test/java/com/cinevault/benchmark/GzipBatchBenchmarkTest.java` | **7** | Dữ liệu entropy cao (`>100%`) & dữ liệu nén tốt, `0` byte (`MEAS-02`), chặn `source == target` (`C-02`), chặn tệp báo cáo ghi đè đầu vào trực tiếp & qua hardlink (`SEC-04`), CLI & định dạng lệnh (`C-01`). |

### 1.4. Tệp mẫu sạch, số liệu thô & ảnh minh họa

| Đường dẫn | Dung lượng | Mô tả |
|---|---:|---|
| `shared_data/sample_poster.png` | `37.331` B | Ảnh PNG 1280×720 tự tạo (không vướng bản quyền) dùng thử chia/ghép 374 mảnh |
| `shared_data/reconstructed_sample_poster.png` | `37.331` B | Ảnh PNG sau ghép (`Files.mismatch = -1`) |
| `shared_data/reconstructed_CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf` | `169.773` B | Bản PDF 6 trang sau chia/ghép 1.698 mảnh khớp từng byte với đặc tả gốc |
| `shared_data/sample_cinevault.mp4` | `725.645` B | MP4 H.264/AAC mẫu 6 giây, 640×360, 24 fps tự tạo bằng FFmpeg (không vướng bản quyền) |
| `shared_data/sample_cinevault.vault` | `725.645` B | Gói `.vault` XOR 7.257 mảnh dùng kiểm chứng trình phát từ chối & đo Chương 6 |
| `shared_data/decoded_sample_cinevault.mp4` | `725.645` B | Video khôi phục độc lập từ `.vault` (`Files.mismatch = -1`) |
| `shared_data/sample_cinevault_hevc.mp4` | `413.350` B | Bản chuyển mã H.265/HEVC (`hvc1`, `yuv420p`, AAC — giảm ~43% so với H.264) |
| `shared_data/sample_cinevault_hevc.vault` | `413.350` B | Gói `.vault` H.265 (4.134 mảnh, CRC32 `7c0e37d6`) dùng thử truyền TCP |
| `shared_data/employee.csv` | `130` B | CSV chuẩn dấu phẩy RFC 4180 + 1 UTF-8 BOM, 1 tiêu đề, 2 nhân sự mẫu (`Nguyễn An`, `Trần "Minh", Hà`) |
| `shared_data/excel-vn/employee.csv` | `152` B | Bản xuất dấu `;` + UTF-8 BOM mở trực tiếp 4 cột trong Microsoft Excel vùng `vi-VN` |
| `docs/benchmarks/format_benchmark_raw.csv` | `936` B | Số liệu thô 7 lượt đo Chương 1 (CSV/JSON/XML) |
| `docs/benchmarks/gzip_batch_raw.csv` | `1.865` B | Số liệu thô 7 lượt đo Chương 6 (GZIP & Batch I/O) |
| `docs/assets/demo_video_playback_chrome.png` | `69.602` B | Ảnh kiểm chứng phát `<video>` Chrome cho MP4 gốc, MP4 giải mã và `.vault` bị từ chối |
| `docs/assets/demo_excel_employee_csv.png` | `35.166` B | Ảnh mở `employee.csv` trên Microsoft Excel 16.0 đủ 4 cột, đúng dấu tiếng Việt |
| `docs/assets/ch1_format_comparison.png` | `27.956` B | Biểu đồ so sánh dung lượng & tốc độ parse Chương 1 |
| `docs/assets/ch6_gzip_batch_comparison.png` | `30.971` B | Biểu đồ dung lượng GZIP & tốc độ Batch I/O Chương 6 |

*(Thư mục `shared_data/tmp/` luôn rỗng `0` tệp sau chạy; các sản phẩm build trong `target/` và `.vscode/` không đưa vào commit.)*

---

## 2. Hướng dẫn tích hợp cho Thành viên 2 và Thành viên 3

### 2.1. Phân định cổng mạng & luồng tổng thể

```text
MP4 nguồn ─(HevcVideoService / FFmpeg libx265)─► MP4 H.265
          ─(VideoCipherService.packVideoToVault)─► <tên>.vault [thư mục gửi]
          ─(VaultTransfer send ──TCP 10001──► VaultTransfer receive + CRC32 + ACK)─► <tên>.vault [thư mục nhận]
          ─(UDP Multicast 230.0.0.1:4446 báo sẵn sàng VAULT_READY)─► các máy nghe TV3
          ─(TV2 gửi tên tệp / khóa / byte ──TCP 9999──► server_log.txt)
          ─(TV3 gọi RMI sayHello() cổng 1099 trước)─► VideoCipherService.decodeVaultToVideo ─► decoded_<tên>.mp4
```

| Kênh / Cổng | Thành phần | Mục đích |
|---|---|---|
| TCP `10001` | TV1 (`VaultTransfer`) | Truyền tệp nhị phân `.vault`, kiểm tra CRC32 và trả `ACK` (thứ tự: `CVT1` → `nameLen` → `fileName` → `fileSize` → `payload` → `crc32` → `flush()` → `shutdownOutput()` → đọc `CVA1`) |
| TCP `9999` | TV2 (`TcpKeyLogServer` / `Client`) | Gửi/nhận chuỗi log khóa giải mã ghi vào `server_log.txt` |
| UDP Multicast `230.0.0.1:4446` | TV1 phát / TV3 nghe | Chỉ phát thông báo sẵn sàng `VAULT_READY` (không gửi dữ liệu phim hay khóa) |
| Java RMI `1099` | TV3 (`CopyrightService`) | Gọi `sayHello()` xác thực bản quyền trước khi giải mã |

### 2.2. Hợp đồng gọi hàm cho TV2 (Module 4 · TCP log)

```java
Path senderDir = Path.of(System.getenv().getOrDefault("CINEVAULT_DATA_DIR", "shared_data"));
VideoCipherService cipher = new VideoCipherService(senderDir);

VideoCipherService.TransferResult pack = cipher.packVideoToVault(
        senderDir.resolve("sample_cinevault_hevc.mp4"),
        senderDir.resolve("sample_cinevault_hevc.vault"),
        VideoCipherService.DEFAULT_SECRET_KEY, // "SECRET_KEY"
        false
);
if (pack.isCompleted()) {
    String fileName = pack.getOutputFileName(); // "sample_cinevault_hevc.vault"
    Path vaultPath  = pack.getOutputPath();
    long sizeBytes  = pack.getTotalBytes();     // khớp Files.size(vaultPath)
    int totalParts  = pack.getTotalParts();     // ceil(sizeBytes / 100.0)
    // Nếu bước dọn mảnh tạm lỗi sau khi đã công bố: kiểm tra pack.hasCleanupWarning() và gọi lại cleanupPartDirectory(...)
}
```

- **Các ngoại lệ cần bắt:** `NoSuchFileException` (thiếu nguồn), `VideoCipherService.MissingPartException` (thiếu `.partN`), `IOException` (lỗi kích thước mảnh hoặc I/O — đích cũ được bảo toàn), `IllegalArgumentException` (khóa rỗng, đích trùng nguồn/mảnh, hoặc thư mục tạm bị tráo đổi).

### 2.3. Hợp đồng gọi hàm cho TV3 (RMI, Multicast, quản lý CSV & giao diện)

1. **Giải mã sau khi gọi RMI `sayHello()`:**
   ```java
   String auth = copyrightStub.sayHello(); // Bắt buộc gọi trước khi giải mã
   VideoCipherService receiverCipher = new VideoCipherService(Path.of("receiver_data"));
   VideoCipherService.DecodeResult decoded = receiverCipher.decodeVaultToVideo(
           Path.of("receiver_data", "sample_cinevault_hevc.vault"),
           Path.of("receiver_data", "decoded_sample_cinevault_hevc.mp4"),
           VideoCipherService.DEFAULT_SECRET_KEY
   );
   ```
   - `DecodeResult` cung cấp: `getOutputPath()`, `getOutputFileName()`, `getTotalParts()`, `getTotalBytes()`, `isCompleted()`, `getLogs()`, `formatLogs()`.

2. **Quản lý nhân sự CSV (`EmployeeCsvService`):**
   - `validateEmployee(id, fullName, role, shift)` → trả `EmployeeRecord` hoặc ném `ValidationException`.
   - `appendEmployee(id, fullName, role, shift)` → trả `AppendResult` (`getCsvPath()`, `isBomWritten()`, `isHeaderWritten()`, `getFileSizeBytes()`, `isCompleted()`, `getLogLine()`).
   - `readAllEmployees()` → trả `List<EmployeeRecord>`; ném `IOException` nếu đọc lỗi hoặc dòng trong tệp hỏng/sai vai trò (kèm số dòng và `ValidationException` trong `getCause()`).
   - `getCsvPath()` → đường dẫn `<dataDir>/employee.csv` (dấu phẩy RFC 4180 dùng chung).
   - `exportForExcelVn()` / `exportForExcelLocale(Path out, char delimiter)` → xuất bản `;` + UTF-8 BOM cho Excel vùng `vi-VN` mà không ghi đè tệp gốc.
   - Vai trò hợp lệ: `"Biên tập"`, `"Kỹ thuật"`, `"Kiểm duyệt"`.

3. **Thống nhất giao diện mạng UDP Multicast với TV3 (`MulticastAlertService`):**
   - Khi chạy demo cùng máy: phía TV1 dùng `--iface loopback`, phía TV3 đặt biến môi trường `MULTICAST_IFACE` theo tên giao diện loopback thực của JVM (`lo` trên JDK 17, `loopback_0` trên JDK 21) bằng lệnh:
     ```powershell
     $env:MULTICAST_IFACE = (java -cp target\classes com.cinevault.net.VaultTransfer iface loopback).Trim()
     ```
   - Đã kiểm chứng thực tế TV1 → 3 node `origin/quynh:MulticastAlertService` trên JDK 21 (`loopback_0`): **3/3 node** (`Node-01`, `Node-02`, `Node-03`) đều nhận đúng 1 lần gói `VAULT_READY`.
   - Khi chạy trong mạng LAN: cả TV1 (`--iface`) và TV3 (`MULTICAST_IFACE`) trỏ cùng card LAN hỗ trợ multicast.

4. **Lưu ý khi ghép nhánh Git (`pom.xml`):**
   - Khi ghép nhánh `duc` với `origin/huy` (TV2) và `origin/quynh` (TV3), chỉ cần giữ **một** khai báo duy nhất cho `gson:2.11.0`, `junit-jupiter:5.11.4` và `maven-surefire-plugin:3.5.4` trong `pom.xml`.

---

## 3. Hướng dẫn chạy kiểm thử & trình diễn (Windows PowerShell 5.1)

Chạy từ thư mục gốc chứa `pom.xml`:

### 3.1. Chạy toàn bộ 91 kiểm thử tự động & đóng gói WAR

```powershell
# Bật FFmpeg có libx265 (nếu bỏ trống biến này, Maven vẫn chạy đạt 89/91 và tự bỏ qua 2 ca tích hợp FFmpeg thật)
$env:CINEVAULT_FFMPEG = (Get-ChildItem "$env:LOCALAPPDATA\CineVault\tools\imageio_ffmpeg\binaries\ffmpeg*.exe" | Select-Object -First 1).FullName
& 'C:\netbeans\java\maven\bin\mvn.cmd' -B -ntp clean verify
```

### 3.2. Kịch bản trình diễn Core I/O, CSV & đo đạc Chủ đề 5 (trong thư mục sạch theo GUID)

```powershell
[Console]::InputEncoding  = [System.Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding           = [System.Text.UTF8Encoding]::new($false)

$demoDir = Join-Path $env:TEMP ("cinevault-demo-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$demoBench = Join-Path $demoDir "benchmarks"
New-Item -ItemType Directory -Force -Path $demoDir | Out-Null
$gsonJar = "$env:USERPROFILE\.m2\repository\com\google\code\gson\gson\2.11.0\gson-2.11.0.jar"

# 1. Chia/ghép nguyên trạng ảnh PNG và PDF (tự chọn PDF ngoài repo hoặc bản đi kèm trong shared_data/)
java -cp target\classes com.cinevault.core.VideoCipherService binary shared_data\sample_poster.png --data-dir $demoDir
$pdfInput = if (Test-Path "..\CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf") { "..\CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf" } else { "shared_data\reconstructed_CineVault_Transfer_DacTa_Va_PhanCong_Task.pdf" }
java -cp target\classes com.cinevault.core.VideoCipherService binary $pdfInput --output (Join-Path $demoDir "reconstructed_CineVault_Spec.pdf") --data-dir $demoDir

# 2. Đóng gói MP4 -> .vault (XOR 100B) -> giải mã độc lập -> decoded_*.mp4
java -cp target\classes com.cinevault.core.VideoCipherService roundtrip-video shared_data\sample_cinevault.mp4 --data-dir $demoDir

# 3. Nhập nhân sự 2 lượt qua Scanner/PrintWriter + xuất bản Excel theo vùng vi-VN
@("", "  NV01  ", "  Nguyễn An  ", "Quản trị", "  Biên tập  ", "  Ca sáng  ") -join "`n" | java -cp target\classes com.cinevault.core.EmployeeCsvService --data-dir $demoDir
@("NV02", '  Trần "Minh", Hà  ', "Kỹ thuật", "Ca tối") -join "`n" | java -cp target\classes com.cinevault.core.EmployeeCsvService --data-dir $demoDir
java -cp target\classes com.cinevault.core.EmployeeCsvService list --data-dir $demoDir
java -cp target\classes com.cinevault.core.EmployeeCsvService export-excel-vn --data-dir $demoDir

# 4. Chạy lại hai chương trình thực nghiệm Chủ đề 5 (Chương 1 & Chương 6)
java -cp "target\classes;$gsonJar" com.cinevault.benchmark.FormatBenchmark --records 10000 --warmup 5 --runs 7 --out-dir $demoBench
java -cp target\classes com.cinevault.benchmark.GzipBatchBenchmark --input (Join-Path $demoDir "sample_cinevault.vault") --warmup 5 --runs 7 --buffer-size 8192 --gzip-buffer-size 8192 --out-dir $demoBench
```

### 3.3. Kịch bản trình diễn H.265 + Truyền TCP `10001` + 3 máy nghe UDP Multicast `4446`

```powershell
# Chuẩn bị & chuyển mã H.265 tại đầu gửi (cửa sổ 1)
$env:CINEVAULT_FFMPEG = (Get-ChildItem "$env:LOCALAPPDATA\CineVault\tools\imageio_ffmpeg\binaries\ffmpeg*.exe" | Select-Object -First 1).FullName
java -cp target\classes com.cinevault.core.HevcVideoService shared_data\sample_cinevault.mp4 shared_data\sender\film_hevc.mp4 --verify
java -cp target\classes com.cinevault.core.VideoCipherService pack shared_data\sender\film_hevc.mp4 --data-dir shared_data\sender

# Mở 3 cửa sổ máy nghe UDP Multicast:
java -cp target\classes com.cinevault.net.VaultTransfer listen 4446 --iface loopback --timeout-ms 180000

# Mở cửa sổ máy nhận TCP (cổng 10001 -> thư mục độc lập shared_data\receiver):
java -cp target\classes com.cinevault.net.VaultTransfer receive 10001 shared_data\receiver --iface loopback --udp-port 4446 --accept-timeout-ms 180000

# Quay lại cửa sổ gửi: truyền TCP, nhận ack=OK, rồi giải mã & đối chiếu SHA-256:
java -cp target\classes com.cinevault.net.VaultTransfer send 127.0.0.1 10001 shared_data\sender\film_hevc.vault
java -cp target\classes com.cinevault.core.VideoCipherService decode shared_data\receiver\film_hevc.vault --data-dir shared_data\receiver
java -cp target\classes com.cinevault.core.HevcVideoService verify shared_data\receiver\decoded_film_hevc.mp4
(Get-FileHash shared_data\sender\film_hevc.vault).Hash -eq (Get-FileHash shared_data\receiver\film_hevc.vault).Hash
(Get-FileHash shared_data\sender\film_hevc.mp4).Hash -eq (Get-FileHash shared_data\receiver\decoded_film_hevc.mp4).Hash
```

### 3.4. Bằng chứng kiểm chứng trực quan

![Kiểm chứng phát HTML5 video trên Google Chrome](docs/assets/demo_video_playback_chrome.png)
*Hình 1: Kiểm chứng phát thực tế trên thẻ `<video>` của Chrome — bản MP4 gốc và bản `decoded_sample_cinevault.mp4` phát bình thường (`640×360`, `6.00s`, `readyState=4`), còn gói `.vault` đổi MIME `video/mp4` bị từ chối với `error.code=4`.*

![Kết quả mở employee.csv trong Microsoft Excel 16.0](docs/assets/demo_excel_employee_csv.png)
*Hình 2: Kết quả mở `employee.csv` trong Microsoft Excel 16.0 — đủ 4 cột, không rác BOM ở ô `A1`, đúng tiếng Việt có dấu và giữ nguyên dấu nháy kép/dấu phẩy trong `Trần "Minh", Hà`.*

---

## 4. Nội dung Báo cáo Lý thuyết Chủ đề 5 — Chương 1 & Chương 6 (~3,5 trang cho TV3 ghép báo cáo 10 trang)

*Môi trường thực nghiệm chung: Intel Core i5-11400H (12 luồng CPU), Windows 11 10.0 (amd64), OpenJDK Temurin `21.0.13.1` (biên dịch `--release 17`), Gson `2.11.0`, quy ước `1 KB = 1.024 byte (KiB)`, thời gian đo bằng `System.nanoTime()` (`1 ms = 1.000.000 ns`), chạy `5` lượt khởi động + `7` lượt đo thực tế.*

### 4.1. Chương 1 — So sánh định dạng dữ liệu CSV, JSON và XML

- **Thiết lập đo:** Sinh xác định cùng **10.000 bản ghi** nhân sự tiếng Việt (có dấu phẩy, nháy kép và ký tự XML `&`, `<`, `>`), tách thời gian sinh (`107,429 ms`) và xuất cả 3 tệp UTF-8 (`239,951 ms`) khỏi thời gian parse. Phạm vi đo parse **có tính thời gian đọc đĩa UTF-8** áp dụng đồng nhất cho cả 3 định dạng (dữ liệu thô: [docs/benchmarks/format_benchmark_raw.csv](docs/benchmarks/format_benchmark_raw.csv)).

| Định dạng (UTF-8) | Số bản ghi | Dung lượng (byte) | Dung lượng (KB) | Min (ms) | Trung vị (ms) | Trung bình (ms) | Max (ms) | Khớp dữ liệu |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| CSV (RFC 4180 + UTF-8 BOM) | 10.000 | 719.242 | 702,38 | 8,154 | **11,627** | 14,142 | 20,416 | Khớp 100% |
| JSON (Gson compact) | 10.000 | 1.127.703 | 1.101,27 | 9,739 | **11,444** | 15,671 | 23,794 | Khớp 100% |
| XML (JDK StAX) | 10.000 | 1.526.265 | 1.490,49 | 16,350 | **20,871** | 26,631 | 55,509 | Khớp 100% |

| Định dạng | Lượt 1 | Lượt 2 | Lượt 3 | Lượt 4 | Lượt 5 | Lượt 6 | Lượt 7 | Trung vị (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| CSV | 20,416 | 20,092 | 17,689 | 11,627 | 11,454 | 8,154 | 9,565 | **11,627** |
| JSON | 23,794 | 23,150 | 19,099 | 11,443 | 11,030 | 9,739 | 11,444 | **11,444** |
| XML | 55,509 | 33,982 | 20,871 | 22,062 | 17,098 | 16,350 | 20,544 | **20,871** |

![Biểu đồ so sánh dung lượng và tốc độ parse CSV, JSON, XML](docs/assets/ch1_format_comparison.png)

- **Nhận xét Chương 1:**
  1. **Dung lượng:** CSV nhỏ nhất (`702,38 KB`) vì không lặp tên cột; JSON lớn gấp `1,57` lần (`1.101,27 KB`) do lặp khóa ở mỗi phần tử; XML lớn gấp `2,12` lần (`1.490,49 KB`) do cặp thẻ mở/đóng và thực thể `&amp;`, `&lt;`, `&gt;`.
  2. **Tốc độ đọc + phân tích:** JSON (Gson `11,444 ms`) và CSV (`11,627 ms`) xấp xỉ nhau trên 10.000 bản ghi (chênh `0,183 ms`, min CSV đạt `8,154 ms`); XML StAX chậm hơn khoảng `1,80–1,82` lần (`20,871 ms`).
  3. **Áp dụng:** CSV UTF-8 + BOM tối ưu nhất cho bảng nhân sự phẳng cần mở Excel (`employee.csv`); JSON phù hợp khi cần cấu trúc lồng nhau; XML chỉ cần khi có ràng buộc lược đồ XSD/SOAP.

### 4.2. Chương 6 — Nén GZIP và tối ưu ghi đĩa bằng Batch I/O (`BufferedOutputStream`)

- **Thiết lập đo:** Đo trên gói thật `shared_data/sample_cinevault.vault` (`725.645` byte ≈ `708,64 KB`) trên cùng ổ đĩa; thời gian đo từ lúc mở đến khi đóng luồng; kiểm tra `Files.mismatch == -1` ngoài khoảng đo (dữ liệu thô: [docs/benchmarks/gzip_batch_raw.csv](docs/benchmarks/gzip_batch_raw.csv)).

| Chỉ số GZIP (`GZIPOutputStream`, buffer `8.192` B) | Giá trị đo thực tế |
|---|---|
| Dung lượng `.vault` gốc → sau nén `.vault.gz` | `725.645` B (`708,64` KB) → `724.024` B (`707,05` KB) |
| Chênh lệch & tỷ lệ dung lượng | `-1.621` byte (`99,78%`, tiết kiệm `+0,22%`) |
| Thời gian nén (Min / **Trung vị** / Mean / Max) | `18,763` / **`20,230`** / `20,534` / `24,319` ms |
| Thời gian giải nén (Min / **Trung vị** / Mean / Max) | `8,264` / **`8,775`** / `9,200` / `12,583` ms |
| Khớp từng byte sau giải nén (`Files.mismatch`) | `-1` (Khớp 100%) |

| Phương án ghi (cùng nguồn `725.645` B, khối `100` B, cùng ổ đĩa) | Bộ đệm | Min (ms) | Trung vị (ms) | Trung bình (ms) | Max (ms) | Khớp byte |
|---|---:|---:|---:|---:|---:|---|
| `FileOutputStream` trực tiếp | 0 (không đệm) | 36,507 | **39,658** | 41,778 | 54,022 | Khớp 100% |
| `BufferedOutputStream` bọc `FileOutputStream` | 8.192 byte | 15,146 | **15,802** | 16,284 | 18,553 | Khớp 100% |

| Phương án | Lượt 1 | Lượt 2 | Lượt 3 | Lượt 4 | Lượt 5 | Lượt 6 | Lượt 7 | Trung vị (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| GZIP nén | 21,025 | 24,319 | 20,230 | 21,143 | 18,763 | 19,448 | 18,808 | **20,230** |
| GZIP giải nén | 8,902 | 8,775 | 12,583 | 8,590 | 8,373 | 8,264 | 8,911 | **8,775** |
| `FileOutputStream` trực tiếp (100B) | 54,022 | 47,837 | 39,658 | 36,507 | 40,192 | 37,052 | 37,182 | **39,658** |
| `BufferedOutputStream` (8192B) | 18,553 | 17,094 | 16,716 | 15,249 | 15,146 | 15,427 | 15,802 | **15,802** |

![Biểu đồ dung lượng GZIP và tốc độ Batch I/O Chương 6](docs/assets/ch6_gzip_batch_comparison.png)

- **Nhận xét & giới hạn Chương 6:**
  1. **GZIP trên `.vault` video:** Chỉ giảm `0,22%` (`-1.621` byte) trong khi tốn thêm ~`29 ms` nén + giải nén vì video H.264/AAC đã nén entropy cao và XOR tiếp tục làm phẳng phân bố byte (với dữ liệu ngẫu nhiên entropy cao, GZIP thậm chí tăng dung lượng `>100%`). Muốn giảm dung lượng truyền video hiệu quả cần nén ở tầng codec video trước khi đóng gói — chuyển mã H.265/HEVC (`HevcVideoService`) đã giảm video mẫu từ `725.645` B xuống `413.350` B (~`43%`). GZIP vẫn rất hiệu quả cho dữ liệu văn bản (`employee.csv`, `server_log.txt`).
  2. **Batch I/O (`BufferedOutputStream` 8.192 B):** Giảm số lời gọi ghi hệ điều hành từ `7.257` lần (100 B/lần) xuống ~`89` lần, giúp trung vị thời gian giảm từ `39,658 ms` xuống `15,802 ms` (**nhanh hơn `2,51` lần**) và khớp 100% từng byte.
  3. **Giới hạn thử nghiệm:** Thực hiện trên 1 tệp demo `708,64 KB` có OS page cache; với tệp hàng trăm MB–GB hoặc ổ HDD cơ, lợi thế Batch I/O sẽ còn lớn hơn.

---

## 5. Trạng thái kiểm thử, phần còn chờ & lệnh push sạch lên GitHub

### 5.1. Trạng thái xác minh hiện tại
- `mvn -B -ntp clean verify` (`javac [debug release 17]`, FFmpeg 9.0.2, đường dẫn tạm `case-2002`): **91/91 kiểm thử đạt (0 lỗi, 0 bỏ qua)**, đóng gói WAR thành công.
- **Phần còn chờ ở giai đoạn ghép nhóm:** kiểm thử Run/Test thủ công trên GUI NetBeans (Maven đi kèm NetBeans đã chạy đạt), phát trực tiếp trên VLC Desktop (đã thay bằng `<video>` Chrome 159 + `ffmpeg`), ghép nhánh với TV2 (`huy`) & TV3 (`quynh`), và TV3 dàn trang ghép báo cáo PDF 10 trang khi có yêu cầu xuất PDF.

### 5.2. Gợi ý lệnh commit & push sạch (tránh đưa `target/` và `.vscode/` lên repo)

```powershell
git add pom.xml TV1_SUMMARY.md src/main/java/com/cinevault src/test/java/com/cinevault shared_data docs/assets docs/benchmarks
git status
git commit -m "TV1: Core I/O, H.265, TCP/UDP transfer, CSV, benchmarks and tests"
git push origin duc
```
