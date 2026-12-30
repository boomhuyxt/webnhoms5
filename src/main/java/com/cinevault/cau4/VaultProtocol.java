package com.cinevault.cau4;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.zip.CRC32;

/** Quy tắc đặt tên, giới hạn dung lượng và kiểm tra CRC32 của kho phim. */
public final class VaultProtocol {
    public static final long DEFAULT_MAX_FILE_SIZE = 512L * 1024 * 1024;
    public static final int BUFFER_SIZE = 8192;
    public static final int MAX_FILENAME_UTF8_BYTES = 255;
    public static final String VAULT_EXTENSION = ".vault";

    private static final String FORBIDDEN_CHARS = "/\\:*?\"<>|";
    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    private VaultProtocol() {
    }

    /**
     * Validates that {@code fileName} is a single, safe filename ending in {@code .vault}
     * with no path traversal, separators, control characters, or Windows reserved names.
     */
    public static String validateSafeVaultFileName(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            throw new IllegalArgumentException("Ten tep khong duoc rong");
        }
        if (!fileName.equals(fileName.trim())) {
            throw new IllegalArgumentException("Ten tep khong duoc co khoang trang o dau hoac cuoi: " + fileName);
        }
        byte[] utf8 = fileName.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_FILENAME_UTF8_BYTES) {
            throw new IllegalArgumentException("Ten tep vuot qua gioi han " + MAX_FILENAME_UTF8_BYTES + " byte UTF-8");
        }
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            if (c < 0x20 || c == 0x7F || FORBIDDEN_CHARS.indexOf(c) >= 0) {
                throw new IllegalArgumentException("Ten tep chua ky tu khong an toan: " + fileName);
            }
        }
        if (fileName.contains("..") || fileName.startsWith(".")) {
            throw new IllegalArgumentException("Ten tep khong hop le hoac co dau hieu thoat thu muc: " + fileName);
        }
        if (!fileName.endsWith(VAULT_EXTENSION) || fileName.length() <= VAULT_EXTENSION.length()) {
            throw new IllegalArgumentException("Ten tep phai co dang <ten>.vault: " + fileName);
        }

        String stem = fileName.substring(0, fileName.length() - VAULT_EXTENSION.length());
        if (stem.isBlank() || stem.endsWith(".") || stem.endsWith(" ")) {
            throw new IllegalArgumentException("Phan ten truoc .vault khong hop le: " + fileName);
        }
        int firstDot = stem.indexOf('.');
        String deviceCheck = (firstDot >= 0 ? stem.substring(0, firstDot) : stem).toUpperCase(Locale.ROOT);
        if (WINDOWS_RESERVED_NAMES.contains(deviceCheck)) {
            throw new IllegalArgumentException("Ten tep trung ten thiet bi he thong: " + fileName);
        }

        try {
            Path parsed = Path.of(fileName);
            if (parsed.isAbsolute() || parsed.getParent() != null || parsed.getNameCount() != 1) {
                throw new IllegalArgumentException("Ten tep phai la mot ten don khong kem thu muc: " + fileName);
            }
        } catch (InvalidPathException ex) {
            throw new IllegalArgumentException("Ten tep khong hop le tren he dieu hanh: " + fileName, ex);
        }
        return fileName;
    }

    /**
     * Resolves {@code safeFileName} directly inside {@code destDir} and double-checks containment.
     */
    public static Path resolveSafeDestination(Path destDir, String safeFileName) {
        Objects.requireNonNull(destDir, "destDir must not be null");
        validateSafeVaultFileName(safeFileName);
        Path normalizedDir = destDir.toAbsolutePath().normalize();
        Path resolved = normalizedDir.resolve(safeFileName).normalize();
        if (!Objects.equals(resolved.getParent(), normalizedDir)) {
            throw new IllegalArgumentException("Duong dan dich thoat khoi thu muc nhan: " + safeFileName);
        }
        return resolved;
    }

    public static String formatCrc32(long crc32) {
        return String.format(Locale.ROOT, "%08x", crc32 & 0xFFFF_FFFFL);
    }

    public static long computeFileCrc32(Path file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                crc.update(buffer, 0, n);
            }
        }
        return crc.getValue();
    }
}
