package com.cinevault.benchmark;

import com.cinevault.cau2.EmployeeCsvService.EmployeeRecord;
import com.cinevault.cau2.EmployeeCsvService;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.XMLStreamWriter;

/**
 * Chapter 1 benchmark (TV1-06): compares UTF-8 file size and parsing time of the exact same
 * employee dataset serialized to CSV (RFC 4180 + UTF-8 BOM), JSON (Gson compact UTF-8), and XML
 * (JDK StAX UTF-8).
 *
 * <p>Methodology guarantees:</p>
 * <ul>
 *   <li>Dataset generation and file export happen strictly outside the parse timing window.</li>
 *   <li>All three formats apply the exact same timing boundary: opening the UTF-8 file on disk,
 *       reading bytes/characters from disk, parsing into {@code List<EmployeeRecord>}, and closing
 *       the stream (disk read included consistently for CSV, JSON, and XML).</li>
 *   <li>After each run (outside the timer), the parsed list is verified record-by-record and
 *       field-by-field against the original dataset, including Vietnamese diacritics, commas,
 *       double quotes, and XML special characters ({@code &}, {@code <}, {@code >}).</li>
 * </ul>
 */
public class FormatBenchmark {

    public static final int DEFAULT_RECORD_COUNT = 10_000;
    public static final int DEFAULT_WARMUP_RUNS = 5;
    public static final int DEFAULT_MEASURED_RUNS = 7;
    public static final double BYTES_PER_KB = 1024.0;
    public static final String UNIT_CONVENTION =
            "1 KB = 1.024 byte (KiB); thời gian đo bằng System.nanoTime() quy đổi ms = ns / 1_000_000.0";
    public static final String DISK_READ_SCOPE =
            "CÓ tính thời gian đọc đĩa UTF-8 (mở tệp -> đọc đĩa -> phân tích cú pháp -> đóng luồng), áp dụng nhất quán cho cả CSV, JSON và XML.";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type DTO_LIST_TYPE = new TypeToken<List<EmployeeDto>>() { }.getType();
    private static final String CSV_CRLF = "\r\n";

    private static final String[] SAMPLE_NAMES = {
        "Nguyễn An",
        "Trần \"Minh\", Hà",
        "Lê Hoàng & Đặng <Phúc>",
        "Phạm Thị Ngọc Ánh",
        "Vũ \"Quang\", Đức Anh",
        "Đỗ Thúy Quỳnh — Kỹ thuật",
        "Bùi Văn 'Kiên' & Cộng sự",
        "Hoàng Minh Tú, Tổ 2"
    };

    private static final String[] SAMPLE_PASS_HASHES = {
        "pbkdf2_sha256$600000$000102030405060708090a0b0c0d0e0f$1111111111111111111111111111111111111111111111111111111111111111",
        "pbkdf2_sha256$600000$101112131415161718191a1b1c1d1e1f$2222222222222222222222222222222222222222222222222222222222222222",
        "pbkdf2_sha256$600000$202122232425262728292a2b2c2d2e2f$3333333333333333333333333333333333333333333333333333333333333333",
        "pbkdf2_sha256$600000$303132333435363738393a3b3c3d3e3f$4444444444444444444444444444444444444444444444444444444444444444",
        "pbkdf2_sha256$600000$404142434445464748494a4b4c4d4e4f$5555555555555555555555555555555555555555555555555555555555555555"
    };

    private static final String[] ROLES = {
        "Biên tập",
        "Kỹ thuật",
        "Kiểm duyệt"
    };

    /**
     * Generates a deterministic dataset of {@code recordCount} valid Vietnamese employee records
     * containing diacritics, commas, double quotes, and XML reserved characters.
     */
    public static List<EmployeeRecord> generateEmployeeDataset(int recordCount) {
        if (recordCount < 1) {
            throw new IllegalArgumentException("recordCount phải >= 1");
        }
        List<EmployeeRecord> list = new ArrayList<>(recordCount);
        for (int i = 0; i < recordCount; i++) {
            String id = String.format(Locale.ROOT, "NV%05d", i + 1);
            String baseName = SAMPLE_NAMES[i % SAMPLE_NAMES.length];
            String fullName = (i < SAMPLE_NAMES.length) ? baseName : (baseName + " #" + (i + 1));
            String passHash = SAMPLE_PASS_HASHES[i % SAMPLE_PASS_HASHES.length];
            String role = ROLES[i % ROLES.length];
            list.add(new EmployeeRecord(
                    EmployeeCsvService.validateRequiredText(id, "Mã nhân viên"),
                    EmployeeCsvService.validateRequiredText(fullName, "Họ và tên"),
                    EmployeeCsvService.validatePasswordHash(passHash),
                    EmployeeCsvService.validateRole(role)
            ));
        }
        return Collections.unmodifiableList(list);
    }

