package com.cinevault.net;

import com.cinevault.net.VaultNotifier.ListenerSession;
import com.cinevault.net.VaultNotifier.VaultReadyMessage;
import com.cinevault.net.VaultProtocol.Ack;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Direct TCP binary file transfer for CineVault {@code .vault} packages with CRC32 verification,
 * TCP ACK confirmation, atomic publication, and one-shot UDP multicast readiness notification.
 *
 * <p>CLI commands:</p>
 * <ul>
 *   <li>{@code receive <port> <destDir> [options]} — accepts one TCP transfer on loopback by default,
 *       verifies byte count and CRC32, publishes atomically, replies ACK over TCP, and sends one
 *       UDP multicast notification to {@code 230.0.0.1:4446}.</li>
 *   <li>{@code send <host> <port> <file.vault> [options]} — streams a {@code .vault} file over TCP
 *       and verifies the receiver ACK.</li>
 *   <li>{@code listen <udpPort> [options]} — listens with a finite timeout for one UDP multicast
 *       readiness notification.</li>
 * </ul>
 *
 * <p>Recommended TCP package port: {@value VaultProtocol#DEFAULT_TCP_PORT} (keeps TV2's port 9999
 * log channel and TV3's Multicast/RMI modules untouched).</p>
 */
public final class VaultTransfer {

    private VaultTransfer() {
    }

    /**
     * Configuration for a one-shot TCP receiver.
     */
    public record ReceiveConfig(
            String bindHost,
            int tcpPort,
            Path destDir,
            long maxFileSize,
            int acceptTimeoutMs,
            int ioTimeoutMs,
            boolean notifyUdp,
            String udpGroup,
            int udpPort,
            String multicastInterface
    ) {
        public ReceiveConfig {
            if (bindHost == null || bindHost.isBlank()) {
                throw new IllegalArgumentException("bindHost khong duoc rong");
            }
            VaultProtocol.validatePort(tcpPort, true);
            Objects.requireNonNull(destDir, "destDir must not be null");
            VaultProtocol.validateMaxFileSize(maxFileSize);
            VaultProtocol.validateTimeout(acceptTimeoutMs, "acceptTimeoutMs");
            VaultProtocol.validateTimeout(ioTimeoutMs, "ioTimeoutMs");
            if (notifyUdp) {
                if (udpGroup == null || udpGroup.isBlank()) {
                    throw new IllegalArgumentException("udpGroup khong duoc rong khi bat UDP");
                }
                VaultProtocol.validatePort(udpPort, false);
            }
        }

        public static ReceiveConfig defaults(int tcpPort, Path destDir) {
            return new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST,
                    tcpPort,
                    destDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE,
                    VaultProtocol.DEFAULT_ACCEPT_TIMEOUT_MS,
                    VaultProtocol.DEFAULT_IO_TIMEOUT_MS,
                    true,
                    VaultProtocol.DEFAULT_UDP_GROUP,
                    VaultProtocol.DEFAULT_UDP_PORT,
                    null
            );
        }
    }

    /**
     * Outcome of a verified TCP send operation.
     */
    public record SendResult(
            Path sourceFile,
            String fileName,
            long bytesSent,
            long crc32,
            String remoteHost,
            int remotePort,
            String ackMessage
    ) {
        public String crc32Hex() {
            return VaultProtocol.formatCrc32(crc32);
        }
    }

    /**
     * Outcome of a verified one-shot TCP receive operation (plus separate UDP notification status).
     */
    public record ReceiveResult(
            Path savedFile,
            String fileName,
            long bytesReceived,
            long crc32,
            SocketAddress clientAddress,
            boolean udpNotified,
            String udpMessage,
            String udpError
    ) {
        public String crc32Hex() {
            return VaultProtocol.formatCrc32(crc32);
        }
    }

    /**
     * Opens a TCP {@link ServerSocket} bound to {@code bindHost:tcpPort} (loopback by default).
     * Passing {@code tcpPort == 0} allocates an ephemeral port usable in automated tests.
     */
    public static ServerSocket openServer(String bindHost, int tcpPort) throws IOException {
        if (bindHost == null || bindHost.isBlank()) {
            throw new IllegalArgumentException("bindHost khong duoc rong");
        }
        VaultProtocol.validatePort(tcpPort, true);
        ServerSocket server = new ServerSocket();
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName(bindHost.trim()), tcpPort));
            return server;
        } catch (IOException | RuntimeException ex) {
            server.close();
            throw ex;
        }
    }

    /**
     * Opens a temporary TCP server, accepts and processes one {@code .vault} transfer, then closes.
     */
    public static ReceiveResult receiveOnce(ReceiveConfig config) throws IOException {
        Objects.requireNonNull(config, "config must not be null");
        prepareDestinationDirectory(config.destDir());
        try (ServerSocket server = openServer(config.bindHost(), config.tcpPort())) {
            return receiveOnce(server, config);
        }
    }

    /**
     * Accepts and processes exactly one TCP connection on an already-bound {@link ServerSocket}.
     *
     * <p>Writes into a temporary file first, checks exact byte count and CRC32, atomically publishes
     * the final {@code .vault} file, sends TCP ACK, and finally broadcasts one UDP multicast ready
     * notification. Any UDP failure is reported separately in {@link ReceiveResult#udpError()}
     * without invalidating the completed TCP transfer.</p>
     */
    public static ReceiveResult receiveOnce(ServerSocket serverSocket, ReceiveConfig config)
            throws IOException {
        Objects.requireNonNull(serverSocket, "serverSocket must not be null");
        Objects.requireNonNull(config, "config must not be null");
        Path destDir = prepareDestinationDirectory(config.destDir());

        serverSocket.setSoTimeout(config.acceptTimeoutMs());
        VerifiedTransfer verified;
        try (Socket client = serverSocket.accept()) {
            client.setSoTimeout(config.ioTimeoutMs());
            verified = handleClientSocket(client, destDir, config.maxFileSize());
        }

        boolean udpNotified = false;
        String udpMessage = null;
        String udpError = null;
        if (config.notifyUdp()) {
            try {
                VaultReadyMessage msg = VaultNotifier.publishReady(
                        config.udpGroup(),
                        config.udpPort(),
                        config.multicastInterface(),
                        verified.fileName(),
                        verified.bytesReceived(),
                        verified.crc32()
                );
                udpNotified = true;
                udpMessage = msg.rawMessage();
            } catch (IOException | RuntimeException ex) {
                udpError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            }
        }

        return new ReceiveResult(
                verified.savedFile(),
                verified.fileName(),
                verified.bytesReceived(),
                verified.crc32(),
                verified.clientAddress(),
                udpNotified,
                udpMessage,
                udpError
        );
    }

    /**
     * Streams a {@code .vault} file over TCP using default timeouts and max file size.
     */
    public static SendResult sendFile(String host, int port, Path sourceFile) throws IOException {
        return sendFile(
                host,
                port,
                sourceFile,
                VaultProtocol.DEFAULT_CONNECT_TIMEOUT_MS,
                VaultProtocol.DEFAULT_IO_TIMEOUT_MS,
                VaultProtocol.DEFAULT_MAX_FILE_SIZE
        );
    }

    /**
     * Streams a {@code .vault} file over TCP, appends CRC32, and verifies the server's TCP ACK.
     */
    public static SendResult sendFile(
            String host,
            int port,
            Path sourceFile,
            int connectTimeoutMs,
            int ioTimeoutMs,
            long maxFileSize
    ) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Dia chi may nhan khong duoc rong");
        }
        VaultProtocol.validatePort(port, false);
        VaultProtocol.validateTimeout(connectTimeoutMs, "connectTimeoutMs");
        VaultProtocol.validateTimeout(ioTimeoutMs, "ioTimeoutMs");
        VaultProtocol.validateMaxFileSize(maxFileSize);
        Objects.requireNonNull(sourceFile, "sourceFile must not be null");

        Path normalizedSource = sourceFile.toAbsolutePath().normalize();
        if (!Files.exists(normalizedSource)) {
            throw new NoSuchFileException("Khong tim thay tep nguon: " + normalizedSource);
        }
        if (!Files.isRegularFile(normalizedSource) || !Files.isReadable(normalizedSource)) {
            throw new IOException("Tep nguon khong phai tep thuong hoac khong doc duoc: " + normalizedSource);
        }

        String fileName = VaultProtocol.validateSafeVaultFileName(normalizedSource.getFileName().toString());
        byte[] fileNameBytes = fileName.getBytes(StandardCharsets.UTF_8);
        long declaredSize = Files.size(normalizedSource);
        if (declaredSize > maxFileSize) {
            throw new IOException("Kich thuoc tep (" + declaredSize + " byte) vuot gioi han " + maxFileSize + " byte");
        }

        try (SocketChannel channel = openConnectedChannel(host.trim(), port, connectTimeoutMs);
             TimedChannelOutputStream timedOut = new TimedChannelOutputStream(channel, ioTimeoutMs);
             TimedChannelInputStream timedIn = new TimedChannelInputStream(channel, ioTimeoutMs)) {

            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(timedOut, VaultProtocol.BUFFER_SIZE)
            );
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(timedIn, VaultProtocol.BUFFER_SIZE)
            );

            out.write(VaultProtocol.MAGIC_REQUEST);
            out.writeInt(fileNameBytes.length);
            out.write(fileNameBytes);
            out.writeLong(declaredSize);

            CRC32 crc = new CRC32();
            byte[] buffer = new byte[VaultProtocol.BUFFER_SIZE];
            long totalSent = 0L;
            try (FileInputStream fileIn = new FileInputStream(normalizedSource.toFile())) {
                int bytesRead;
                while ((bytesRead = fileIn.read(buffer)) != -1) {
                    totalSent += bytesRead;
                    if (totalSent > declaredSize) {
                        throw new IOException("Tep nguon bi thay doi kich thuoc trong luc dang gui");
                    }
                    crc.update(buffer, 0, bytesRead);
                    out.write(buffer, 0, bytesRead);
                }
            }
            if (totalSent != declaredSize) {
                throw new IOException(
                        "So byte thuc doc (" + totalSent + ") khong khop kich thuoc tep (" + declaredSize + ")"
                );
            }

            long actualCrc = crc.getValue();
            out.writeLong(actualCrc);
            out.flush();
            channel.shutdownOutput();

            Ack ack = VaultProtocol.readAck(in);
            if (!ack.isOk()) {
                throw new IOException("May nhan tu choi goi: " + ack.message());
            }
            if (ack.receivedBytes() != declaredSize || ack.crc32() != actualCrc) {
                throw new IOException(String.format(
                        "ACK khong khop: gui=%d byte (crc=%s), nhan=%d byte (crc=%s)",
                        declaredSize,
                        VaultProtocol.formatCrc32(actualCrc),
                        ack.receivedBytes(),
                        VaultProtocol.formatCrc32(ack.crc32())
                ));
            }

            return new SendResult(
                    normalizedSource,
                    fileName,
                    declaredSize,
                    actualCrc,
                    host.trim(),
                    port,
                    ack.message()
            );
        }
    }

    private static SocketChannel openConnectedChannel(String host, int port, int connectTimeoutMs)
            throws IOException {
        SocketChannel channel = SocketChannel.open();
        boolean connected = false;
        try {
            channel.configureBlocking(false);
            if (!channel.connect(new InetSocketAddress(host, port))) {
                long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs);
                try (Selector connectSelector = Selector.open()) {
                    channel.register(connectSelector, SelectionKey.OP_CONNECT);
                    while (!channel.finishConnect()) {
                        long remMs = remainingMillis(deadlineNanos);
                        if (remMs <= 0L) {
                            throw new SocketTimeoutException(
                                    "Qua thoi gian cho ket noi TCP toi " + host + ":" + port
                                            + " (" + connectTimeoutMs + " ms)"
                            );
                        }
                        connectSelector.selectedKeys().clear();
                        connectSelector.select(remMs);
                    }
                }
            }
            connected = true;
            return channel;
        } finally {
            if (!connected) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Best-effort close on failed connect.
                }
            }
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        long remNanos = deadlineNanos - System.nanoTime();
        if (remNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, (remNanos + 999_999L) / 1_000_000L);
    }

    /**
     * Non-blocking {@link OutputStream} over {@link SocketChannel} enforcing an inactivity timeout
     * on every write and flush so a stalled receiver cannot hang the sender indefinitely.
     */
    private static final class TimedChannelOutputStream extends OutputStream {
        private final SocketChannel channel;
        private final int ioTimeoutMs;
        private final Selector writeSelector;

        TimedChannelOutputStream(SocketChannel channel, int ioTimeoutMs) throws IOException {
            this.channel = channel;
            this.ioTimeoutMs = ioTimeoutMs;
            this.writeSelector = Selector.open();
            try {
                this.channel.register(this.writeSelector, SelectionKey.OP_WRITE);
            } catch (IOException | RuntimeException ex) {
                this.writeSelector.close();
                throw ex;
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] { (byte) b }, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return;
            }
            ByteBuffer bb = ByteBuffer.wrap(b, off, len);
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ioTimeoutMs);
            while (bb.hasRemaining()) {
                int written = channel.write(bb);
                if (written > 0) {
                    deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ioTimeoutMs);
                    continue;
                }
                long remMs = remainingMillis(deadlineNanos);
                if (remMs <= 0L) {
                    throw new SocketTimeoutException(
                            "Qua thoi gian cho ghi du lieu TCP (" + ioTimeoutMs + " ms): may nhan ngung doc"
                    );
                }
                writeSelector.selectedKeys().clear();
                writeSelector.select(remMs);
            }
        }

        @Override
        public void close() throws IOException {
            writeSelector.close();
        }
    }

    /**
     * Non-blocking {@link InputStream} over {@link SocketChannel} enforcing {@code ioTimeoutMs} on
     * reads (ACK frame).
     */
    private static final class TimedChannelInputStream extends InputStream {
        private final SocketChannel channel;
        private final int ioTimeoutMs;
        private final Selector readSelector;

        TimedChannelInputStream(SocketChannel channel, int ioTimeoutMs) throws IOException {
            this.channel = channel;
            this.ioTimeoutMs = ioTimeoutMs;
            this.readSelector = Selector.open();
            try {
                this.channel.register(this.readSelector, SelectionKey.OP_READ);
            } catch (IOException | RuntimeException ex) {
                this.readSelector.close();
                throw ex;
            }
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return n == -1 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            ByteBuffer bb = ByteBuffer.wrap(b, off, len);
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ioTimeoutMs);
            while (true) {
                int n = channel.read(bb);
                if (n != 0) {
                    return n;
                }
                long remMs = remainingMillis(deadlineNanos);
                if (remMs <= 0L) {
                    throw new SocketTimeoutException(
                            "Qua thoi gian cho doc phan hoi TCP (" + ioTimeoutMs + " ms)"
                    );
                }
                readSelector.selectedKeys().clear();
                readSelector.select(remMs);
            }
        }

        @Override
        public void close() throws IOException {
            readSelector.close();
        }
    }

    private record VerifiedTransfer(
            Path savedFile,
            String fileName,
            long bytesReceived,
            long crc32,
            SocketAddress clientAddress
    ) {
    }

    private static VerifiedTransfer handleClientSocket(Socket client, Path destDir, long maxFileSize)
            throws IOException {
        DataInputStream in = new DataInputStream(
                new BufferedInputStream(client.getInputStream(), VaultProtocol.BUFFER_SIZE)
        );
        DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(client.getOutputStream(), VaultProtocol.BUFFER_SIZE)
        );

        Path tempFile = null;
        boolean published = false;
        try {
            byte[] magic = new byte[VaultProtocol.MAGIC_REQUEST.length];
            in.readFully(magic);
            for (int i = 0; i < VaultProtocol.MAGIC_REQUEST.length; i++) {
                if (magic[i] != VaultProtocol.MAGIC_REQUEST[i]) {
                    throw new IOException("Sai header giao thuc TCP (khong khop magic CVT1)");
                }
            }

            int nameLen = in.readInt();
            if (nameLen <= 0 || nameLen > VaultProtocol.MAX_FILENAME_UTF8_BYTES) {
                throw new IOException("Do dai ten tep khong hop le: " + nameLen);
            }
            byte[] nameBytes = new byte[nameLen];
            in.readFully(nameBytes);
            String fileName = VaultProtocol.validateSafeVaultFileName(decodeStrictUtf8(nameBytes));
            Path destFile = VaultProtocol.resolveSafeDestination(destDir, fileName);
            if (Files.isSymbolicLink(destFile)) {
                throw new IOException("Tu choi ghi de lien ket tuong trung tai dich: " + destFile.getFileName());
            }
            if (Files.isDirectory(destFile)) {
                throw new IOException("Duong dan dich trung voi thu muc dang ton tai: " + destFile.getFileName());
            }

            long declaredSize = in.readLong();
            if (declaredSize < 0L) {
                throw new IOException("Kich thuoc goi am khong hop le: " + declaredSize);
            }
            if (declaredSize > maxFileSize) {
                throw new IOException(
                        "Kich thuoc goi (" + declaredSize + " byte) vuot gioi han " + maxFileSize + " byte"
                );
            }

            tempFile = Files.createTempFile(destDir, ".vault-recv-", ".tmp");
            CRC32 crc = new CRC32();
            byte[] buffer = new byte[VaultProtocol.BUFFER_SIZE];
            long remaining = declaredSize;
            long totalRead = 0L;

            try (OutputStream fileOut = new BufferedOutputStream(
                    Files.newOutputStream(tempFile), VaultProtocol.BUFFER_SIZE)) {
                while (remaining > 0L) {
                    int toRead = (int) Math.min(buffer.length, remaining);
                    int n = in.read(buffer, 0, toRead);
                    if (n == -1) {
                        throw new EOFException(String.format(
                                "Ket noi bi ngat som: moi nhan %d/%d byte", totalRead, declaredSize
                        ));
                    }
                    crc.update(buffer, 0, n);
                    fileOut.write(buffer, 0, n);
                    totalRead += n;
                    remaining -= n;
                }
                fileOut.flush();
            }

            long expectedCrc = in.readLong();
            if (!VaultProtocol.isUnsigned32Bit(expectedCrc)) {
                throw new IOException("Gia tri CRC32 nhan duoc khong hop le: " + expectedCrc);
            }
            long actualCrc = crc.getValue();
            if (actualCrc != expectedCrc) {
                throw new IOException(String.format(
                        "Sai CRC32: tinh=%s, nhan=%s",
                        VaultProtocol.formatCrc32(actualCrc),
                        VaultProtocol.formatCrc32(expectedCrc)
                ));
            }
            int trailing;
            try {
                trailing = in.read();
            } catch (SocketTimeoutException ex) {
                SocketTimeoutException timeout = new SocketTimeoutException(
                        "Het thoi gian cho ket thuc luong ghi (EOF) sau khung CRC32"
                );
                timeout.initCause(ex);
                throw timeout;
            }
            if (trailing != -1) {
                throw new IOException("Phat hien du lieu thua sau khung CRC32");
            }

            long tempSize = Files.size(tempFile);
            if (tempSize != declaredSize) {
                throw new IOException("Dung luong tep tam khong khop: " + tempSize + " != " + declaredSize);
            }

            moveAtomically(tempFile, destFile);
            published = true;

            VaultProtocol.writeAck(out, VaultProtocol.ACK_OK, totalRead, actualCrc, "OK");
            return new VerifiedTransfer(destFile, fileName, totalRead, actualCrc, client.getRemoteSocketAddress());
        } catch (IOException | IllegalArgumentException ex) {
            if (!published) {
                sendErrorAckQuietly(out, ex.getMessage());
            }
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException(ex.getMessage(), ex);
        } finally {
            if (!published && tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temp file
                }
            }
        }
    }

    private static String decodeStrictUtf8(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new IOException("Ten tep khong phai chuoi UTF-8 hop le", ex);
        }
    }

    private static Path prepareDestinationDirectory(Path destDir) throws IOException {
        Path normalized = destDir.toAbsolutePath().normalize();
        if (Files.exists(normalized) && !Files.isDirectory(normalized)) {
            throw new IOException("Thu muc dich khong phai la thu muc: " + normalized);
        }
        Files.createDirectories(normalized);
        return normalized;
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void sendErrorAckQuietly(DataOutputStream out, String message) {
        try {
            VaultProtocol.writeAck(
                    out,
                    VaultProtocol.ACK_ERROR,
                    0L,
                    0L,
                    (message == null || message.isBlank()) ? "Loi nhan goi" : message
            );
        } catch (IOException ignored) {
            // Peer may already have closed the connection
        }
    }

    // -------------------------------------------------------------------------
    // Command-line interface
    // -------------------------------------------------------------------------

    public static void main(String[] args) {
        int exitCode = runCli(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Executes the CLI without calling {@link System#exit(int)}, making CLI behavior directly testable.
     */
    public static int runCli(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0
                || "-h".equals(args[0]) || "--help".equals(args[0]) || "help".equalsIgnoreCase(args[0])) {
            printUsage(out);
            return 0;
        }

        String command = args[0].toLowerCase(java.util.Locale.ROOT);
        try {
            return switch (command) {
                case "receive" -> runReceiveCli(args, out, err);
                case "send" -> runSendCli(args, out, err);
                case "listen" -> runListenCli(args, out, err);
                case "iface" -> runIfaceCli(args, out);
                default -> {
                    err.println("[ERROR] Lenh khong hop le: " + args[0]);
                    printUsage(err);
                    yield 1;
                }
            };
        } catch (Exception ex) {
            err.println("[ERROR] " + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
            return 1;
        }
    }

    private static int runIfaceCli(String[] args, PrintStream out) throws IOException {
        String spec = (args.length >= 2) ? args[1] : "loopback";
        java.net.NetworkInterface nif = VaultNotifier.resolveMulticastInterface(spec);
        if (nif == null) {
            throw new IOException("Khong tim thay giao dien multicast phu hop: " + spec);
        }
        out.println(nif.getName());
        return 0;
    }

    private static int runReceiveCli(String[] args, PrintStream out, PrintStream err) throws IOException {
        String bindHost = VaultProtocol.DEFAULT_TCP_HOST;
        String udpGroup = VaultProtocol.DEFAULT_UDP_GROUP;
        int udpPort = VaultProtocol.DEFAULT_UDP_PORT;
        String iface = null;
        boolean notifyUdp = true;
        int acceptTimeoutMs = VaultProtocol.DEFAULT_ACCEPT_TIMEOUT_MS;
        int ioTimeoutMs = VaultProtocol.DEFAULT_IO_TIMEOUT_MS;
        long maxBytes = VaultProtocol.DEFAULT_MAX_FILE_SIZE;

        List<String> positional = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--bind" -> bindHost = requireOptionValue(args, ++i, "--bind");
                case "--udp-group" -> udpGroup = requireOptionValue(args, ++i, "--udp-group");
                case "--udp-port" -> udpPort = parseIntArg(requireOptionValue(args, ++i, "--udp-port"), "--udp-port");
                case "--iface" -> iface = requireOptionValue(args, ++i, "--iface");
                case "--no-udp" -> notifyUdp = false;
                case "--accept-timeout-ms" ->
                        acceptTimeoutMs = parseIntArg(requireOptionValue(args, ++i, "--accept-timeout-ms"), "--accept-timeout-ms");
                case "--io-timeout-ms" ->
                        ioTimeoutMs = parseIntArg(requireOptionValue(args, ++i, "--io-timeout-ms"), "--io-timeout-ms");
                case "--max-bytes" ->
                        maxBytes = parseLongArg(requireOptionValue(args, ++i, "--max-bytes"), "--max-bytes");
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Tuy chon khong ho tro cho receive: " + args[i]);
                    }
                    positional.add(args[i]);
                }
            }
        }

        if (positional.size() != 2) {
            throw new IllegalArgumentException("Cu phap: receive <port> <destDir> [tuy chon]");
        }
        int tcpPort = parseIntArg(positional.get(0), "port");
        Path destDir = Path.of(positional.get(1));

        ReceiveConfig config = new ReceiveConfig(
                bindHost,
                tcpPort,
                destDir,
                maxBytes,
                acceptTimeoutMs,
                ioTimeoutMs,
                notifyUdp,
                udpGroup,
                udpPort,
                iface
        );

        prepareDestinationDirectory(destDir);
        try (ServerSocket server = openServer(bindHost, tcpPort)) {
            out.printf("[TCP] Dang cho 1 goi .vault tai %s:%d -> %s (timeout=%dms)%n",
                    bindHost, server.getLocalPort(), destDir.toAbsolutePath().normalize(), acceptTimeoutMs);
            out.flush();

            ReceiveResult result = receiveOnce(server, config);
            out.printf("[TCP] Nhan thanh cong: file=%s | bytes=%d | crc32=%s | path=%s%n",
                    result.fileName(), result.bytesReceived(), result.crc32Hex(), result.savedFile());
            if (config.notifyUdp()) {
                if (result.udpNotified()) {
                    out.printf("[UDP] Da phat thong bao toi %s:%d -> %s%n",
                            config.udpGroup(), config.udpPort(), result.udpMessage());
                } else {
                    err.printf("[UDP-WARN] Phat thong bao UDP that bai (TCP da nhan thanh cong): %s%n",
                            result.udpError());
                }
            }
            out.flush();
            return 0;
        }
    }

    private static int runSendCli(String[] args, PrintStream out, PrintStream err) throws IOException {
        int connectTimeoutMs = VaultProtocol.DEFAULT_CONNECT_TIMEOUT_MS;
        int ioTimeoutMs = VaultProtocol.DEFAULT_IO_TIMEOUT_MS;
        long maxBytes = VaultProtocol.DEFAULT_MAX_FILE_SIZE;

        List<String> positional = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--connect-timeout-ms" ->
                        connectTimeoutMs = parseIntArg(requireOptionValue(args, ++i, "--connect-timeout-ms"), "--connect-timeout-ms");
                case "--io-timeout-ms" ->
                        ioTimeoutMs = parseIntArg(requireOptionValue(args, ++i, "--io-timeout-ms"), "--io-timeout-ms");
                case "--max-bytes" ->
                        maxBytes = parseLongArg(requireOptionValue(args, ++i, "--max-bytes"), "--max-bytes");
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Tuy chon khong ho tro cho send: " + args[i]);
                    }
                    positional.add(args[i]);
                }
            }
        }

        if (positional.size() != 3) {
            throw new IllegalArgumentException("Cu phap: send <host> <port> <file.vault> [tuy chon]");
        }
        String host = positional.get(0);
        int port = parseIntArg(positional.get(1), "port");
        Path sourceFile = Path.of(positional.get(2));

        SendResult result = sendFile(host, port, sourceFile, connectTimeoutMs, ioTimeoutMs, maxBytes);
        out.printf("[TCP] Gui thanh cong: file=%s | bytes=%d | crc32=%s | target=%s:%d | ack=%s%n",
                result.fileName(), result.bytesSent(), result.crc32Hex(),
                result.remoteHost(), result.remotePort(), result.ackMessage());
        out.flush();
        return 0;
    }

    private static int runListenCli(String[] args, PrintStream out, PrintStream err) throws IOException {
        String udpGroup = VaultProtocol.DEFAULT_UDP_GROUP;
        String iface = null;
        int timeoutMs = VaultProtocol.DEFAULT_LISTEN_TIMEOUT_MS;

        List<String> positional = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--udp-group" -> udpGroup = requireOptionValue(args, ++i, "--udp-group");
                case "--iface" -> iface = requireOptionValue(args, ++i, "--iface");
                case "--timeout-ms" ->
                        timeoutMs = parseIntArg(requireOptionValue(args, ++i, "--timeout-ms"), "--timeout-ms");
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Tuy chon khong ho tro cho listen: " + args[i]);
                    }
                    positional.add(args[i]);
                }
            }
        }

        if (positional.size() != 1) {
            throw new IllegalArgumentException("Cu phap: listen <udpPort> [tuy chon]");
        }
        int udpPort = parseIntArg(positional.get(0), "udpPort");
        VaultProtocol.validatePort(udpPort, false);
        VaultProtocol.validateTimeout(timeoutMs, "--timeout-ms");

        try (ListenerSession session = VaultNotifier.openListener(udpGroup, udpPort, iface)) {
            out.printf("[UDP] Dang nghe 1 thong bao tai %s:%d (iface=%s, timeout=%dms)...%n",
                    udpGroup, session.getLocalPort(), session.describeInterface(), timeoutMs);
            out.flush();

            VaultReadyMessage msg = session.awaitNotification(timeoutMs);
            out.printf("[UDP] Da nhan: %s (from=%s)%n", msg.rawMessage(), msg.senderAddress());
            out.flush();
            return 0;
        }
    }

    private static String requireOptionValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Thieu gia tri cho tuy chon " + flag);
        }
        return args[index];
    }

    private static int parseIntArg(String value, String name) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Gia tri so nguyen khong hop le cho " + name + ": " + value);
        }
    }

    private static long parseLongArg(String value, String name) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Gia tri so nguyen dai khong hop le cho " + name + ": " + value);
        }
    }

    private static void printUsage(PrintStream stream) {
        stream.println("CineVault VaultTransfer CLI (TCP binary + UDP multicast notification)");
        stream.println("  receive <port> <destDir> [--bind 127.0.0.1] [--udp-group 230.0.0.1] [--udp-port 4446]");
        stream.println("                           [--iface <ten|ip|loopback>] [--no-udp]");
        stream.println("                           [--accept-timeout-ms 60000] [--io-timeout-ms 15000] [--max-bytes 536870912]");
        stream.println("  send    <host> <port> <file.vault> [--connect-timeout-ms 10000] [--io-timeout-ms 15000] [--max-bytes 536870912]");
        stream.println("  listen  <udpPort> [--udp-group 230.0.0.1] [--iface <ten|ip|loopback>] [--timeout-ms 30000]");
        stream.println("De xuat cong TCP: " + VaultProtocol.DEFAULT_TCP_PORT
                + " | UDP multicast mac dinh: " + VaultProtocol.DEFAULT_UDP_GROUP + ":" + VaultProtocol.DEFAULT_UDP_PORT);
    }
}
