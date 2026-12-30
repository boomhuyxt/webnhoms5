package com.cinevault.cau1;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Lop dieu phoi (facade) cho Cau 1, tach phan ma hoa sang {@link VideoEncryptService} va phan
 * giai ma sang {@link VideoDecryptService}.
 *
 * <p>Giu nguyen hang so, kieu du lieu ket qua, cac ham tien ich dung chung (XOR/IO/kiem tra duong
 * dan) va CLI de tuong thich nguoc voi cac module va bai kiem thu hien co.</p>
 *
 * <p><strong>Security note:</strong> The XOR byte transformation is strictly for academic
 * demonstration of byte-stream manipulation in the CineVault Transfer assignment and is NOT
 * cryptographically secure encryption.</p>
 */
public class VideoCipherService {

    public static final int CHUNK_SIZE = 100;
    /** Buffered I/O size (64 KiB) used to avoid 100-byte OS syscall thrashing. */
    public static final int IO_BUFFER_SIZE = 65_536;
    /**
     * When {@code keepTempParts} is {@code false}, files larger than 256 KiB (&gt; 2,621 chunks)
     * automatically use the streaming 100-byte chunk pipeline so multi-MB videos (e.g. 10 MB)
     * pack in a fraction of a second instead of creating/deleting 100,000+ tiny temp files.
     */
    public static final long AUTO_STREAMING_THRESHOLD_BYTES = 262_144L;
    public static final String DEFAULT_SECRET_KEY = "SECRET_KEY";
    public static final Path DEFAULT_DATA_DIR = Path.of("shared_data");
    public static final String VAULT_EXTENSION = ".vault";
    public static final String DECODED_PREFIX = "decoded_";
    public static final String RECONSTRUCTED_PREFIX = "reconstructed_";
    public static final String PART_MARKER = ".part";
    public static final String XOR_DEMO_NOTE =
            "Luu y: Phep XOR chi dung minh hoa bien doi byte trong demo, khong phai ma hoa bao mat thuc te.";

    private final VideoEncryptService encryptService;
    private final VideoDecryptService decryptService;

    /**
     * Creates a service using the default data directory ({@code shared_data/}).
     */
    public VideoCipherService() {
        this(DEFAULT_DATA_DIR);
    }

    /**
     * Creates a service using a caller-specified data directory.
     *
     * @param dataDir base directory for outputs and isolated per-run temporary chunk folders
     */
    public VideoCipherService(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir must not be null");
        Path normalized = dataDir.toAbsolutePath().normalize();
        this.encryptService = new VideoEncryptService(normalized);
        this.decryptService = new VideoDecryptService(normalized);
    }

    public Path getDataDir() {
        return encryptService.getDataDir();
    }

    public Path getTempRootDir() {
        return encryptService.getTempRootDir();
    }

    // --- Uy quyen ma hoa / chia va ghep manh sang VideoEncryptService ---

    public SplitResult splitFile(Path sourceFile) throws IOException {
        return encryptService.splitFile(sourceFile);
    }

    public SplitResult splitFile(Path sourceFile, boolean applyXor, String secretKey) throws IOException {
        return encryptService.splitFile(sourceFile, applyXor, secretKey);
    }

    public MergeResult mergeParts(SplitResult splitResult, Path outputFile, boolean cleanupAfterMerge)
            throws IOException {
        return encryptService.mergeParts(splitResult, outputFile, cleanupAfterMerge);
    }

    public MergeResult mergeParts(Path partDirectory, String partPrefix, int expectedPartCount, Path outputFile)
            throws IOException {
        return encryptService.mergeParts(partDirectory, partPrefix, expectedPartCount, outputFile);
    }

    public MergeResult mergeParts(
            Path partDirectory,
            String partPrefix,
            int expectedPartCount,
            long expectedTotalBytes,
            Path outputFile
    ) throws IOException {
        return encryptService.mergeParts(partDirectory, partPrefix, expectedPartCount, expectedTotalBytes, outputFile);
    }

