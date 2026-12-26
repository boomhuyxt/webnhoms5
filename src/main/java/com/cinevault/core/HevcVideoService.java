package com.cinevault.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Dịch vụ chuyển mã video MP4 sang chuẩn HEVC (H.265) bằng FFmpeg cục bộ ({@code libx265}).
 *
 * <p>Đặc điểm chính:</p>
 * <ul>
 *   <li>Gọi trực tiếp tiến trình FFmpeg bằng {@link ProcessBuilder} với từng tham số riêng, không dùng shell.</li>
 *   <li>Đầu ra MP4 dùng codec {@code libx265}, thẻ {@code hvc1}, định dạng màu {@code yuv420p}, giữ âm thanh nếu có,
 *       và giới hạn số luồng CPU phù hợp máy demo.</li>
 *   <li>Không đổi đuôi giả, không tự rơi về H.264; kiểm tra cấu trúc hộp MP4 ({@code ftyp} + {@code hvc1})
 *       trước khi công bố tệp đích.</li>
 *   <li>Ghi ra tệp tạm trong thư mục đích rồi mới chuyển sang tệp đích để bảo vệ tệp nguồn và tệp đích cũ khi có lỗi.</li>
 * </ul>
 */
public class HevcVideoService {

    public static final String ENV_FFMPEG = "CINEVAULT_FFMPEG";
    public static final String DEFAULT_FFMPEG_COMMAND = "ffmpeg";
    public static final String VIDEO_CODEC = "libx265";
    public static final String CODEC_TAG = "hvc1";
    public static final String PIXEL_FORMAT = "yuv420p";
    public static final String DEFAULT_PRESET = "medium";
    public static final int DEFAULT_CRF = 28;
    public static final int DEFAULT_MAX_THREADS = 2;
    public static final int MAX_ALLOWED_THREADS = 16;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

    private static final int MAX_CAPTURED_LOG_BYTES = 64 * 1024;
    private static final int MAX_MP4_BOXES_TO_SCAN = 4096;
    private static final long PROCESS_KILL_WAIT_SECONDS = 5L;
    private static final Pattern YUV420P_PATTERN = Pattern.compile("\\byuv420p\\b");
    private static final Set<String> VALID_PRESETS = Set.of(
            "ultrafast", "superfast", "veryfast", "faster", "fast",
            "medium", "slow", "slower", "veryslow", "placebo"
    );

    private final String ffmpegExecutable;
    private final Duration timeout;
    private final int maxThreads;
    private final String preset;
    private final int crf;

    /**
     * Khởi tạo dịch vụ với đường dẫn FFmpeg lấy từ biến môi trường {@value #ENV_FFMPEG}
     * hoặc lệnh {@value #DEFAULT_FFMPEG_COMMAND} trên {@code PATH}.
     */
    public HevcVideoService() {
        this(resolveFfmpegExecutable(System.getenv()), DEFAULT_TIMEOUT, DEFAULT_MAX_THREADS, DEFAULT_PRESET, DEFAULT_CRF);
    }

    /**
     * Khởi tạo dịch vụ với đường dẫn hoặc tên lệnh FFmpeg chỉ định.
     */
    public HevcVideoService(String ffmpegExecutable) {
        this(ffmpegExecutable, DEFAULT_TIMEOUT, DEFAULT_MAX_THREADS, DEFAULT_PRESET, DEFAULT_CRF);
    }

    /**
     * Khởi tạo dịch vụ với đường dẫn FFmpeg, timeout và giới hạn luồng CPU tùy chỉnh.
     */
    public HevcVideoService(String ffmpegExecutable, Duration timeout, int maxThreads) {
        this(ffmpegExecutable, timeout, maxThreads, DEFAULT_PRESET, DEFAULT_CRF);
    }

