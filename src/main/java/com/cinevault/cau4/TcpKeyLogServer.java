package com.cinevault.cau4;

import com.cinevault.cau2.DBAccess;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * Module 4 (Server): Máy chủ Socket TCP lắng nghe cổng 9999 để nhận thông tin
 * tên file {@code .vault}, mã khóa giải mã (Key), kích thước byte cùng mã băm
 * kiểm tra toàn vẹn MD5/CRC32, ghi nối tiếp vào {@code server_log.txt} bằng
 * {@link PrintWriter} và phản hồi gói tin {@code ACK}/{@code NACK}.
 */
public class TcpKeyLogServer {

    public static final int DEFAULT_PORT = 9999;
    public static final String DEFAULT_BIND_HOST = "0.0.0.0";
    public static final String MESSAGE_PREFIX = "KEYLOG|";
    public static final int SOCKET_TIMEOUT_MS = 5_000;
    public static final int MAX_LINE_LENGTH = 8_192;
    private static final int DEFAULT_WORKER_THREADS = 16;

    private static final DateTimeFormatter LOG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final String bindHost;
    private final int configuredPort;
    private final Path logFilePath;
    private final MovieRequestService movies;
    private final Object fileLock = new Object();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong totalMessagesReceived = new AtomicLong(0);
    private final AtomicLong totalVerifiedOk = new AtomicLong(0);
    private final AtomicLong totalChecksumMismatch = new AtomicLong(0);

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptorThread;
    private volatile ExecutorService clientPool;
    private volatile int boundPort = -1;

    public record LogSnapshot(
            String logFilePath,
            long fileSizeBytes,
            int totalLines,
            long lastModifiedMs,
            List<String> lines
    ) {
    }

    public TcpKeyLogServer() {
        this(resolveEnvBindHost(), resolveEnvPort(), resolveDefaultLogFile());
    }

    public TcpKeyLogServer(int port, Path logFilePath) {
        this(DEFAULT_BIND_HOST, port, logFilePath);
    }

    public TcpKeyLogServer(String bindHost, int port, Path logFilePath) {
        this(bindHost, port, logFilePath, new DBAccess()::authenticate);
    }

