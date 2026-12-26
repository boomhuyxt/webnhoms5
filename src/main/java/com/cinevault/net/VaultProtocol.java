package com.cinevault.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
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

/**
 * Binary TCP framing constants, safe {@code .vault} filename validation, and ACK/CRC32 helpers
 * shared by {@link VaultTransfer} and {@link VaultNotifier}.
 *
 * <p>Request frame and EOF framing (Client -&gt; Server):</p>
 * <pre>
 *   1. [4B magic "CVT1"]
 *   2. [4B int nameLen (1..255)]
 *   3. [nameLen bytes UTF-8 single safe "*.vault" filename]
 *   4. [8B long fileSize (0..maxFileSize)]
 *   5. [fileSize bytes raw binary payload]
 *   6. [8B long crc32 (unsigned 32-bit in 0..0xFFFFFFFF)]
 *   7. flush() + socket/channel shutdownOutput() (half-close EOF before reading ACK)
 * </pre>
 *
 * <p>The receiver reads strictly until TCP EOF after CRC32 within {@code ioTimeoutMs} before
 * publishing the file and sending ACK. A sender that waits for ACK without calling
 * {@code shutdownOutput()}, or sends trailing bytes after CRC32, is rejected.</p>
 *
 * <p>ACK frame (Server -&gt; Client over the same TCP connection):</p>
 * <pre>
 *   [4B magic "CVA1"]
 *   [1B status: 0=OK, 1=ERROR]
 *   [8B long receivedBytes]
 *   [8B long verifiedCrc32]
 *   [4B int messageLen (0..1024)]
 *   [messageLen bytes UTF-8 message]
 * </pre>
 */
public final class VaultProtocol {

    public static final byte[] MAGIC_REQUEST = {'C', 'V', 'T', '1'};
    public static final byte[] MAGIC_ACK = {'C', 'V', 'A', '1'};

    public static final byte ACK_OK = 0;
    public static final byte ACK_ERROR = 1;

    public static final String DEFAULT_TCP_HOST = "127.0.0.1";
    public static final int DEFAULT_TCP_PORT = 10001;
    public static final String DEFAULT_UDP_GROUP = "230.0.0.1";
    public static final int DEFAULT_UDP_PORT = 4446;

    public static final long DEFAULT_MAX_FILE_SIZE = 512L * 1024L * 1024L; // 512 MiB
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_IO_TIMEOUT_MS = 15_000;
    public static final int DEFAULT_ACCEPT_TIMEOUT_MS = 60_000;
    public static final int DEFAULT_LISTEN_TIMEOUT_MS = 30_000;

    public static final int BUFFER_SIZE = 8192;
    public static final int MAX_FILENAME_UTF8_BYTES = 255;
    public static final int MAX_ACK_MESSAGE_UTF8_BYTES = 1024;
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
     * Structured ACK sent by the TCP receiver back to the TCP sender.
     */
    public record Ack(byte status, long receivedBytes, long crc32, String message) {
        public boolean isOk() {
            return status == ACK_OK;
        }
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

    public static void validatePort(int port, boolean allowZero) {
        int min = allowZero ? 0 : 1;
        if (port < min || port > 65535) {
            throw new IllegalArgumentException("Cong mang khong hop le (" + min + "..65535): " + port);
        }
    }

    public static void validateTimeout(int timeoutMs, String name) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException(name + " phai lon hon 0 ms: " + timeoutMs);
        }
    }

    public static void validateMaxFileSize(long maxFileSize) {
        if (maxFileSize < 0) {
            throw new IllegalArgumentException("maxFileSize phai >= 0: " + maxFileSize);
        }
    }

    public static boolean isUnsigned32Bit(long value) {
        return (value & ~0xFFFF_FFFFL) == 0L;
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

    public static void writeAck(
            DataOutputStream out,
            byte status,
            long receivedBytes,
            long crc32,
            String message
    ) throws IOException {
        byte[] msgBytes = truncateUtf8(message == null ? "" : message, MAX_ACK_MESSAGE_UTF8_BYTES);
        out.write(MAGIC_ACK);
        out.writeByte(status);
        out.writeLong(receivedBytes);
        out.writeLong(crc32);
        out.writeInt(msgBytes.length);
        out.write(msgBytes);
        out.flush();
    }

    public static Ack readAck(DataInputStream in) throws IOException {
        byte[] magic = new byte[MAGIC_ACK.length];
        in.readFully(magic);
        for (int i = 0; i < MAGIC_ACK.length; i++) {
            if (magic[i] != MAGIC_ACK[i]) {
                throw new IOException("Khung ACK khong dung dinh dang giao thuc (sai magic)");
            }
        }
        byte status = in.readByte();
        if (status != ACK_OK && status != ACK_ERROR) {
            throw new IOException("Ma trang thai ACK khong hop le: " + status);
        }
        long receivedBytes = in.readLong();
        long crc32 = in.readLong();
        int msgLen = in.readInt();
        if (msgLen < 0 || msgLen > MAX_ACK_MESSAGE_UTF8_BYTES) {
            throw new IOException("Do dai thong diep ACK khong hop le: " + msgLen);
        }
        byte[] msgBytes = new byte[msgLen];
        in.readFully(msgBytes);
        return new Ack(status, receivedBytes, crc32, new String(msgBytes, StandardCharsets.UTF_8));
    }

    private static byte[] truncateUtf8(String text, int maxBytes) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) {
            return raw;
        }
        int end = maxBytes;
        while (end > 0 && (raw[end] & 0xC0) == 0x80) {
            end--;
        }
        byte[] trimmed = new byte[end];
        System.arraycopy(raw, 0, trimmed, 0, end);
        return trimmed;
    }
}
