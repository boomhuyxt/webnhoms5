package com.cinevault.benchmark;

import com.cinevault.core.EmployeeCsvService;
import com.cinevault.core.VideoCipherService;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Chapter 6 benchmark (TV1-07): evaluates GZIP compression/decompression on a CineVault
 * {@code .vault} file and compares direct {@link FileOutputStream} vs
 * {@link BufferedOutputStream} (Batch I/O) using fixed 100-byte chunks on the same disk.
 *
 * <p>Methodology guarantees:</p>
 * <ul>
 *   <li>Input {@code .vault} file is never modified; all benchmark outputs are written inside an
 *       isolated per-run temporary folder on the same drive/directory and cleaned up afterward.</li>
 *   <li>GZIP compression writes a separate {@code .gz} file, decompresses back, and verifies
 *       byte-for-byte identity ({@code Files.mismatch == -1}) outside the timer. Exact measured
 *       sizes and ratios are preserved even if the compressed file is larger than the original.</li>
 *   <li>Direct {@code FileOutputStream} and {@code BufferedOutputStream} read the exact same input
 *       in 100-byte chunks via {@code FileInputStream}, write on the same drive, time strictly from
 *       stream open through stream close, and verify output equality outside the timer.</li>
 * </ul>
 */
public class GzipBatchBenchmark {

    public static final Path DEFAULT_VAULT_FILE = Path.of("shared_data", "sample_cinevault.vault");
    public static final int IO_CHUNK_SIZE = VideoCipherService.CHUNK_SIZE; // 100 bytes
    public static final int DEFAULT_BUFFERED_SIZE = 8192;
    public static final int DEFAULT_GZIP_BUFFER_SIZE = 8192;
    public static final int DEFAULT_WARMUP_RUNS = 5;
    public static final int DEFAULT_MEASURED_RUNS = 7;
    public static final double BYTES_PER_KB = 1024.0;
    public static final String UNIT_CONVENTION =
            "1 KB = 1.024 byte (KiB); thời gian đo bằng System.nanoTime() từ lúc mở đến khi đóng luồng (ms = ns / 1_000_000.0)";
    public static final String RAW_CSV_FILE_NAME = "gzip_batch_raw.csv";
    public static final String SUMMARY_MD_FILE_NAME = "gzip_batch_summary.md";

    private static final String CSV_CRLF = "\r\n";