    /**
     * Khởi tạo đầy đủ tham số cho dịch vụ chuyển mã HEVC.
     */
    public HevcVideoService(
            String ffmpegExecutable,
            Duration timeout,
            int maxThreads,
            String preset,
            int crf
    ) {
        if (ffmpegExecutable == null || ffmpegExecutable.isBlank()) {
            throw new IllegalArgumentException("Duong dan FFmpeg khong duoc rong.");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Timeout phai lon hon 0.");
        }
        if (maxThreads < 1 || maxThreads > MAX_ALLOWED_THREADS) {
            throw new IllegalArgumentException(
                    "So luong CPU phai nam trong khoang 1.." + MAX_ALLOWED_THREADS + ": " + maxThreads
            );
        }
        if (preset == null || !VALID_PRESETS.contains(preset)) {
            throw new IllegalArgumentException("Preset x265 khong hop le: " + preset);
        }
        if (crf < 0 || crf > 51) {
            throw new IllegalArgumentException("Gia tri CRF phai nam trong khoang 0..51: " + crf);
        }

        this.ffmpegExecutable = ffmpegExecutable.trim();
        this.timeout = timeout;
        this.maxThreads = maxThreads;
        this.preset = preset;
        this.crf = crf;
    }

    /**
     * Xác định đường dẫn thực thi FFmpeg từ biến môi trường {@value #ENV_FFMPEG};
     * nếu không đặt hoặc chỉ chứa khoảng trắng thì trả về {@value #DEFAULT_FFMPEG_COMMAND}.
     */
    public static String resolveFfmpegExecutable(Map<String, String> environment) {
        if (environment != null) {
            String configured = environment.get(ENV_FFMPEG);
            if (configured != null && !configured.isBlank()) {
                return configured.trim();
            }
        }
        return DEFAULT_FFMPEG_COMMAND;
    }

