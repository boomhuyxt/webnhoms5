package com.cinevault.net;

import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.ExportException;
import java.rmi.server.UnicastRemoteObject;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Module 6 - Trien khai RMI Server cho he thong CineVault Transfer.
 * Dang ky dich vu len LocateRegistry voi ten dinh danh "CopyrightService".
 */
public class RmiCopyrightServer extends UnicastRemoteObject implements CopyrightRemoteService {

    public static final String REMOTE_CALLED_MESSAGE = "Server đã được gọi từ xa";

    private static final int MAX_LOGS = 200;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static final CopyOnWriteArrayList<String> SERVER_LOGS = new CopyOnWriteArrayList<>();
    private static final AtomicLong CALL_COUNT = new AtomicLong(0);
    private static final AtomicLong EXTERNAL_CALL_COUNT = new AtomicLong(0);

    private static volatile RmiCopyrightServer embeddedInstance;

    private final String nodeName;

    public RmiCopyrightServer() throws RemoteException {
        this(envOrDefault("RMI_NODE_NAME", "RMI-Master-Node"));
    }

    public RmiCopyrightServer(String nodeName) throws RemoteException {
        super();
        this.nodeName = (nodeName == null || nodeName.isBlank()) ? "RMI-Master-Node" : nodeName.trim();
    }

    @Override
    public String sayHello() throws RemoteException {
        long count = CALL_COUNT.incrementAndGet();
        String now = TIME_FMT.format(Instant.now());
        // In dung chuoi kiem chung theo dac ta: "Server đã được gọi từ xa"
        System.out.println(REMOTE_CALLED_MESSAGE);
        recordLog("[" + now + "][#" + count + "][" + nodeName + "] " + REMOTE_CALLED_MESSAGE);
        return REMOTE_CALLED_MESSAGE + " | node=" + nodeName + " | call=#" + count + " | time=" + now;
    }

    @Override
    public String verifyVideoHash(byte[] chunk) throws RemoteException {
        if (chunk == null) {
            throw new RemoteException("Du lieu chunk kiem tra hash khong duoc null");
        }
        long startNanos = System.nanoTime();
        String sha256Hex = computeSha256Hex(chunk);
        double elapsedMs = Math.round(((System.nanoTime() - startNanos) / 1_000_000.0) * 1000.0) / 1000.0;
        long count = CALL_COUNT.incrementAndGet();
        String now = TIME_FMT.format(Instant.now());
        String summary = "HASH_OK | node=" + nodeName
                + " | bytes=" + chunk.length
                + " | sha256=" + sha256Hex
                + " | elapsedMs=" + elapsedMs
                + " | call=#" + count
                + " | time=" + now;
        System.out.println("[RMI][" + nodeName + "] verifyVideoHash(" + chunk.length + "B) -> " + sha256Hex);
        recordLog("[" + now + "][#" + count + "][" + nodeName + "] verifyVideoHash " + chunk.length + "B -> " + sha256Hex);
        return summary;
    }