    /**
     * Runs both GZIP and Direct-vs-Buffered Batch I/O benchmarks on {@code inputVaultFile}.
     *
     * @param inputVaultFile source {@code .vault} file (never modified)
     * @param workRootDir    parent directory for temporary outputs (null defaults to input parent dir
     *                       so reads and writes stay on the same drive)
     * @param warmupRuns     number of warmup iterations discarded from statistics ({@code >= 0})
     * @param measuredRuns   number of measured iterations ({@code >= 1}, recommended {@code >= 5})
     * @param bufferedSize   buffer size in bytes for {@link BufferedOutputStream} ({@code >= 1})
     * @param gzipBufferSize I/O buffer size in bytes for GZIP streaming ({@code >= 1})
     * @return complete immutable {@link BenchmarkReport}
     * @throws IOException if the input cannot be read, writing fails, or byte comparison mismatches
     */
    public BenchmarkReport runBenchmark(
            Path inputVaultFile,
            Path workRootDir,
            int warmupRuns,
            int measuredRuns,
            int bufferedSize,
            int gzipBufferSize
    ) throws IOException {
        Path normalizedInput = validateReadableFile(inputVaultFile);
        if (warmupRuns < 0) {
            throw new IllegalArgumentException("warmupRuns phải >= 0");
        }
        if (measuredRuns < 1) {
            throw new IllegalArgumentException("measuredRuns phải >= 1");
        }
        if (bufferedSize < 1) {
            throw new IllegalArgumentException("bufferedSize phải >= 1");
        }
        if (gzipBufferSize < 1) {
            throw new IllegalArgumentException("gzipBufferSize phải >= 1");
        }

        Path effectiveWorkRoot = (workRootDir != null)
                ? workRootDir.toAbsolutePath().normalize()
                : (normalizedInput.getParent() != null
                        ? normalizedInput.getParent()
                        : Path.of(".").toAbsolutePath().normalize());
        if (Files.exists(effectiveWorkRoot) && !Files.isDirectory(effectiveWorkRoot)) {
            throw new IllegalArgumentException("Thư mục làm việc tạm không phải là thư mục: " + effectiveWorkRoot);
        }
        Files.createDirectories(effectiveWorkRoot);
        Path runDir = Files.createTempDirectory(effectiveWorkRoot, ".cinevault-ch6-bench-");

        try {
            long originalBytes = Files.size(normalizedInput);
            Path gzFile = runDir.resolve(normalizedInput.getFileName() + ".gz");
            Path gunzipFile = runDir.resolve(normalizedInput.getFileName() + ".gunzip");
            Path directOut = runDir.resolve("direct_100b.out");
            Path bufferedOut = runDir.resolve("buffered_100b.out");

            // --- Part 1: GZIP warmup ---
            for (int w = 0; w < warmupRuns; w++) {
                gzipCompress(normalizedInput, gzFile, gzipBufferSize);
                gzipDecompress(gzFile, gunzipFile, gzipBufferSize);
                verifyIdentical("GZIP warmup", normalizedInput, gunzipFile);
            }

            // --- Part 1: GZIP measured runs ---
            List<Double> gzipCompressMs = new ArrayList<>(measuredRuns);
            List<Double> gzipDecompressMs = new ArrayList<>(measuredRuns);
            long compressedBytes = -1L;

            for (int r = 0; r < measuredRuns; r++) {
                long cStart = System.nanoTime();
                gzipCompress(normalizedInput, gzFile, gzipBufferSize);
                double cMs = nanosToMillis(System.nanoTime() - cStart);
                long currentGzBytes = Files.size(gzFile);
                if (compressedBytes < 0L) {
                    compressedBytes = currentGzBytes;
                } else if (compressedBytes != currentGzBytes) {
                    // Keep deterministic record; GZIP output for identical input is constant.
                    compressedBytes = currentGzBytes;
                }
                gzipCompressMs.add(cMs);

                long dStart = System.nanoTime();
                gzipDecompress(gzFile, gunzipFile, gzipBufferSize);
                double dMs = nanosToMillis(System.nanoTime() - dStart);
                gzipDecompressMs.add(dMs);

                // Strictly outside timing window
                verifyIdentical("GZIP run " + (r + 1), normalizedInput, gunzipFile);
            }

            double sizeRatioPercent = (originalBytes == 0L)
                    ? Double.NaN
                    : (compressedBytes * 100.0 / originalBytes);
            double savingPercent = (originalBytes == 0L)
                    ? Double.NaN
                    : ((originalBytes - compressedBytes) * 100.0 / originalBytes);

            GzipMetrics gzipMetrics = new GzipMetrics(
                    originalBytes,
                    originalBytes / BYTES_PER_KB,
                    compressedBytes,
                    compressedBytes / BYTES_PER_KB,
                    compressedBytes - originalBytes,
                    sizeRatioPercent,
                    savingPercent,
                    gzipBufferSize,
                    TimingSummary.of(gzipCompressMs),
                    TimingSummary.of(gzipDecompressMs),
                    true
            );

            // --- Part 2: Batch I/O warmup ---
            for (int w = 0; w < warmupRuns; w++) {
                copyDirect100ByteChunks(normalizedInput, directOut);
                copyBuffered100ByteChunks(normalizedInput, bufferedOut, bufferedSize);
                verifyIdentical("Batch warmup direct vs buffered", directOut, bufferedOut);
            }

            // --- Part 2: Batch I/O measured runs (interleaved on same disk) ---
            List<Double> directTimesMs = new ArrayList<>(measuredRuns);
            List<Double> bufferedTimesMs = new ArrayList<>(measuredRuns);

            for (int r = 0; r < measuredRuns; r++) {
                long directStart = System.nanoTime();
                copyDirect100ByteChunks(normalizedInput, directOut);
                double directMs = nanosToMillis(System.nanoTime() - directStart);
                directTimesMs.add(directMs);

                long bufferedStart = System.nanoTime();
                copyBuffered100ByteChunks(normalizedInput, bufferedOut, bufferedSize);
                double bufferedMs = nanosToMillis(System.nanoTime() - bufferedStart);
                bufferedTimesMs.add(bufferedMs);

                // Verify both outputs match each other and original strictly outside timer
                verifyIdentical("Batch run " + (r + 1) + " direct vs source", normalizedInput, directOut);
                verifyIdentical("Batch run " + (r + 1) + " buffered vs source", normalizedInput, bufferedOut);
                verifyIdentical("Batch run " + (r + 1) + " direct vs buffered", directOut, bufferedOut);
            }

            TimingSummary directSummary = TimingSummary.of(directTimesMs);
            TimingSummary bufferedSummary = TimingSummary.of(bufferedTimesMs);
            double speedupRatio = (bufferedSummary.medianMs() > 0.0)
                    ? (directSummary.medianMs() / bufferedSummary.medianMs())
                    : 0.0;

            BatchIoMetrics batchIoMetrics = new BatchIoMetrics(
                    originalBytes,
                    IO_CHUNK_SIZE,
                    bufferedSize,
                    directSummary,
                    bufferedSummary,
                    speedupRatio,
                    true
            );

            return new BenchmarkReport(
                    normalizedInput,
                    effectiveWorkRoot,
                    warmupRuns,
                    measuredRuns,
                    gzipMetrics,
                    batchIoMetrics,
                    captureEnvironmentInfo()
            );
        } finally {
            deleteDirectoryQuietly(runDir);
        }
    }

