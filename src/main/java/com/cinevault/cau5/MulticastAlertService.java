package com.cinevault.cau5;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.StandardSocketOptions;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Module 5 - Co che Multicast trong Java (MulticastSocket).
 * 1 Server phat 1 DatagramPacket duy nhat toi Group IP 230.0.0.1:4446
 * va 3 Client gia lap (Node-01, Node-02, Node-03) tham gia nhom de nhan dong thoi.
 */
public class MulticastAlertService {

    public static final String DEFAULT_GROUP_IP = envOrDefault("MULTICAST_GROUP", "230.0.0.1");
    public static final int DEFAULT_PORT = envIntOrDefault("MULTICAST_PORT", 4446);
    public static final int DEFAULT_TTL = envIntOrDefault("MULTICAST_TTL", 1);
    public static final String DEFAULT_SAMPLE_MESSAGE = "PHIM MOI: Teaser_4K.vault da san sang giai ma!";
    public static final List<String> DEFAULT_NODES = List.of("Node-01", "Node-02", "Node-03");

    private static final int MAX_BUFFER_SIZE = 65507;
    private static final int MAX_LOGS = 200;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static final MulticastAlertService INSTANCE = new MulticastAlertService(
            DEFAULT_GROUP_IP, DEFAULT_PORT, DEFAULT_NODES);

    private final String groupIp;
    private final int port;
    private final List<String> nodeIds;
    private final Map<String, ClientNode> nodes = new LinkedHashMap<>();
    private final CopyOnWriteArrayList<AlertRecord> allLogs = new CopyOnWriteArrayList<>();
    private final AtomicLong recordSeq = new AtomicLong(0);
    private final AtomicLong broadcastCount = new AtomicLong(0);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile ExecutorService executor;
    private volatile String activeInterfaceName = "auto";
    private volatile String lastError = null;
    private volatile BroadcastResult lastBroadcast = null;

    public MulticastAlertService(String groupIp, int port, List<String> nodeIds) {
        this.groupIp = groupIp;
        this.port = port;
        this.nodeIds = List.copyOf(nodeIds);
        for (String id : this.nodeIds) {
            nodes.put(id, new ClientNode(id));
        }
    }

    public static MulticastAlertService getInstance() {
        return INSTANCE;
    }

    public synchronized void startListeners() {
        if (running.get()) {
            return;
        }
        lastError = null;
        try {
            InetAddress group = InetAddress.getByName(groupIp);
            NetworkInterface netIf = resolveNetworkInterface();
            activeInterfaceName = netIf != null ? netIf.getDisplayName() + " (" + netIf.getName() + ")" : "default";

            executor = Executors.newFixedThreadPool(nodeIds.size(), runnable -> {
                Thread t = new Thread(runnable);
                t.setDaemon(true);
                return t;
            });
            running.set(true);

            for (String nodeId : nodeIds) {
                nodes.get(nodeId).start(group, port, netIf, executor);
            }
            waitUntilAllListening(1500);
        } catch (IOException e) {
            lastError = "Khong the khoi dong Multicast listeners: " + e.getMessage();
            running.set(false);
            stopListeners();
            throw new IllegalStateException(lastError, e);
        }
    }

