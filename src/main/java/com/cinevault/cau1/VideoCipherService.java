package com.cinevault.cau1;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Core binary file chunking, merging, and XOR demo packaging service for CineVault Transfer.
 *
 * <p>Supports two workflows without loading the entire file into memory:</p>
 * <ul>
 *   <li>Lossless binary split/merge (images, PDFs, arbitrary binary files) using fixed 100-byte
 *       chunks ({@code .part1}, {@code .part2}, ...).</li>
 *   <li>MP4 video packaging into {@code <name>.vault} by XOR-transforming each valid chunk with
 *       a shared demo key (default {@value #DEFAULT_SECRET_KEY}), and decoding directly from the
 *       {@code .vault} file back to {@code decoded_<name>.mp4}.</li>
 * </ul>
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
     *
     * @param sourceFile source file to split
     * @return split stage result containing temp directory, part list, part count, and byte count
     * @throws IOException if the source file cannot be read or chunk files cannot be written
     */
    public SplitResult splitFile(Path sourceFile) throws IOException {
        return splitFile(sourceFile, false, null);
    }

    /**
     * Splits a file sequentially into physical 100-byte chunks inside a unique per-run temporary
     * directory, optionally applying XOR transformation to the valid bytes of each chunk.
     *
     * @param sourceFile source file to split
     * @param applyXor   {@code true} to XOR each chunk before writing, {@code false} for lossless copy
     * @param secretKey  XOR key (required when {@code applyXor} is {@code true})
     * @return split stage result with part count and exact byte count (counted once, never doubled)
     * @throws IOException if reading or writing fails
     */
    public SplitResult splitFile(Path sourceFile, boolean applyXor, String secretKey) throws IOException {
        Path normalizedSource = validateReadableSource(sourceFile);
        byte[] keyBytes = applyXor ? validateAndEncodeKey(secretKey) : null;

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
            while ((bytesRead = readFullChunk(in, buffer)) > 0) {
                if (applyXor) {
                    applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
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
     *
     * <p>If any expected part is missing, a {@link MissingPartException} is thrown and no partial
     * output file is published.</p>
     *
     * @param splitResult       result from a prior split operation
     * @param outputFile        destination path (must differ from the source file)
     * @param cleanupAfterMerge if {@code true}, deletes only this run's temp directory after a successful merge
     * @return merge stage result
     * @throws IOException if any expected part is missing or I/O fails
     */
    public MergeResult mergeParts(SplitResult splitResult, Path outputFile, boolean cleanupAfterMerge)
            throws IOException {
        Objects.requireNonNull(splitResult, "splitResult must not be null");
        validateSplitResultMetadata(splitResult);
        Path normalizedOutput = validateOutputPath(outputFile, splitResult.getSourceFile());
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
     *
     * <p>Uses a staging temporary file and publishes {@code outputFile} only after every expected
     * part has been merged without error. When {@code partDirectory} was produced by
     * {@link #splitFile(Path, boolean, String)}, automatically enforces the recorded source-file
     * protection, expected part count, and exact total byte size (including final part length).
     * Never overwrites any input {@code .partN} file.</p>
     *
     * @param partDirectory     directory containing the physical {@code .partN} files
     * @param partPrefix        filename prefix before {@code .partN}
     * @param expectedPartCount exact number of expected parts ({@code >= 0})
     * @param outputFile        destination path
     * @return merge stage result with merged part count and exact byte count
     * @throws MissingPartException if one or more expected parts are missing or unreadable
     * @throws IOException          if another I/O error occurs
     */
    public MergeResult mergeParts(Path partDirectory, String partPrefix, int expectedPartCount, Path outputFile)
            throws IOException {
        return mergePartsInternal(partDirectory, partPrefix, expectedPartCount, null, null, outputFile);
    }

    /**
     * Merges expected part files {@code <partPrefix>.part1} .. {@code <partPrefix>.part<expectedPartCount>}
     * with an explicit exact {@code expectedTotalBytes} verification (validating the exact length of
     * the final chunk even for external directories not split in the current JVM).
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
        Path normalizedOutput = validateOutputPath(outputFile, declaredSourceFile);
        if (isSamePathOrFile(normalizedOutput, normalizedPartDir)) {
            throw new IllegalArgumentException("Duong dan dau ra khong duoc trung thu muc manh tam: " + normalizedOutput);
        }

        // Enforce recorded split metadata whenever partDirectory corresponds to a tracked split run,
        // preventing source-file overwrite and mismatched/truncated final chunks even on the 4-arg overload.
        RunMetadata trackedMeta = lookupRunMetadata(normalizedPartDir);
        Long effectiveExpectedTotalBytes = expectedTotalBytes;
        if (trackedMeta != null) {
            validateDistinctPaths(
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

        Path canonicalOutput = canonicalizePath(normalizedOutput);
        Path canonicalPartDir = canonicalizePath(normalizedPartDir);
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
                        while ((bytesRead = readFullChunk(partIn, buffer)) > 0) {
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
        Path normalizedSource = validateReadableSource(sourceFile);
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
     * per-run temp directory so the caller can inspect {@code .part1}, {@code .part2}, ... before
     * calling {@link #cleanupPartDirectory(Path)}.
     */
    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile, boolean keepTempParts)
            throws IOException {
        Path normalizedSource = validateReadableSource(sourceFile);
        boolean autoStream = !keepTempParts && Files.size(normalizedSource) > AUTO_STREAMING_THRESHOLD_BYTES;
        return splitAndMergeFile(normalizedSource, outputFile, keepTempParts, autoStream);
    }

    /**
     * Lossless 100-byte split and merge with explicit control over streaming fast-path vs physical
     * {@code .partN} temp files.
     *
     * @param sourceFile    input file (left untouched)
     * @param outputFile    destination path
     * @param keepTempParts {@code true} to retain per-run {@code .partN} files on disk
     * @param streamingMode {@code true} to process strictly in 100-byte chunks via buffered streams
     *                      with zero intermediate {@code .partN} disk files (cannot combine with
     *                      {@code keepTempParts=true})
     */
    public TransferResult splitAndMergeFile(
            Path sourceFile,
            Path outputFile,
            boolean keepTempParts,
            boolean streamingMode
    ) throws IOException {
        Path normalizedSource = validateReadableSource(sourceFile);
        Path normalizedOutput = validateOutputPath(outputFile, normalizedSource);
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
     * with {@value #DEFAULT_SECRET_KEY} and cleans up temp parts after merge (TV1-03).
     */
    public TransferResult packVideoToVault(Path sourceVideoFile) throws IOException {
        Path normalizedSource = validateReadableSource(sourceVideoFile);
        Path defaultVault = resolveDefaultVaultPath(normalizedSource);
        return packVideoToVault(normalizedSource, defaultVault, DEFAULT_SECRET_KEY, false);
    }

    /**
     * Packs a video file into {@code vaultOutputFile} using {@value #DEFAULT_SECRET_KEY}.
     */
    public TransferResult packVideoToVault(Path sourceVideoFile, Path vaultOutputFile) throws IOException {
        return packVideoToVault(sourceVideoFile, vaultOutputFile, DEFAULT_SECRET_KEY, false);
    }

    /**
     * Packs a video file into {@code vaultOutputFile} by splitting into 100-byte chunks, XORing
     * each valid chunk with {@code secretKey}, and merging into a single {@code .vault} file.
     * Files larger than {@value #AUTO_STREAMING_THRESHOLD_BYTES} bytes automatically use the
     * streaming 100-byte buffered pipeline when {@code keepTempParts} is {@code false}.
     *
     * @param sourceVideoFile input video file (left untouched)
     * @param vaultOutputFile destination {@code .vault} file path
     * @param secretKey       non-empty demo XOR key
     * @param keepTempParts   {@code true} to retain per-run {@code .partN} files for inspection
     * @return transfer result with per-stage logs, part count, and byte count
     * @throws IOException if reading or writing fails
     */
    public TransferResult packVideoToVault(
            Path sourceVideoFile,
            Path vaultOutputFile,
            String secretKey,
            boolean keepTempParts
    ) throws IOException {
        Path normalizedSource = validateReadableSource(sourceVideoFile);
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
        Path normalizedSource = validateReadableSource(sourceVideoFile);
        Path normalizedVault = validateOutputPath(vaultOutputFile, normalizedSource);
        validateAndEncodeKey(secretKey);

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
     * High-speed buffered pipeline that reads sequentially in exact {@value #CHUNK_SIZE}-byte
     * blocks ({@code byte[100]}), optionally XOR-transforms each block, and writes directly to
     * a staging file before atomic replacement—eliminating 100,000+ tiny NTFS/Docker temp files
     * for multi-megabyte videos while producing byte-for-byte identical output.
     */
    private TransferResult runStreaming100BytePipeline(
            String mode,
            Path normalizedSource,
            Path normalizedOutput,
            boolean applyXor,
            String secretKey
    ) throws IOException {
        byte[] keyBytes = applyXor ? validateAndEncodeKey(secretKey) : null;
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
                while ((bytesRead = readFullChunk(in, buffer)) > 0) {
                    if (applyXor) {
                        applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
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
     * Decodes a {@code .vault} file directly back to {@code <dataDir>/decoded_<name>.mp4}
     * using {@value #DEFAULT_SECRET_KEY}, without touching the original video or old part files.
     */
    public DecodeResult decodeVaultToVideo(Path vaultFile) throws IOException {
        Path normalizedVault = validateReadableSource(vaultFile);
        Path defaultDecoded = resolveDefaultDecodedPath(normalizedVault);
        return decodeVaultToVideo(normalizedVault, defaultDecoded, DEFAULT_SECRET_KEY);
    }

    /**
     * Decodes a {@code .vault} file directly into {@code outputVideoFile} using
     * {@value #DEFAULT_SECRET_KEY}.
     */
    public DecodeResult decodeVaultToVideo(Path vaultFile, Path outputVideoFile) throws IOException {
        return decodeVaultToVideo(vaultFile, outputVideoFile, DEFAULT_SECRET_KEY);
    }

    /**
     * Reads {@code vaultFile} sequentially in 100-byte blocks via {@link FileInputStream}, applies
     * XOR with {@code secretKey}, and writes the restored video to {@code outputVideoFile}.
     *
     * <p>This method reads strictly from {@code vaultFile} and never references the original video
     * or any previously generated {@code .partN} files.</p>
     *
     * @param vaultFile       input {@code .vault} file
     * @param outputVideoFile destination video path (e.g. {@code decoded_<name>.mp4})
     * @param secretKey       non-empty demo XOR key matching the pack step
     * @return decode result with block count, byte count, output path, and log lines
     * @throws IOException if reading or writing fails
     */
    public DecodeResult decodeVaultToVideo(Path vaultFile, Path outputVideoFile, String secretKey)
            throws IOException {
        Path normalizedVault = validateReadableSource(vaultFile);
        Path normalizedOutput = validateOutputPath(outputVideoFile, normalizedVault);
        byte[] keyBytes = validateAndEncodeKey(secretKey);

        Path parentDir = normalizedOutput.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }

        Path stagingFile = Files.createTempFile(
                parentDir != null ? parentDir : dataDir,
                ".cinevault-decode-",
                ".tmp"
        );

        byte[] buffer = new byte[CHUNK_SIZE];
        long totalBytes = 0L;
        int totalParts = 0;
        boolean published = false;

        try {
            try (InputStream in = new BufferedInputStream(new FileInputStream(normalizedVault.toFile()), IO_BUFFER_SIZE);
                 BufferedOutputStream out = new BufferedOutputStream(
                         new FileOutputStream(stagingFile.toFile()), IO_BUFFER_SIZE)) {
                int bytesRead;
                while ((bytesRead = readFullChunk(in, buffer)) > 0) {
                    applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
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

        String stageLog = String.format(
                "[DECODE] vault=%s -> output=%s | parts=%d | bytes=%d | %s",
                normalizedVault.getFileName(),
                normalizedOutput.getFileName(),
                totalParts,
                totalBytes,
                XOR_DEMO_NOTE
        );

        return new DecodeResult(
                normalizedVault,
                normalizedOutput,
                totalParts,
                totalBytes,
                true,
                List.of(stageLog)
        );
    }

    /**
     * Deletes only the specified per-run temporary chunk directory created by this service for a
     * split run. Refuses to delete unmanaged directories (even inside {@link #getTempRootDir()})
     * and treats a repeated cleanup call on an already-cleaned run directory as an idempotent no-op.
     *
     * @param runPartDirectory per-run temp directory returned by {@link SplitResult#getPartDirectory()}
     * @throws IOException if deletion fails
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
        sorted.sort(Comparator.comparingInt(VideoCipherService::extractPartNumber));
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
        String baseName = stripExtension(sourceVideoFile.getFileName().toString());
        return dataDir.resolve(baseName + VAULT_EXTENSION).normalize();
    }

    public Path resolveDefaultDecodedPath(Path vaultFile) {
        String fileName = vaultFile.getFileName().toString();
        String baseName = fileName.endsWith(VAULT_EXTENSION)
                ? fileName.substring(0, fileName.length() - VAULT_EXTENSION.length())
                : stripExtension(fileName);
        return dataDir.resolve(DECODED_PREFIX + baseName + ".mp4").normalize();
    }

    /**
     * Reads up to {@code buffer.length} bytes into {@code buffer}, looping across short reads until
     * either the buffer is full or EOF is reached.
     */
    private static int readFullChunk(InputStream in, byte[] buffer) throws IOException {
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

    private static void applyXorInPlace(byte[] buffer, int length, byte[] keyBytes, long streamOffset) {
        int keyLen = keyBytes.length;
        int keyIdx = (int) (streamOffset % keyLen);
        for (int i = 0; i < length; i++) {
            buffer[i] = (byte) (buffer[i] ^ keyBytes[keyIdx]);
            if (++keyIdx == keyLen) {
                keyIdx = 0;
            }
        }
    }

    private static byte[] validateAndEncodeKey(String secretKey) {
        if (secretKey == null || secretKey.isEmpty()) {
            throw new IllegalArgumentException("secretKey must not be null or empty");
        }
        return secretKey.getBytes(StandardCharsets.UTF_8);
    }

    private static Path validateReadableSource(Path sourceFile) throws IOException {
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

    private static Path validateOutputPath(Path outputFile, Path sourceFile) throws IOException {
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

    private static void validateDistinctPaths(Path first, Path second, String reason) throws IOException {
        if (isSamePathOrFile(first, second)) {
            throw new IllegalArgumentException(reason + ": " + first.toAbsolutePath().normalize());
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

    private static boolean isSameOrInsideDirectory(Path candidatePath, Path directory) throws IOException {
        Path normCandidate = candidatePath.toAbsolutePath().normalize();
        Path normDir = directory.toAbsolutePath().normalize();
        if (normCandidate.startsWith(normDir)) {
            return true;
        }
        return canonicalizePath(normCandidate).startsWith(canonicalizePath(normDir));
    }

    private static Path canonicalizeDirectoryTarget(Path normalizedPath) throws IOException {
        Path parent = normalizedPath.getParent();
        if (parent == null) {
            return normalizedPath;
        }
        return canonicalizePath(parent).resolve(normalizedPath.getFileName()).normalize();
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

    private static String stripExtension(String fileName) {
        int dotIdx = fileName.lastIndexOf('.');
        if (dotIdx <= 0) {
            return fileName;
        }
        return fileName.substring(0, dotIdx);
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

    /**
     * CLI demo entry point supporting both TV1-02 (lossless image/PDF split-merge) and TV1-03
     * (MP4 pack to {@code .vault} and decode to {@code decoded_<name>.mp4}).
     *
     * <p>Usage:</p>
     * <pre>
     *   VideoCipherService &lt;imageOrPdfPath&gt; [--output &lt;path&gt;] [--data-dir &lt;dir&gt;] [--keep-parts]
     *   VideoCipherService binary &lt;inputPath&gt; [--output &lt;path&gt;] [--data-dir &lt;dir&gt;] [--keep-parts]
     *   VideoCipherService pack &lt;mp4Path&gt; [--output &lt;vaultPath&gt;] [--data-dir &lt;dir&gt;] [--key &lt;key&gt;] [--keep-parts]
     *   VideoCipherService decode &lt;vaultPath&gt; [--output &lt;mp4Path&gt;] [--data-dir &lt;dir&gt;] [--key &lt;key&gt;]
     *   VideoCipherService roundtrip-video &lt;mp4Path&gt; [--output &lt;decodedMp4Path&gt;] [--data-dir &lt;dir&gt;] [--key &lt;key&gt;] [--keep-parts]
     * </pre>
     */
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