    /**
     * Compresses {@code source} to {@code gzTarget} using {@link GZIPOutputStream} and closes streams.
     */
    public static void gzipCompress(Path source, Path gzTarget, int bufferSize) throws IOException {
        validateDistinctSourceAndTarget(source, gzTarget);
        if (bufferSize < 1) {
            throw new IllegalArgumentException("bufferSize phải >= 1");
        }
        byte[] buffer = new byte[bufferSize];
        try (FileInputStream in = new FileInputStream(source.toFile());
             GZIPOutputStream gzOut = new GZIPOutputStream(new FileOutputStream(gzTarget.toFile()), bufferSize)) {
            int bytesRead;
            while ((bytesRead = in.read(buffer)) != -1) {
                gzOut.write(buffer, 0, bytesRead);
            }
        }
    }

    /**
     * Decompresses {@code gzSource} to {@code target} using {@link GZIPInputStream} and closes streams.
     */
    public static void gzipDecompress(Path gzSource, Path target, int bufferSize) throws IOException {
        validateDistinctSourceAndTarget(gzSource, target);
        if (bufferSize < 1) {
            throw new IllegalArgumentException("bufferSize phải >= 1");
        }
        byte[] buffer = new byte[bufferSize];
        try (GZIPInputStream gzIn = new GZIPInputStream(new FileInputStream(gzSource.toFile()), bufferSize);
             FileOutputStream out = new FileOutputStream(target.toFile())) {
            int bytesRead;
            while ((bytesRead = gzIn.read(buffer)) != -1) {
                out.write(buffer, 0, bytesRead);
            }
        }
    }

    /**
     * Copies {@code source} to {@code target} in fixed 100-byte chunks writing directly to
     * {@link FileOutputStream} (unbuffered writes) until both streams are closed.
     */
    public static long copyDirect100ByteChunks(Path source, Path target) throws IOException {
        validateDistinctSourceAndTarget(source, target);
        byte[] buffer = new byte[IO_CHUNK_SIZE];
        long total = 0L;
        try (FileInputStream in = new FileInputStream(source.toFile());
             FileOutputStream out = new FileOutputStream(target.toFile())) {
            int bytesRead;
            while ((bytesRead = readFullChunk(in, buffer)) > 0) {
                out.write(buffer, 0, bytesRead);
                total += bytesRead;
            }
        }
        return total;
    }

    /**
     * Copies {@code source} to {@code target} in fixed 100-byte chunks writing through
     * {@link BufferedOutputStream} (Batch I/O) with the given buffer size until both streams are closed.
     */
    public static long copyBuffered100ByteChunks(Path source, Path target, int bufferSize) throws IOException {
        validateDistinctSourceAndTarget(source, target);
        if (bufferSize < 1) {
            throw new IllegalArgumentException("bufferSize phải >= 1");
        }
        byte[] buffer = new byte[IO_CHUNK_SIZE];
        long total = 0L;
        try (FileInputStream in = new FileInputStream(source.toFile());
             BufferedOutputStream out = new BufferedOutputStream(
                     new FileOutputStream(target.toFile()), bufferSize)) {
            int bytesRead;
            while ((bytesRead = readFullChunk(in, buffer)) > 0) {
                out.write(buffer, 0, bytesRead);
                total += bytesRead;
            }
        }
        return total;
    }

    private static void validateDistinctSourceAndTarget(Path source, Path target) throws IOException {
        Path normSource = validateReadableFile(source);
        Objects.requireNonNull(target, "target must not be null");
        Path normTarget = target.toAbsolutePath().normalize();
        if (Files.isDirectory(normTarget)) {
            throw new IllegalArgumentException("Đường dẫn đích không được là thư mục: " + normTarget);
        }
        if (isSamePathOrFile(normSource, normTarget)) {
            throw new IllegalArgumentException(
                    "Đường dẫn đích không được trùng tệp nguồn để tránh làm rỗng nguồn: " + normTarget
            );
        }
    }

    private static void validateReportOutputDirectory(Path inputFile, Path outDir) throws IOException {
        Objects.requireNonNull(outDir, "outDir must not be null");
        Path normalizedOut = outDir.toAbsolutePath().normalize();
        if (Files.exists(normalizedOut) && !Files.isDirectory(normalizedOut)) {
            throw new IllegalArgumentException(
                    "Đường dẫn thư mục xuất báo cáo không phải là thư mục: " + normalizedOut
            );
        }
        Path rawCsv = normalizedOut.resolve(RAW_CSV_FILE_NAME).normalize();
        Path summaryMd = normalizedOut.resolve(SUMMARY_MD_FILE_NAME).normalize();
        validateDistinctReportFile(inputFile, rawCsv);
        validateDistinctReportFile(inputFile, summaryMd);
    }

