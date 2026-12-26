package com.cinevault.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * UDP Multicast notifier and listener for CineVault package-ready alerts.
 *
 * <p>Uses {@link MulticastSocket} on {@code 230.0.0.1:4446} by default and transmits ONLY
 * lightweight readiness metadata (safe filename, byte size, CRC32 hex, UTC timestamp).
 * File data and XOR keys are NEVER sent over UDP.</p>
 */
public final class VaultNotifier {

    public static final String MESSAGE_PREFIX = "VAULT_READY|";
    public static final int MAX_DATAGRAM_BYTES = 1024;
    private static final int DEFAULT_TTL = 1;

    private VaultNotifier() {
    }

    /**
     * Parsed UDP readiness notification.
     */
    public record VaultReadyMessage(
            String fileName,
            long fileSize,
            long crc32,
            String timestamp,
            String rawMessage,
            SocketAddress senderAddress
    ) {
        public String crc32Hex() {
            return VaultProtocol.formatCrc32(crc32);
        }

        public static VaultReadyMessage create(String safeFileName, long fileSize, long crc32) {
            VaultProtocol.validateSafeVaultFileName(safeFileName);
            if (fileSize < 0) {
                throw new IllegalArgumentException("fileSize phai >= 0: " + fileSize);
            }
            if (!VaultProtocol.isUnsigned32Bit(crc32)) {
                throw new IllegalArgumentException("crc32 khong hop le: " + crc32);
            }
            String time = Instant.now().toString();
            String raw = MESSAGE_PREFIX
                    + "file=" + safeFileName
                    + "|bytes=" + fileSize
                    + "|crc32=" + VaultProtocol.formatCrc32(crc32)
                    + "|time=" + time;
            return new VaultReadyMessage(safeFileName, fileSize, crc32, time, raw, null);
        }

        public static VaultReadyMessage parse(String raw, SocketAddress senderAddress) {
            if (raw == null || !raw.startsWith(MESSAGE_PREFIX)) {
                throw new IllegalArgumentException("Khong phai thong bao VAULT_READY: " + raw);
            }
            String body = raw.substring(MESSAGE_PREFIX.length());
            Map<String, String> fields = new LinkedHashMap<>();
            for (String token : body.split("\\|")) {
                int eq = token.indexOf('=');
                if (eq > 0 && eq < token.length() - 1) {
                    fields.put(token.substring(0, eq), token.substring(eq + 1));
                }
            }
            String fileName = VaultProtocol.validateSafeVaultFileName(fields.get("file"));
            String bytesStr = fields.get("bytes");
            String crcHex = fields.get("crc32");
            String time = fields.getOrDefault("time", "");
            if (bytesStr == null || crcHex == null) {
                throw new IllegalArgumentException("Thong bao VAULT_READY thieu truong bat buoc: " + raw);
            }
            long fileSize = Long.parseLong(bytesStr);
            if (fileSize < 0) {
                throw new IllegalArgumentException("So byte trong thong bao am: " + fileSize);
            }
            long crc32 = Long.parseLong(crcHex, 16);
            if (!VaultProtocol.isUnsigned32Bit(crc32)) {
                throw new IllegalArgumentException("CRC32 trong thong bao khong hop le: " + crcHex);
            }
            return new VaultReadyMessage(fileName, fileSize, crc32, time, raw, senderAddress);
        }
    }

    /**
     * Bound multicast listener session that has already joined the multicast group.
     * Separating join from {@link #awaitNotification(int)} avoids race conditions in tests and demos.
     */
    public static final class ListenerSession implements AutoCloseable {
        private final MulticastSocket socket;
        private final InetSocketAddress groupSocketAddress;
        private final NetworkInterface networkInterface;
        private boolean closed;

        private ListenerSession(
                MulticastSocket socket,
                InetSocketAddress groupSocketAddress,
                NetworkInterface networkInterface
        ) {
            this.socket = socket;
            this.groupSocketAddress = groupSocketAddress;
            this.networkInterface = networkInterface;
        }

        public int getLocalPort() {
            return socket.getLocalPort();
        }

        public NetworkInterface getNetworkInterface() {
            return networkInterface;
        }

