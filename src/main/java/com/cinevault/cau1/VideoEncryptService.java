package com.cinevault.cau1;

import com.cinevault.cau1.VideoCipherService.MergeResult;
import com.cinevault.cau1.VideoCipherService.MissingPartException;
import com.cinevault.cau1.VideoCipherService.SplitResult;
import com.cinevault.cau1.VideoCipherService.TransferResult;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.cinevault.cau1.VideoCipherService.AUTO_STREAMING_THRESHOLD_BYTES;
import static com.cinevault.cau1.VideoCipherService.CHUNK_SIZE;
import static com.cinevault.cau1.VideoCipherService.DEFAULT_DATA_DIR;
import static com.cinevault.cau1.VideoCipherService.DEFAULT_SECRET_KEY;
import static com.cinevault.cau1.VideoCipherService.IO_BUFFER_SIZE;
import static com.cinevault.cau1.VideoCipherService.PART_MARKER;
import static com.cinevault.cau1.VideoCipherService.RECONSTRUCTED_PREFIX;
import static com.cinevault.cau1.VideoCipherService.VAULT_EXTENSION;
import static com.cinevault.cau1.VideoCipherService.XOR_DEMO_NOTE;

/**
 * Dich vu chia/ghep manh 100 byte va ma hoa (dong goi XOR) video thanh tep {@code .vault} cua Cau 1.
 *
 * <p>Ho tro ca che do tao manh vat ly {@code .part1}, {@code .part2}, ... (kem theo doi va don dep
 * an toan thu muc tam) va che do streaming 100 byte bang bo dem cho tep dung luong lon.</p>
 */
public class VideoEncryptService {