    public TransferResult splitAndMergeFile(Path sourceFile) throws IOException {
        return encryptService.splitAndMergeFile(sourceFile);
    }

    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile) throws IOException {
        return encryptService.splitAndMergeFile(sourceFile, outputFile);
    }

    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile, boolean keepTempParts)
            throws IOException {
        return encryptService.splitAndMergeFile(sourceFile, outputFile, keepTempParts);
    }

    public TransferResult splitAndMergeFile(
            Path sourceFile,
            Path outputFile,
            boolean keepTempParts,
            boolean streamingMode
    ) throws IOException {
        return encryptService.splitAndMergeFile(sourceFile, outputFile, keepTempParts, streamingMode);
    }

    public TransferResult packVideoToVault(Path sourceVideoFile) throws IOException {
        return encryptService.packVideoToVault(sourceVideoFile);
    }

    public TransferResult packVideoToVault(Path sourceVideoFile, Path vaultOutputFile) throws IOException {
        return encryptService.packVideoToVault(sourceVideoFile, vaultOutputFile);
    }

    public TransferResult packVideoToVault(
            Path sourceVideoFile,
            Path vaultOutputFile,
            String secretKey,
            boolean keepTempParts
    ) throws IOException {
        return encryptService.packVideoToVault(sourceVideoFile, vaultOutputFile, secretKey, keepTempParts);
    }

    public TransferResult packVideoToVault(
            Path sourceVideoFile,
            Path vaultOutputFile,
            String secretKey,
            boolean keepTempParts,
            boolean streamingMode
    ) throws IOException {
        return encryptService.packVideoToVault(sourceVideoFile, vaultOutputFile, secretKey, keepTempParts, streamingMode);
    }

    public void cleanupPartDirectory(Path runPartDirectory) throws IOException {
        encryptService.cleanupPartDirectory(runPartDirectory);
    }

    public static List<Path> sortPartFilesNumerically(List<Path> partFiles) {
        return VideoEncryptService.sortPartFilesNumerically(partFiles);
    }

    public static int extractPartNumber(Path partFile) {
        return VideoEncryptService.extractPartNumber(partFile);
    }

    public Path resolveDefaultReconstructedPath(Path sourceFile) {
        return encryptService.resolveDefaultReconstructedPath(sourceFile);
    }

    public Path resolveDefaultVaultPath(Path sourceVideoFile) {
        return encryptService.resolveDefaultVaultPath(sourceVideoFile);
    }

    // --- Uy quyen giai ma sang VideoDecryptService ---

    public DecodeResult decodeVaultToVideo(Path vaultFile) throws IOException {
        return decryptService.decodeVaultToVideo(vaultFile);
    }

    public DecodeResult decodeVaultToVideo(Path vaultFile, Path outputVideoFile) throws IOException {
        return decryptService.decodeVaultToVideo(vaultFile, outputVideoFile);
    }

    public DecodeResult decodeVaultToVideo(Path vaultFile, Path outputVideoFile, String secretKey)
            throws IOException {
        return decryptService.decodeVaultToVideo(vaultFile, outputVideoFile, secretKey);
    }

    public Path resolveDefaultDecodedPath(Path vaultFile) {
        return decryptService.resolveDefaultDecodedPath(vaultFile);
    }

    // --- Cac ham tien ich dung chung trong package com.cinevault.cau1 ---

    /**
     * Reads up to {@code buffer.length} bytes into {@code buffer}, looping across short reads until
     * either the buffer is full or EOF is reached.
     */
    static int readFullChunk(InputStream in, byte[] buffer) throws IOException {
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

    static void applyXorInPlace(byte[] buffer, int length, byte[] keyBytes, long streamOffset) {
        int keyLen = keyBytes.length;
        int keyIdx = (int) (streamOffset % keyLen);
        for (int i = 0; i < length; i++) {
            buffer[i] = (byte) (buffer[i] ^ keyBytes[keyIdx]);
            if (++keyIdx == keyLen) {
                keyIdx = 0;
            }
        }
    }

    static byte[] validateAndEncodeKey(String secretKey) {
        if (secretKey == null || secretKey.isEmpty()) {
            throw new IllegalArgumentException("secretKey must not be null or empty");
        }
        return secretKey.getBytes(StandardCharsets.UTF_8);
    }

    static Path validateReadableSource(Path sourceFile) throws IOException {
        Objects.requireNonNull(sourceFile, "sourceFile must not be null");
        Path normalized = sourceFile.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new NoSuchFileException("Source file does not exist: " + normalized);
        }
        if (!Files.isRegularFile(normalized)) {
            throw new IOException("Source path is not a regular file: " + normalized);
        }
        return normalized;
    }

    static Path validateOutputPath(Path outputFile, Path sourceFile) throws IOException {
        Objects.requireNonNull(outputFile, "outputFile must not be null");
        Path normalizedOutput = outputFile.toAbsolutePath().normalize();
        if (Files.isDirectory(normalizedOutput)) {
            throw new IllegalArgumentException("Output path must not be a directory: " + normalizedOutput);
        }
        if (sourceFile != null) {
            validateDistinctPaths(
                    normalizedOutput,
                    sourceFile,
                    "Output path must differ from source file so the original file stays untouched"
            );
        }
        return normalizedOutput;
    }

    static void validateDistinctPaths(Path first, Path second, String reason) throws IOException {
        if (isSamePathOrFile(first, second)) {
            throw new IllegalArgumentException(reason + ": " + first.toAbsolutePath().normalize());
        }
    }

    static boolean isSamePathOrFile(Path first, Path second) throws IOException {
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

    static Path canonicalizePath(Path path) throws IOException {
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

    static String stripExtension(String fileName) {
        int dotIdx = fileName.lastIndexOf('.');
        if (dotIdx <= 0) {
            return fileName;
        }
        return fileName.substring(0, dotIdx);
    }

    // --- Kieu du lieu ket qua ---

    /**
     * Exception thrown when one or more expected {@code .partN} files are missing during merge.
     */
    public static final class MissingPartException extends IOException {
        private final Path partDirectory;
        private final String partPrefix;
        private final int expectedPartCount;
        private final List<Integer> missingPartNumbers;
        private final List<String> missingPartNames;

        public MissingPartException(
                Path partDirectory,
                String partPrefix,
                int expectedPartCount,
                List<Integer> missingPartNumbers,
                List<String> missingPartNames
        ) {
            super(String.format(
                    "Thieu %d/%d manh du kien cho '%s' trong thu muc %s: %s",
                    missingPartNumbers.size(),
                    expectedPartCount,
                    partPrefix,
                    partDirectory,
                    missingPartNames
            ));
            this.partDirectory = partDirectory;
            this.partPrefix = partPrefix;
            this.expectedPartCount = expectedPartCount;
            this.missingPartNumbers = List.copyOf(missingPartNumbers);
            this.missingPartNames = List.copyOf(missingPartNames);
        }

        public Path getPartDirectory() {
            return partDirectory;
        }

        public String getPartPrefix() {
            return partPrefix;
        }

        public int getExpectedPartCount() {
            return expectedPartCount;
        }

        public List<Integer> getMissingPartNumbers() {
            return missingPartNumbers;
        }

        public List<String> getMissingPartNames() {
            return missingPartNames;
        }
    }

    /**
     * Result of the split stage (each chunk written to {@code .part1}, {@code .part2}, ...).
     */
    public static final class SplitResult {
        private final Path sourceFile;
        private final Path partDirectory;
        private final String partPrefix;
        private final List<Path> partFiles;
        private final int totalParts;
        private final long totalBytes;
        private final boolean xorApplied;
        private final String stageLog;

        public SplitResult(
                Path sourceFile,
                Path partDirectory,
                String partPrefix,
                List<Path> partFiles,
                int totalParts,
                long totalBytes,
                boolean xorApplied,
                String stageLog
        ) {
            this.sourceFile = sourceFile;
            this.partDirectory = partDirectory;
            this.partPrefix = partPrefix;
            this.partFiles = partFiles;
            this.totalParts = totalParts;
            this.totalBytes = totalBytes;
            this.xorApplied = xorApplied;
            this.stageLog = stageLog;
        }

        public Path getSourceFile() {
            return sourceFile;
        }

        public Path getPartDirectory() {
            return partDirectory;
        }

        public String getPartPrefix() {
            return partPrefix;
        }

        public List<Path> getPartFiles() {
            return partFiles;
        }

        public int getTotalParts() {
            return totalParts;
        }

        public long getTotalBytes() {
            return totalBytes;
        }

        public boolean isXorApplied() {
            return xorApplied;
        }

        public String getStageLog() {
            return stageLog;
        }
    }

    /**
     * Result of the merge stage. Separates file publication success from post-merge temp cleanup
     * status so callers know when the output file was published even if temp cleanup needs retry.
     */
    public static final class MergeResult {
        private final Path outputPath;
        private final int totalParts;
        private final long totalBytes;
        private final String stageLog;
        private final boolean tempPartsCleaned;
        private final IOException cleanupError;
        private final String cleanupWarning;

        public MergeResult(Path outputPath, int totalParts, long totalBytes, String stageLog) {
            this(outputPath, totalParts, totalBytes, stageLog, false, null, null);
        }

        public MergeResult(
                Path outputPath,
                int totalParts,
                long totalBytes,
                String stageLog,
                boolean tempPartsCleaned,
                IOException cleanupError,
                String cleanupWarning
        ) {
            this.outputPath = outputPath;
            this.totalParts = totalParts;
            this.totalBytes = totalBytes;
            this.stageLog = stageLog;
            this.tempPartsCleaned = tempPartsCleaned;
            this.cleanupError = cleanupError;
            this.cleanupWarning = cleanupWarning;
        }

        public Path getOutputPath() {
            return outputPath;
        }

        public String getOutputFileName() {
            return outputPath.getFileName().toString();
        }

        public int getTotalParts() {
            return totalParts;
        }

        public long getTotalBytes() {
            return totalBytes;
        }

        public String getStageLog() {
            return stageLog;
        }

        public boolean isTempPartsCleaned() {
            return tempPartsCleaned;
        }

        public IOException getCleanupError() {
            return cleanupError;
        }

        public String getCleanupWarning() {
            return cleanupWarning;
        }

        public boolean hasCleanupWarning() {
            return cleanupWarning != null && !cleanupWarning.isBlank();
        }
    }

    /**
     * Combined result for split + merge workflows (lossless binary or XOR {@code .vault} pack).
     * Exposes per-stage results separately so byte counts are never summed twice.
     */
    public static final class TransferResult {
        private final Path sourcePath;
        private final Path outputPath;
        private final int totalParts;
        private final long totalBytes;
        private final boolean xorApplied;
        private final SplitResult splitResult;
        private final MergeResult mergeResult;
        private final boolean tempPartsCleaned;
        private final boolean completed;
        private final List<String> logs;
        private final boolean streamingMode;

        public TransferResult(
                Path sourcePath,
                Path outputPath,
                int totalParts,
                long totalBytes,
                boolean xorApplied,
                SplitResult splitResult,
                MergeResult mergeResult,
                boolean tempPartsCleaned,
                boolean completed,
                List<String> logs
        ) {
            this(sourcePath, outputPath, totalParts, totalBytes, xorApplied, splitResult, mergeResult,
                    tempPartsCleaned, completed, logs, false);
        }

        public TransferResult(
                Path sourcePath,
                Path outputPath,
                int totalParts,
                long totalBytes,
                boolean xorApplied,
                SplitResult splitResult,
                MergeResult mergeResult,
                boolean tempPartsCleaned,
                boolean completed,
                List<String> logs,
                boolean streamingMode
        ) {
            this.sourcePath = sourcePath;
            this.outputPath = outputPath;
            this.totalParts = totalParts;
            this.totalBytes = totalBytes;
            this.xorApplied = xorApplied;
            this.splitResult = splitResult;
            this.mergeResult = mergeResult;
            this.tempPartsCleaned = tempPartsCleaned;
            this.completed = completed;
            this.logs = logs;
            this.streamingMode = streamingMode;
        }

        public boolean isStreamingMode() {
            return streamingMode;
        }

        public Path getSourcePath() {
            return sourcePath;
        }

        public Path getOutputPath() {
            return outputPath;
        }

        public String getOutputFileName() {
            return outputPath.getFileName().toString();
        }

        public int getTotalParts() {
            return totalParts;
        }

        public long getTotalBytes() {
            return totalBytes;
        }

        public boolean isXorApplied() {
            return xorApplied;
        }

        public SplitResult getSplitResult() {
            return splitResult;
        }

        public MergeResult getMergeResult() {
            return mergeResult;
        }

        public Path getTempPartDirectory() {
            return splitResult.getPartDirectory();
        }

        public boolean isTempPartsCleaned() {
            return tempPartsCleaned;
        }

        public IOException getCleanupError() {
            return mergeResult.getCleanupError();
        }

        public String getCleanupWarning() {
            return mergeResult.getCleanupWarning();
        }

        public boolean hasCleanupWarning() {
            return mergeResult.hasCleanupWarning();
        }

        public boolean isCompleted() {
            return completed;
        }

        public List<String> getLogs() {
            return logs;
        }

        public String formatLogs() {
            return String.join(System.lineSeparator(), logs);
        }
    }

    /**
     * Result of decoding a {@code .vault} file back to a playable video file.
     */
    public static final class DecodeResult {
        private final Path inputVaultPath;
        private final Path outputPath;
        private final int totalParts;
        private final long totalBytes;
        private final boolean completed;
        private final List<String> logs;

        public DecodeResult(
                Path inputVaultPath,
                Path outputPath,
                int totalParts,
                long totalBytes,
                boolean completed,
                List<String> logs
        ) {
            this.inputVaultPath = inputVaultPath;
            this.outputPath = outputPath;
            this.totalParts = totalParts;
            this.totalBytes = totalBytes;
            this.completed = completed;
            this.logs = logs;
        }

        public Path getInputVaultPath() {
            return inputVaultPath;
        }

        public Path getOutputPath() {
            return outputPath;
        }

        public String getOutputFileName() {
            return outputPath.getFileName().toString();
        }

        public int getTotalParts() {
            return totalParts;
        }

        public long getTotalBytes() {
            return totalBytes;
        }

        public boolean isCompleted() {
            return completed;
        }

        public List<String> getLogs() {
            return logs;
        }

        public String formatLogs() {
            return String.join(System.lineSeparator(), logs);
        }
    }

    // --- CLI demo ---

    public static void main(String[] args) {
        int exitCode = runCli(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Executes CLI arguments and returns {@code 0} on success or {@code 1} on error.
     */
    public static int runCli(String[] args, PrintStream out, PrintStream err) {
        return runCli(args, out, err, VideoCipherService::new);
    }

    static int runCli(
            String[] args,
            PrintStream out,
            PrintStream err,
            Function<Path, VideoCipherService> serviceFactory
    ) {
        if (args == null || args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage(out);
            return 0;
        }

        String command;
        int argStart;
        switch (args[0]) {
            case "binary", "pack", "decode", "roundtrip-video" -> {
                command = args[0];
                argStart = 1;
            }
            default -> {
                command = "binary";
                argStart = 0;
            }
        }

        if (argStart >= args.length) {
            err.println("Thieu duong dan tep dau vao.");
            printUsage(err);
            return 1;
        }

        Path inputPath = Path.of(args[argStart]);
        Path outputPath = null;
        Path dataDir = DEFAULT_DATA_DIR;
        String key = DEFAULT_SECRET_KEY;
        boolean keepParts = false;

        try {
            for (int i = argStart + 1; i < args.length; i++) {
                switch (args[i]) {
                    case "--output" -> {
                        if (i + 1 >= args.length) {
                            throw new IllegalArgumentException("Thieu gia tri cho --output");
                        }
                        outputPath = Path.of(args[++i]);
                    }
                    case "--data-dir" -> {
                        if (i + 1 >= args.length) {
                            throw new IllegalArgumentException("Thieu gia tri cho --data-dir");
                        }
                        dataDir = Path.of(args[++i]);
                    }
                    case "--key" -> {
                        if (i + 1 >= args.length) {
                            throw new IllegalArgumentException("Thieu gia tri cho --key");
                        }
                        key = args[++i];
                    }
                    case "--keep-parts" -> keepParts = true;
                    default -> throw new IllegalArgumentException("Tham so khong hop le: " + args[i]);
                }
            }

            VideoCipherService service = serviceFactory.apply(dataDir);

            switch (command) {
                case "binary" -> {
                    Path normalizedInput = validateReadableSource(inputPath);
                    Path target = outputPath != null
                            ? outputPath
                            : service.resolveDefaultReconstructedPath(normalizedInput);
                    TransferResult result = service.splitAndMergeFile(normalizedInput, target, keepParts);
                    out.println(result.formatLogs());
                    out.println("[SAVED] File dau ra da luu tai: " + result.getOutputPath().toAbsolutePath().normalize());
                    long mismatch = Files.mismatch(normalizedInput, result.getOutputPath());
                    out.println("[VERIFY] Files.mismatch(source, output)=" + mismatch);
                    if (mismatch != -1L) {
                        err.println("Xac minh that bai: tep phuc hoi khac tep nguon tai byte " + mismatch);
                        return 1;
                    }
                }
                case "pack" -> {
                    Path normalizedInput = validateReadableSource(inputPath);
                    Path target = outputPath != null
                            ? outputPath
                            : service.resolveDefaultVaultPath(normalizedInput);
                    TransferResult result = service.packVideoToVault(normalizedInput, target, key, keepParts);
                    out.println(result.formatLogs());
                    out.println("[SAVED] File .vault da luu tai: " + result.getOutputPath().toAbsolutePath().normalize());
                    long mismatch = Files.mismatch(normalizedInput, result.getOutputPath());
                    out.println("[VERIFY] Files.mismatch(source, vault)=" + mismatch);
                }
                case "decode" -> {
                    Path normalizedInput = validateReadableSource(inputPath);
                    Path target = outputPath != null
                            ? outputPath
                            : service.resolveDefaultDecodedPath(normalizedInput);
                    DecodeResult result = service.decodeVaultToVideo(normalizedInput, target, key);
                    out.println(result.formatLogs());
                    out.println("[SAVED] File da giai ma luu tai: " + result.getOutputPath().toAbsolutePath().normalize());
                }
                case "roundtrip-video" -> {
                    Path normalizedInput = validateReadableSource(inputPath);
                    Path vaultPath = service.resolveDefaultVaultPath(normalizedInput);
                    Path decodedPath = outputPath != null
                            ? outputPath.toAbsolutePath().normalize()
                            : service.resolveDefaultDecodedPath(vaultPath);

                    validateOutputPath(vaultPath, normalizedInput);
                    validateOutputPath(decodedPath, normalizedInput);
                    validateDistinctPaths(
                            decodedPath,
                            vaultPath,
                            "Duong dan dau ra phuc hoi khong duoc trung goi .vault trung gian"
                    );
                    validateAndEncodeKey(key);

                    TransferResult packResult = service.packVideoToVault(normalizedInput, vaultPath, key, keepParts);
                    out.println(packResult.formatLogs());
                    out.println("[SAVED] File .vault da luu tai: " + packResult.getOutputPath().toAbsolutePath().normalize());
                    DecodeResult decodeResult = service.decodeVaultToVideo(vaultPath, decodedPath, key);
                    out.println(decodeResult.formatLogs());
                    out.println("[SAVED] File da giai ma luu tai: " + decodeResult.getOutputPath().toAbsolutePath().normalize());
                    long vaultMismatch = Files.mismatch(normalizedInput, vaultPath);
                    long decodedMismatch = Files.mismatch(normalizedInput, decodedPath);
                    out.println("[VERIFY] Files.mismatch(source, vault)=" + vaultMismatch);
                    out.println("[VERIFY] Files.mismatch(source, decoded)=" + decodedMismatch);
                    if (decodedMismatch != -1L) {
                        err.println("Xac minh that bai: tep phuc hoi khac tep nguon tai byte " + decodedMismatch);
                        return 1;
                    }
                }
                default -> {
                    printUsage(out);
                    return 1;
                }
            }
            return 0;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("Loi xu ly tep: " + ex.getMessage());
            return 1;
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("Cach dung VideoCipherService:");
        out.println("  binary <inputPath> [--output <path>] [--data-dir <dir>] [--keep-parts]");
        out.println("  pack <mp4Path> [--output <vaultPath>] [--data-dir <dir>] [--key <key>] [--keep-parts]");
        out.println("  decode <vaultPath> [--output <mp4Path>] [--data-dir <dir>] [--key <key>]");
        out.println("  roundtrip-video <mp4Path> [--output <decodedMp4Path>] [--data-dir <dir>] [--key <key>] [--keep-parts]");
        out.println("  <imageOrPdfPath> [--output <path>] [--data-dir <dir>] [--keep-parts]  (mac dinh che do binary)");
    }
}