    /**
     * Exports the employee list to UTF-8 CSV with BOM ({@code EF BB BF}) and RFC 4180 escaping.
     */
    public static void writeCsv(List<EmployeeRecord> records, Path targetFile) throws IOException {
        Objects.requireNonNull(records, "records must not be null");
        Objects.requireNonNull(targetFile, "targetFile must not be null");
        ensureParentDir(targetFile);
        try (OutputStream out = Files.newOutputStream(targetFile)) {
            out.write(EmployeeCsvService.UTF8_BOM);
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
                writer.write(EmployeeCsvService.CSV_HEADER_LINE);
                writer.write(CSV_CRLF);
                for (EmployeeRecord rec : records) {
                    writer.write(EmployeeCsvService.formatCsvRow(rec));
                    writer.write(CSV_CRLF);
                }
            }
        }
    }

    /**
     * Parses UTF-8 CSV from disk using RFC 4180 line parsing (stripping optional UTF-8 BOM and header).
     */
    public static List<EmployeeRecord> readCsv(Path csvFile) throws IOException {
        Objects.requireNonNull(csvFile, "csvFile must not be null");
        List<EmployeeRecord> result = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(csvFile, StandardCharsets.UTF_8)) {
            String line;
            boolean firstLine = true;
            int lineNum = 0;
            while ((line = reader.readLine()) != null) {
                lineNum++;
                if (firstLine) {
                    firstLine = false;
                    if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                        line = line.substring(1);
                    }
                    if (line.isEmpty()) {
                        continue;
                    }
                    List<String> header = EmployeeCsvService.parseCsvLine(line);
                    if (header.equals(EmployeeCsvService.CSV_HEADERS)) {
                        continue;
                    }
                }
                if (line.isEmpty()) {
                    continue;
                }
                List<String> cols = EmployeeCsvService.parseCsvLine(line);
                if (cols.size() != 4) {
                    throw new IOException("Dòng CSV " + lineNum + " có " + cols.size() + " cột (cần 4).");
                }
                result.add(new EmployeeRecord(cols.get(0), cols.get(1), cols.get(2), cols.get(3)));
            }
        }
        return result;
    }

    /**
     * Exports the employee list to compact UTF-8 JSON using Gson.
     */
    public static void writeJson(List<EmployeeRecord> records, Path targetFile) throws IOException {
        Objects.requireNonNull(records, "records must not be null");
        Objects.requireNonNull(targetFile, "targetFile must not be null");
        ensureParentDir(targetFile);
        List<EmployeeDto> dtos = new ArrayList<>(records.size());
        for (EmployeeRecord rec : records) {
            dtos.add(EmployeeDto.fromRecord(rec));
        }
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            GSON.toJson(dtos, DTO_LIST_TYPE, writer);
        }
    }

    /**
     * Parses UTF-8 JSON from disk using Gson.
     */
    public static List<EmployeeRecord> readJson(Path jsonFile) throws IOException {
        Objects.requireNonNull(jsonFile, "jsonFile must not be null");
        try (BufferedReader reader = Files.newBufferedReader(jsonFile, StandardCharsets.UTF_8)) {
            List<EmployeeDto> dtos = GSON.fromJson(reader, DTO_LIST_TYPE);
            if (dtos == null) {
                return List.of();
            }
            List<EmployeeRecord> result = new ArrayList<>(dtos.size());
            for (EmployeeDto dto : dtos) {
                if (dto == null || dto.maNhanVien == null || dto.hoVaTen == null
                        || dto.pass == null || dto.vaiTro == null) {
                    throw new IOException("Phần tử JSON thiếu trường nhân sự bắt buộc.");
                }
                result.add(dto.toRecord());
            }
            return result;
        }
    }

    /**
     * Exports the employee list to UTF-8 XML using JDK StAX {@link XMLStreamWriter}.
     */
    public static void writeXml(List<EmployeeRecord> records, Path targetFile) throws IOException {
        Objects.requireNonNull(records, "records must not be null");
        Objects.requireNonNull(targetFile, "targetFile must not be null");
        ensureParentDir(targetFile);
        XMLOutputFactory factory = XMLOutputFactory.newInstance();
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            XMLStreamWriter xml = factory.createXMLStreamWriter(writer);
            try {
                xml.writeStartDocument("UTF-8", "1.0");
                xml.writeCharacters("\n");
                xml.writeStartElement("employees");
                xml.writeCharacters("\n");
                for (EmployeeRecord rec : records) {
                    xml.writeStartElement("employee");
                    writeXmlElement(xml, "maNhanVien", rec.getEmployeeId());
                    writeXmlElement(xml, "hoVaTen", rec.getFullName());
                    writeXmlElement(xml, "pass", rec.getPass());
                    writeXmlElement(xml, "vaiTro", rec.getRole());
                    xml.writeEndElement();
                    xml.writeCharacters("\n");
                }
                xml.writeEndElement();
                xml.writeEndDocument();
                xml.flush();
            } finally {
                xml.close();
            }
        } catch (XMLStreamException ex) {
            throw new IOException("Lỗi ghi XML: " + ex.getMessage(), ex);
        }
    }

    /**
     * Parses UTF-8 XML from disk using JDK StAX {@link XMLStreamReader} with XXE disabled and
     * coalescing enabled.
     */
    public static List<EmployeeRecord> readXml(Path xmlFile) throws IOException {
        Objects.requireNonNull(xmlFile, "xmlFile must not be null");
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);

        List<EmployeeRecord> result = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(xmlFile, StandardCharsets.UTF_8)) {
            XMLStreamReader xml = factory.createXMLStreamReader(reader);
            try {
                String currentTag = null;
                String maNhanVien = null;
                String hoVaTen = null;
                String pass = null;
                String vaiTro = null;
                StringBuilder textBuf = new StringBuilder();

                while (xml.hasNext()) {
                    int event = xml.next();
                    switch (event) {
                        case XMLStreamConstants.START_ELEMENT -> {
                            String name = xml.getLocalName();
                            if ("employee".equals(name)) {
                                maNhanVien = null;
                                hoVaTen = null;
                                pass = null;
                                vaiTro = null;
                                currentTag = null;
                            } else if ("maNhanVien".equals(name) || "hoVaTen".equals(name)
                                    || "pass".equals(name) || "vaiTro".equals(name)) {
                                currentTag = name;
                                textBuf.setLength(0);
                            }
                        }
                        case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                            if (currentTag != null) {
                                textBuf.append(xml.getText());
                            }
                        }
                        case XMLStreamConstants.END_ELEMENT -> {
                            String name = xml.getLocalName();
                            if ("maNhanVien".equals(name)) {
                                maNhanVien = textBuf.toString();
                                currentTag = null;
                            } else if ("hoVaTen".equals(name)) {
                                hoVaTen = textBuf.toString();
                                currentTag = null;
                            } else if ("pass".equals(name)) {
                                pass = textBuf.toString();
                                currentTag = null;
                            } else if ("vaiTro".equals(name)) {
                                vaiTro = textBuf.toString();
                                currentTag = null;
                            } else if ("employee".equals(name)) {
                                if (maNhanVien == null || hoVaTen == null || pass == null || vaiTro == null) {
                                    throw new IOException("Phần tử <employee> thiếu trường bắt buộc trong XML.");
                                }
                                result.add(new EmployeeRecord(maNhanVien, hoVaTen, pass, vaiTro));
                            }
                        }
                        default -> {
                            // Ignore comments, whitespace outside tags, etc.
                        }
                    }
                }
            } finally {
                xml.close();
            }
        } catch (XMLStreamException ex) {
            throw new IOException("Lỗi phân tích XML: " + ex.getMessage(), ex);
        }
        return result;
    }

    /**
     * Runs the complete CSV/JSON/XML benchmark inside an isolated temporary directory under
     * {@code workRootDir}, verifying exact record-by-record equality on every run.
     */
    public BenchmarkReport runBenchmark(
            int recordCount,
            int warmupRuns,
            int measuredRuns,
            Path workRootDir,
            boolean keepGeneratedFiles
    ) throws IOException {
        return runBenchmark(recordCount, warmupRuns, measuredRuns, workRootDir, keepGeneratedFiles, null);
    }

    /** Ngoài dữ liệu sinh tự động, có thể đo đúng danh sách đã nhập ở câu 2. */
    public BenchmarkReport measureEmployees(List<EmployeeRecord> records, int warmupRuns,
            int measuredRuns, Path workRootDir) throws IOException {
        return runBenchmark(records.size(), warmupRuns, measuredRuns, workRootDir, false, List.copyOf(records));
    }

    private BenchmarkReport runBenchmark(int recordCount, int warmupRuns, int measuredRuns,
            Path workRootDir, boolean keepGeneratedFiles, List<EmployeeRecord> input) throws IOException {
        if (recordCount < 1) {
            throw new IllegalArgumentException("recordCount phải >= 1");
        }
        if (warmupRuns < 0) {
            throw new IllegalArgumentException("warmupRuns phải >= 0");
        }
        if (measuredRuns < 1) {
            throw new IllegalArgumentException("measuredRuns phải >= 1");
        }
        Objects.requireNonNull(workRootDir, "workRootDir must not be null");

        Path normalizedWorkRoot = workRootDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedWorkRoot);
        Path runDir = Files.createTempDirectory(normalizedWorkRoot, "format-bench-");

        try {
            // Phase 1: Dataset generation (strictly outside parse timing)
            long genStart = System.nanoTime();
            List<EmployeeRecord> expected = input != null ? input : generateEmployeeDataset(recordCount);
            double datasetGenerationMs = nanosToMillis(System.nanoTime() - genStart);

            // Phase 2: Export exact same list to CSV, JSON, XML (outside parse timing)
            Path csvFile = runDir.resolve("employees.csv");
            Path jsonFile = runDir.resolve("employees.json");
            Path xmlFile = runDir.resolve("employees.xml");

            long exportStart = System.nanoTime();
            writeCsv(expected, csvFile);
            writeJson(expected, jsonFile);
            writeXml(expected, xmlFile);
            double exportAllMs = nanosToMillis(System.nanoTime() - exportStart);

            long csvBytes = Files.size(csvFile);
            long jsonBytes = Files.size(jsonFile);
            long xmlBytes = Files.size(xmlFile);

            // Phase 3: Warmup runs (interleaved, discarded from statistics, still verified)
            for (int w = 0; w < warmupRuns; w++) {
                verifyMatches("CSV", expected, readCsv(csvFile));
                verifyMatches("JSON", expected, readJson(jsonFile));
                verifyMatches("XML", expected, readXml(xmlFile));
            }

            // Phase 4: Measured runs (interleaved CSV -> JSON -> XML; verification outside timer)
            List<Double> csvTimes = new ArrayList<>(measuredRuns);
            List<Double> jsonTimes = new ArrayList<>(measuredRuns);
            List<Double> xmlTimes = new ArrayList<>(measuredRuns);

            for (int r = 0; r < measuredRuns; r++) {
                long t0 = System.nanoTime();
                List<EmployeeRecord> parsedCsv = readCsv(csvFile);
                double csvMs = nanosToMillis(System.nanoTime() - t0);
                verifyMatches("CSV", expected, parsedCsv);
                csvTimes.add(csvMs);

                long t1 = System.nanoTime();
                List<EmployeeRecord> parsedJson = readJson(jsonFile);
                double jsonMs = nanosToMillis(System.nanoTime() - t1);
                verifyMatches("JSON", expected, parsedJson);
                jsonTimes.add(jsonMs);

                long t2 = System.nanoTime();
                List<EmployeeRecord> parsedXml = readXml(xmlFile);
                double xmlMs = nanosToMillis(System.nanoTime() - t2);
                verifyMatches("XML", expected, parsedXml);
                xmlTimes.add(xmlMs);
            }

            Map<String, FormatMetrics> metrics = new LinkedHashMap<>();
            metrics.put("CSV", FormatMetrics.of("CSV (RFC 4180 + UTF-8 BOM)", csvBytes, csvTimes, true));
            metrics.put("JSON", FormatMetrics.of("JSON (Gson UTF-8 compact)", jsonBytes, jsonTimes, true));
            metrics.put("XML", FormatMetrics.of("XML (JDK StAX UTF-8)", xmlBytes, xmlTimes, true));

            return new BenchmarkReport(
                    recordCount,
                    warmupRuns,
                    measuredRuns,
                    datasetGenerationMs,
                    exportAllMs,
                    true,
                    Collections.unmodifiableMap(metrics),
                    captureEnvironmentInfo(),
                    keepGeneratedFiles ? runDir : null
            );
        } finally {
            if (!keepGeneratedFiles) {
                deleteDirectoryQuietly(runDir);
            }
        }
    }

    /**
     * Writes raw per-run CSV data and a Markdown summary table for the given report.
     */
    public static void writeReportFiles(BenchmarkReport report, Path outDir, String commandUsed)
            throws IOException {
        Objects.requireNonNull(report, "report must not be null");
        Objects.requireNonNull(outDir, "outDir must not be null");
        Path normalizedOut = outDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOut);

        Path rawCsv = normalizedOut.resolve("format_benchmark_raw.csv");
        try (OutputStream out = Files.newOutputStream(rawCsv)) {
            out.write(EmployeeCsvService.UTF8_BOM);
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
                w.write("Format,Run,ParseMs,FileBytes,FileKB,RecordCount,DataMatched");
                w.write(CSV_CRLF);
                for (Map.Entry<String, FormatMetrics> entry : report.metrics().entrySet()) {
                    String fmt = entry.getKey();
                    FormatMetrics m = entry.getValue();
                    for (int i = 0; i < m.rawParseTimesMs().size(); i++) {
                        w.write(String.format(
                                Locale.ROOT,
                                "%s,%d,%.3f,%d,%.3f,%d,%s%s",
                                fmt,
                                i + 1,
                                m.rawParseTimesMs().get(i),
                                m.fileBytes(),
                                m.fileKb(),
                                report.recordCount(),
                                m.dataMatched(),
                                CSV_CRLF
                        ));
                    }
                }
            }
        }

        Path summaryMd = normalizedOut.resolve("format_benchmark_summary.md");
        Files.writeString(summaryMd, formatMarkdownSummary(report, commandUsed), StandardCharsets.UTF_8);
    }

    /**
     * Formats a Markdown report containing environment info, summary table, raw run timings,
     * unit conventions, and observations derived strictly from the measured results.
     */
    public static String formatMarkdownSummary(BenchmarkReport report, String commandUsed) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Kết quả thực nghiệm Chương 1 · So sánh CSV, JSON, XML (TV1-06)\n\n");
        sb.append("- **Thời điểm chạy:** `").append(report.environment().timestamp()).append("`\n");
        sb.append("- **Máy & HĐH:** `").append(report.environment().osName())
                .append(" ").append(report.environment().osVersion())
                .append(" (").append(report.environment().osArch()).append(")`, ")
                .append(report.environment().availableProcessors()).append(" luồng CPU\n");
        sb.append("- **JDK:** `").append(report.environment().javaVersion())
                .append("` (`").append(report.environment().javaVendor()).append("`)\n");
        sb.append("- **Dữ liệu đo:** `").append(report.recordCount())
                .append("` bản ghi nhân sự tiếng Việt có dấu, dấu phẩy, nháy kép và ký tự đặc biệt XML (`&`, `<`, `>`), xuất từ **cùng một danh sách** sang UTF-8\n");
        sb.append("- **Cấu hình lượt đo:** `").append(report.warmupRuns())
                .append("` lượt khởi động (loại bỏ) + `").append(report.measuredRuns())
                .append("` lượt đo thực tế xen kẽ (CSV → JSON → XML)\n");
        sb.append("- **Tách sinh dữ liệu:** Sinh dữ liệu `")
                .append(String.format(Locale.ROOT, "%.3f", report.datasetGenerationMs()))
                .append(" ms`, xuất cả 3 tệp `")
                .append(String.format(Locale.ROOT, "%.3f", report.exportAllMs()))
                .append(" ms` (tách hoàn toàn khỏi thời gian parse)\n");
        sb.append("- **Phạm vi đo parse:** ").append(DISK_READ_SCOPE).append("\n");
        sb.append("- **Quy ước đơn vị:** ").append(UNIT_CONVENTION).append("\n");
        if (commandUsed != null && !commandUsed.isBlank()) {
            sb.append("- **Lệnh chạy:** `").append(commandUsed).append("`\n");
        }
        sb.append("\n## Bảng tổng hợp\n\n");
        sb.append("| Định dạng | Số bản ghi | Dung lượng (byte) | Dung lượng (KB) | Min (ms) | Trung vị (ms) | Trung bình (ms) | Max (ms) | Khớp dữ liệu |\n");
        sb.append("|---|---:|---:|---:|---:|---:|---:|---:|---|\n");
        for (FormatMetrics m : report.metrics().values()) {
            sb.append(String.format(
                    Locale.ROOT,
                    "| %s | %d | %d | %.2f | %.3f | %.3f | %.3f | %.3f | %s |\n",
                    m.label(),
                    report.recordCount(),
                    m.fileBytes(),
                    m.fileKb(),
                    m.minMs(),
                    m.medianMs(),
                    m.meanMs(),
                    m.maxMs(),
                    m.dataMatched() ? "KHỚP 100%" : "SAI LỆCH"
            ));
        }

        sb.append("\n## Số liệu thô từng lượt parse (ms)\n\n");
        sb.append("| Định dạng |");
        for (int i = 1; i <= report.measuredRuns(); i++) {
            sb.append(" Lượt ").append(i).append(" |");
        }
        sb.append(" Trung vị (ms) |\n|---|");
        for (int i = 1; i <= report.measuredRuns(); i++) {
            sb.append("---:|");
        }
        sb.append("---:|\n");

        for (Map.Entry<String, FormatMetrics> entry : report.metrics().entrySet()) {
            FormatMetrics m = entry.getValue();
            sb.append("| ").append(entry.getKey()).append(" |");
            for (Double ms : m.rawParseTimesMs()) {
                sb.append(String.format(Locale.ROOT, " %.3f |", ms));
            }
            sb.append(String.format(Locale.ROOT, " %.3f |\n", m.medianMs()));
        }

        // Observations computed strictly from actual measured numbers
        FormatMetrics smallest = report.metrics().values().stream()
                .min(Comparator.comparingLong(FormatMetrics::fileBytes)).orElseThrow();
        FormatMetrics largest = report.metrics().values().stream()
                .max(Comparator.comparingLong(FormatMetrics::fileBytes)).orElseThrow();
        FormatMetrics fastest = report.metrics().values().stream()
                .min(Comparator.comparingDouble(FormatMetrics::medianMs)).orElseThrow();
        FormatMetrics slowest = report.metrics().values().stream()
                .max(Comparator.comparingDouble(FormatMetrics::medianMs)).orElseThrow();

        double sizeFactor = (smallest.fileBytes() > 0)
                ? ((double) largest.fileBytes() / smallest.fileBytes())
                : 1.0;
        double speedFactor = (fastest.medianMs() > 0.0)
                ? (slowest.medianMs() / fastest.medianMs())
                : 1.0;

        sb.append("\n## Nhận xét từ số liệu thực tế\n\n");
        sb.append(String.format(
                Locale.ROOT,
                "- **Kích thước tệp:** `%s` nhỏ nhất (`%d` byte ≈ `%.2f` KB) và `%s` lớn nhất (`%d` byte ≈ `%.2f` KB, gấp `%.2f` lần) do khác biệt về chi phí lặp tên khóa/thẻ đánh dấu trên mỗi bản ghi.\n",
                smallest.label(), smallest.fileBytes(), smallest.fileKb(),
                largest.label(), largest.fileBytes(), largest.fileKb(), sizeFactor
        ));
        sb.append(String.format(
                Locale.ROOT,
                "- **Tốc độ đọc + phân tích (trung vị %d lượt):** `%s` có trung vị thấp nhất (`%.3f` ms), trong khi `%s` có trung vị cao nhất (`%.3f` ms, chậm hơn khoảng `%.2f` lần trong cấu hình đo hiện tại).\n",
                report.measuredRuns(),
                fastest.label(), fastest.medianMs(),
                slowest.label(), slowest.medianMs(), speedFactor
        ));
        sb.append("- **Tính toàn vẹn dữ liệu:** Cả 3 định dạng đều đọc lại khớp 100% số dòng và từng trường (gồm dấu tiếng Việt, dấu phẩy, nháy kép và ký tự đặc biệt XML).\n");
        return sb.toString();
    }

    public static double computeMedian(List<Double> values) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("values must not be empty");
        }
        double[] sorted = new double[values.size()];
        for (int i = 0; i < values.size(); i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        if (sorted.length % 2 == 1) {
            return sorted[mid];
        }
        return (sorted[mid - 1] + sorted[mid]) / 2.0;
    }

    public static double computeMean(List<Double> values) {
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.size();
    }

    private static void verifyMatches(String format, List<EmployeeRecord> expected, List<EmployeeRecord> actual) {
        if (expected.size() != actual.size()) {
            throw new IllegalStateException(String.format(
                    "Sai số bản ghi khi đọc %s: dự kiến %d, thực tế %d",
                    format, expected.size(), actual.size()
            ));
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).equals(actual.get(i))) {
                throw new IllegalStateException(String.format(
                        "Sai dữ liệu khi đọc %s ở bản ghi #%d: dự kiến=%s, thực tế=%s",
                        format, i + 1, expected.get(i), actual.get(i)
                ));
            }
        }
    }

    private static void writeXmlElement(XMLStreamWriter xml, String tag, String value)
            throws XMLStreamException {
        xml.writeStartElement(tag);
        xml.writeCharacters(value);
        xml.writeEndElement();
    }

    private static void ensureParentDir(Path file) throws IOException {
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private static double nanosToMillis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup of temp benchmark files.
        }
    }

    private static EnvironmentInfo captureEnvironmentInfo() {
        return new EnvironmentInfo(
                OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                System.getProperty("os.name", "unknown"),
                System.getProperty("os.version", "unknown"),
                System.getProperty("os.arch", "unknown"),
                System.getProperty("java.version", "unknown"),
                System.getProperty("java.vendor", "unknown"),
                Runtime.getRuntime().availableProcessors()
        );
    }

    private static final class EmployeeDto {
        String maNhanVien;
        String hoVaTen;
        String pass;
        String vaiTro;

        static EmployeeDto fromRecord(EmployeeRecord r) {
            EmployeeDto dto = new EmployeeDto();
            dto.maNhanVien = r.getEmployeeId();
            dto.hoVaTen = r.getFullName();
            dto.pass = r.getPass();
            dto.vaiTro = r.getRole();
            return dto;
        }

        EmployeeRecord toRecord() {
            return new EmployeeRecord(maNhanVien, hoVaTen, pass, vaiTro);
        }
    }

    public record EnvironmentInfo(
            String timestamp,
            String osName,
            String osVersion,
            String osArch,
            String javaVersion,
            String javaVendor,
            int availableProcessors
    ) { }

    public record FormatMetrics(
            String label,
            long fileBytes,
            double fileKb,
            List<Double> rawParseTimesMs,
            double minMs,
            double medianMs,
            double meanMs,
            double maxMs,
            boolean dataMatched
    ) {
        static FormatMetrics of(String label, long fileBytes, List<Double> rawTimes, boolean matched) {
            double min = rawTimes.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
            double max = rawTimes.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            return new FormatMetrics(
                    label,
                    fileBytes,
                    fileBytes / BYTES_PER_KB,
                    List.copyOf(rawTimes),
                    min,
                    computeMedian(rawTimes),
                    computeMean(rawTimes),
                    max,
                    matched
            );
        }
    }

    public record BenchmarkReport(
            int recordCount,
            int warmupRuns,
            int measuredRuns,
            double datasetGenerationMs,
            double exportAllMs,
            boolean includesDiskRead,
            Map<String, FormatMetrics> metrics,
            EnvironmentInfo environment,
            Path retainedWorkDir
    ) { }

    /**
     * CLI entry point for Chapter 1 CSV/JSON/XML benchmark.
     *
     * <p>Usage:</p>
     * <pre>
     *   FormatBenchmark [--records &lt;n&gt;] [--warmup &lt;n&gt;] [--runs &lt;n&gt;] [--work-dir &lt;dir&gt;] [--out-dir &lt;dir&gt;] [--keep-files]
     * </pre>
     */
    public static void main(String[] args) {
        PrintStream utf8Out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream utf8Err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        int exitCode = runCli(args, utf8Out, utf8Err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    public static int runCli(String[] args, PrintStream out, PrintStream err) {
        int records = DEFAULT_RECORD_COUNT;
        int warmup = DEFAULT_WARMUP_RUNS;
        int runs = DEFAULT_MEASURED_RUNS;
        Path workDir = Path.of(System.getProperty("java.io.tmpdir"), "cinevault-format-bench");
        boolean workDirSpecified = false;
        Path outDir = null;
        boolean keepFiles = false;

        try {
            if (args != null) {
                for (int i = 0; i < args.length; i++) {
                    switch (args[i]) {
                        case "--help", "-h" -> {
                            printUsage(out);
                            return 0;
                        }
                        case "--records" -> records = parseNextInt(args, ++i, "--records");
                        case "--warmup" -> warmup = parseNextInt(args, ++i, "--warmup");
                        case "--runs" -> runs = parseNextInt(args, ++i, "--runs");
                        case "--work-dir" -> {
                            workDir = Path.of(parseNextString(args, ++i, "--work-dir"));
                            workDirSpecified = true;
                        }
                        case "--out-dir" -> outDir = Path.of(parseNextString(args, ++i, "--out-dir"));
                        case "--keep-files" -> keepFiles = true;
                        default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + args[i]);
                    }
                }
            }

            StringBuilder cmdBuilder = new StringBuilder(
                    "java -cp \"target\\classes;$env:USERPROFILE\\.m2\\repository\\com\\google\\code\\gson\\gson\\2.11.0\\gson-2.11.0.jar\" "
                            + "com.cinevault.benchmark.FormatBenchmark --records " + records
                            + " --warmup " + warmup + " --runs " + runs
            );
            if (workDirSpecified) {
                cmdBuilder.append(" --work-dir ").append(quotePowerShellArg(workDir.toString()));
            }
            if (outDir != null) {
                cmdBuilder.append(" --out-dir ").append(quotePowerShellArg(outDir.toString()));
            }
            if (keepFiles) {
                cmdBuilder.append(" --keep-files");
            }
            String cmdDesc = cmdBuilder.toString();

            FormatBenchmark benchmark = new FormatBenchmark();
            BenchmarkReport report = benchmark.runBenchmark(records, warmup, runs, workDir, keepFiles);

            out.println(formatMarkdownSummary(report, cmdDesc));
            if (outDir != null) {
                writeReportFiles(report, outDir, cmdDesc);
                out.println("[SAVED] Raw CSV: " + outDir.toAbsolutePath().normalize().resolve("format_benchmark_raw.csv"));
                out.println("[SAVED] Summary: " + outDir.toAbsolutePath().normalize().resolve("format_benchmark_summary.md"));
            }
            return 0;
        } catch (IOException | IllegalArgumentException | IllegalStateException ex) {
            err.println("Lỗi chạy FormatBenchmark: " + ex.getMessage());
            return 1;
        }
    }

    static String quotePowerShellArg(String value) {
        if (value == null || value.isEmpty()) {
            return "''";
        }
        boolean needsQuoting = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isWhitespace(ch) || "'\"()&;$,{}|<>`".indexOf(ch) >= 0) {
                needsQuoting = true;
                break;
            }
        }
        if (!needsQuoting) {
            return value;
        }
        return "'" + value.replace("'", "''") + "'";
    }

    private static int parseNextInt(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Thiếu giá trị số cho " + flag);
        }
        return Integer.parseInt(args[idx]);
    }

    private static String parseNextString(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Thiếu giá trị cho " + flag);
        }
        return args[idx];
    }

    private static void printUsage(PrintStream out) {
        out.println("Cách dùng FormatBenchmark:");
        out.println("  FormatBenchmark [--records <n>] [--warmup <n>] [--runs <n>] [--work-dir <dir>] [--out-dir <dir>] [--keep-files]");
    }
}