    private static void validateDistinctReportFile(Path inputFile, Path reportFile) throws IOException {
        if (Files.isDirectory(reportFile)) {
            throw new IllegalArgumentException("Đường dẫn tệp báo cáo là một thư mục: " + reportFile);
        }
        if (inputFile != null && isSamePathOrFile(inputFile, reportFile)) {
            throw new IllegalArgumentException(
                    "Đường dẫn tệp báo cáo không được trùng tệp đầu vào để tránh ghi đè nguồn: " + reportFile
            );
        }
    }

    private static boolean isSamePathOrFile(Path first, Path second) throws IOException {
        Path normFirst = first.toAbsolutePath().normalize();
        Path normSecond = second.toAbsolutePath().normalize();
        if (normFirst.equals(normSecond)) {
            return true;
        }
        if (canonicalizePath(normFirst).equals(canonicalizePath(normSecond))) {
            return true;
        }
        if (Files.exists(normFirst) && Files.exists(normSecond)) {
            return Files.isSameFile(normFirst, normSecond);
        }
        return false;
    }

    private static Path canonicalizePath(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        List<Path> missingSegments = new ArrayList<>();
        Path cursor = normalized;
        while (cursor != null && !Files.exists(cursor)) {
            Path fileName = cursor.getFileName();
            if (fileName == null) {
                return normalized;
            }
            missingSegments.add(fileName);
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return normalized;
        }
        Path resolved = cursor.toRealPath();
        for (int i = missingSegments.size() - 1; i >= 0; i--) {
            resolved = resolved.resolve(missingSegments.get(i));
        }
        return resolved.normalize();
    }

    /**
     * Writes raw per-run CSV data and a Markdown summary table into {@code outDir}.
     *
     * <p>Refuses to overwrite {@link BenchmarkReport#inputVaultFile()} if either report path
     * resolves to the same path, symlink, or hardlink as the benchmark input file.</p>
     */
    public static void writeReportFiles(BenchmarkReport report, Path outDir, String commandUsed)
            throws IOException {
        Objects.requireNonNull(report, "report must not be null");
        Objects.requireNonNull(outDir, "outDir must not be null");
        validateReportOutputDirectory(report.inputVaultFile(), outDir);

        Path normalizedOut = outDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOut);

        Path rawCsv = normalizedOut.resolve(RAW_CSV_FILE_NAME);
        Path summaryMd = normalizedOut.resolve(SUMMARY_MD_FILE_NAME);
        Path stagingRaw = Files.createTempFile(normalizedOut, ".cinevault-gzip-raw-", ".tmp");
        Path stagingSummary = Files.createTempFile(normalizedOut, ".cinevault-gzip-summary-", ".tmp");
        boolean rawPublished = false;
        boolean summaryPublished = false;

        try {
            try (OutputStream out = Files.newOutputStream(stagingRaw)) {
                out.write(EmployeeCsvService.UTF8_BOM);
                try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
                    w.write("Experiment,Variant,Run,ElapsedMs,InputBytes,OutputBytes,ChunkBytes,BufferBytes,ByteMatch");
                    w.write(CSV_CRLF);

                    GzipMetrics gz = report.gzipMetrics();
                    writeRawRows(w, "GZIP", "GZIP_COMPRESS", gz.compressTiming().rawTimesMs(),
                            gz.originalBytes(), gz.compressedBytes(), gz.gzipBufferSize(), gz.gzipBufferSize(),
                            gz.roundTripByteMatched());
                    writeRawRows(w, "GZIP", "GZIP_DECOMPRESS", gz.decompressTiming().rawTimesMs(),
                            gz.compressedBytes(), gz.originalBytes(), gz.gzipBufferSize(), gz.gzipBufferSize(),
                            gz.roundTripByteMatched());

                    BatchIoMetrics bio = report.batchIoMetrics();
                    writeRawRows(w, "BATCH_IO", "FileOutputStream_Direct", bio.directTiming().rawTimesMs(),
                            bio.dataBytes(), bio.dataBytes(), bio.chunkSizeBytes(), 0,
                            bio.outputsByteMatched());
                    writeRawRows(w, "BATCH_IO", "BufferedOutputStream", bio.bufferedTiming().rawTimesMs(),
                            bio.dataBytes(), bio.dataBytes(), bio.chunkSizeBytes(), bio.bufferSizeBytes(),
                            bio.outputsByteMatched());
                }
            }

