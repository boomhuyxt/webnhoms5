package com.cinevault.cau1;

import com.cinevault.cau1.VideoCipherService.DecodeResult;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;

import static com.cinevault.cau1.VideoCipherService.CHUNK_SIZE;
import static com.cinevault.cau1.VideoCipherService.DECODED_PREFIX;
import static com.cinevault.cau1.VideoCipherService.DEFAULT_DATA_DIR;
import static com.cinevault.cau1.VideoCipherService.DEFAULT_SECRET_KEY;
import static com.cinevault.cau1.VideoCipherService.IO_BUFFER_SIZE;
import static com.cinevault.cau1.VideoCipherService.VAULT_EXTENSION;
import static com.cinevault.cau1.VideoCipherService.XOR_DEMO_NOTE;

/**
 * Dich vu giai ma goi phim {@code .vault} cua Cau 1.
 *
 * <p>Doc tuan tu tep {@code .vault} theo khoi 100 byte bang {@link FileInputStream}, ap dung XOR
 * nguoc voi khoa bi mat va xuat ra tep video goc qua tep staging tam truoc khi thay the dich.</p>
 */
public class VideoDecryptService {

    private final Path dataDir;

    /**
     * Khoi tao dich vu giai ma voi thu muc du lieu mac dinh ({@code shared_data/}).
     */
    public VideoDecryptService() {
        this(DEFAULT_DATA_DIR);
    }

    /**
     * Khoi tao dich vu giai ma voi thu muc du lieu chi dinh.
     *
     * @param dataDir thu muc co so chua tep dau ra giai ma
     */
    public VideoDecryptService(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir must not be null");
        this.dataDir = dataDir.toAbsolutePath().normalize();
    }

    public Path getDataDir() {
        return dataDir;
    }

    /**
     * Decodes a {@code .vault} file directly back to {@code <dataDir>/decoded_<name>.mp4}
     * using {@value VideoCipherService#DEFAULT_SECRET_KEY}, without touching the original video
     * or old part files.
     */
    public DecodeResult decodeVaultToVideo(Path vaultFile) throws IOException {
        Path normalizedVault = VideoCipherService.validateReadableSource(vaultFile);
        Path defaultDecoded = resolveDefaultDecodedPath(normalizedVault);
        return decodeVaultToVideo(normalizedVault, defaultDecoded, DEFAULT_SECRET_KEY);
    }

    /**
     * Decodes a {@code .vault} file directly into {@code outputVideoFile} using
     * {@value VideoCipherService#DEFAULT_SECRET_KEY}.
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
        Path normalizedVault = VideoCipherService.validateReadableSource(vaultFile);
        Path normalizedOutput = VideoCipherService.validateOutputPath(outputVideoFile, normalizedVault);
        byte[] keyBytes = VideoCipherService.validateAndEncodeKey(secretKey);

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
                while ((bytesRead = VideoCipherService.readFullChunk(in, buffer)) > 0) {
                    VideoCipherService.applyXorInPlace(buffer, bytesRead, keyBytes, totalBytes);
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

    public Path resolveDefaultDecodedPath(Path vaultFile) {
        String fileName = vaultFile.getFileName().toString();
        String baseName = fileName.endsWith(VAULT_EXTENSION)
                ? fileName.substring(0, fileName.length() - VAULT_EXTENSION.length())
                : VideoCipherService.stripExtension(fileName);
        return dataDir.resolve(DECODED_PREFIX + baseName + ".mp4").normalize();
    }
}
