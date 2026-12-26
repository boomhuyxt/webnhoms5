package com.cinevault.net;

import com.cinevault.net.MulticastAlertService.AlertRecord;
import com.cinevault.net.MulticastAlertService.BroadcastResult;
import com.cinevault.net.MulticastAlertService.NodeStatus;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TCP Socket Control Server dieu khien Module 5 (MulticastSocket) va Module 6 (Java RMI)
 * thay the cho REST API.
 *
 * <p>Giao thuc van ban theo tung dong (UTF-8), moi phan hoi ket thuc bang dong {@code END}.
 */
public class M56TcpControlServer {

    public static final String DEFAULT_BIND_HOST = envOrDefault("M56_TCP_BIND_HOST", "0.0.0.0");
    public static final int DEFAULT_PORT = envIntOrDefault("M56_TCP_PORT", 9095);
    public static final String END_MARKER = "END";

    private final String bindHost;
    private final int port;
    private final boolean autoStartRmi;
    private final MulticastAlertService multicastService = MulticastAlertService.getInstance();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile ExecutorService workerPool;
    private volatile Thread acceptThread;

    public M56TcpControlServer(String bindHost, int port, boolean autoStartRmi) {
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? "0.0.0.0" : bindHost.trim();
        this.port = port;
        this.autoStartRmi = autoStartRmi;
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName(bindHost), port));
        this.serverSocket = ss;

        this.workerPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "m56-tcp-handler");
            t.setDaemon(true);
            return t;
        });
        running.set(true);

        this.acceptThread = new Thread(this::acceptLoop, "m56-tcp-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : port;
    }

    public String getBindHost() {
        return bindHost;
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                ExecutorService pool = this.workerPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.submit(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException e) {
                if (running.get()) {
                    System.err.println("[M56-TCP] Loi accept socket: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket client = socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true)) {

            out.println("OK|CONNECTED|service=M56TcpControlServer|port=" + getPort() + "|hint=HELP");
            out.println(END_MARKER);

            String line;
            while ((line = in.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if ("QUIT".equalsIgnoreCase(trimmed) || "EXIT".equalsIgnoreCase(trimmed)) {
                    out.println("OK|BYE");
                    out.println(END_MARKER);
                    break;
                }
                String response = executeCommand(trimmed);
                for (String respLine : response.split("\n")) {
                    out.println(respLine);
                }
                out.println(END_MARKER);
            }
        } catch (IOException ignored) {
        }
    }

    public String executeCommand(String rawCommand) {
        String[] parts = rawCommand.split("\\|", -1);
        String cmd = parts[0].trim().toUpperCase();

        try {
            return switch (cmd) {
                case "PING" -> "OK|PONG|port=" + getPort()
                        + "|multicastRunning=" + multicastService.isRunning()
                        + "|rmiEmbedded=" + RmiCopyrightServer.isEmbeddedRunning();
                case "HELP" -> buildHelp();
                case "MC_START" -> handleMcStart();
                case "MC_STOP" -> handleMcStop();
                case "MC_STATUS" -> handleMcStatus();
                case "MC_SEND" -> handleMcSend(parts.length > 1 ? rawCommand.substring(rawCommand.indexOf('|') + 1) : "");
                case "MC_LOGS" -> handleMcLogs();
                case "MC_CLEAR" -> {
                    multicastService.clearLogs();
                    yield "OK|MC_LOGS_CLEARED";
                }
                case "RMI_STATUS" -> handleRmiStatus();
                case "RMI_HELLO" -> handleRmiHello();
                case "RMI_VERIFY" -> handleRmiVerify(
                        parts.length > 1 ? parts[1].trim() : "",
                        parts.length > 2 ? parseIntSafe(parts[2].trim(), 65536) : 65536
                );
                case "RMI_LOGS" -> handleRmiLogs();
                case "RMI_CLEAR" -> {
                    RmiCopyrightServer.clearLogs();
                    yield "OK|RMI_LOGS_CLEARED";
                }
                default -> "ERR|UNKNOWN_COMMAND|" + cmd + "|go HELP de xem danh sach lenh";
            };
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return "ERR|" + cmd + "|" + sanitizeLine(msg);
        }
    }

    private String buildHelp() {
        return String.join("\n",
                "OK|COMMANDS",
                "  PING               - Kiem tra ket noi TCP server",
                "  MC_START           - Bat 3 Multicast listeners (Node-01..03)",
                "  MC_STOP            - Tat Multicast listeners",
                "  MC_STATUS          - Xem trang thai Multicast & tung node",
                "  MC_SEND|<message>  - Phat 1 DatagramPacket toi 230.0.0.1:4446",
                "  MC_LOGS            - Xem lich su thong diep da nhan",
                "  MC_CLEAR           - Xoa log Multicast",
                "  RMI_STATUS         - Xem trang thai RMI Registry",
                "  RMI_HELLO          - Goi tu xa stub.sayHello()",
                "  RMI_VERIFY|<f>|<s> - Chia file trong shared_data va goi verifyVideoHash song song",
                "  RMI_LOGS           - Xem log RMI server",
                "  RMI_CLEAR          - Xoa log RMI",
                "  QUIT               - Dong ket noi TCP"
        );
    }

    private String handleMcStart() {
        multicastService.startListeners();
        return "OK|MC_STARTED\n" + handleMcStatus();
    }

    private String handleMcStop() {
        multicastService.stopListeners();
        return "OK|MC_STOPPED";
    }

    private String handleMcStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("OK|MC_STATUS|running=").append(multicastService.isRunning())
                .append("|group=").append(multicastService.getGroupIp())
                .append("|port=").append(multicastService.getPort())
                .append("|sent=").append(multicastService.getBroadcastCount())
                .append("|iface=").append(sanitizeLine(multicastService.getActiveInterfaceName()));
        for (NodeStatus n : multicastService.getNodeStatuses()) {
            sb.append("\nNODE|").append(n.nodeId())
                    .append("|listening=").append(n.listening())
                    .append("|received=").append(n.receivedCount())
                    .append("|bytes=").append(n.totalBytes());
            if (n.lastError() != null) {
                sb.append("|error=").append(sanitizeLine(n.lastError()));
            }
        }
        return sb.toString();
    }

    private String handleMcSend(String message) throws IOException {
        BroadcastResult r = multicastService.broadcastAlert(sanitizeLine(message));
        StringBuilder sb = new StringBuilder();
        sb.append("OK|MC_SENT|seq=").append(r.sequence())
                .append("|group=").append(r.groupIp()).append(':').append(r.port())
                .append("|packets=").append(r.packetsSent())
                .append("|bytes=").append(r.byteLength())
                .append("|durationMs=").append(r.sendDurationMs())
                .append("|message=").append(sanitizeLine(r.message()));
        for (NodeStatus n : multicastService.getNodeStatuses()) {
            sb.append("\nNODE|").append(n.nodeId())
                    .append("|listening=").append(n.listening())
                    .append("|received=").append(n.receivedCount())
                    .append("|bytes=").append(n.totalBytes());
        }
        return sb.toString();
    }

    private String handleMcLogs() {
        List<AlertRecord> logs = multicastService.getAllLogs();
        StringBuilder sb = new StringBuilder();
        sb.append("OK|MC_LOGS|count=").append(logs.size());
        for (AlertRecord l : logs) {
            sb.append("\nLOG|").append(l.receivedAt())
                    .append('|').append(l.nodeId())
                    .append('|').append(l.groupIp()).append(':').append(l.port())
                    .append('|').append(l.byteLength()).append("B")
                    .append("|from=").append(l.senderIp())
                    .append('|').append(sanitizeLine(l.message()));
        }
        return sb.toString();
    }

    private String handleRmiStatus() {
        String rmiHost = envOrDefault("RMI_HOST", "127.0.0.1");
        int rmiPort = envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
        boolean reachable = RmiCopyrightServer.isRegistryReachable(rmiHost, rmiPort);
        return "OK|RMI_STATUS|service=" + CopyrightRemoteService.SERVICE_NAME
                + "|endpoint=" + rmiHost + ":" + rmiPort
                + "|connected=" + reachable
                + "|embedded=" + RmiCopyrightServer.isEmbeddedRunning()
                + "|calls=" + RmiCopyrightServer.getCallCount();
    }

    private String handleRmiHello() throws Exception {
        String rmiHost = envOrDefault("RMI_HOST", "127.0.0.1");
        int rmiPort = envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
        long start = System.nanoTime();
        String response = RmiCopyrightServer.callRemoteSayHello(rmiHost, rmiPort, autoStartRmi);
        double elapsedMs = Math.round(((System.nanoTime() - start) / 1_000_000.0) * 100.0) / 100.0;
        if (!RmiCopyrightServer.isEmbeddedRunning()) {
            RmiCopyrightServer.recordExternalLog(response);
        }
        return "OK|RMI_HELLO|endpoint=" + rmiHost + ":" + rmiPort
                + "|elapsedMs=" + elapsedMs
                + "|exactLog=" + RmiCopyrightServer.REMOTE_CALLED_MESSAGE
                + "\nRESPONSE|" + sanitizeLine(response);
    }

    private String handleRmiVerify(String requestedFile, int rawChunkSize) throws Exception {
        String fileName = requestedFile.isBlank() ? "sample_cinevault.vault" : requestedFile;
        Path target = resolveSafeSharedFile(fileName);
        long fileSize = Files.size(target);
        int chunkSize = Math.max(1024, Math.min(rawChunkSize, 1_048_576));
        byte[] allBytes = Files.readAllBytes(target);

        List<byte[]> chunks = new ArrayList<>();
        if (allBytes.length == 0) {
            chunks.add(new byte[0]);
        } else {
            int maxChunks = 64;
            int effectiveChunkSize = Math.max(chunkSize, (int) Math.ceil(allBytes.length / (double) maxChunks));
            for (int offset = 0; offset < allBytes.length; offset += effectiveChunkSize) {
                int end = Math.min(allBytes.length, offset + effectiveChunkSize);
                chunks.add(Arrays.copyOfRange(allBytes, offset, end));
            }
        }

        String rmiHost = envOrDefault("RMI_HOST", "127.0.0.1");
        int rmiPort = envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
        CopyrightRemoteService stub = RmiCopyrightServer.lookupStub(rmiHost, rmiPort, autoStartRmi);
        String fullSha256 = RmiCopyrightServer.computeSha256Hex(allBytes);

        int workerCount = Math.min(4, Math.max(1, chunks.size()));
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        long startNanos = System.nanoTime();
        List<String> chunkResults = new ArrayList<>(chunks.size());
        try {
            List<Future<String>> futures = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                final int idx = i;
                final byte[] chunk = chunks.get(i);
                futures.add(pool.submit(() -> {
                    String localHash = RmiCopyrightServer.computeSha256Hex(chunk);
                    String remoteResp = stub.verifyVideoHash(chunk);
                    boolean matched = remoteResp.contains("sha256=" + localHash);
                    return "CHUNK|" + (idx + 1)
                            + "|bytes=" + chunk.length
                            + "|matched=" + matched
                            + "|sha256=" + localHash
                            + "|worker=" + sanitizeLine(remoteResp);
                }));
            }
            for (Future<String> future : futures) {
                chunkResults.add(future.get());
            }
        } finally {
            pool.shutdownNow();
        }
        double elapsedMs = Math.round(((System.nanoTime() - startNanos) / 1_000_000.0) * 100.0) / 100.0;
        boolean allMatched = chunkResults.stream().allMatch(line -> line.contains("|matched=true|"));
        if (!RmiCopyrightServer.isEmbeddedRunning()) {
            RmiCopyrightServer.recordExternalLog("verifyVideoHash batch file=" + fileName
                    + " chunks=" + chunks.size() + " matched=" + allMatched + " fullSha256=" + fullSha256);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("OK|RMI_VERIFY|endpoint=").append(rmiHost).append(':').append(rmiPort)
                .append("|file=").append(sanitizeLine(fileName))
                .append("|fileBytes=").append(fileSize)
                .append("|chunks=").append(chunks.size())
                .append("|workers=").append(workerCount)
                .append("|allMatched=").append(allMatched)
                .append("|fullSha256=").append(fullSha256)
                .append("|elapsedMs=").append(elapsedMs);
        for (String line : chunkResults) {
            sb.append('\n').append(line);
        }
        return sb.toString();
    }

    private static Path resolveSafeSharedFile(String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new IllegalArgumentException("Ten tep trong shared_data khong hop le");
        }
        Path baseDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
        Path resolved = baseDir.resolve(fileName).normalize();
        if (!resolved.startsWith(baseDir) || !Files.isRegularFile(resolved)) {
            throw new IllegalArgumentException("Khong tim thay tep trong shared_data: " + fileName);
        }
        return resolved;
    }

    private String handleRmiLogs() {
        List<String> logs = RmiCopyrightServer.getServerLogs();
        StringBuilder sb = new StringBuilder();
        sb.append("OK|RMI_LOGS|count=").append(logs.size());
        for (String line : logs) {
            sb.append("\nLOG|").append(sanitizeLine(line));
        }
        return sb.toString();
    }

    private static String sanitizeLine(String text) {
        return text == null ? "" : text.replace('\r', ' ').replace('\n', ' ');
    }

    private static int parseIntSafe(String val, int fallback) {
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String envOrDefault(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static int envIntOrDefault(String key, int fallback) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return fallback;
        }
        return parseIntSafe(val.trim(), fallback);
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? parseIntSafe(args[0], DEFAULT_PORT) : DEFAULT_PORT;
        boolean startRmi = !"false".equalsIgnoreCase(System.getenv("RMI_AUTO_START"));

        MulticastAlertService.getInstance().startListeners();
        if (startRmi) {
            int rmiPort = envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
            try {
                RmiCopyrightServer.startEmbedded(rmiPort, "RMI-Master-Node");
            } catch (Exception e) {
                System.out.println("[M56-TCP] RMI da co server rieng hoac khong the tu khoi dong: " + e.getMessage());
            }
        }

        M56TcpControlServer server = new M56TcpControlServer(DEFAULT_BIND_HOST, port, startRmi);
        server.start();
        System.out.println("=== M56 TCP CONTROL SERVER READY ===");
        System.out.println("  TCP Listen  : " + server.getBindHost() + ":" + server.getPort());
        System.out.println("  Multicast   : " + MulticastAlertService.DEFAULT_GROUP_IP + ":" + MulticastAlertService.DEFAULT_PORT);
        System.out.println("  RMI Service : " + CopyrightRemoteService.SERVICE_NAME + " (port "
                + envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT) + ")");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            MulticastAlertService.getInstance().stopListeners();
        }));

        Object lock = new Object();
        synchronized (lock) {
            lock.wait();
        }
    }
}
