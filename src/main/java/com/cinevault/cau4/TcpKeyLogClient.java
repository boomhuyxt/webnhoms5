package com.cinevault.cau4;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Module 4 (Client): Mở Socket TCP tới {@link TcpKeyLogServer} (mặc định
 * {@code 127.0.0.1:9999}), tính mã băm MD5/CRC32 Checksum cho file {@code .vault}
 * và bản tin TCP, gửi tên file, mã khóa giải mã (Key), kích thước byte và đọc
 * gói tin phản hồi {@code ACK}/{@code NACK}.
 */
public class TcpKeyLogClient {

    public static final int CONNECT_TIMEOUT_MS = 3_000;
    public static final int READ_TIMEOUT_MS = 5_000;
    private static final int IO_BUFFER_SIZE = 8_192;

    private final String host;
    private final int port;

    public record FileChecksums(long sizeBytes, String md5, String crc32) {
    }

    public record TcpSendResult(
            boolean acknowledged,
            boolean checksumValid,
            String host,
            int port,
            String fileName,
            String encryptionKey,
            long fileSizeBytes,
            String status,
            String vaultMd5,
            String vaultCrc32,
            String msgMd5,
            String msgCrc32,
            String sentPayload,
            String serverResponse,
            boolean corruptedSimulation,
            long roundTripMs,
            String errorMessage
    ) {
    }

    public TcpKeyLogClient() {
        this(TcpKeyLogServer.resolveEnvClientHost(), TcpKeyLogServer.resolveEnvPort());
    }