    public String getFfmpegExecutable() {
        return ffmpegExecutable;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public int getMaxThreads() {
        return maxThreads;
    }

    public String getPreset() {
        return preset;
    }

    public int getCrf() {
        return crf;
    }

    /**
     * Tạo danh sách tham số riêng lẻ truyền vào {@link ProcessBuilder} để chuyển mã sang MP4 HEVC.
     */
    public List<String> buildTranscodeCommand(Path inputFile, Path outputFile) {
        Objects.requireNonNull(inputFile, "inputFile must not be null");
        Objects.requireNonNull(outputFile, "outputFile must not be null");

        String x265Params = "pools=" + maxThreads + ":frame-threads=" + maxThreads + ":log-level=error";
        return List.of(
                ffmpegExecutable,
                "-hide_banner",
                "-loglevel", "error",
                "-xerror",
                "-nostdin",
                "-y",
                "-i", inputFile.toAbsolutePath().normalize().toString(),
                "-map", "0:v:0",
                "-map", "0:a?",
                "-c:v", VIDEO_CODEC,
                "-preset", preset,
                "-crf", String.valueOf(crf),
                "-pix_fmt", PIXEL_FORMAT,
                "-tag:v", CODEC_TAG,
                "-threads", String.valueOf(maxThreads),
                "-x265-params", x265Params,
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                "-f", "mp4",
                outputFile.toAbsolutePath().normalize().toString()
        );
    }

    /**
     * Tạo danh sách tham số FFmpeg để đọc thông tin luồng và giải mã kiểm thử toàn bộ tệp MP4.
     */
    public List<String> buildVerifyCommand(Path mp4File) {
        Objects.requireNonNull(mp4File, "mp4File must not be null");
        return List.of(
                ffmpegExecutable,
                "-hide_banner",
                "-nostdin",
                "-v", "info",
                "-xerror",
                "-i", mp4File.toAbsolutePath().normalize().toString(),
                "-f", "null",
                "-"
        );
    }

    /**
     * Chuyển mã tệp video đầu vào sang MP4 HEVC ({@code libx265}, {@code hvc1}, {@code yuv420p}).
     *
     * <p>Tệp nguồn luôn được giữ nguyên. Quá trình ghi diễn ra qua tệp tạm cùng thư mục đích;
     * nếu xảy ra lỗi (thiếu FFmpeg, dữ liệu hỏng, mã thoát khác 0, timeout hoặc đầu ra không phải HEVC),
     * tệp tạm sẽ bị xóa và tệp đích cũ (nếu có) vẫn nguyên vẹn.</p>
     */
    public TranscodeResult transcodeToHevc(Path inputFile, Path outputFile) throws IOException {
        return transcodeInternal(inputFile, outputFile, false).transcode();
    }

    private TranscodeOutcome transcodeInternal(
            Path inputFile,
            Path outputFile,
            boolean verifyBeforePublish
    ) throws IOException {
        Path normalizedInput = validateInputFile(inputFile);
        Path normalizedOutput = validateOutputFile(outputFile, normalizedInput);
        validateExplicitExecutableIfPath();

        long inputBytes = Files.size(normalizedInput);
        Path parentDir = normalizedOutput.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }

        Path stagingDir = parentDir != null ? parentDir : Path.of(".").toAbsolutePath().normalize();
        Path stagingFile = Files.createTempFile(stagingDir, ".cinevault-hevc-", ".mp4");
        boolean published = false;
        long startNanos = System.nanoTime();

        try {
            List<String> command = buildTranscodeCommand(normalizedInput, stagingFile);
            ProcessRunResult run = runProcess(command);

            if (run.timedOut()) {
                throw new HevcTimeoutException(
                        "FFmpeg vuot qua thoi gian cho (" + timeout.toMillis() + " ms) khi chuyen ma: "
                                + normalizedInput.getFileName(),
                        run.output()
                );
            }
            if (run.exitCode() != 0) {
                throw new HevcTranscodeException(
                        "FFmpeg chuyen ma that bai (ma thoat " + run.exitCode() + ")"
                                + formatDetailSuffix(run.output()),
                        run.exitCode(),
                        run.output()
                );
            }
            if (!Files.isRegularFile(stagingFile) || Files.size(stagingFile) <= 0L) {
                throw new HevcTranscodeException(
                        "FFmpeg ket thuc nhung khong tao duoc tep dau ra hop le (rong hoac khong ton tai).",
                        0,
                        run.output()
                );
            }

            validateHevcMp4Container(stagingFile);
            VerificationResult verified = null;
            if (verifyBeforePublish) {
                VerificationResult stagingVerified = verifyHevcVideo(stagingFile);
                verified = new VerificationResult(
                        normalizedOutput,
                        stagingVerified.fileBytes(),
                        stagingVerified.videoStreamInfo(),
                        stagingVerified.audioStreamInfo(),
                        stagingVerified.hasAudio(),
                        stagingVerified.decodedCleanly()
                );
            }
            publishStagingFile(stagingFile, normalizedOutput);
            published = true;

            long outputBytes = Files.size(normalizedOutput);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            TranscodeResult transcode = new TranscodeResult(
                    normalizedInput,
                    normalizedOutput,
                    inputBytes,
                    outputBytes,
                    VIDEO_CODEC,
                    CODEC_TAG,
                    PIXEL_FORMAT,
                    maxThreads,
                    elapsedMillis,
                    command
            );
            return new TranscodeOutcome(transcode, verified);
        } finally {
            if (!published) {
                deleteStagingQuietly(stagingFile);
            }
        }
    }

    /**
     * Xác minh tệp MP4 đầu ra thật sự là HEVC ({@code hvc1}, {@code yuv420p}) và có thể giải mã
     * hoàn chỉnh bằng FFmpeg mà không lỗi.
     */
    public VerificationResult verifyHevcVideo(Path mp4File) throws IOException {
        Path normalizedFile = validateInputFile(mp4File);
        validateExplicitExecutableIfPath();
        validateHevcMp4Container(normalizedFile);

        List<String> command = buildVerifyCommand(normalizedFile);
        ProcessRunResult run = runProcess(command);

        if (run.timedOut()) {
            throw new HevcTimeoutException(
                    "FFmpeg vuot qua thoi gian cho (" + timeout.toMillis() + " ms) khi xac minh tep: "
                            + normalizedFile.getFileName(),
                    run.output()
            );
        }
        if (run.exitCode() != 0) {
            throw new HevcTranscodeException(
                    "FFmpeg giai ma xac minh that bai (ma thoat " + run.exitCode() + ")"
                            + formatDetailSuffix(run.output()),
                    run.exitCode(),
                    run.output()
            );
        }

        return parseAndValidateVerificationOutput(normalizedFile, Files.size(normalizedFile), run.output());
    }