        public String describeInterface() {
            return networkInterface != null ? networkInterface.getName() : "default";
        }

        /**
         * Waits for one valid {@code VAULT_READY} datagram within {@code timeoutMs}.
         */
        public VaultReadyMessage awaitNotification(int timeoutMs) throws IOException {
            VaultProtocol.validateTimeout(timeoutMs, "timeoutMs");
            long deadlineNanos = System.nanoTime() + (long) timeoutMs * 1_000_000L;
            byte[] buffer = new byte[MAX_DATAGRAM_BYTES];

            while (true) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new SocketTimeoutException(
                            "Het thoi gian cho thong bao UDP multicast (" + timeoutMs + " ms)"
                    );
                }
                int sliceMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (remainingNanos + 999_999L) / 1_000_000L));
                socket.setSoTimeout(sliceMs);

                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);

                String raw = new String(
                        packet.getData(),
                        packet.getOffset(),
                        packet.getLength(),
                        StandardCharsets.UTF_8
                ).trim();
                if (!raw.startsWith(MESSAGE_PREFIX)) {
                    // Ignore unrelated UDP packets on the same group/port until timeout expires
                    continue;
                }
                try {
                    return VaultReadyMessage.parse(raw, packet.getSocketAddress());
                } catch (IllegalArgumentException ignored) {
                    // Ignore malformed packet and continue waiting within the remaining timeout
                }
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (networkInterface != null) {
                    socket.leaveGroup(groupSocketAddress, networkInterface);
                } else {
                    socket.leaveGroup(groupSocketAddress, null);
                }
            } catch (IOException ignored) {
                // Best-effort leaveGroup before closing socket
            } finally {
                socket.close();
            }
        }
    }

    /**
     * Broadcasts exactly one readiness notification datagram via {@link MulticastSocket}.
     */
    public static VaultReadyMessage publishReady(
            String groupAddress,
            int udpPort,
            String interfaceSpec,
            String safeFileName,
            long fileSize,
            long crc32
    ) throws IOException {
        VaultProtocol.validatePort(udpPort, false);
        InetAddress group = resolveMulticastGroup(groupAddress);
        NetworkInterface nif = resolveMulticastInterface(interfaceSpec);
        VaultReadyMessage message = VaultReadyMessage.create(safeFileName, fileSize, crc32);

        byte[] payload = message.rawMessage().getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_DATAGRAM_BYTES) {
            throw new IOException("Thong bao UDP vuot qua gioi han " + MAX_DATAGRAM_BYTES + " byte");
        }

        try (MulticastSocket socket = new MulticastSocket()) {
            if (nif != null) {
                socket.setNetworkInterface(nif);
            }
            socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
            socket.setTimeToLive(DEFAULT_TTL);

            DatagramPacket packet = new DatagramPacket(payload, payload.length, group, udpPort);
            socket.send(packet);
        }
        return message;
    }

    /**
     * Opens a multicast listener, binds {@code udpPort} (use {@code 0} for an ephemeral port in tests),
     * and joins {@code groupAddress} on the selected interface.
     */
    public static ListenerSession openListener(
            String groupAddress,
            int udpPort,
            String interfaceSpec
    ) throws IOException {
        VaultProtocol.validatePort(udpPort, true);
        InetAddress group = resolveMulticastGroup(groupAddress);
        NetworkInterface nif = resolveMulticastInterface(interfaceSpec);

        MulticastSocket socket = new MulticastSocket(null);
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(udpPort));
            int boundPort = socket.getLocalPort();
            InetSocketAddress groupSocketAddress = new InetSocketAddress(group, boundPort);
            socket.joinGroup(groupSocketAddress, nif);
            return new ListenerSession(socket, groupSocketAddress, nif);
        } catch (IOException | RuntimeException ex) {
            socket.close();
            throw ex;
        }
    }

    /**
     * Convenience one-shot listener: joins {@code groupAddress:udpPort}, waits up to
     * {@code timeoutMs} for one {@code VAULT_READY} message, then leaves and closes cleanly.
     */
    public static VaultReadyMessage listenOnce(
            String groupAddress,
            int udpPort,
            String interfaceSpec,
            int timeoutMs
    ) throws IOException {
        VaultProtocol.validatePort(udpPort, false);
        VaultProtocol.validateTimeout(timeoutMs, "timeoutMs");
        try (ListenerSession session = openListener(groupAddress, udpPort, interfaceSpec)) {
            return session.awaitNotification(timeoutMs);
        }
    }

    public static InetAddress resolveMulticastGroup(String groupAddress) throws IOException {
        Objects.requireNonNull(groupAddress, "groupAddress must not be null");
        String trimmed = groupAddress.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Dia chi nhom multicast khong duoc rong");
        }
        InetAddress addr = InetAddress.getByName(trimmed);
        if (!addr.isMulticastAddress()) {
            throw new IllegalArgumentException("Dia chi khong phai nhom multicast hop le: " + trimmed);
        }
        return addr;
    }

    /**
     * Resolves a multicast-capable {@link NetworkInterface}.
     *
     * <p>When {@code interfaceSpec} is null or blank, prefers an UP IPv4 loopback interface
     * supporting multicast (ideal for deterministic local tests on Windows/Linux), falling back
     * to the first UP IPv4 multicast interface if loopback does not support multicast.</p>
     *
     * <p>When {@code interfaceSpec} is specified, accepts an interface name (e.g. {@code loopback_0},
     * {@code wireless_32768}, {@code lo}), an IP address (e.g. {@code 127.0.0.1}, {@code 192.168.1.10}),
     * the keyword {@code loopback}, or a matching display name.</p>
     */
    public static NetworkInterface resolveMulticastInterface(String interfaceSpec) throws IOException {
        if (interfaceSpec != null && !interfaceSpec.isBlank()) {
            String spec = interfaceSpec.trim();
            if ("loopback".equalsIgnoreCase(spec)) {
                NetworkInterface loopback = findPreferredLoopbackInterface();
                if (loopback != null) {
                    return loopback;
                }
                throw new IOException("Khong tim thay giao dien loopback ho tro multicast");
            }
            NetworkInterface byName = NetworkInterface.getByName(spec);
            if (byName != null) {
                return validateMulticastInterface(byName, spec);
            }
            try {
                InetAddress ip = InetAddress.getByName(spec);
                NetworkInterface byAddr = NetworkInterface.getByInetAddress(ip);
                if (byAddr != null) {
                    return validateMulticastInterface(byAddr, spec);
                }
            } catch (IOException ignored) {
                // Fall through to display-name matching
            }
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface candidate = all.nextElement();
                if (spec.equalsIgnoreCase(candidate.getDisplayName())) {
                    return validateMulticastInterface(candidate, spec);
                }
            }
            throw new IOException("Khong tim thay giao dien mang multicast: " + spec);
        }

        NetworkInterface loopback = findPreferredLoopbackInterface();
        if (loopback != null) {
            return loopback;
        }
        return findFirstUpIpv4MulticastInterface();
    }

    private static NetworkInterface validateMulticastInterface(NetworkInterface nif, String spec)
            throws IOException {
        if (!nif.isUp()) {
            throw new IOException("Giao dien mang dang tat: " + spec + " (" + nif.getName() + ")");
        }
        if (!nif.supportsMulticast()) {
            throw new IOException("Giao dien mang khong ho tro multicast: " + spec + " (" + nif.getName() + ")");
        }
        return nif;
    }

    private static NetworkInterface findPreferredLoopbackInterface() throws IOException {
        Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        while (all != null && all.hasMoreElements()) {
            NetworkInterface nif = all.nextElement();
            if (nif.isUp() && nif.isLoopback() && nif.supportsMulticast() && hasIpv4Address(nif)) {
                return nif;
            }
        }
        return null;
    }

    private static NetworkInterface findFirstUpIpv4MulticastInterface() throws IOException {
        Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        while (all != null && all.hasMoreElements()) {
            NetworkInterface nif = all.nextElement();
            if (nif.isUp() && !nif.isLoopback() && nif.supportsMulticast() && hasIpv4Address(nif)) {
                return nif;
            }
        }
        return null;
    }

    private static boolean hasIpv4Address(NetworkInterface nif) {
        for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
            if (ia.getAddress() instanceof Inet4Address) {
                return true;
            }
        }
        return false;
    }
}