            Files.writeString(stagingSummary, formatMarkdownSummary(report, commandUsed), StandardCharsets.UTF_8);

            // Re-validate immediately before publishing in case input/report links changed concurrently.
            validateReportOutputDirectory(report.inputVaultFile(), normalizedOut);
            Files.move(stagingRaw, rawCsv, StandardCopyOption.REPLACE_EXISTING);
            rawPublished = true;
            Files.move(stagingSummary, summaryMd, StandardCopyOption.REPLACE_EXISTING);
            summaryPublished = true;
        } finally {
            if (!rawPublished) {
                Files.deleteIfExists(stagingRaw);
            }
            if (!summaryPublished) {
                Files.deleteIfExists(stagingSummary);
            }
        }
    }

    /**
     * Formats a Markdown report with environment details, GZIP table, Batch I/O table, raw runs,
     * and factual observations derived directly from measured numbers.
     */
    public static String formatMarkdownSummary(BenchmarkReport report, String commandUsed) {
        GzipMetrics gz = report.gzipMetrics();
        BatchIoMetrics bio = report.batchIoMetrics();
        StringBuilder sb = new StringBuilder();

        sb.append("# Kết quả thực nghiệm Chương 6 · Nén GZIP và Batch I/O (TV1-07)\n\n");
        sb.append("- **Thời điểm chạy:** `").append(report.environment().timestamp()).append("`\n");
        sb.append("- **Máy & HĐH:** `").append(report.environment().osName())
                .append(" ").append(report.environment().osVersion())
                .append(" (").append(report.environment().osArch()).append(")`, ")
                .append(report.environment().availableProcessors()).append(" luồng CPU\n");
        sb.append("- **JDK:** `").append(report.environment().javaVersion())
                .append("` (`").append(report.environment().javaVendor()).append("`)\n");
        sb.append("- **Dữ liệu đầu vào:** `").append(report.inputVaultFile().getFileName())
                .append("` (`").append(gz.originalBytes()).append("` byte ≈ `")
                .append(String.format(Locale.ROOT, "%.2f", gz.originalKb())).append("` KB)\n");
        sb.append("- **Thư mục/ổ đĩa ghi tạm:** `").append(report.workRootDir()).append("` (cùng ổ đĩa giữa các phương án)\n");
        sb.append("- **Cấu hình lượt đo:** `").append(report.warmupRuns())
                .append("` lượt khởi động + `").append(report.measuredRuns()).append("` lượt đo thực tế\n");
        sb.append("- **Quy ước đơn vị:** ").append(UNIT_CONVENTION).append("\n");
        if (commandUsed != null && !commandUsed.isBlank()) {
            sb.append("- **Lệnh chạy:** `").append(commandUsed).append("`\n");
        }

        sb.append("\n## Phần 1 · Nén và giải nén GZIP trên tệp `.vault`\n\n");
        sb.append("| Chỉ số | Giá trị đo thực tế |\n");
        sb.append("|---|---|\n");
        sb.append(String.format(Locale.ROOT, "| Dung lượng gói `.vault` gốc | `%d` byte (`%.2f` KB) |\n",
                gz.originalBytes(), gz.originalKb()));
        sb.append(String.format(Locale.ROOT, "| Dung lượng sau nén `.vault.gz` (`GZIPOutputStream`, buffer `%d` byte) | `%d` byte (`%.2f` KB) |\n",
                gz.gzipBufferSize(), gz.compressedBytes(), gz.compressedKb()));
        sb.append(String.format(Locale.ROOT, "| Chênh lệch dung lượng (sau − trước) | `%+d` byte |\n",
                gz.deltaBytes()));
        String ratioText = Double.isNaN(gz.sizeRatioPercent())
                ? "Không xác định (tệp gốc 0 byte)"
                : String.format(Locale.ROOT, "`%.2f%%`", gz.sizeRatioPercent());
        String savingText = Double.isNaN(gz.savingPercent())
                ? "Không xác định (tệp gốc 0 byte)"
                : String.format(Locale.ROOT, "`%+.2f%%`", gz.savingPercent());
        sb.append("| Tỷ lệ dung lượng (sau / trước) | ").append(ratioText).append(" |\n");
        sb.append("| Mức tiết kiệm ((trước − sau) / trước) | ").append(savingText).append(" |\n");
        sb.append(String.format(Locale.ROOT, "| Thời gian nén (min / **trung vị** / mean / max) | `%.3f` / **`%.3f`** / `%.3f` / `%.3f` ms |\n",
                gz.compressTiming().minMs(), gz.compressTiming().medianMs(),
                gz.compressTiming().meanMs(), gz.compressTiming().maxMs()));
        sb.append(String.format(Locale.ROOT, "| Thời gian giải nén (min / **trung vị** / mean / max) | `%.3f` / **`%.3f`** / `%.3f` / `%.3f` ms |\n",
                gz.decompressTiming().minMs(), gz.decompressTiming().medianMs(),
                gz.decompressTiming().meanMs(), gz.decompressTiming().maxMs()));
        sb.append("| So sánh từng byte sau giải nén (`Files.mismatch`) | ")
                .append(gz.roundTripByteMatched() ? "`-1` (KHỚP 100%)" : "SAI LỆCH").append(" |\n");

        sb.append("\n## Phần 2 · So sánh `FileOutputStream` trực tiếp và `BufferedOutputStream` (Batch I/O)\n\n");
        sb.append("Cả hai phương án đọc cùng tệp nguồn qua `FileInputStream` theo khối cố định **")
                .append(bio.chunkSizeBytes()).append(" byte**, ghi ra cùng ổ đĩa, đo thời gian đến khi đóng luồng; kiểm tra `Files.mismatch` nằm ngoài khoảng đo.\n\n");
        sb.append("| Phương án ghi | Khối đọc/ghi | Kích thước bộ đệm | Min (ms) | Trung vị (ms) | Trung bình (ms) | Max (ms) | Khớp từng byte |\n");
        sb.append("|---|---:|---:|---:|---:|---:|---:|---|\n");
        sb.append(String.format(
                Locale.ROOT,
                "| `FileOutputStream` trực tiếp | %d byte | Không đệm (0) | %.3f | %.3f | %.3f | %.3f | %s |\n",
                bio.chunkSizeBytes(),
                bio.directTiming().minMs(), bio.directTiming().medianMs(),
                bio.directTiming().meanMs(), bio.directTiming().maxMs(),
                bio.outputsByteMatched() ? "KHỚP 100%" : "SAI LỆCH"
        ));
        sb.append(String.format(
                Locale.ROOT,
                "| `BufferedOutputStream` bọc `FileOutputStream` | %d byte | %d byte | %.3f | %.3f | %.3f | %.3f | %s |\n",
                bio.chunkSizeBytes(), bio.bufferSizeBytes(),
                bio.bufferedTiming().minMs(), bio.bufferedTiming().medianMs(),
                bio.bufferedTiming().meanMs(), bio.bufferedTiming().maxMs(),
                bio.outputsByteMatched() ? "KHỚP 100%" : "SAI LỆCH"
        ));

        sb.append("\n## Số liệu thô từng lượt (ms)\n\n");
        sb.append("| Phương án |");
        for (int i = 1; i <= report.measuredRuns(); i++) {
            sb.append(" Lượt ").append(i).append(" |");
        }
        sb.append(" Trung vị (ms) |\n|---|");
        for (int i = 1; i <= report.measuredRuns(); i++) {
            sb.append("---:|");
        }
        sb.append("---:|\n");
        appendRawMdRow(sb, "GZIP nén", gz.compressTiming());
        appendRawMdRow(sb, "GZIP giải nén", gz.decompressTiming());
        appendRawMdRow(sb, "FileOutputStream trực tiếp (100B)", bio.directTiming());
        appendRawMdRow(sb, "BufferedOutputStream (" + bio.bufferSizeBytes() + "B)", bio.bufferedTiming());

        sb.append("\n## Nhận xét từ số liệu thực tế\n\n");
        if (gz.originalBytes() == 0L) {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Hiệu quả nén GZIP:** Tệp đầu vào rỗng (`0` byte) sau nén GZIP có dung lượng `%d` byte (`%+d` byte phần tiêu đề/đuôi khung GZIP); tỷ lệ phần trăm và mức tiết kiệm không xác định do mẫu số bằng `0`. Thời gian trung vị nén `%.3f` ms, giải nén `%.3f` ms; bản giải nén khớp từng byte với tệp gốc.\n",
                    gz.compressedBytes(), gz.deltaBytes(),
                    gz.compressTiming().medianMs(), gz.decompressTiming().medianMs()
            ));
        } else if (gz.compressedBytes() > gz.originalBytes()) {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Hiệu quả nén GZIP:** Dung lượng tệp sau nén **tăng thêm `%+d` byte** (`%.2f%%` so với gốc, mức tiết kiệm `%+.2f%%`) trong khi tốn thêm trung vị `%.3f` ms nén và `%.3f` ms giải nén. Số liệu thực tế cho thấy dữ liệu đầu vào có độ dư thừa thấp / entropy cao so với chi phí tiêu đề và khối DEFLATE của GZIP; số đo được giữ nguyên trung thực và bản giải nén khớp từng byte với tệp gốc.\n",
                    gz.deltaBytes(), gz.sizeRatioPercent(), gz.savingPercent(),
                    gz.compressTiming().medianMs(), gz.decompressTiming().medianMs()
            ));
        } else {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Hiệu quả nén GZIP:** Dung lượng sau nén đạt `%.2f%%` so với gốc (chênh lệch `%+d` byte, tiết kiệm `%+.2f%%`), với thời gian trung vị nén `%.3f` ms và giải nén `%.3f` ms; bản giải nén khớp từng byte với tệp gốc.\n",
                    gz.sizeRatioPercent(), gz.deltaBytes(), gz.savingPercent(),
                    gz.compressTiming().medianMs(), gz.decompressTiming().medianMs()
            ));
        }

        if (bio.bufferedTiming().medianMs() < bio.directTiming().medianMs()) {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Hiệu quả Batch I/O (`BufferedOutputStream` %d byte vs `FileOutputStream` trực tiếp, khối %d byte):** Trung vị thời gian giảm từ `%.3f` ms xuống `%.3f` ms (nhanh hơn khoảng **`%.2f` lần**) nhờ gom nhiều lần ghi nhỏ 100 byte vào bộ đệm trước khi gọi xuống hệ điều hành.\n",
                    bio.bufferSizeBytes(), bio.chunkSizeBytes(),
                    bio.directTiming().medianMs(), bio.bufferedTiming().medianMs(), bio.speedupRatio()
            ));
        } else {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Kết quả Batch I/O (`BufferedOutputStream` %d byte vs `FileOutputStream` trực tiếp, khối %d byte):** Trung vị `FileOutputStream` trực tiếp là `%.3f` ms, `BufferedOutputStream` là `%.3f` ms (tỷ lệ `%.2f` lần trên cấu hình ổ đĩa/cache hiện tại); hai tệp đầu ra khớp từng byte.\n",
                    bio.bufferSizeBytes(), bio.chunkSizeBytes(),
                    bio.directTiming().medianMs(), bio.bufferedTiming().medianMs(), bio.speedupRatio()
            ));
        }
        return sb.toString();
    }

    private static void appendRawMdRow(StringBuilder sb, String name, TimingSummary summary) {
        sb.append("| ").append(name).append(" |");
        for (Double ms : summary.rawTimesMs()) {
            sb.append(String.format(Locale.ROOT, " %.3f |", ms));
        }
        sb.append(String.format(Locale.ROOT, " %.3f |\n", summary.medianMs()));
    }

    private static void writeRawRows(
            BufferedWriter w,
            String experiment,
            String variant,
            List<Double> times,
            long inputBytes,
            long outputBytes,
            int chunkBytes,
            int bufferBytes,
            boolean byteMatch
    ) throws IOException {
        for (int i = 0; i < times.size(); i++) {
            w.write(String.format(
                    Locale.ROOT,
                    "%s,%s,%d,%.3f,%d,%d,%d,%d,%s%s",
                    experiment,
                    variant,
                    i + 1,
                    times.get(i),
                    inputBytes,
                    outputBytes,
                    chunkBytes,
                    bufferBytes,
                    byteMatch,
                    CSV_CRLF
            ));
        }
    }

    private static int readFullChunk(FileInputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int n = in.read(buffer, offset, buffer.length - offset);
            if (n == -1) {
                break;
            }
            offset += n;
        }
        return offset;
    }

    private static void verifyIdentical(String label, Path first, Path second) throws IOException {
        long mismatch = Files.mismatch(first, second);
        if (mismatch != -1L) {
            throw new IOException(String.format(
                    "Sai lệch dữ liệu [%s]: Files.mismatch(%s, %s) = %d",
                    label, first.getFileName(), second.getFileName(), mismatch
            ));
        }
    }

    private static Path validateReadableFile(Path file) throws IOException {
        Objects.requireNonNull(file, "inputVaultFile must not be null");
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new NoSuchFileException("Không tìm thấy tệp đầu vào: " + normalized);
        }
        if (!Files.isRegularFile(normalized)) {
            throw new IOException("Đường dẫn đầu vào không phải tệp thường: " + normalized);
        }
        return normalized;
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

    public record EnvironmentInfo(
            String timestamp,
            String osName,
            String osVersion,
            String osArch,
            String javaVersion,
            String javaVendor,
            int availableProcessors
    ) { }

    public record TimingSummary(
            List<Double> rawTimesMs,
            double minMs,
            double medianMs,
            double meanMs,
            double maxMs
    ) {
        static TimingSummary of(List<Double> rawTimes) {
            double min = rawTimes.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
            double max = rawTimes.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            return new TimingSummary(
                    List.copyOf(rawTimes),
                    min,
                    computeMedian(rawTimes),
                    computeMean(rawTimes),
                    max
            );
        }
    }

    public record GzipMetrics(
            long originalBytes,
            double originalKb,
            long compressedBytes,
            double compressedKb,
            long deltaBytes,
            double sizeRatioPercent,
            double savingPercent,
            int gzipBufferSize,
            TimingSummary compressTiming,
            TimingSummary decompressTiming,
            boolean roundTripByteMatched
    ) { }

    public record BatchIoMetrics(
            long dataBytes,
            int chunkSizeBytes,
            int bufferSizeBytes,
            TimingSummary directTiming,
            TimingSummary bufferedTiming,
            double speedupRatio,
            boolean outputsByteMatched
    ) { }

    public record BenchmarkReport(
            Path inputVaultFile,
            Path workRootDir,
            int warmupRuns,
            int measuredRuns,
            GzipMetrics gzipMetrics,
            BatchIoMetrics batchIoMetrics,
            EnvironmentInfo environment
    ) { }

    /**
     * CLI entry point for Chapter 6 GZIP & Batch I/O benchmark.
     *
     * <p>Usage:</p>
     * <pre>
     *   GzipBatchBenchmark [--input &lt;vaultPath&gt;] [--work-dir &lt;dir&gt;] [--out-dir &lt;dir&gt;] [--warmup &lt;n&gt;] [--runs &lt;n&gt;] [--buffer-size &lt;bytes&gt;]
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
        Path inputFile = DEFAULT_VAULT_FILE;
        Path workDir = null;
        Path outDir = null;
        int warmup = DEFAULT_WARMUP_RUNS;
        int runs = DEFAULT_MEASURED_RUNS;
        int bufferSize = DEFAULT_BUFFERED_SIZE;
        int gzipBufferSize = DEFAULT_GZIP_BUFFER_SIZE;

        try {
            if (args != null) {
                for (int i = 0; i < args.length; i++) {
                    switch (args[i]) {
                        case "--help", "-h" -> {
                            printUsage(out);
                            return 0;
                        }
                        case "--input" -> inputFile = Path.of(parseNextString(args, ++i, "--input"));
                        case "--work-dir" -> workDir = Path.of(parseNextString(args, ++i, "--work-dir"));
                        case "--out-dir" -> outDir = Path.of(parseNextString(args, ++i, "--out-dir"));
                        case "--warmup" -> warmup = parseNextInt(args, ++i, "--warmup");
                        case "--runs" -> runs = parseNextInt(args, ++i, "--runs");
                        case "--buffer-size" -> bufferSize = parseNextInt(args, ++i, "--buffer-size");
                        case "--gzip-buffer-size" -> gzipBufferSize = parseNextInt(args, ++i, "--gzip-buffer-size");
                        default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + args[i]);
                    }
                }
            }

            StringBuilder cmdBuilder = new StringBuilder(
                    "java -cp target\\classes com.cinevault.benchmark.GzipBatchBenchmark --input "
                            + quotePowerShellArg(inputFile.toString())
                            + " --warmup " + warmup
                            + " --runs " + runs
                            + " --buffer-size " + bufferSize
                            + " --gzip-buffer-size " + gzipBufferSize
            );
            if (workDir != null) {
                cmdBuilder.append(" --work-dir ").append(quotePowerShellArg(workDir.toString()));
            }
            if (outDir != null) {
                cmdBuilder.append(" --out-dir ").append(quotePowerShellArg(outDir.toString()));
            }
            String cmdDesc = cmdBuilder.toString();

            Path validatedInput = validateReadableFile(inputFile);
            if (outDir != null) {
                validateReportOutputDirectory(validatedInput, outDir);
            }

            GzipBatchBenchmark benchmark = new GzipBatchBenchmark();
            BenchmarkReport report = benchmark.runBenchmark(
                    validatedInput, workDir, warmup, runs, bufferSize, gzipBufferSize
            );

            out.println(formatMarkdownSummary(report, cmdDesc));
            if (outDir != null) {
                writeReportFiles(report, outDir, cmdDesc);
                out.println("[SAVED] Raw CSV: " + outDir.toAbsolutePath().normalize().resolve(RAW_CSV_FILE_NAME));
                out.println("[SAVED] Summary: " + outDir.toAbsolutePath().normalize().resolve(SUMMARY_MD_FILE_NAME));
            }
            return 0;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("Lỗi chạy GzipBatchBenchmark: " + ex.getMessage());
            return 1;
        }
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

    private static void printUsage(PrintStream out) {
        out.println("Cách dùng GzipBatchBenchmark:");
        out.println("  GzipBatchBenchmark [--input <vaultPath>] [--work-dir <dir>] [--out-dir <dir>] [--warmup <n>] [--runs <n>] [--buffer-size <bytes>] [--gzip-buffer-size <bytes>]");
    }
}