    private static final Pattern PART_NUMBER_PATTERN = Pattern.compile("\\.part(\\d+)$");
    private static final int MAX_TRACKED_CLEANED_DIRS = 10_000;
    private static final Object STATIC_METADATA_LOCK = new Object();
    private static final Map<Path, RunMetadata> RUN_METADATA_BY_DIR =
            new LinkedHashMap<Path, RunMetadata>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Path, RunMetadata> eldest) {
                    return size() > MAX_TRACKED_CLEANED_DIRS;
                }
            };

    private final Path dataDir;
    private final Path tempRootDir;
    private final Object runDirLock = new Object();
    private final Map<Path, ManagedRunRecord> managedRunDirs = new HashMap<>();
    private final Set<Path> cleanedRunDirs = Collections.newSetFromMap(
            new LinkedHashMap<Path, Boolean>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Path, Boolean> eldest) {
                    return size() > MAX_TRACKED_CLEANED_DIRS;
                }
            }
    );

    /**
     * Khoi tao dich vu ma hoa/dong goi voi thu muc du lieu mac dinh ({@code shared_data/}).
     */
    public VideoEncryptService() {
        this(DEFAULT_DATA_DIR);
    }

    /**
     * Khoi tao dich vu ma hoa/dong goi voi thu muc du lieu chi dinh.
     *
     * @param dataDir thu muc co so chua tep dau ra va thu muc tam theo tung luot chay
     */
    public VideoEncryptService(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir must not be null");
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.tempRootDir = this.dataDir.resolve("tmp").normalize();
    }

    public Path getDataDir() {
        return dataDir;
    }

    public Path getTempRootDir() {
        return tempRootDir;
    }

    /**
     * Splits a file sequentially into physical 100-byte chunks ({@code .part1}, {@code .part2}, ...)
     * inside an isolated per-run temporary directory without modifying the original file.
     */
    public SplitResult splitFile(Path sourceFile) throws IOException {
        return splitFile(sourceFile, false, null);
    }

    /**
     * Splits a file sequentially into physical 100-byte chunks inside a unique per-run temporary
     * directory, optionally applying XOR transformation to the valid bytes of each chunk.
     */
    public SplitResult splitFile(Path sourceFile, boolean applyXor, String secretKey) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceFile);
        byte[] keyBytes = applyXor ? VideoCipherService.validateAndEncodeKey(secretKey) : null;

        String fileName = normalizedSource.getFileName().toString();
        ensureSafeTempRootDirectory();
        Path runDir = Files.createTempDirectory(tempRootDir, sanitizeDirPrefix(fileName) + "-");
        ManagedRunRecord runRecord = registerManagedRunDirectory(runDir, normalizedSource, fileName);

        List<Path> partFiles = new ArrayList<>();
        byte[] buffer = new byte[CHUNK_SIZE];
        long totalBytes = 0L;
        int partIndex = 0;

        try (InputStream in = new BufferedInputStream(new FileInputStream(normalizedSource.toFile()), IO_BUFFER_SIZE)) {
            int bytesRead;
            while ((bytesRead = VideoCipherService.readFullChunk(in, buffer)) > 0) {
                if (applyXor) {
                    VideoCipherService.applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
                }
                partIndex++;
                String partName = fileName + PART_MARKER + partIndex;
                synchronized (runDirLock) {
                    runRecord.allowedPartNames.add(partName);
                }
                Path partPath = runDir.resolve(partName);
                try (FileOutputStream partOut = new FileOutputStream(partPath.toFile())) {
                    partOut.write(buffer, 0, bytesRead);
                }
                partFiles.add(partPath);
                totalBytes += bytesRead;
            }
            finalizeManagedRunMetadata(runRecord, partIndex, totalBytes);
        } catch (IOException | RuntimeException ex) {
            cleanupPartDirectoryQuietly(runDir);
            throw ex;
        }

        String stageLabel = applyXor ? "SPLIT+XOR" : "SPLIT";
        String stageLog = String.format(
                "[%s] source=%s | parts=%d | bytes=%d | partDir=%s%s",
                stageLabel,
                normalizedSource.getFileName(),
                partIndex,
                totalBytes,
                runDir,
                applyXor ? " | " + XOR_DEMO_NOTE : ""
        );

        return new SplitResult(
                normalizedSource,
                runDir,
                fileName,
                Collections.unmodifiableList(partFiles),
                partIndex,
                totalBytes,
                applyXor,
                stageLog
        );
    }

    /**
     * Merges the expected part files from a {@link SplitResult} in strict numeric order
     * ({@code .part1}, {@code .part2}, ..., {@code .part10}, ...) into {@code outputFile}.
     */
    public MergeResult mergeParts(SplitResult splitResult, Path outputFile, boolean cleanupAfterMerge)
            throws IOException {
        Objects.requireNonNull(splitResult, "splitResult must not be null");
        validateSplitResultMetadata(splitResult);
        Path normalizedOutput = VideoCipherService.validateOutputPath(outputFile, splitResult.getSourceFile());
        Path normalizedPartDir = splitResult.getPartDirectory().toAbsolutePath().normalize();

        if (cleanupAfterMerge) {
            if (isSameOrInsideDirectory(normalizedOutput, normalizedPartDir)) {
                throw new IllegalArgumentException(
                        "Duong dan dau ra khong duoc nam trong thu muc tam sap don: " + normalizedOutput
                );
            }
            if (Files.exists(normalizedPartDir, LinkOption.NOFOLLOW_LINKS)) {
                validateActiveManagedRunDirectory(normalizedPartDir);
            }
        }

        MergeResult result = mergePartsInternal(
                normalizedPartDir,
                splitResult.getPartPrefix(),
                splitResult.getTotalParts(),
                splitResult.getTotalBytes(),
                splitResult.getSourceFile(),
                normalizedOutput
        );
        if (!cleanupAfterMerge) {
            return result;
        }
        try {
            cleanupPartDirectory(normalizedPartDir);
            return new MergeResult(
                    result.getOutputPath(),
                    result.getTotalParts(),
                    result.getTotalBytes(),
                    result.getStageLog(),
                    true,
                    null,
                    null
            );
        } catch (IOException cleanupEx) {
            String warning = "Da cong bo tep dich thanh cong nhung chua don duoc thu muc tam "
                    + normalizedPartDir
                    + " (co the goi cleanupPartDirectory lai): "
                    + cleanupEx.getClass().getSimpleName()
                    + (cleanupEx.getMessage() != null ? (": " + cleanupEx.getMessage()) : "");
            return new MergeResult(
                    result.getOutputPath(),
                    result.getTotalParts(),
                    result.getTotalBytes(),
                    result.getStageLog() + " | cleanupWarning=" + warning,
                    false,
                    cleanupEx,
                    warning
            );
        }
    }

    /**
     * Merges expected part files {@code <partPrefix>.part1} .. {@code <partPrefix>.part<expectedPartCount>}
     * in numeric order into {@code outputFile}.
     */
    public MergeResult mergeParts(Path partDirectory, String partPrefix, int expectedPartCount, Path outputFile)
            throws IOException {
        return mergePartsInternal(partDirectory, partPrefix, expectedPartCount, null, null, outputFile);
    }

    /**
     * Merges expected part files with an explicit exact {@code expectedTotalBytes} verification.
     */
    public MergeResult mergeParts(
            Path partDirectory,
            String partPrefix,
            int expectedPartCount,
            long expectedTotalBytes,
            Path outputFile
    ) throws IOException {
        validateExpectedCountAndBytes(expectedPartCount, expectedTotalBytes);
        return mergePartsInternal(partDirectory, partPrefix, expectedPartCount, expectedTotalBytes, null, outputFile);
    }

    private MergeResult mergePartsInternal(
            Path partDirectory,
            String partPrefix,
            int expectedPartCount,
            Long expectedTotalBytes,
            Path declaredSourceFile,
            Path outputFile
    ) throws IOException {
        Objects.requireNonNull(partDirectory, "partDirectory must not be null");
        validatePartPrefix(partPrefix);
        if (expectedPartCount < 0) {
            throw new IllegalArgumentException("expectedPartCount must be >= 0");
        }
        if (expectedTotalBytes != null) {
            validateExpectedCountAndBytes(expectedPartCount, expectedTotalBytes);
        }
        Path normalizedPartDir = partDirectory.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalizedPartDir)) {
            throw new NoSuchFileException("Thu muc manh tam khong ton tai: " + normalizedPartDir);
        }
        Path normalizedOutput = VideoCipherService.validateOutputPath(outputFile, declaredSourceFile);
        if (VideoCipherService.isSamePathOrFile(normalizedOutput, normalizedPartDir)) {
            throw new IllegalArgumentException("Duong dan dau ra khong duoc trung thu muc manh tam: " + normalizedOutput);
        }

        // Enforce recorded split metadata whenever partDirectory corresponds to a tracked split run,
        // preventing source-file overwrite and mismatched/truncated final chunks even on the 4-arg overload.
        RunMetadata trackedMeta = lookupRunMetadata(normalizedPartDir);
        Long effectiveExpectedTotalBytes = expectedTotalBytes;
        if (trackedMeta != null) {
            VideoCipherService.validateDistinctPaths(
                    normalizedOutput,
                    trackedMeta.sourceRealPath,
                    "Output path must differ from source file so the original file stays untouched"
            );
            if (trackedMeta.partPrefix.equals(partPrefix)) {
                if (expectedPartCount != trackedMeta.totalParts) {
                    throw new IOException(String.format(
                            "So manh du kien (%d) khong khop ket qua chia thuc te (%d) cho '%s'",
                            expectedPartCount,
                            trackedMeta.totalParts,
                            partPrefix
                    ));
                }
                if (effectiveExpectedTotalBytes != null
                        && effectiveExpectedTotalBytes.longValue() != trackedMeta.totalBytes) {
                    throw new IOException(String.format(
                            "Tong dung luong du kien (%d) khong khop ket qua chia thuc te (%d) cho '%s'",
                            effectiveExpectedTotalBytes,
                            trackedMeta.totalBytes,
                            partPrefix
                    ));
                }
                effectiveExpectedTotalBytes = trackedMeta.totalBytes;
            }
        }

        validateNoUnexpectedExtraParts(normalizedPartDir, partPrefix, expectedPartCount);

        List<Path> orderedParts = new ArrayList<>(expectedPartCount);
        long[] declaredSizes = new long[expectedPartCount];
        List<Integer> missingNumbers = new ArrayList<>();
        List<String> missingNames = new ArrayList<>();

        Path canonicalOutput = VideoCipherService.canonicalizePath(normalizedOutput);
        Path canonicalPartDir = VideoCipherService.canonicalizePath(normalizedPartDir);
        boolean outputExists = Files.exists(normalizedOutput, LinkOption.NOFOLLOW_LINKS);
        Object outputFileKey = null;
        if (outputExists) {
            outputFileKey = Files.readAttributes(normalizedOutput, BasicFileAttributes.class).fileKey();
        }

        for (int partNumber = 1; partNumber <= expectedPartCount; partNumber++) {
            String expectedName = partPrefix + PART_MARKER + partNumber;
            Path partPath = normalizedPartDir.resolve(expectedName).normalize();
            if (!Objects.equals(partPath.getParent(), normalizedPartDir)) {
                throw new IllegalArgumentException("Ten manh khong hop le (thoat thu muc): " + expectedName);
            }
            BasicFileAttributes partAttrs;
            try {
                partAttrs = Files.readAttributes(partPath, BasicFileAttributes.class);
            } catch (IOException ex) {
                partAttrs = null;
            }
            if (partAttrs == null || !partAttrs.isRegularFile() || !Files.isReadable(partPath)) {
                missingNumbers.add(partNumber);
                missingNames.add(expectedName);
            } else {
                Path canonicalPart = canonicalPartDir.resolve(expectedName).normalize();
                if (canonicalOutput.equals(canonicalPart)) {
                    throw new IllegalArgumentException(
                            "Output path must not overwrite an input part file: " + normalizedOutput
                    );
                }
                if (outputExists) {
                    Object partKey = partAttrs.fileKey();
                    boolean sameFile;
                    if (outputFileKey != null && partKey != null) {
                        sameFile = outputFileKey.equals(partKey);
                    } else {
                        sameFile = Files.isSameFile(normalizedOutput, partPath);
                    }
                    if (sameFile) {
                        throw new IllegalArgumentException(
                                "Output path must not overwrite an input part file: " + normalizedOutput
                        );
                    }
                }
                orderedParts.add(partPath);
                declaredSizes[partNumber - 1] = partAttrs.size();
            }
        }

        if (!missingNumbers.isEmpty()) {
            throw new MissingPartException(
                    normalizedPartDir,
                    partPrefix,
                    expectedPartCount,
                    missingNumbers,
                    missingNames
            );
        }

        Path parentDir = normalizedOutput.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }

        Path stagingFile = Files.createTempFile(
                parentDir != null ? parentDir : dataDir,
                ".cinevault-merge-",
                ".tmp"
        );

        long totalBytes = 0L;
        byte[] buffer = new byte[CHUNK_SIZE];
        boolean published = false;

        try {
            try (BufferedOutputStream out = new BufferedOutputStream(
                    new FileOutputStream(stagingFile.toFile()), IO_BUFFER_SIZE)) {
                for (int i = 0; i < orderedParts.size(); i++) {
                    Path partPath = orderedParts.get(i);
                    int partNumber = i + 1;
                    if (!Files.isRegularFile(partPath)) {
                        throw new MissingPartException(
                                normalizedPartDir,
                                partPrefix,
                                expectedPartCount,
                                List.of(partNumber),
                                List.of(partPath.getFileName().toString())
                        );
                    }

                    boolean isLastPart = (partNumber == expectedPartCount);
                    long minPartBytes;
                    long maxPartBytes;
                    if (!isLastPart) {
                        minPartBytes = CHUNK_SIZE;
                        maxPartBytes = CHUNK_SIZE;
                    } else if (effectiveExpectedTotalBytes != null) {
                        long expectedLastSize = effectiveExpectedTotalBytes - ((long) (expectedPartCount - 1) * CHUNK_SIZE);
                        minPartBytes = expectedLastSize;
                        maxPartBytes = expectedLastSize;
                    } else {
                        minPartBytes = 1L;
                        maxPartBytes = CHUNK_SIZE;
                    }

                    long declaredSize = declaredSizes[i];
                    if (declaredSize > maxPartBytes) {
                        throw new IOException(String.format(
                                "Manh '%s' qua dai: kich thuoc %d byte, vuot du kien %d byte",
                                partPath.getFileName(),
                                declaredSize,
                                maxPartBytes
                        ));
                    }
                    if (declaredSize < minPartBytes) {
                        String expectedDesc = (minPartBytes == maxPartBytes)
                                ? String.valueOf(minPartBytes)
                                : (minPartBytes + ".." + maxPartBytes);
                        throw new IOException(String.format(
                                "Manh '%s' thieu du lieu: kich thuoc %d byte, du kien %s byte",
                                partPath.getFileName(),
                                declaredSize,
                                expectedDesc
                        ));
                    }

                    long partBytesRead = 0L;
                    try (FileInputStream partIn = new FileInputStream(partPath.toFile())) {
                        int bytesRead;
                        while ((bytesRead = VideoCipherService.readFullChunk(partIn, buffer)) > 0) {
                            partBytesRead += bytesRead;
                            if (partBytesRead > maxPartBytes) {
                                throw new IOException(String.format(
                                        "Manh '%s' qua dai: thuc doc it nhat %d byte, vuot du kien %d byte",
                                        partPath.getFileName(),
                                        partBytesRead,
                                        maxPartBytes
                                ));
                            }
                            out.write(buffer, 0, bytesRead);
                            totalBytes += bytesRead;
                        }
                    }

                    if (partBytesRead < minPartBytes) {
                        String expectedDesc = (minPartBytes == maxPartBytes)
                                ? String.valueOf(minPartBytes)
                                : (minPartBytes + ".." + maxPartBytes);
                        throw new IOException(String.format(
                                "Manh '%s' thieu du lieu: thuc doc %d byte, du kien %s byte",
                                partPath.getFileName(),
                                partBytesRead,
                                expectedDesc
                        ));
                    }
                }
            }

            if (effectiveExpectedTotalBytes != null && totalBytes != effectiveExpectedTotalBytes) {
                throw new IOException(String.format(
                        "Tong dung luong ghep khong khop du kien: thuc doc %d byte, du kien %d byte",
                        totalBytes,
                        effectiveExpectedTotalBytes
                ));
            }

            Files.move(stagingFile, normalizedOutput, StandardCopyOption.REPLACE_EXISTING);
            published = true;
        } finally {
            if (!published) {
                Files.deleteIfExists(stagingFile);
            }
        }

        String stageLog = String.format(
                "[MERGE] output=%s | parts=%d | bytes=%d",
                normalizedOutput.getFileName(),
                expectedPartCount,
                totalBytes
        );

        return new MergeResult(normalizedOutput, expectedPartCount, totalBytes, stageLog);
    }

    /**
     * Lossless 100-byte split and merge for images, PDFs, or any binary file (TV1-02).
     * Writes output to {@code <dataDir>/reconstructed_<originalName>} and cleans up temp parts.
     */
    public TransferResult splitAndMergeFile(Path sourceFile) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceFile);
        Path defaultOutput = resolveDefaultReconstructedPath(normalizedSource);
        return splitAndMergeFile(normalizedSource, defaultOutput, false);
    }

    /**
     * Lossless 100-byte split and merge into a specified output path, cleaning up temp parts.
     */
    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile) throws IOException {
        return splitAndMergeFile(sourceFile, outputFile, false);
    }

    /**
     * Lossless 100-byte split and merge into a specified output path, optionally retaining the
     * per-run temp directory.
     */
    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile, boolean keepTempParts)
            throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceFile);
        boolean autoStream = !keepTempParts && Files.size(normalizedSource) > AUTO_STREAMING_THRESHOLD_BYTES;
        return splitAndMergeFile(normalizedSource, outputFile, keepTempParts, autoStream);
    }

    /**
     * Lossless 100-byte split and merge with explicit control over streaming fast-path vs physical
     * {@code .partN} temp files.
     */
    public TransferResult splitAndMergeFile(
            Path sourceFile,
            Path outputFile,
            boolean keepTempParts,
            boolean streamingMode
    ) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceFile);
        Path normalizedOutput = VideoCipherService.validateOutputPath(outputFile, normalizedSource);
        if (streamingMode) {
            if (keepTempParts) {
                throw new IllegalArgumentException(
                        "Khong the giu manh .partN vat ly khi bat che do streaming 100 byte."
                );
            }
            return runStreaming100BytePipeline("BINARY", normalizedSource, normalizedOutput, false, null);
        }

        SplitResult splitResult = splitFile(normalizedSource, false, null);
        boolean cleaned = false;
        try {
            MergeResult mergeResult = mergeParts(splitResult, normalizedOutput, !keepTempParts);
            cleaned = mergeResult.isTempPartsCleaned();
            List<String> logs = buildTransferLogs("BINARY", splitResult, mergeResult, cleaned);
            return new TransferResult(
                    normalizedSource,
                    mergeResult.getOutputPath(),
                    mergeResult.getTotalParts(),
                    mergeResult.getTotalBytes(),
                    false,
                    splitResult,
                    mergeResult,
                    cleaned,
                    true,
                    logs
            );
        } catch (IOException | RuntimeException ex) {
            if (!keepTempParts) {
                cleanupPartDirectoryQuietly(splitResult.getPartDirectory());
            }
            throw ex;
        }
    }

    /**
     * Packs an MP4 (or video) file into {@code <dataDir>/<name>.vault} using 100-byte XOR chunks
     * with {@value VideoCipherService#DEFAULT_SECRET_KEY} and cleans up temp parts after merge (TV1-03).
     */
    public TransferResult packVideoToVault(Path sourceVideoFile) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceVideoFile);
        Path defaultVault = resolveDefaultVaultPath(normalizedSource);
        return packVideoToVault(normalizedSource, defaultVault, DEFAULT_SECRET_KEY, false);
    }

    /**
     * Packs a video file into {@code vaultOutputFile} using
     * {@value VideoCipherService#DEFAULT_SECRET_KEY}.
     */
    public TransferResult packVideoToVault(Path sourceVideoFile, Path vaultOutputFile) throws IOException {
        return packVideoToVault(sourceVideoFile, vaultOutputFile, DEFAULT_SECRET_KEY, false);
    }

    /**
     * Packs a video file into {@code vaultOutputFile} by splitting into 100-byte chunks, XORing
     * each valid chunk with {@code secretKey}, and merging into a single {@code .vault} file.
     */
    public TransferResult packVideoToVault(
            Path sourceVideoFile,
            Path vaultOutputFile,
            String secretKey,
            boolean keepTempParts
    ) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceVideoFile);
        boolean autoStream = !keepTempParts && Files.size(normalizedSource) > AUTO_STREAMING_THRESHOLD_BYTES;
        return packVideoToVault(normalizedSource, vaultOutputFile, secretKey, keepTempParts, autoStream);
    }

    /**
     * Packs a video file into {@code vaultOutputFile} with explicit control over streaming
     * fast-path vs physical {@code .partN} temp files.
     */
    public TransferResult packVideoToVault(
            Path sourceVideoFile,
            Path vaultOutputFile,
            String secretKey,
            boolean keepTempParts,
            boolean streamingMode
    ) throws IOException {
        Path normalizedSource = VideoCipherService.validateReadableSource(sourceVideoFile);
        Path normalizedVault = VideoCipherService.validateOutputPath(vaultOutputFile, normalizedSource);
        VideoCipherService.validateAndEncodeKey(secretKey);

        if (streamingMode) {
            if (keepTempParts) {
                throw new IllegalArgumentException(
                        "Khong the giu manh .partN vat ly khi bat che do streaming 100 byte."
                );
            }
            return runStreaming100BytePipeline("PACK_VAULT", normalizedSource, normalizedVault, true, secretKey);
        }

        SplitResult splitResult = splitFile(normalizedSource, true, secretKey);
        boolean cleaned = false;
        try {
            MergeResult mergeResult = mergeParts(splitResult, normalizedVault, !keepTempParts);
            cleaned = mergeResult.isTempPartsCleaned();
            List<String> logs = buildTransferLogs("PACK_VAULT", splitResult, mergeResult, cleaned);
            return new TransferResult(
                    normalizedSource,
                    mergeResult.getOutputPath(),
                    mergeResult.getTotalParts(),
                    mergeResult.getTotalBytes(),
                    true,
                    splitResult,
                    mergeResult,
                    cleaned,
                    true,
                    logs
            );
        } catch (IOException | RuntimeException ex) {
            if (!keepTempParts) {
                cleanupPartDirectoryQuietly(splitResult.getPartDirectory());
            }
            throw ex;
        }
    }

    /**
     * High-speed buffered pipeline that reads sequentially in exact
     * {@value VideoCipherService#CHUNK_SIZE}-byte blocks, optionally XOR-transforms each block,
     * and writes directly to a staging file before atomic replacement.
     */
    private TransferResult runStreaming100BytePipeline(
            String mode,
            Path normalizedSource,
            Path normalizedOutput,
            boolean applyXor,
            String secretKey
    ) throws IOException {
        byte[] keyBytes = applyXor ? VideoCipherService.validateAndEncodeKey(secretKey) : null;
        String fileName = normalizedSource.getFileName().toString();
        Path parentDir = normalizedOutput.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }

        Path stagingFile = Files.createTempFile(
                parentDir != null ? parentDir : dataDir,
                ".cinevault-stream-",
                ".tmp"
        );
        // Logical marker path (never created on disk) so callers inspecting tempPartDirectory see it absent.
        Path virtualPartDir = tempRootDir.resolve(
                sanitizeDirPrefix(fileName) + "-stream-" + System.nanoTime()
        ).normalize();

        byte[] buffer = new byte[CHUNK_SIZE];
        long totalBytes = 0L;
        int totalParts = 0;
        boolean published = false;

        try {
            try (InputStream in = new BufferedInputStream(new FileInputStream(normalizedSource.toFile()), IO_BUFFER_SIZE);
                 BufferedOutputStream out = new BufferedOutputStream(
                         new FileOutputStream(stagingFile.toFile()), IO_BUFFER_SIZE)) {
                int bytesRead;
                while ((bytesRead = VideoCipherService.readFullChunk(in, buffer)) > 0) {
                    if (applyXor) {
                        VideoCipherService.applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
                    }
                    out.write(buffer, 0, bytesRead);
                    totalBytes += bytesRead;
                    totalParts++;
                }
            }
            Files.move(stagingFile, normalizedOutput, StandardCopyOption.REPLACE_EXISTING);
            published = true;
        } finally {
            if (!published) {
                Files.deleteIfExists(stagingFile);
            }
        }

        String splitStageLabel = applyXor ? "STREAMING_100B+XOR" : "STREAMING_100B";
        String splitLog = String.format(
                "[%s] source=%s | parts=%d | bytes=%d | chunk=%dB | ioBuffer=%dB%s",
                splitStageLabel,
                fileName,
                totalParts,
                totalBytes,
                CHUNK_SIZE,
                IO_BUFFER_SIZE,
                applyXor ? " | " + XOR_DEMO_NOTE : ""
        );
        String mergeLog = String.format(
                "[MERGE] output=%s | parts=%d | bytes=%d | mode=STREAMING_100B",
                normalizedOutput.getFileName(),
                totalParts,
                totalBytes
        );

        SplitResult splitResult = new SplitResult(
                normalizedSource,
                virtualPartDir,
                fileName,
                List.of(),
                totalParts,
                totalBytes,
                applyXor,
                splitLog
        );
        MergeResult mergeResult = new MergeResult(
                normalizedOutput,
                totalParts,
                totalBytes,
                mergeLog,
                true,
                null,
                null
        );
        List<String> logs = buildTransferLogs(mode, splitResult, mergeResult, true);
        return new TransferResult(
                normalizedSource,
                mergeResult.getOutputPath(),
                totalParts,
                totalBytes,
                applyXor,
                splitResult,
                mergeResult,
                true,
                true,
                logs,
                true
        );
    }

    /**
     * Deletes only the specified per-run temporary chunk directory created by this service for a
     * split run.
     */
    public void cleanupPartDirectory(Path runPartDirectory) throws IOException {
        if (runPartDirectory == null) {
            return;
        }
        Path normalized = runPartDirectory.toAbsolutePath().normalize();
        boolean pathEntryExists = Files.exists(normalized, LinkOption.NOFOLLOW_LINKS);
        if (pathEntryExists) {
            BasicFileAttributes targetAttrs = Files.readAttributes(
                    normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (targetAttrs.isSymbolicLink() || targetAttrs.isOther()) {
                throw new IllegalArgumentException(
                        "Refusing to delete symbolic link or junction/reparse point instead of managed run directory: "
                                + normalized
                );
            }
            if (!targetAttrs.isDirectory()) {
                throw new IllegalArgumentException(
                        "Refusing to delete non-directory path instead of managed run directory: " + normalized
                );
            }
        }

        Path trackedKey = canonicalizeDirectoryTarget(normalized);

        synchronized (runDirLock) {
            ManagedRunRecord record = managedRunDirs.get(trackedKey);
            if (record != null) {
                if (pathEntryExists) {
                    List<Path> verifiedParts = validateAndCollectManagedEntries(normalized, record);
                    for (Path part : verifiedParts) {
                        BasicFileAttributes partAttrs = Files.readAttributes(
                                part, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                        );
                        if (partAttrs.isSymbolicLink() || partAttrs.isOther() || !partAttrs.isRegularFile()) {
                            throw new IllegalArgumentException(
                                    "Refusing to delete non-regular or link entry inside temp directory: " + part
                            );
                        }
                        if (!Objects.equals(part.getParent().toRealPath(), record.realPath)) {
                            throw new IllegalArgumentException(
                                    "Refusing to delete entry whose parent directory was replaced: " + part
                            );
                        }
                        Files.deleteIfExists(part);
                    }
                    // Final non-recursive removal: re-verify identity and delete only an empty real directory.
                    validateManagedDirectoryIdentity(normalized, record);
                    Files.delete(record.realPath);
                }
                managedRunDirs.remove(trackedKey);
                cleanedRunDirs.add(trackedKey);
                removeRunMetadata(record.realPath);
                return;
            }

            if (cleanedRunDirs.contains(trackedKey)) {
                if (!pathEntryExists) {
                    return;
                }
                throw new IllegalArgumentException(
                        "Refusing to delete directory recreated after cleanup: " + normalized
                );
            }

            throw new IllegalArgumentException(
                    "Refusing to delete unmanaged directory not created by this service: " + normalized
            );
        }
    }

    /**
     * Sorts {@code .partN} file paths numerically by {@code N} (ensuring {@code .part2} precedes
     * {@code .part10}).
     */
    public static List<Path> sortPartFilesNumerically(List<Path> partFiles) {
        Objects.requireNonNull(partFiles, "partFiles must not be null");
        List<Path> sorted = new ArrayList<>(partFiles);
        sorted.sort(Comparator.comparingInt(VideoEncryptService::extractPartNumber));
        return sorted;
    }

    /**
     * Extracts the numeric part index from a {@code *.partN} filename.
     */
    public static int extractPartNumber(Path partFile) {
        Objects.requireNonNull(partFile, "partFile must not be null");
        String name = partFile.getFileName().toString();
        Matcher matcher = PART_NUMBER_PATTERN.matcher(name);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Not a valid .partN filename: " + name);
        }
        return Integer.parseInt(matcher.group(1));
    }

    public Path resolveDefaultReconstructedPath(Path sourceFile) {
        String fileName = sourceFile.getFileName().toString();
        return dataDir.resolve(RECONSTRUCTED_PREFIX + fileName).normalize();
    }

    public Path resolveDefaultVaultPath(Path sourceVideoFile) {
        String baseName = VideoCipherService.stripExtension(sourceVideoFile.getFileName().toString());
        return dataDir.resolve(baseName + VAULT_EXTENSION).normalize();
    }

    private static void validateSplitResultMetadata(SplitResult splitResult) {
        Objects.requireNonNull(splitResult.getSourceFile(), "SplitResult.sourceFile must not be null");
        Objects.requireNonNull(splitResult.getPartDirectory(), "SplitResult.partDirectory must not be null");
        validatePartPrefix(splitResult.getPartPrefix());
        validateExpectedCountAndBytes(splitResult.getTotalParts(), splitResult.getTotalBytes());
    }

    private static void validateExpectedCountAndBytes(int totalParts, long totalBytes) {
        if (totalParts < 0 || totalBytes < 0L) {
            throw new IllegalArgumentException(
                    "Metadata manh khong hop le: totalParts=" + totalParts + ", totalBytes=" + totalBytes
            );
        }
        if (totalParts == 0) {
            if (totalBytes != 0L) {
                throw new IllegalArgumentException(
                        "Metadata manh khong hop le: 0 manh nhung totalBytes=" + totalBytes
                );
            }
            return;
        }
        long minExpectedTotal = (long) (totalParts - 1) * CHUNK_SIZE + 1L;
        long maxExpectedTotal = (long) totalParts * CHUNK_SIZE;
        if (totalBytes < minExpectedTotal || totalBytes > maxExpectedTotal) {
            throw new IllegalArgumentException(String.format(
                    "Metadata manh khong hop le: totalParts=%d khong khop totalBytes=%d (hop le %d..%d)",
                    totalParts,
                    totalBytes,
                    minExpectedTotal,
                    maxExpectedTotal
            ));
        }
    }

    private static void validatePartPrefix(String partPrefix) {
        if (partPrefix == null || partPrefix.isBlank()) {
            throw new IllegalArgumentException("partPrefix must not be blank");
        }
        if (".".equals(partPrefix)
                || "..".equals(partPrefix)
                || partPrefix.indexOf('/') >= 0
                || partPrefix.indexOf('\\') >= 0
                || partPrefix.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("partPrefix khong duoc chua ky tu duong dan: " + partPrefix);
        }
    }

    private static void validateNoUnexpectedExtraParts(
            Path normalizedPartDir,
            String partPrefix,
            int expectedPartCount
    ) throws IOException {
        String prefixWithMarker = partPrefix + PART_MARKER;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(normalizedPartDir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(prefixWithMarker)) {
                    continue;
                }
                String suffix = name.substring(prefixWithMarker.length());
                if (suffix.isEmpty() || !suffix.chars().allMatch(Character::isDigit)) {
                    continue;
                }
                int partNum;
                try {
                    partNum = Integer.parseInt(suffix);
                } catch (NumberFormatException ex) {
                    throw new IOException("Phat hien manh co chi so ngoai pham vi: " + name, ex);
                }
                if (partNum < 1 || partNum > expectedPartCount) {
                    throw new IOException(String.format(
                            "Phat hien manh thua '%s' ngoai so manh du kien (%d) cho '%s'",
                            name,
                            expectedPartCount,
                            partPrefix
                    ));
                }
            }
        }
    }

    private void ensureSafeTempRootDirectory() throws IOException {
        if (Files.exists(tempRootDir, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes rootAttrs = Files.readAttributes(
                    tempRootDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (rootAttrs.isSymbolicLink() || rootAttrs.isOther() || !rootAttrs.isDirectory()) {
                throw new IOException(
                        "Thu muc goc tam khong an toan (khong phai thu muc that): " + tempRootDir
                );
            }
            return;
        }
        Files.createDirectories(tempRootDir);
    }

    private ManagedRunRecord registerManagedRunDirectory(
            Path runDir,
            Path normalizedSource,
            String partPrefix
    ) throws IOException {
        Path normalized = runDir.toAbsolutePath().normalize();
        BasicFileAttributes runAttrs = Files.readAttributes(
                normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
        );
        if (runAttrs.isSymbolicLink() || runAttrs.isOther() || !runAttrs.isDirectory()) {
            throw new IOException("Thu muc tam vua tao khong phai thu muc that: " + normalized);
        }
        Path realRunDir = normalized.toRealPath();
        BasicFileAttributes tempRootAttrs = Files.readAttributes(
                tempRootDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
        );
        if (tempRootAttrs.isSymbolicLink() || tempRootAttrs.isOther() || !tempRootAttrs.isDirectory()) {
            throw new IOException("Thu muc goc tam khong phai thu muc that: " + tempRootDir);
        }
        Path realTempRoot = tempRootDir.toRealPath();
        if (!Objects.equals(realRunDir.getParent(), realTempRoot)) {
            throw new IOException("Thu muc tam nam ngoai tempRootDir that: " + realRunDir);
        }
        Path sourceRealPath = normalizedSource.toRealPath();
        ManagedRunRecord record = new ManagedRunRecord(
                realRunDir,
                realTempRoot,
                tempRootAttrs.fileKey(),
                tempRootAttrs.creationTime(),
                sourceRealPath,
                partPrefix,
                runAttrs.fileKey(),
                runAttrs.creationTime()
        );
        synchronized (runDirLock) {
            cleanedRunDirs.remove(realRunDir);
            managedRunDirs.put(realRunDir, record);
        }
        return record;
    }

    private void finalizeManagedRunMetadata(ManagedRunRecord record, int totalParts, long totalBytes) {
        RunMetadata metadata = new RunMetadata(
                record.sourceRealPath,
                record.partPrefix,
                totalParts,
                totalBytes
        );
        synchronized (runDirLock) {
            record.totalParts = totalParts;
            record.totalBytes = totalBytes;
            record.splitCompleted = true;
        }
        synchronized (STATIC_METADATA_LOCK) {
            RUN_METADATA_BY_DIR.put(record.realPath, metadata);
        }
    }

    private static RunMetadata lookupRunMetadata(Path normalizedPartDir) throws IOException {
        if (!Files.exists(normalizedPartDir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Path realDir = normalizedPartDir.toRealPath();
        synchronized (STATIC_METADATA_LOCK) {
            return RUN_METADATA_BY_DIR.get(realDir);
        }
    }

    private static void removeRunMetadata(Path realRunDir) {
        synchronized (STATIC_METADATA_LOCK) {
            RUN_METADATA_BY_DIR.remove(realRunDir);
        }
    }

    private void validateActiveManagedRunDirectory(Path runDir) throws IOException {
        Path normalized = runDir.toAbsolutePath().normalize();
        Path trackedKey = canonicalizeDirectoryTarget(normalized);
        synchronized (runDirLock) {
            ManagedRunRecord record = managedRunDirs.get(trackedKey);
            if (record == null) {
                throw new IllegalArgumentException(
                        "Refusing to clean unmanaged directory not created by this service: " + normalized
                );
            }
            validateAndCollectManagedEntries(normalized, record);
        }
    }

    private void validateManagedDirectoryIdentity(Path normalizedRunDir, ManagedRunRecord record)
            throws IOException {
        if (!Files.exists(tempRootDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(
                    "Refusing to delete temp directory because tempRootDir no longer exists: " + tempRootDir
            );
        }
        BasicFileAttributes rootAttrs = Files.readAttributes(
                tempRootDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
        );
        if (rootAttrs.isSymbolicLink() || rootAttrs.isOther() || !rootAttrs.isDirectory()) {
            throw new IllegalArgumentException(
                    "Refusing to delete temp directory because tempRootDir was replaced with link/junction: "
                            + tempRootDir
            );
        }
        Path currentTempRootReal = tempRootDir.toRealPath();
        if (!Objects.equals(currentTempRootReal, record.tempRootRealPath)) {
            throw new IllegalArgumentException(
                    "Refusing to delete temp directory because tempRootDir target changed: " + tempRootDir
            );
        }
        if (record.tempRootFileKey != null) {
            if (!Objects.equals(record.tempRootFileKey, rootAttrs.fileKey())) {
                throw new IllegalArgumentException(
                        "Refusing to delete temp directory because tempRootDir was replaced (fileKey mismatch): "
                                + tempRootDir
                );
            }
        } else if (record.tempRootCreationTime != null
                && !Objects.equals(record.tempRootCreationTime, rootAttrs.creationTime())) {
            throw new IllegalArgumentException(
                    "Refusing to delete temp directory because tempRootDir was replaced (creationTime mismatch): "
                            + tempRootDir
            );
        }

        BasicFileAttributes dirAttrs = Files.readAttributes(
                normalizedRunDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
        );
        if (dirAttrs.isSymbolicLink() || dirAttrs.isOther() || !dirAttrs.isDirectory()) {
            throw new IllegalArgumentException(
                    "Refusing to delete symbolic link, junction, or non-directory at managed path: "
                            + normalizedRunDir
            );
        }
        Path currentRealPath = normalizedRunDir.toRealPath();
        if (!Objects.equals(currentRealPath, record.realPath)
                || !Objects.equals(currentRealPath.getParent(), record.tempRootRealPath)) {
            throw new IllegalArgumentException(
                    "Refusing to delete replaced temp directory resolving outside original managed path: "
                            + normalizedRunDir
            );
        }
        if (record.fileKey != null) {
            if (!Objects.equals(record.fileKey, dirAttrs.fileKey())) {
                throw new IllegalArgumentException(
                        "Refusing to delete replaced temp directory (fileKey mismatch): " + normalizedRunDir
                );
            }
        } else if (record.creationTime != null && !Objects.equals(record.creationTime, dirAttrs.creationTime())) {
            throw new IllegalArgumentException(
                    "Refusing to delete replaced temp directory (creationTime mismatch): " + normalizedRunDir
            );
        }
    }

    private List<Path> validateAndCollectManagedEntries(Path normalizedRunDir, ManagedRunRecord record)
            throws IOException {
        validateManagedDirectoryIdentity(normalizedRunDir, record);
        List<Path> verifiedParts = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(record.realPath)) {
            for (Path entry : stream) {
                BasicFileAttributes entryAttrs = Files.readAttributes(
                        entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                );
                if (entryAttrs.isSymbolicLink() || entryAttrs.isOther() || !entryAttrs.isRegularFile()) {
                    throw new IllegalArgumentException(
                            "Refusing to delete temp directory containing unexpected subdirectory or link: " + entry
                    );
                }
                String entryName = entry.getFileName().toString();
                if (!record.allowedPartNames.contains(entryName)) {
                    throw new IllegalArgumentException(
                            "Refusing to delete temp directory containing foreign/untracked file: " + entry
                    );
                }
                verifiedParts.add(entry);
            }
        }
        verifiedParts.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return verifiedParts;
    }

    private static boolean isSameOrInsideDirectory(Path candidatePath, Path directory) throws IOException {
        Path normCandidate = candidatePath.toAbsolutePath().normalize();
        Path normDir = directory.toAbsolutePath().normalize();
        if (normCandidate.startsWith(normDir)) {
            return true;
        }
        return VideoCipherService.canonicalizePath(normCandidate)
                .startsWith(VideoCipherService.canonicalizePath(normDir));
    }

    private static Path canonicalizeDirectoryTarget(Path normalizedPath) throws IOException {
        Path parent = normalizedPath.getParent();
        if (parent == null) {
            return normalizedPath;
        }
        return VideoCipherService.canonicalizePath(parent).resolve(normalizedPath.getFileName()).normalize();
    }

    private static String sanitizeDirPrefix(String fileName) {
        String sanitized = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
        return sanitized.isBlank() ? "run" : sanitized;
    }

    private void cleanupPartDirectoryQuietly(Path runPartDirectory) {
        try {
            cleanupPartDirectory(runPartDirectory);
        } catch (IOException | IllegalArgumentException ignored) {
            // Suppress secondary cleanup exception while propagating original failure.
        }
    }

    private static List<String> buildTransferLogs(
            String mode,
            SplitResult splitResult,
            MergeResult mergeResult,
            boolean tempCleaned
    ) {
        List<String> logs = new ArrayList<>(mergeResult.hasCleanupWarning() ? 4 : 3);
        logs.add(splitResult.getStageLog());
        logs.add(mergeResult.getStageLog());
        logs.add(String.format(
                "[SUMMARY:%s] output=%s | totalParts=%d | totalBytes=%d | tempPartsCleaned=%s",
                mode,
                mergeResult.getOutputPath(),
                mergeResult.getTotalParts(),
                mergeResult.getTotalBytes(),
                tempCleaned
        ));
        if (mergeResult.hasCleanupWarning()) {
            logs.add("[CLEANUP_WARN] " + mergeResult.getCleanupWarning());
        }
        return Collections.unmodifiableList(logs);
    }

    private static final class ManagedRunRecord {
        final Path realPath;
        final Path tempRootRealPath;
        final Object tempRootFileKey;
        final FileTime tempRootCreationTime;
        final Path sourceRealPath;
        final String partPrefix;
        final Object fileKey;
        final FileTime creationTime;
        final Set<String> allowedPartNames = new HashSet<>();
        int totalParts;
        long totalBytes;
        boolean splitCompleted;

        ManagedRunRecord(
                Path realPath,
                Path tempRootRealPath,
                Object tempRootFileKey,
                FileTime tempRootCreationTime,
                Path sourceRealPath,
                String partPrefix,
                Object fileKey,
                FileTime creationTime
        ) {
            this.realPath = realPath;
            this.tempRootRealPath = tempRootRealPath;
            this.tempRootFileKey = tempRootFileKey;
            this.tempRootCreationTime = tempRootCreationTime;
            this.sourceRealPath = sourceRealPath;
            this.partPrefix = partPrefix;
            this.fileKey = fileKey;
            this.creationTime = creationTime;
        }
    }

    private static final class RunMetadata {
        final Path sourceRealPath;
        final String partPrefix;
        final int totalParts;
        final long totalBytes;

        RunMetadata(Path sourceRealPath, String partPrefix, int totalParts, long totalBytes) {
            this.sourceRealPath = sourceRealPath;
            this.partPrefix = partPrefix;
            this.totalParts = totalParts;
            this.totalBytes = totalBytes;
        }
    }
}