    public static String computeSha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Khong tim thay thuat toan SHA-256", e);
        }
    }

    public String getNodeName() {
        return nodeName;
    }

    public static List<String> getServerLogs() {
        return new ArrayList<>(SERVER_LOGS);
    }

    public static long getCallCount() {
        return Math.max(CALL_COUNT.get(), EXTERNAL_CALL_COUNT.get());
    }

    public static void clearLogs() {
        SERVER_LOGS.clear();
        CALL_COUNT.set(0);
        EXTERNAL_CALL_COUNT.set(0);
    }

    /**
     * Ghi nhan log phia client khi goi RMI server chay o container/tien trinh tach biet
     * de Web Dashboard van hien thi "Server đã được gọi từ xa".
     */
    public static void recordExternalLog(String line) {
        long count = EXTERNAL_CALL_COUNT.incrementAndGet();
        String now = TIME_FMT.format(Instant.now());
        recordLog("[" + now + "][remote-#" + count + "] " + line);
    }

    public static synchronized boolean isEmbeddedRunning() {
        return embeddedInstance != null;
    }

    public static synchronized RmiCopyrightServer startEmbedded(int port, String nodeName) throws RemoteException {
        if (embeddedInstance != null) {
            return embeddedInstance;
        }
        String rmiHost = System.getenv("RMI_ADVERTISE_HOST");
        if (rmiHost != null && !rmiHost.isBlank()) {
            System.setProperty("java.rmi.server.hostname", rmiHost.trim());
        }
        Registry registry = createOrGetRegistry(port);
        RmiCopyrightServer server = new RmiCopyrightServer(nodeName);
        registry.rebind(CopyrightRemoteService.SERVICE_NAME, server);
        embeddedInstance = server;
        recordLog("[" + TIME_FMT.format(Instant.now()) + "][" + server.getNodeName()
                + "] Da dang ky RMI service '" + CopyrightRemoteService.SERVICE_NAME + "' tren cong " + port);
        return server;
    }

    public static Registry createOrGetRegistry(int port) throws RemoteException {
        try {
            return LocateRegistry.createRegistry(port);
        } catch (ExportException alreadyExists) {
            return LocateRegistry.getRegistry("127.0.0.1", port);
        }
    }

    /**
     * Tra cuu stub tu RMI Registry (co tuy chon tu khoi chay embedded neu host cuc bo).
     */
    public static CopyrightRemoteService lookupStub(String host, int port, boolean autoStartEmbedded) throws Exception {
        try {
            Registry registry = LocateRegistry.getRegistry(host, port);
            return (CopyrightRemoteService) registry.lookup(CopyrightRemoteService.SERVICE_NAME);
        } catch (Exception firstError) {
            if (autoStartEmbedded && isLocalHost(host)) {
                startEmbedded(port, "RMI-Master-Node");
                Registry registry = LocateRegistry.getRegistry(host, port);
                return (CopyrightRemoteService) registry.lookup(CopyrightRemoteService.SERVICE_NAME);
            }
            throw firstError;
        }
    }

    /**
     * Tra cuu stub tu RMI Registry va goi ham tu xa sayHello().
     */
    public static String callRemoteSayHello(String host, int port, boolean autoStartEmbedded) throws Exception {
        CopyrightRemoteService stub = lookupStub(host, port, autoStartEmbedded);
        return stub.sayHello();
    }

    /**
     * Tra cuu stub tu RMI Registry va goi ham tu xa verifyVideoHash(byte[] chunk).
     */
    public static String callRemoteVerifyVideoHash(String host, int port, byte[] chunk, boolean autoStartEmbedded)
            throws Exception {
        CopyrightRemoteService stub = lookupStub(host, port, autoStartEmbedded);
        return stub.verifyVideoHash(chunk);
    }

    public static boolean isRegistryReachable(String host, int port) {
        try {
            Registry registry = LocateRegistry.getRegistry(host, port);
            CopyrightRemoteService stub = (CopyrightRemoteService) registry.lookup(CopyrightRemoteService.SERVICE_NAME);
            return stub != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static String resolveEnvRmiHost() {
        return envOrDefault("RMI_HOST", "127.0.0.1");
    }

    public static int resolveEnvRmiPort() {
        return envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
    }

    private static void recordLog(String line) {
        SERVER_LOGS.add(0, line);
        while (SERVER_LOGS.size() > MAX_LOGS) {
            SERVER_LOGS.remove(SERVER_LOGS.size() - 1);
        }
    }

    private static boolean isLocalHost(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equalsIgnoreCase(host) || "::1".equals(host);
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
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static void main(String[] args) throws Exception {
        int port = envIntOrDefault("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
        String nodeName = envOrDefault("RMI_NODE_NAME", "RMI-Master-Node");
        String hostname = System.getenv("RMI_HOST");

        if (args.length >= 1 && !args[0].isBlank()) {
            port = Integer.parseInt(args[0].trim());
        }
        if (args.length >= 2 && !args[1].isBlank()) {
            nodeName = args[1].trim();
        }
        if (hostname != null && !hostname.isBlank()) {
            System.setProperty("java.rmi.server.hostname", hostname.trim());
        }

        Registry registry = createOrGetRegistry(port);
        RmiCopyrightServer server = new RmiCopyrightServer(nodeName);
        registry.rebind(CopyrightRemoteService.SERVICE_NAME, server);

        System.out.println("=== CINEVAULT RMI SERVER READY ===");
        System.out.println("  Node     : " + server.getNodeName());
        System.out.println("  Service  : " + CopyrightRemoteService.SERVICE_NAME);
        System.out.println("  Port     : " + port);
        System.out.println("  Hostname : " + System.getProperty("java.rmi.server.hostname", "auto"));

        Object lock = new Object();
        synchronized (lock) {
            lock.wait();
        }
    }
}