    /**
     * Kiểm tra tệp có cấu trúc hộp MP4 hợp lệ ({@code ftyp}) và luồng video gắn thẻ {@code hvc1}
     * trong {@code moov/trak/mdia/minf/stbl/stsd}, từ chối H.264 ({@code avc1}) hoặc tệp đổi đuôi giả.
     */
    static void validateHevcMp4Container(Path mp4File) throws IOException {
        Mp4InspectResult inspected = inspectMp4Container(mp4File);
        if (!inspected.hasFtyp()) {
            throw new HevcTranscodeException(
                    "Tep dau ra khong co hop MP4 'ftyp' hop le (tu choi tep gia hoac hong): "
                            + mp4File.getFileName(),
                    0,
                    ""
            );
        }
        if (!inspected.sampleEntries().contains(CODEC_TAG)) {
            String detected = inspected.sampleEntries().isEmpty()
                    ? "khong xac dinh"
                    : String.join(", ", inspected.sampleEntries());
            throw new HevcTranscodeException(
                    "Tep dau ra khong mang the video HEVC 'hvc1' (phat hien: " + detected
                            + "). Khong chap nhan roi ve H.264 hoac doi duoi gia.",
                    0,
                    ""
            );
        }
    }

    /**
     * Đọc nhanh các hộp chuẩn ISO BMFF (MP4) mà không tải toàn bộ video vào bộ nhớ.
     */
    static Mp4InspectResult inspectMp4Container(Path mp4File) throws IOException {
        boolean hasFtyp = false;
        Set<String> sampleEntries = new LinkedHashSet<>();
        int[] scannedBoxes = { 0 };

        try (SeekableByteChannel channel = Files.newByteChannel(mp4File, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            long pos = 0L;
            while (pos + 8L <= fileSize && scannedBoxes[0] < MAX_MP4_BOXES_TO_SCAN) {
                Mp4Box box = readBoxHeader(channel, pos, fileSize);
                if (box == null) {
                    break;
                }
                scannedBoxes[0]++;
                if ("ftyp".equals(box.type())) {
                    hasFtyp = true;
                } else if ("moov".equals(box.type())) {
                    scanMoovForSampleEntries(channel, box.payloadStart(), box.end(), sampleEntries, scannedBoxes);
                }
                pos = box.end();
            }
        }
        return new Mp4InspectResult(hasFtyp, Set.copyOf(sampleEntries));
    }

    private static void scanMoovForSampleEntries(
            SeekableByteChannel channel,
            long start,
            long end,
            Set<String> sampleEntries,
            int[] scannedBoxes
    ) throws IOException {
        long pos = start;
        while (pos + 8L <= end && scannedBoxes[0] < MAX_MP4_BOXES_TO_SCAN) {
            Mp4Box box = readBoxHeader(channel, pos, end);
            if (box == null) {
                break;
            }
            scannedBoxes[0]++;
            switch (box.type()) {
                case "trak", "mdia", "minf", "stbl" ->
                        scanMoovForSampleEntries(channel, box.payloadStart(), box.end(), sampleEntries, scannedBoxes);
                case "stsd" -> {
                    // Hộp stsd có 4 byte version/flags + 4 byte entry_count trước danh sách hộp mẫu codec
                    long entryPos = box.payloadStart() + 8L;
                    while (entryPos + 8L <= box.end() && scannedBoxes[0] < MAX_MP4_BOXES_TO_SCAN) {
                        Mp4Box entry = readBoxHeader(channel, entryPos, box.end());
                        if (entry == null) {
                            break;
                        }
                        scannedBoxes[0]++;
                        sampleEntries.add(entry.type());
                        entryPos = entry.end();
                    }
                }
                default -> {
                    // Bỏ qua các hộp siêu dữ liệu khác
                }
            }
            pos = box.end();
        }
    }

    private static Mp4Box readBoxHeader(SeekableByteChannel channel, long start, long limit) throws IOException {
        if (start + 8L > limit) {
            return null;
        }
        ByteBuffer header = ByteBuffer.allocate(8);
        if (!readFully(channel, start, header)) {
            return null;
        }
        long rawSize = Integer.toUnsignedLong(header.getInt(0));
        String type = new String(header.array(), 4, 4, StandardCharsets.ISO_8859_1);

        long payloadStart = start + 8L;
        long boxEnd;
        if (rawSize == 0L) {
            boxEnd = limit;
        } else if (rawSize == 1L) {
            if (start + 16L > limit) {
                return null;
            }
            ByteBuffer extSize = ByteBuffer.allocate(8);
            if (!readFully(channel, start + 8L, extSize)) {
                return null;
            }
            long largeSize = extSize.getLong(0);
            if (largeSize < 16L || largeSize > limit - start) {
                return null;
            }
            payloadStart = start + 16L;
            boxEnd = start + largeSize;
        } else {
            if (rawSize < 8L || rawSize > limit - start) {
                return null;
            }
            boxEnd = start + rawSize;
        }
        if (boxEnd <= start) {
            return null;
        }
        return new Mp4Box(type, payloadStart, boxEnd);
    }

    private static boolean readFully(SeekableByteChannel channel, long position, ByteBuffer buffer) throws IOException {
        channel.position(position);
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer);
            if (n == -1) {
                return false;
            }
        }
        buffer.flip();
        return true;
    }

    static VerificationResult parseAndValidateVerificationOutput(
            Path filePath,
            long fileBytes,
            String ffmpegOutput
    ) throws HevcTranscodeException {
        String videoLine = null;
        String audioLine = null;
        boolean insideInputSection = false;

        for (String rawLine : ffmpegOutput.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("Input #0")) {
                insideInputSection = true;
                continue;
            }
            if (insideInputSection && (line.startsWith("Output #0") || line.startsWith("Stream mapping:"))) {
                break;
            }
            if (insideInputSection && line.startsWith("Stream #0:")) {
                if (videoLine == null && line.contains("Video:")) {
                    videoLine = line;
                } else if (audioLine == null && line.contains("Audio:")) {
                    audioLine = line;
                }
            }
        }

        if (videoLine == null) {
            throw new HevcTranscodeException(
                    "Khong tim thay thong tin luong video trong ket qua xac minh FFmpeg.",
                    0,
                    ffmpegOutput
            );
        }

        String lowerVideo = videoLine.toLowerCase(Locale.ROOT);
        boolean isHevc = lowerVideo.contains("video: hevc");
        boolean isHvc1 = lowerVideo.contains("(hvc1") || lowerVideo.contains("hvc1 /");
        boolean isYuv420p = YUV420P_PATTERN.matcher(lowerVideo).find();

        if (!isHevc || !isHvc1 || !isYuv420p) {
            throw new HevcTranscodeException(
                    "Tep khong dat yeu cau HEVC/hvc1/yuv420p. Luong video phat hien: " + videoLine,
                    0,
                    ffmpegOutput
            );
        }

        return new VerificationResult(
                filePath,
                fileBytes,
                videoLine,
                audioLine,
                audioLine != null,
                true
        );
    }

    private ProcessRunResult runProcess(List<String> command) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            throw new FfmpegNotFoundException(
                    "Khong the khoi chay FFmpeg ('" + ffmpegExecutable + "'). Hay dat bien moi truong "
                            + ENV_FFMPEG + " hoac cai ffmpeg vao PATH. Chi tiet: " + ex.getMessage(),
                    ex
            );
        }

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread drainThread = new Thread(() -> drainStreamBounded(process.getInputStream(), captured), "hevc-ffmpeg-log");
        drainThread.setDaemon(true);
        drainThread.start();

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            terminateProcessTree(process);
            joinQuietly(drainThread);
            Thread.currentThread().interrupt();
            throw new HevcTranscodeException("Tien trinh FFmpeg bi ngat khi dang chuyen ma.", -1, toUtf8(captured), ex);
        }

        if (!finished) {
            terminateProcessTree(process);
            joinQuietly(drainThread);
            return new ProcessRunResult(-1, true, toUtf8(captured));
        }

        joinQuietly(drainThread);
        return new ProcessRunResult(process.exitValue(), false, toUtf8(captured));
    }

    private static void drainStreamBounded(InputStream in, ByteArrayOutputStream sink) {
        byte[] buffer = new byte[4096];
        int totalWritten = 0;
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (totalWritten < MAX_CAPTURED_LOG_BYTES) {
                    int allowed = Math.min(n, MAX_CAPTURED_LOG_BYTES - totalWritten);
                    sink.write(buffer, 0, allowed);
                    totalWritten += allowed;
                }
            }
        } catch (IOException ignored) {
            // Tiến trình đã đóng luồng xuất hoặc bị dừng bắt buộc
        }
    }

    private static void terminateProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
            // Bỏ qua nếu tiến trình con đã thoát trước đó
        }
        process.destroyForcibly();
        try {
            process.waitFor(PROCESS_KILL_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2_000L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String toUtf8(ByteArrayOutputStream out) {
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    private void validateExplicitExecutableIfPath() throws FfmpegNotFoundException {
        boolean looksLikePath = ffmpegExecutable.contains("/")
                || ffmpegExecutable.contains("\\")
                || ffmpegExecutable.startsWith(".");
        if (!looksLikePath) {
            return;
        }
        Path execPath = Path.of(ffmpegExecutable).toAbsolutePath().normalize();
        if (Files.isDirectory(execPath)) {
            throw new FfmpegNotFoundException(
                    "Duong dan FFmpeg la thu muc, khong phai tep thuc thi: " + execPath
            );
        }
        if (!Files.exists(execPath)) {
            throw new FfmpegNotFoundException(
                    "Khong tim thay trinh thuc thi FFmpeg tai: " + execPath
                            + ". Hay kiem tra bien moi truong " + ENV_FFMPEG + " hoac cai ffmpeg vao PATH."
            );
        }
    }

    private static Path validateInputFile(Path inputFile) throws IOException {
        Objects.requireNonNull(inputFile, "inputFile must not be null");
        Path normalized = inputFile.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new NoSuchFileException("Tep video nguon khong ton tai: " + normalized);
        }
        if (!Files.isRegularFile(normalized)) {
            throw new IOException("Duong dan nguon khong phai tep hop le: " + normalized);
        }
        if (!Files.isReadable(normalized)) {
            throw new IOException("Khong co quyen doc tep video nguon: " + normalized);
        }
        if (Files.size(normalized) == 0L) {
            throw new IOException("Tep video nguon rong (0 byte): " + normalized);
        }
        return normalized;
    }

    private static Path validateOutputFile(Path outputFile, Path normalizedInput) throws IOException {
        Objects.requireNonNull(outputFile, "outputFile must not be null");
        Path normalized = outputFile.toAbsolutePath().normalize();
        if (Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("Duong dan dau ra khong duoc la thu muc: " + normalized);
        }
        if (isSamePathOrFile(normalizedInput, normalized)) {
            throw new IllegalArgumentException(
                    "Duong dan dau ra khong duoc trung tep nguon de bao ve tep goc: " + normalized
            );
        }
        return normalized;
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

    private static void publishStagingFile(Path stagingFile, Path targetOutput) throws IOException {
        try {
            Files.move(stagingFile, targetOutput, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(stagingFile, targetOutput, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteStagingQuietly(Path stagingFile) {
        if (stagingFile == null) {
            return;
        }
        for (int attempt = 0; attempt < 6; attempt++) {
            try {
                if (Files.deleteIfExists(stagingFile) || !Files.exists(stagingFile)) {
                    return;
                }
            } catch (IOException ignored) {
                // Trên Windows, tiến trình vừa bị dừng có thể cần vài mili giây để nhả tay cầm tệp
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String formatDetailSuffix(String processOutput) {
        if (processOutput == null || processOutput.isBlank()) {
            return ".";
        }
        String singleLine = processOutput.replaceAll("\\R+", " | ").trim();
        if (singleLine.length() > 400) {
            singleLine = singleLine.substring(0, 400) + "...";
        }
        return ": " + singleLine;
    }

    /**
     * Điểm chạy dòng lệnh: {@code HevcVideoService <input.mp4> <output.mp4>}
     * (tùy chọn {@code --verify}, {@code --ffmpeg}, {@code --threads}, {@code --timeout}, {@code --crf}, {@code --preset}
     * hoặc chế độ kiểm tra {@code HevcVideoService verify <hevc.mp4>}).
     */
    public static void main(String[] args) {
        int exitCode = runCli(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Chạy CLI trả về mã thoát {@code 0} khi thành công và khác {@code 0} khi thất bại.
     */
    public static int runCli(String[] args, PrintStream out, PrintStream err) {
        return runCli(args, System.getenv(), out, err);
    }

    static int runCli(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            err.println("Thieu tham so dau vao/dau ra.");
            printUsage(err);
            return 1;
        }
        if ("--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage(out);
            return 0;
        }

        boolean verifyOnly = "verify".equals(args[0]);
        int startIndex = verifyOnly ? 1 : 0;

        List<String> positionals = new ArrayList<>();
        String ffmpegOverride = null;
        int maxThreads = DEFAULT_MAX_THREADS;
        Duration timeout = DEFAULT_TIMEOUT;
        String preset = DEFAULT_PRESET;
        int crf = DEFAULT_CRF;
        boolean verifyAfterTranscode = false;

        try {
            for (int i = startIndex; i < args.length; i++) {
                String token = args[i];
                switch (token) {
                    case "--ffmpeg" -> ffmpegOverride = requireOptionValue(args, ++i, "--ffmpeg");
                    case "--threads" -> maxThreads = parseIntOption(requireOptionValue(args, ++i, "--threads"), "--threads");
                    case "--timeout" -> timeout = Duration.ofSeconds(
                            parseLongOption(requireOptionValue(args, ++i, "--timeout"), "--timeout")
                    );
                    case "--preset" -> preset = requireOptionValue(args, ++i, "--preset");
                    case "--crf" -> crf = parseIntOption(requireOptionValue(args, ++i, "--crf"), "--crf");
                    case "--verify" -> verifyAfterTranscode = true;
                    default -> {
                        if (token.startsWith("--")) {
                            throw new IllegalArgumentException("Tuy chon khong hop le: " + token);
                        }
                        positionals.add(token);
                    }
                }
            }

            String resolvedFfmpeg = ffmpegOverride != null ? ffmpegOverride : resolveFfmpegExecutable(env);
            HevcVideoService service = new HevcVideoService(resolvedFfmpeg, timeout, maxThreads, preset, crf);

            if (verifyOnly) {
                if (positionals.size() != 1) {
                    err.println("Che do verify can dung 1 duong dan tep MP4.");
                    printUsage(err);
                    return 1;
                }
                VerificationResult verified = service.verifyHevcVideo(Path.of(positionals.get(0)));
                printVerificationSummary(out, verified);
                return 0;
            }

            if (positionals.size() != 2) {
                err.println("Can truyen dung 2 tham so: <input.mp4> <output.mp4>.");
                printUsage(err);
                return 1;
            }

            Path inputPath = Path.of(positionals.get(0));
            Path outputPath = Path.of(positionals.get(1));
            TranscodeOutcome outcome = service.transcodeInternal(inputPath, outputPath, verifyAfterTranscode);
            TranscodeResult result = outcome.transcode();
            out.printf(
                    "[HEVC] input=%s (%d bytes) -> output=%s (%d bytes) | codec=%s | tag=%s | pix_fmt=%s | threads=%d | time=%d ms%n",
                    result.inputPath().getFileName(),
                    result.inputBytes(),
                    result.outputPath().getFileName(),
                    result.outputBytes(),
                    result.videoCodec(),
                    result.codecTag(),
                    result.pixelFormat(),
                    result.maxThreads(),
                    result.elapsedMillis()
            );

            if (outcome.verification() != null) {
                printVerificationSummary(out, outcome.verification());
            }
            return 0;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("Loi chuyen ma HEVC: " + ex.getMessage());
            return 1;
        }
    }

    private static void printVerificationSummary(PrintStream out, VerificationResult verified) {
        out.printf(
                "[VERIFY] file=%s (%d bytes) | decoded=%s | hasAudio=%s%n",
                verified.filePath().getFileName(),
                verified.fileBytes(),
                verified.decodedCleanly(),
                verified.hasAudio()
        );
        out.println("[VERIFY] " + verified.videoStreamInfo());
        if (verified.audioStreamInfo() != null) {
            out.println("[VERIFY] " + verified.audioStreamInfo());
        }
    }

    private static String requireOptionValue(String[] args, int valueIndex, String optionName) {
        if (valueIndex >= args.length) {
            throw new IllegalArgumentException("Thieu gia tri cho tuy chon " + optionName);
        }
        return args[valueIndex];
    }

    private static int parseIntOption(String raw, String optionName) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Gia tri so nguyen khong hop le cho " + optionName + ": " + raw);
        }
    }

    private static long parseLongOption(String raw, String optionName) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Gia tri so nguyen khong hop le cho " + optionName + ": " + raw);
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("Cach dung HevcVideoService:");
        out.println("  HevcVideoService <input.mp4> <output.mp4> [--verify] [--ffmpeg <path>] [--threads <n>] [--timeout <sec>] [--crf <n>] [--preset <name>]");
        out.println("  HevcVideoService verify <hevc.mp4> [--ffmpeg <path>] [--timeout <sec>]");
        out.println("Bien moi truong FFmpeg: " + ENV_FFMPEG + " (mac dinh dung lenh 'ffmpeg' tren PATH).");
    }

    private record ProcessRunResult(int exitCode, boolean timedOut, String output) {
    }

    private record TranscodeOutcome(TranscodeResult transcode, VerificationResult verification) {
    }

    private record Mp4Box(String type, long payloadStart, long end) {
    }

    record Mp4InspectResult(boolean hasFtyp, Set<String> sampleEntries) {
    }

    /**
     * Kết quả chuyển mã MP4 sang HEVC thành công.
     */
    public record TranscodeResult(
            Path inputPath,
            Path outputPath,
            long inputBytes,
            long outputBytes,
            String videoCodec,
            String codecTag,
            String pixelFormat,
            int maxThreads,
            long elapsedMillis,
            List<String> command
    ) {
    }

    /**
     * Kết quả xác minh tệp MP4 HEVC bằng FFmpeg.
     */
    public record VerificationResult(
            Path filePath,
            long fileBytes,
            String videoStreamInfo,
            String audioStreamInfo,
            boolean hasAudio,
            boolean decodedCleanly
    ) {
    }

    /**
     * Ngoại lệ khi quá trình chuyển mã hoặc xác minh HEVC gặp lỗi.
     */
    public static class HevcTranscodeException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int exitCode;
        private final String ffmpegOutput;

        public HevcTranscodeException(String message, int exitCode, String ffmpegOutput) {
            super(message);
            this.exitCode = exitCode;
            this.ffmpegOutput = ffmpegOutput != null ? ffmpegOutput : "";
        }

        public HevcTranscodeException(String message, int exitCode, String ffmpegOutput, Throwable cause) {
            super(message, cause);
            this.exitCode = exitCode;
            this.ffmpegOutput = ffmpegOutput != null ? ffmpegOutput : "";
        }

        public int getExitCode() {
            return exitCode;
        }

        public String getFfmpegOutput() {
            return ffmpegOutput;
        }
    }

    /**
     * Ngoại lệ khi không tìm thấy hoặc không khởi chạy được trình thực thi FFmpeg.
     */
    public static final class FfmpegNotFoundException extends HevcTranscodeException {
        private static final long serialVersionUID = 1L;

        public FfmpegNotFoundException(String message) {
            super(message, -1, "");
        }

        public FfmpegNotFoundException(String message, Throwable cause) {
            super(message, -1, "", cause);
        }
    }

    /**
     * Ngoại lệ khi tiến trình FFmpeg chạy vượt quá giới hạn thời gian cho phép.
     */
    public static final class HevcTimeoutException extends HevcTranscodeException {
        private static final long serialVersionUID = 1L;

        public HevcTimeoutException(String message, String ffmpegOutput) {
            super(message, -1, ffmpegOutput);
        }
    }
}