    public TcpKeyLogClient(String host, int port) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        this.host = host.trim();
        this.port = port;
    }

    public TcpSendResult sendKeyLog(String fileName, String encryptionKey, long fileSizeBytes) {
        return sendKeyLog(fileName, encryptionKey, fileSizeBytes, "PACKED_OK", "N/A", "N/A", false);
    }

    public TcpSendResult sendKeyLogFromFile(
            Path vaultFile,
            String encryptionKey,
            String status,
            boolean simulateCorruption
    ) throws IOException {
        if (vaultFile == null || !Files.isRegularFile(vaultFile)) {
            throw new IOException("Không tìm thấy tệp .vault: " + vaultFile);
        }
        FileChecksums checksums = computeFileChecksums(vaultFile);
        return sendKeyLog(
                vaultFile.getFileName().toString(),
                encryptionKey,
                checksums.sizeBytes(),
                status,
                checksums.md5(),
                checksums.crc32(),
                simulateCorruption
        );
    }

    public TcpSendResult sendKeyLog(
            String fileName,
            String encryptionKey,
            long fileSizeBytes,
            String status,
            String vaultMd5,
            String vaultCrc32,
            boolean simulateCorruption
    ) {
        String safeFileName = TcpKeyLogServer.sanitizeField(fileName);
        String safeKey = TcpKeyLogServer.sanitizeField(encryptionKey);
        String safeStatus = TcpKeyLogServer.sanitizeField(
                (status == null || status.isBlank()) ? "PACKED_OK" : status);
        String safeVaultMd5 = TcpKeyLogServer.sanitizeField(
                (vaultMd5 == null || vaultMd5.isBlank()) ? "N/A" : vaultMd5).toLowerCase();
        String safeVaultCrc32 = TcpKeyLogServer.sanitizeField(
                (vaultCrc32 == null || vaultCrc32.isBlank()) ? "N/A" : vaultCrc32).toLowerCase();

        if (safeFileName.isEmpty()) {
            throw new IllegalArgumentException("Tên file .vault không được để trống");
        }
        if (safeKey.isEmpty()) {
            throw new IllegalArgumentException("Mã khóa giải mã (Key) không được để trống");
        }
        if (fileSizeBytes < 0) {
            throw new IllegalArgumentException("Kích thước file phải >= 0 byte");
        }

        String sizeStr = Long.toString(fileSizeBytes);
        String canonical = TcpKeyLogServer.buildCanonicalPayload(
                safeFileName, safeKey, sizeStr, safeStatus, safeVaultMd5, safeVaultCrc32);
        String msgMd5 = TcpKeyLogServer.computeTextMd5(canonical);
        String msgCrc32 = TcpKeyLogServer.computeTextCrc32(canonical);

        String sentMd5 = simulateCorruption ? corruptHex(msgMd5) : msgMd5;
        String sentCrc32 = simulateCorruption ? corruptHex(msgCrc32) : msgCrc32;

        String frame = String.format(
                "%sfileName=%s|key=%s|sizeBytes=%s|status=%s|vaultMd5=%s|vaultCrc32=%s|msgMd5=%s|msgCrc32=%s",
                TcpKeyLogServer.MESSAGE_PREFIX,
                safeFileName,
                safeKey,
                sizeStr,
                safeStatus,
                safeVaultMd5,
                safeVaultCrc32,
                sentMd5,
                sentCrc32
        );

        long startNanos = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);

            try (PrintWriter out = new PrintWriter(
                         new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                 BufferedReader in = new BufferedReader(
                         new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {

                out.println(frame);
                String response = in.readLine();
                long rttMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

                boolean ack = response != null && response.startsWith("ACK|");
                boolean checksumOk = ack && response.contains("checksum=OK");

                return new TcpSendResult(
                        ack,
                        checksumOk,
                        host,
                        port,
                        safeFileName,
                        safeKey,
                        fileSizeBytes,
                        safeStatus,
                        "n/a".equals(safeVaultMd5) ? "N/A" : safeVaultMd5,
                        "n/a".equals(safeVaultCrc32) ? "N/A" : safeVaultCrc32,
                        sentMd5,
                        sentCrc32,
                        frame,
                        response != null ? response : "",
                        simulateCorruption,
                        rttMs,
                        ack ? null : "Server từ chối bản tin (xem phản hồi NACK)"
                );
            }
        } catch (IOException e) {
            long rttMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            return new TcpSendResult(
                    false,
                    false,
                    host,
                    port,
                    safeFileName,
                    safeKey,
                    fileSizeBytes,
                    safeStatus,
                    "n/a".equals(safeVaultMd5) ? "N/A" : safeVaultMd5,
                    "n/a".equals(safeVaultCrc32) ? "N/A" : safeVaultCrc32,
                    sentMd5,
                    sentCrc32,
                    frame,
                    "",
                    simulateCorruption,
                    rttMs,
                    "Không kết nối được TCP Server " + host + ":" + port + " — " + e.getMessage()
            );
        }
    }

    /**
     * Tính đồng thời kích thước byte, MD5 và CRC32 trong một lượt đọc stream.
     */
    public static FileChecksums computeFileChecksums(Path file) throws IOException {
        MessageDigest md5;
        try {
            md5 = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
        CRC32 crc32 = new CRC32();
        long totalBytes = 0L;
        byte[] buffer = new byte[IO_BUFFER_SIZE];

        try (InputStream fis = new BufferedInputStream(Files.newInputStream(file));
             DigestInputStream dis = new DigestInputStream(fis, md5)) {
            int read;
            while ((read = dis.read(buffer)) != -1) {
                crc32.update(buffer, 0, read);
                totalBytes += read;
            }
        }
        return new FileChecksums(
                totalBytes,
                TcpKeyLogServer.toHex(md5.digest()),
                String.format("%08x", crc32.getValue())
        );
    }

    public static String computeFileMd5(Path file) throws IOException {
        return computeFileChecksums(file).md5();
    }

    public static String computeFileCrc32(Path file) throws IOException {
        return computeFileChecksums(file).crc32();
    }

    private static String corruptHex(String hex) {
        if (hex == null || hex.isEmpty()) {
            return "deadbeef";
        }
        char last = hex.charAt(hex.length() - 1);
        char flipped = (last == '0') ? '1' : '0';
        return hex.substring(0, hex.length() - 1) + flipped;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    /** Bài 6. Gửi nguyên một dòng nhập từ bàn phím rồi đợi máy chủ ghi xong. */
    public String sendText(String message) throws IOException {
        if (message == null || message.isBlank() || message.length() > 500 || message.matches("(?s).*\\R.*")) {
            throw new IllegalArgumentException("Nhập một dòng văn bản từ 1 đến 500 ký tự.");
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            var out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out.println("TEXT|" + message);
            String reply = TcpKeyLogServer.readBoundedLine(in, 1024);
            if (reply == null || !reply.startsWith("ACK|status=SAVED|crc32=" + TcpKeyLogServer.computeTextCrc32(message))) {
                throw new IOException("Chưa nhận được xác nhận lưu văn bản.");
            }
            return reply;
        }
    }

    public static void main(String[] args) throws IOException {
        String host = TcpKeyLogServer.resolveEnvClientHost();
        int port = TcpKeyLogServer.resolveEnvPort();
        String fileName = "Teaser_4K.vault";
        String key = "CINEVAULT-SECRET-2026";
        long sizeBytes = 1_048_576L;
        String status = "PACKED_OK";
        Path filePath = null;
        boolean corrupt = false;
        boolean interactive = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> {
                    if (i + 1 < args.length) host = args[++i];
                }
                case "--port" -> {
                    if (i + 1 < args.length) port = Integer.parseInt(args[++i]);
                }
                case "--name" -> {
                    if (i + 1 < args.length) fileName = args[++i];
                }
                case "--key" -> {
                    if (i + 1 < args.length) key = args[++i];
                }
                case "--size" -> {
                    if (i + 1 < args.length) sizeBytes = Long.parseLong(args[++i]);
                }
                case "--status" -> {
                    if (i + 1 < args.length) status = args[++i];
                }
                case "--file" -> {
                    if (i + 1 < args.length) filePath = Paths.get(args[++i]);
                }
                case "--corrupt" -> corrupt = true;
                case "--text" -> interactive = true;
                default -> {
                    // ignore unknown flag
                }
            }
        }

        TcpKeyLogClient client = new TcpKeyLogClient(host, port);
        if (interactive) {
            System.out.println("Nhập một dòng văn bản rồi nhấn Enter");
            var input = new java.util.Scanner(System.in, StandardCharsets.UTF_8);
            if (input.hasNextLine()) System.out.println(client.sendText(input.nextLine()));
            return;
        }
        TcpSendResult result = (filePath != null)
                ? client.sendKeyLogFromFile(filePath, key, status, corrupt)
                : client.sendKeyLog(fileName, key, sizeBytes, status, "N/A", "N/A", corrupt);

        System.out.println("=== CINEVAULT TRANSFER - MODULE 4: TCP KEY LOG CLIENT ===");
        System.out.println("Đã gửi tới   : " + result.host() + ":" + result.port());
        System.out.println("Payload      : " + result.sentPayload());
        System.out.println("Phản hồi     : " + result.serverResponse());
        System.out.println("ACK thành công: " + result.acknowledged() + " | Checksum hợp lệ: " + result.checksumValid());
        System.out.println("RTT          : " + result.roundTripMs() + " ms");
        if (result.errorMessage() != null) {
            System.out.println("Lỗi          : " + result.errorMessage());
        }
    }
}