    TcpKeyLogServer(String bindHost, int port, Path logFilePath, MovieLoginService.Verifier verifier) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? DEFAULT_BIND_HOST : bindHost.trim();
        this.configuredPort = port;
        this.logFilePath = (logFilePath == null ? resolveDefaultLogFile() : logFilePath).toAbsolutePath().normalize();
        this.movies = new MovieRequestService(this, new MovieLoginService(verifier, java.time.Clock.systemUTC()));
    }

    public static String resolveEnvBindHost() {
        String env = System.getenv("TCP_LOG_BIND_HOST");
        return (env == null || env.isBlank()) ? DEFAULT_BIND_HOST : env.trim();
    }

    public static String resolveEnvClientHost() {
        String env = System.getenv("TCP_LOG_HOST");
        return (env == null || env.isBlank()) ? "127.0.0.1" : env.trim();
    }

    public static int resolveEnvPort() {
        String env = System.getenv("TCP_LOG_PORT");
        if (env == null || env.isBlank()) {
            return DEFAULT_PORT;
        }
        try {
            return Integer.parseInt(env.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_PORT;
        }
    }

    public static Path resolveSharedDataDir() {
        String sharedDirEnv = System.getenv("SHARED_DATA_DIR");
        if (sharedDirEnv != null && !sharedDirEnv.isBlank()) {
            return Paths.get(sharedDirEnv.trim()).toAbsolutePath().normalize();
        }
        String logFileEnv = System.getenv("SERVER_LOG_FILE");
        if (logFileEnv != null && !logFileEnv.isBlank()) {
            Path parent = Paths.get(logFileEnv.trim()).toAbsolutePath().normalize().getParent();
            if (parent != null) {
                return parent;
            }
        }
        return Paths.get("shared_data").toAbsolutePath().normalize();
    }

    public static Path resolveDefaultLogFile() {
        String logFileEnv = System.getenv("SERVER_LOG_FILE");
        if (logFileEnv != null && !logFileEnv.isBlank()) {
            return Paths.get(logFileEnv.trim()).toAbsolutePath().normalize();
        }
        return resolveSharedDataDir().resolve("server_log.txt").normalize();
    }

    /**
     * Khởi động Server ở chế độ nền (non-blocking) trên daemon thread.
     */
    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        ensureLogFileReady();

        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName(bindHost), configuredPort), 50);

        AtomicInteger workerSeq = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(DEFAULT_WORKER_THREADS, r -> {
            Thread t = new Thread(r, "TcpKeyLog-Worker-" + workerSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        this.serverSocket = socket;
        this.boundPort = socket.getLocalPort();
        this.clientPool = pool;
        this.running.set(true);

        Thread thread = new Thread(this::acceptLoop, "TcpKeyLog-Acceptor-" + boundPort);
        thread.setDaemon(true);
        this.acceptorThread = thread;
        thread.start();

        System.out.printf("[TcpKeyLogServer] Đang lắng nghe TCP tại %s:%d | Log file: %s%n",
                bindHost, boundPort, logFilePath);
    }

    /**
     * Khởi động Server và giữ luồng chính chạy tới khi nhận tín hiệu dừng.
     */
    public void startBlocking() throws IOException {
        start();
        Thread t = this.acceptorThread;
        if (t != null) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop();
            }
        }
    }

    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ServerSocket socket = this.serverSocket;
        this.serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing during shutdown
            }
        }

        ExecutorService pool = this.clientPool;
        this.clientPool = null;
        if (pool != null) {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(3, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pool.shutdownNow();
            }
        }
        System.out.printf("[TcpKeyLogServer] Đã dừng máy chủ TCP cổng %d%n", boundPort);
    }

    private void acceptLoop() {
        while (running.get()) {
            ServerSocket currentSocket = this.serverSocket;
            if (currentSocket == null || currentSocket.isClosed()) {
                break;
            }
            try {
                Socket client = currentSocket.accept();
                ExecutorService pool = this.clientPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.submit(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (SocketException e) {
                if (!running.get()) {
                    break;
                }
                System.err.println("[TcpKeyLogServer] Socket error in accept loop: " + e.getMessage());
            } catch (IOException e) {
                if (running.get()) {
                    System.err.println("[TcpKeyLogServer] I/O error accepting client: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket client) {
        String clientAddr = client.getRemoteSocketAddress() != null
                ? client.getRemoteSocketAddress().toString().replaceFirst("^/", "")
                : "unknown";
        try (Socket socket = client;
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter writer = new PrintWriter(
                     new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true)) {

            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            String message = readBoundedLine(reader, MAX_LINE_LENGTH);
            if (message == null || message.isBlank()) {
                String ts = LocalDateTime.now().format(LOG_TIME_FORMAT);
                writer.println("NACK|status=EMPTY_MESSAGE|timestamp=" + ts);
                return;
            }

            if (message.startsWith("MOVIE|")) {
                socket.setSoTimeout(30_000);
                movies.handle(message, socket, reader, writer, clientAddr);
                return;
            }

            String response = processMessage(message, clientAddr);
            writer.println(response);
        } catch (IOException e) {
            System.err.printf("[TcpKeyLogServer] Lỗi xử lý client %s: %s%n", clientAddr, e.getMessage());
        }
    }

    private String processMessage(String rawMessage, String clientAddr) {
        String timestamp = LocalDateTime.now().format(LOG_TIME_FORMAT);
        totalMessagesReceived.incrementAndGet();

        if (rawMessage.startsWith("TEXT|")) {
            String payload = rawMessage.substring(5);
            if (payload.isBlank() || payload.length() > 500 || payload.matches("(?s).*\\R.*")) {
                return "NACK|status=INVALID_TEXT";
            }
            String line = "[" + timestamp + "] [TEXT] client=" + clientAddr + " | payload=" + payload;
            return appendLogLine(line) ? "ACK|status=SAVED|crc32=" + computeTextCrc32(payload)
                    : "NACK|status=WRITE_ERROR";
        }

        if (!rawMessage.startsWith(MESSAGE_PREFIX)) {
            String sanitizedRaw = sanitizeField(rawMessage);
            String logLine = String.format("[%s] [RAW_MESSAGE] client=%s | payload=%s",
                    timestamp, clientAddr, sanitizedRaw);
            boolean written = appendLogLine(logLine);
            if (!written) {
                return "NACK|status=WRITE_ERROR|timestamp=" + timestamp;
            }
            return String.format("ACK|status=SAVED|checksum=NONE|timestamp=%s|logFile=%s|client=%s",
                    timestamp, logFilePath.getFileName(), clientAddr);
        }

        Map<String, String> fields = parseFields(rawMessage.substring(MESSAGE_PREFIX.length()));
        String fileName = sanitizeField(fields.getOrDefault("fileName", "unknown.vault"));
        String key = sanitizeField(fields.getOrDefault("key", ""));
        String sizeBytes = sanitizeField(fields.getOrDefault("sizeBytes", "0"));
        String status = sanitizeField(fields.getOrDefault("status", "PACKED_OK"));
        String vaultMd5 = sanitizeField(fields.getOrDefault("vaultMd5", "N/A"));
        String vaultCrc32 = sanitizeField(fields.getOrDefault("vaultCrc32", "N/A"));
        String receivedMsgMd5 = sanitizeField(fields.getOrDefault("msgMd5", "")).toLowerCase();
        String receivedMsgCrc32 = sanitizeField(fields.getOrDefault("msgCrc32", "")).toLowerCase();

        String canonicalPayload = buildCanonicalPayload(fileName, key, sizeBytes, status, vaultMd5, vaultCrc32);
        String expectedMsgMd5 = computeTextMd5(canonicalPayload);
        String expectedMsgCrc32 = computeTextCrc32(canonicalPayload);

        boolean hasChecksums = !receivedMsgMd5.isEmpty() || !receivedMsgCrc32.isEmpty();
        boolean md5Ok = expectedMsgMd5.equalsIgnoreCase(receivedMsgMd5);
        boolean crcOk = expectedMsgCrc32.equalsIgnoreCase(receivedMsgCrc32);

        if (hasChecksums && !(md5Ok && crcOk)) {
            totalChecksumMismatch.incrementAndGet();
            String logLine = String.format(
                    "[%s] [CHECKSUM_MISMATCH] client=%s | file=%s | key=%s | size=%s bytes | status=%s | vaultMD5=%s | vaultCRC32=%s | recvMD5=%s (exp=%s) | recvCRC32=%s (exp=%s)",
                    timestamp, clientAddr, fileName, key, sizeBytes, status,
                    vaultMd5, vaultCrc32, receivedMsgMd5, expectedMsgMd5, receivedMsgCrc32, expectedMsgCrc32);
            appendLogLine(logLine);
            return String.format(
                    "NACK|status=REJECTED|checksum=MISMATCH|expectedMd5=%s|receivedMd5=%s|expectedCrc32=%s|receivedCrc32=%s|timestamp=%s|client=%s",
                    expectedMsgMd5, receivedMsgMd5, expectedMsgCrc32, receivedMsgCrc32, timestamp, clientAddr);
        }

        String tag = hasChecksums ? "VERIFIED_OK" : "NO_CHECKSUM";
        String logLine = String.format(
                "[%s] [%s] client=%s | file=%s | key=%s | size=%s bytes | status=%s | vaultMD5=%s | vaultCRC32=%s | msgMD5=%s | msgCRC32=%s",
                timestamp, tag, clientAddr, fileName, key, sizeBytes, status,
                vaultMd5, vaultCrc32, expectedMsgMd5, expectedMsgCrc32);

        boolean written = appendLogLine(logLine);
        if (!written) {
            return "NACK|status=WRITE_ERROR|timestamp=" + timestamp;
        }
        if (hasChecksums) {
            totalVerifiedOk.incrementAndGet();
        }
        return String.format(
                "ACK|status=SAVED|checksum=%s|md5=%s|crc32=%s|timestamp=%s|logFile=%s|client=%s",
                hasChecksums ? "OK" : "NONE",
                expectedMsgMd5,
                expectedMsgCrc32,
                timestamp,
                logFilePath.getFileName(),
                clientAddr);
    }

    boolean appendLogLine(String line) {
        synchronized (fileLock) {
            try {
                ensureLogFileReady();
                try (PrintWriter pw = new PrintWriter(
                        new OutputStreamWriter(new FileOutputStream(logFilePath.toFile(), true), StandardCharsets.UTF_8),
                        true)) {
                    pw.println(line);
                    return !pw.checkError();
                }
            } catch (IOException e) {
                System.err.println("[TcpKeyLogServer] Không thể ghi server_log.txt: " + e.getMessage());
                return false;
            }
        }
    }

    private void ensureLogFileReady() throws IOException {
        Path parent = logFilePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!Files.exists(logFilePath)) {
            Files.createFile(logFilePath);
        }
    }

    public LogSnapshot readRecentLogs(int maxLines) {
        synchronized (fileLock) {
            return readRecentLogsFromFile(logFilePath, maxLines);
        }
    }

    public void clearLogFile() throws IOException {
        synchronized (fileLock) {
            ensureLogFileReady();
            Files.writeString(logFilePath, "", StandardCharsets.UTF_8);
            totalMessagesReceived.set(0);
            totalVerifiedOk.set(0);
            totalChecksumMismatch.set(0);
        }
    }

    public static LogSnapshot readRecentLogsFromFile(Path file, int maxLines) {
        int limit = Math.max(1, Math.min(maxLines, 2_000));
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            return new LogSnapshot(normalized.toString(), 0L, 0, 0L, Collections.emptyList());
        }
        try {
            long size = Files.size(normalized);
            long lastModified = Files.getLastModifiedTime(normalized).toMillis();
            Deque<String> tail = new ArrayDeque<>(limit);
            int totalLines = 0;

            try (BufferedReader br = Files.newBufferedReader(normalized, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    totalLines++;
                    if (tail.size() == limit) {
                        tail.removeFirst();
                    }
                    tail.addLast(line);
                }
            }
            return new LogSnapshot(normalized.toString(), size, totalLines, lastModified, new ArrayList<>(tail));
        } catch (IOException e) {
            return new LogSnapshot(normalized.toString(), 0L, 0, 0L, Collections.emptyList());
        }
    }

    public static String buildCanonicalPayload(
            String fileName,
            String key,
            String sizeBytes,
            String status,
            String vaultMd5,
            String vaultCrc32
    ) {
        return String.join("|",
                sanitizeField(fileName),
                sanitizeField(key),
                sanitizeField(sizeBytes),
                sanitizeField(status),
                sanitizeField(vaultMd5),
                sanitizeField(vaultCrc32));
    }

    public static String sanitizeField(String input) {
        if (input == null) {
            return "";
        }
        return input
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .replace('|', '_')
                .trim();
    }

    public static String computeTextMd5(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
    }

    public static String computeTextCrc32(String text) {
        CRC32 crc32 = new CRC32();
        crc32.update(text.getBytes(StandardCharsets.UTF_8));
        return String.format("%08x", crc32.getValue());
    }

    static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static Map<String, String> parseFields(String content) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String token : content.split("\\|")) {
            int eq = token.indexOf('=');
            if (eq > 0) {
                map.put(token.substring(0, eq).trim(), token.substring(eq + 1));
            }
        }
        return map;
    }

    static String readBoundedLine(BufferedReader reader, int maxLength) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = reader.read()) != -1) {
            if (ch == '\n') {
                break;
            }
            if (ch == '\r') {
                continue;
            }
            if (sb.length() >= maxLength) {
                throw new IOException("Message exceeded maximum allowed length of " + maxLength + " characters");
            }
            sb.append((char) ch);
        }
        return (ch == -1 && sb.isEmpty()) ? null : sb.toString();
    }

    public boolean isRunning() {
        return running.get();
    }

    public String getBindHost() {
        return bindHost;
    }

    public int getPort() {
        return boundPort > 0 ? boundPort : configuredPort;
    }

    public Path getLogFilePath() {
        return logFilePath;
    }

    public long getTotalMessagesReceived() {
        return totalMessagesReceived.get();
    }

    public long getTotalVerifiedOk() {
        return totalVerifiedOk.get();
    }

    public long getTotalChecksumMismatch() {
        return totalChecksumMismatch.get();
    }

    public static void main(String[] args) throws IOException {
        int port = resolveEnvPort();
        Path logFile = resolveDefaultLogFile();
        String bindHost = resolveEnvBindHost();

        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--log".equals(args[i]) && i + 1 < args.length) {
                logFile = Paths.get(args[++i]);
            } else if ("--host".equals(args[i]) && i + 1 < args.length) {
                bindHost = args[++i];
            }
        }

        TcpKeyLogServer server = new TcpKeyLogServer(bindHost, port, logFile);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "TcpKeyLog-ShutdownHook"));
        server.startBlocking();
    }
}