    public synchronized void stopListeners() {
        running.set(false);
        for (ClientNode node : nodes.values()) {
            node.stop();
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    /**
     * Dong goi thong diep vao mot DatagramPacket duy nhat va phat toi Multicast Group IP.
     */
    public BroadcastResult broadcastAlert(String rawMessage) throws IOException {
        String message = (rawMessage == null || rawMessage.isBlank())
                ? DEFAULT_SAMPLE_MESSAGE
                : rawMessage.trim();

        if (!running.get()) {
            startListeners();
        }

        byte[] payload = message.getBytes(StandardCharsets.UTF_8);
        InetAddress group = InetAddress.getByName(groupIp);
        NetworkInterface netIf = resolveNetworkInterface();

        long startNanos = System.nanoTime();
        try (MulticastSocket senderSocket = new MulticastSocket()) {
            senderSocket.setTimeToLive(DEFAULT_TTL);
            try {
                senderSocket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
            } catch (UnsupportedOperationException | IOException ignored) {
            }
            if (netIf != null) {
                try {
                    senderSocket.setNetworkInterface(netIf);
                } catch (SocketException ignored) {
                }
            }

            DatagramPacket packet = new DatagramPacket(payload, payload.length, group, port);
            senderSocket.send(packet);
        }

        double sendDurationMs = Math.round(((System.nanoTime() - startNanos) / 1_000_000.0) * 100.0) / 100.0;
        long seq = broadcastCount.incrementAndGet();
        String sentAt = TIME_FMT.format(Instant.now());

        sleepQuietly(180);

        BroadcastResult result = new BroadcastResult(
                seq,
                message,
                groupIp,
                port,
                payload.length,
                1,
                sentAt,
                sendDurationMs,
                nodeIds.size(),
                activeInterfaceName
        );
        this.lastBroadcast = result;
        return result;
    }

    public boolean isRunning() {
        return running.get();
    }

    public String getGroupIp() {
        return groupIp;
    }

    public int getPort() {
        return port;
    }

    public String getActiveInterfaceName() {
        return activeInterfaceName;
    }

    public String getLastError() {
        return lastError;
    }

    public long getBroadcastCount() {
        return broadcastCount.get();
    }

    public BroadcastResult getLastBroadcast() {
        return lastBroadcast;
    }

    public List<NodeStatus> getNodeStatuses() {
        List<NodeStatus> statuses = new ArrayList<>();
        for (ClientNode node : nodes.values()) {
            statuses.add(node.snapshot());
        }
        return statuses;
    }

    public List<AlertRecord> getAllLogs() {
        return new ArrayList<>(allLogs);
    }

    public void clearLogs() {
        allLogs.clear();
        for (ClientNode node : nodes.values()) {
            node.clear();
        }
        lastBroadcast = null;
        broadcastCount.set(0);
    }

    private void recordReceipt(String nodeId, String message, int byteLength, String senderIp) {
        AlertRecord record = new AlertRecord(
                recordSeq.incrementAndGet(),
                nodeId,
                groupIp,
                port,
                message,
                byteLength,
                senderIp,
                TIME_FMT.format(Instant.now())
        );
        allLogs.add(0, record);
        while (allLogs.size() > MAX_LOGS) {
            allLogs.remove(allLogs.size() - 1);
        }
        ClientNode node = nodes.get(nodeId);
        if (node != null) {
            node.addRecord(record);
        }
    }

    private void waitUntilAllListening(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            boolean allReady = true;
            for (ClientNode node : nodes.values()) {
                if (!node.isListening()) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                return;
            }
            sleepQuietly(25);
        }
    }

    public static NetworkInterface resolveNetworkInterface() {
        try {
            String configured = System.getenv("MULTICAST_IFACE");
            if (configured != null && !configured.isBlank()) {
                NetworkInterface chosen = NetworkInterface.getByName(configured.trim());
                if (chosen != null && chosen.isUp() && chosen.supportsMulticast()) {
                    return chosen;
                }
            }

            NetworkInterface loopbackCandidate = null;
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || !ni.supportsMulticast() || ni.isVirtual()) {
                    continue;
                }
                if (ni.isLoopback()) {
                    loopbackCandidate = ni;
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr.getAddress().length == 4 && !addr.isLinkLocalAddress()) {
                        return ni;
                    }
                }
            }
            return loopbackCandidate;
        } catch (SocketException ignored) {
            return null;
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private final class ClientNode {
        private final String nodeId;
        private final CopyOnWriteArrayList<AlertRecord> received = new CopyOnWriteArrayList<>();
        private final AtomicBoolean listening = new AtomicBoolean(false);
        private final AtomicLong totalBytes = new AtomicLong(0);
        private volatile MulticastSocket socket;
        private volatile String lastError;
        private volatile InetSocketAddress groupAddress;
        private volatile NetworkInterface joinedInterface;

        private ClientNode(String nodeId) {
            this.nodeId = nodeId;
        }

        private void start(InetAddress group, int targetPort, NetworkInterface netIf, ExecutorService pool) {
            stop();
            lastError = null;
            pool.submit(() -> runLoop(group, targetPort, netIf));
        }

        private void runLoop(InetAddress group, int targetPort, NetworkInterface netIf) {
            try {
                MulticastSocket ms = new MulticastSocket(null);
                ms.setReuseAddress(true);
                ms.bind(new InetSocketAddress(targetPort));
                try {
                    ms.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
                } catch (UnsupportedOperationException | IOException ignored) {
                }

                this.groupAddress = new InetSocketAddress(group, targetPort);
                this.joinedInterface = netIf;
                joinMulticastGroup(ms, group, targetPort, netIf);
                this.socket = ms;
                this.listening.set(true);

                byte[] buffer = new byte[MAX_BUFFER_SIZE];
                while (running.get() && !ms.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    ms.receive(packet);
                    String text = new String(
                            packet.getData(),
                            packet.getOffset(),
                            packet.getLength(),
                            StandardCharsets.UTF_8);
                    String sender = packet.getAddress() != null ? packet.getAddress().getHostAddress() : "unknown";
                    recordReceipt(nodeId, text, packet.getLength(), sender);
                }
            } catch (IOException e) {
                if (running.get()) {
                    lastError = e.getMessage();
                    System.err.println("[Multicast][" + nodeId + "] Loi lang nghe: " + e.getMessage());
                }
            } finally {
                this.listening.set(false);
                closeSocket();
            }
        }

        @SuppressWarnings("deprecation")
        private void joinMulticastGroup(MulticastSocket ms, InetAddress group, int targetPort, NetworkInterface netIf)
                throws IOException {
            if (netIf != null) {
                try {
                    ms.joinGroup(new InetSocketAddress(group, targetPort), netIf);
                    return;
                } catch (IOException e) {
                    this.joinedInterface = null;
                }
            }
            ms.joinGroup(group);
        }

        private void stop() {
            listening.set(false);
            closeSocket();
        }

        @SuppressWarnings("deprecation")
        private void closeSocket() {
            MulticastSocket ms = this.socket;
            this.socket = null;
            if (ms != null && !ms.isClosed()) {
                try {
                    if (groupAddress != null) {
                        if (joinedInterface != null) {
                            ms.leaveGroup(groupAddress, joinedInterface);
                        } else {
                            ms.leaveGroup(groupAddress.getAddress());
                        }
                    }
                } catch (IOException ignored) {
                }
                ms.close();
            }
        }

        private void addRecord(AlertRecord record) {
            totalBytes.addAndGet(record.byteLength());
            received.add(0, record);
            while (received.size() > 50) {
                received.remove(received.size() - 1);
            }
            System.out.println("[Multicast][" + nodeId + "] (" + record.receivedAt() + ") Da nhan: "
                    + record.message() + " [" + record.byteLength() + " bytes tu " + record.senderIp() + "]");
        }

        private void clear() {
            received.clear();
            totalBytes.set(0);
        }

        private boolean isListening() {
            return listening.get();
        }

        private NodeStatus snapshot() {
            return new NodeStatus(
                    nodeId,
                    listening.get(),
                    received.size(),
                    totalBytes.get(),
                    lastError,
                    Collections.unmodifiableList(new ArrayList<>(received))
            );
        }
    }

    public record AlertRecord(
            long id,
            String nodeId,
            String groupIp,
            int port,
            String message,
            int byteLength,
            String senderIp,
            String receivedAt
    ) {
    }

    public record NodeStatus(
            String nodeId,
            boolean listening,
            int receivedCount,
            long totalBytes,
            String lastError,
            List<AlertRecord> messages
    ) {
    }

    public record BroadcastResult(
            long sequence,
            String message,
            String groupIp,
            int port,
            int byteLength,
            int packetsSent,
            String sentAt,
            double sendDurationMs,
            int targetNodes,
            String networkInterface
    ) {
    }

    public static void main(String[] args) throws Exception {
        String msg = args.length > 0 ? String.join(" ", args) : DEFAULT_SAMPLE_MESSAGE;
        MulticastAlertService service = getInstance();
        System.out.println("=== DEMO MODULE 5: JAVA MULTICAST SOCKET (" + service.getGroupIp() + ":" + service.getPort() + ") ===");
        service.startListeners();
        System.out.println("Da khoi dong " + DEFAULT_NODES.size() + " client tren interface: " + service.getActiveInterfaceName());

        BroadcastResult result = service.broadcastAlert(msg);
        System.out.println("Server da phat " + result.packetsSent() + " DatagramPacket ("
                + result.byteLength() + " bytes) trong " + result.sendDurationMs() + " ms.");

        for (NodeStatus status : service.getNodeStatuses()) {
            System.out.printf("  %s | listening=%s | received=%d | bytes=%d%n",
                    status.nodeId(), status.listening(), status.receivedCount(), status.totalBytes());
        }
        service.stopListeners();
    }
}
