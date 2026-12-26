package com.cinevault.net;

import com.cinevault.core.VideoCipherService;
import com.cinevault.net.VaultNotifier.ListenerSession;
import com.cinevault.net.VaultNotifier.VaultReadyMessage;
import com.cinevault.net.VaultProtocol.Ack;
import com.cinevault.net.VaultTransfer.ReceiveConfig;
import com.cinevault.net.VaultTransfer.ReceiveResult;
import com.cinevault.net.VaultTransfer.SendResult;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-socket unit and integration tests for {@link VaultTransfer}, {@link VaultProtocol},
 * and {@link VaultNotifier} using dynamic loopback ports and isolated temporary folders.
 */
class VaultTransferTest {

    @Test
    @DisplayName("TCP transfer delivers .vault byte-for-byte across directories and broadcasts one UDP ready alert")
    void tcpTransferAndUdpNotificationExactByteMatch(@TempDir Path tempDir) throws Exception {
        Path senderDir = tempDir.resolve("sender");
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(senderDir);

        Path sourceVault = senderDir.resolve("clip_hevc.vault");
        byte[] payload = createPayload(128_437);
        Files.write(sourceVault, payload);
        long expectedCrc = crc32Of(payload);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (ListenerSession udpListener = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null);
             ServerSocket tcpServer = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {

            int tcpPort = tcpServer.getLocalPort();
            int udpPort = udpListener.getLocalPort();

            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST,
                    tcpPort,
                    receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE,
                    5_000,
                    5_000,
                    true,
                    VaultProtocol.DEFAULT_UDP_GROUP,
                    udpPort,
                    null
            );

            Future<VaultReadyMessage> udpFuture = pool.submit(() -> udpListener.awaitNotification(5_000));
            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(tcpServer, config));

            SendResult sendResult = VaultTransfer.sendFile(VaultProtocol.DEFAULT_TCP_HOST, tcpPort, sourceVault);
            ReceiveResult recvResult = serverFuture.get(10, TimeUnit.SECONDS);
            VaultReadyMessage udpMsg = udpFuture.get(10, TimeUnit.SECONDS);

            assertEquals("clip_hevc.vault", sendResult.fileName());
            assertEquals(payload.length, sendResult.bytesSent());
            assertEquals(expectedCrc, sendResult.crc32());
            assertEquals("OK", sendResult.ackMessage());

            assertEquals("clip_hevc.vault", recvResult.fileName());
            assertEquals(payload.length, recvResult.bytesReceived());
            assertEquals(expectedCrc, recvResult.crc32());
            assertEquals(receiverDir.resolve("clip_hevc.vault").toAbsolutePath().normalize(), recvResult.savedFile());
            assertEquals(-1L, Files.mismatch(sourceVault, recvResult.savedFile()));
            assertNoTempFiles(receiverDir);

            assertTrue(recvResult.udpNotified(), "UDP notification should succeed: " + recvResult.udpError());
            assertNull(recvResult.udpError());
            assertEquals("clip_hevc.vault", udpMsg.fileName());
            assertEquals(payload.length, udpMsg.fileSize());
            assertEquals(expectedCrc, udpMsg.crc32());
            assertFalse(udpMsg.rawMessage().contains(VideoCipherService.DEFAULT_SECRET_KEY),
                    "UDP notification must never include XOR key");
            assertTrue(udpMsg.rawMessage().length() < 256,
                    "UDP notification must only carry compact metadata, not file bytes");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Integration with VideoCipherService: pack MP4 -> TCP transfer .vault -> decode MP4 byte-for-byte")
    void endToEndWithVideoCipherServicePackTcpDecode(@TempDir Path tempDir) throws Exception {
        Path senderDir = tempDir.resolve("sender_node");
        Path receiverDir = tempDir.resolve("receiver_node");
        Files.createDirectories(senderDir);
        Files.createDirectories(receiverDir);

        Path sourceMp4 = senderDir.resolve("demo_hevc.mp4");
        byte[] mp4Bytes = createPayload(35_219);
        byte[] ftyp = {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'h', 'v', 'c', '1'};
        System.arraycopy(ftyp, 0, mp4Bytes, 0, ftyp.length);
        Files.write(sourceMp4, mp4Bytes);

        VideoCipherService senderCipher = new VideoCipherService(senderDir);
        Path packedVault = senderCipher.packVideoToVault(sourceMp4).getOutputPath();
        assertEquals(0L, Files.mismatch(sourceMp4, packedVault));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket tcpServer = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int tcpPort = tcpServer.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, tcpPort, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 5_000,
                    false, VaultProtocol.DEFAULT_UDP_GROUP, VaultProtocol.DEFAULT_UDP_PORT, null
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(tcpServer, config));
            VaultTransfer.sendFile(VaultProtocol.DEFAULT_TCP_HOST, tcpPort, packedVault);
            ReceiveResult received = serverFuture.get(10, TimeUnit.SECONDS);

            assertEquals(-1L, Files.mismatch(packedVault, received.savedFile()));

            VideoCipherService receiverCipher = new VideoCipherService(receiverDir);
            Path decodedMp4 = receiverCipher.decodeVaultToVideo(received.savedFile()).getOutputPath();
            assertEquals(-1L, Files.mismatch(sourceMp4, decodedMp4));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Empty 0-byte .vault file transfers cleanly with verified CRC32")
    void emptyVaultFileTransfersCleanly(@TempDir Path tempDir) throws Exception {
        Path source = tempDir.resolve("empty.vault");
        Path receiverDir = tempDir.resolve("recv");
        Files.write(source, new byte[0]);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int port = server.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, port, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 5_000,
                    false, VaultProtocol.DEFAULT_UDP_GROUP, VaultProtocol.DEFAULT_UDP_PORT, null
            );
            Future<ReceiveResult> recvFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));
            SendResult send = VaultTransfer.sendFile(VaultProtocol.DEFAULT_TCP_HOST, port, source);
            ReceiveResult recv = recvFuture.get(10, TimeUnit.SECONDS);

            assertEquals(0L, send.bytesSent());
            assertEquals(0L, send.crc32());
            assertEquals(0L, recv.bytesReceived());
            assertEquals(-1L, Files.mismatch(source, recv.savedFile()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Wrong CRC32 is rejected with ERROR ACK, preserves existing file, cleans temp, and sends no UDP alert")
    void rejectsCorruptedCrcAndPreservesExistingDestination(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(receiverDir);
        Path existingFile = receiverDir.resolve("movie.vault");
        byte[] oldContent = "EXISTING-GOOD-VAULT-DO-NOT-CORRUPT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingFile, oldContent);

        byte[] incoming = createPayload(4_096);
        long badCrc = crc32Of(incoming) ^ 0x0000_00FFL;

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ListenerSession udpListener = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null);
             ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {

            int tcpPort = server.getLocalPort();
            int udpPort = udpListener.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, tcpPort, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 5_000,
                    true, VaultProtocol.DEFAULT_UDP_GROUP, udpPort, null
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            Ack ack;
            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, tcpPort)) {
                client.setSoTimeout(5_000);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));

                writeRequestHeader(out, "movie.vault", incoming.length);
                out.write(incoming);
                out.writeLong(badCrc);
                out.flush();
                client.shutdownOutput();

                ack = VaultProtocol.readAck(in);
            }

            assertFalse(ack.isOk(), "Server must NOT send OK ACK on CRC mismatch");
            assertEquals(VaultProtocol.ACK_ERROR, ack.status());
            assertTrue(ack.message().contains("CRC32"));

            ExecutionException ex = assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof IOException);
            assertTrue(ex.getCause().getMessage().contains("CRC32"));

            assertEquals(new String(oldContent, StandardCharsets.UTF_8), Files.readString(existingFile));
            assertNoTempFiles(receiverDir);

            // Confirm no UDP alert was broadcast for the failed package
            assertThrows(SocketTimeoutException.class, () -> udpListener.awaitNotification(300));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Premature TCP disconnect rejects transfer, preserves existing file, cleans temp, and sends no UDP alert")
    void rejectsEarlyDisconnectAndPreservesExistingDestination(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(receiverDir);
        Path existingFile = receiverDir.resolve("cut.vault");
        byte[] oldContent = "ORIGINAL-CUT-VAULT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingFile, oldContent);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ListenerSession udpListener = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null);
             ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {

            int tcpPort = server.getLocalPort();
            int udpPort = udpListener.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, tcpPort, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 5_000,
                    true, VaultProtocol.DEFAULT_UDP_GROUP, udpPort, null
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, tcpPort)) {
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                writeRequestHeader(out, "cut.vault", 4_096);
                out.write(createPayload(512)); // Truncated stream!
                out.flush();
            } // Closes immediately -> EOF

            ExecutionException ex = assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof IOException);
            assertEquals(new String(oldContent, StandardCharsets.UTF_8), Files.readString(existingFile));
            assertNoTempFiles(receiverDir);
            assertThrows(SocketTimeoutException.class, () -> udpListener.awaitNotification(300));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Disconnect right before CRC32 trailer is rejected and valid retransmission atomically replaces old file")
    void rejectsMissingCrcTrailerThenValidRetransmissionReplacesOldFile(@TempDir Path tempDir) throws Exception {
        Path senderDir = tempDir.resolve("sender");
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(senderDir);
        Files.createDirectories(receiverDir);

        Path existingFile = receiverDir.resolve("retry.vault");
        Files.writeString(existingFile, "OLD-VERSION", StandardCharsets.UTF_8);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 1. Drop right after payload without sending the 8-byte CRC32 trailer
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 10_000);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                    byte[] payload = createPayload(256);
                    writeRequestHeader(out, "retry.vault", payload.length);
                    out.write(payload);
                    out.flush(); // Close without CRC32 trailer
                }

                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
                assertEquals("OLD-VERSION", Files.readString(existingFile, StandardCharsets.UTF_8));
                assertNoTempFiles(receiverDir);
            }

            // 2. Valid retransmission atomically replaces existing file
            Path newSource = senderDir.resolve("retry.vault");
            Files.write(newSource, createPayload(512));
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 10_000);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                VaultTransfer.sendFile(VaultProtocol.DEFAULT_TCP_HOST, port, newSource);
                ReceiveResult result = serverFuture.get(10, TimeUnit.SECONDS);

                assertEquals(-1L, Files.mismatch(newSource, result.savedFile()));
                assertNoTempFiles(receiverDir);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Malformed UTF-8 filename bytes are rejected over TCP")
    void rejectsMalformedUtf8FileName(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int port = server.getLocalPort();
            ReceiveConfig config = noUdpConfig(port, receiverDir, 10_000);
            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            Ack ack;
            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                client.setSoTimeout(5_000);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                byte[] badUtf8Name = {(byte) 0xFF, (byte) 0xFE, '.', 'v', 'a', 'u', 'l', 't'};
                out.write(VaultProtocol.MAGIC_REQUEST);
                out.writeInt(badUtf8Name.length);
                out.write(badUtf8Name);
                out.writeLong(0L);
                out.writeLong(0L);
                out.flush();
                client.shutdownOutput();
                ack = VaultProtocol.readAck(in);
            }
            assertFalse(ack.isOk());
            assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Wrong byte counts (excess payload, trailing bytes, negative size, over limit) are rejected cleanly")
    void rejectsWrongByteCountsAndSizeLimits(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(receiverDir);
        Path existingFile = receiverDir.resolve("sized.vault");
        byte[] oldContent = "KEEP-ME-INTACT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingFile, oldContent);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Case 1: Declared 100 bytes, actually sends 120 payload bytes + CRC -> rejected
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 1024);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                Ack ack;
                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    client.setSoTimeout(5_000);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                    DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                    byte[] realPayload = createPayload(120);
                    writeRequestHeader(out, "sized.vault", 100);
                    out.write(realPayload);
                    out.writeLong(crc32Of(realPayload));
                    out.flush();
                    client.shutdownOutput();
                    ack = VaultProtocol.readAck(in);
                }
                assertFalse(ack.isOk());
                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
                assertEquals("KEEP-ME-INTACT", Files.readString(existingFile));
                assertNoTempFiles(receiverDir);
            }

            // Case 2: Declared 100 bytes + valid CRC + 10 extra trailing bytes -> rejected
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 1024);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                Ack ack;
                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    client.setSoTimeout(5_000);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                    DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                    byte[] exactPayload = createPayload(100);
                    writeRequestHeader(out, "sized.vault", 100);
                    out.write(exactPayload);
                    out.writeLong(crc32Of(exactPayload));
                    out.write(new byte[10]); // Extra unexpected trailing bytes
                    out.flush();
                    client.shutdownOutput();
                    ack = VaultProtocol.readAck(in);
                }
                assertFalse(ack.isOk());
                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
                assertEquals("KEEP-ME-INTACT", Files.readString(existingFile));
                assertNoTempFiles(receiverDir);
            }

            // Case 3: Declared size exceeds maxFileSize (1024) -> rejected immediately
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 1024);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                Ack ack;
                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    client.setSoTimeout(5_000);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                    DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                    writeRequestHeader(out, "sized.vault", 2048);
                    out.flush();
                    ack = VaultProtocol.readAck(in);
                }
                assertFalse(ack.isOk());
                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
                assertEquals("KEEP-ME-INTACT", Files.readString(existingFile));
                assertNoTempFiles(receiverDir);
            }

            // Case 4: Negative declared size -> rejected immediately
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 1024);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                Ack ack;
                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    client.setSoTimeout(5_000);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                    DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                    writeRequestHeader(out, "sized.vault", -10L);
                    out.flush();
                    ack = VaultProtocol.readAck(in);
                }
                assertFalse(ack.isOk());
                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
                assertEquals("KEEP-ME-INTACT", Files.readString(existingFile));
                assertNoTempFiles(receiverDir);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Delayed trailing byte after CRC32 is rejected with ERROR ACK, no UDP alert, and preserves existing file")
    void rejectsDelayedTrailingByteAfterCrcAndPreservesExistingDestination(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(receiverDir);
        Path existingFile = receiverDir.resolve("delayed.vault");
        byte[] oldContent = "EXISTING-GOOD-BEFORE-DELAYED-EXTRA-BYTE".getBytes(StandardCharsets.UTF_8);
        Files.write(existingFile, oldContent);

        byte[] incoming = createPayload(2_048);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ListenerSession udpListener = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null);
             ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {

            int tcpPort = server.getLocalPort();
            int udpPort = udpListener.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, tcpPort, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 3_000,
                    true, VaultProtocol.DEFAULT_UDP_GROUP, udpPort, null
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            Ack ack;
            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, tcpPort)) {
                client.setSoTimeout(5_000);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));

                writeRequestHeader(out, "delayed.vault", incoming.length);
                out.write(incoming);
                out.writeLong(crc32Of(incoming));
                out.flush();

                Thread.sleep(150);
                assertFalse(serverFuture.isDone(), "Server must wait for sender EOF before publishing");
                out.write(0x00); // 1 delayed trailing byte
                out.flush();
                client.shutdownOutput();

                ack = VaultProtocol.readAck(in);
            }

            assertFalse(ack.isOk(), "Server must NOT send OK ACK when delayed trailing byte arrives");
            assertEquals(VaultProtocol.ACK_ERROR, ack.status());
            assertTrue(ack.message().contains("thua"));

            ExecutionException ex = assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof IOException);
            assertEquals(new String(oldContent, StandardCharsets.UTF_8), Files.readString(existingFile));
            assertNoTempFiles(receiverDir);
            assertThrows(SocketTimeoutException.class, () -> udpListener.awaitNotification(300));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Missing write half-close (no EOF) times out with ERROR ACK, no UDP alert, and preserves existing file")
    void rejectsMissingShutdownOutputAndPreservesExistingDestination(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(receiverDir);
        Path existingFile = receiverDir.resolve("no_eof.vault");
        byte[] oldContent = "EXISTING-GOOD-BEFORE-NO-EOF".getBytes(StandardCharsets.UTF_8);
        Files.write(existingFile, oldContent);

        byte[] incoming = createPayload(2_048);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ListenerSession udpListener = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null);
             ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {

            int tcpPort = server.getLocalPort();
            int udpPort = udpListener.getLocalPort();
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST, tcpPort, receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE, 5_000, 350,
                    true, VaultProtocol.DEFAULT_UDP_GROUP, udpPort, null
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            Ack ack;
            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, tcpPort)) {
                client.setSoTimeout(5_000);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));

                writeRequestHeader(out, "no_eof.vault", incoming.length);
                out.write(incoming);
                out.writeLong(crc32Of(incoming));
                out.flush();
                // Intentionally do NOT call client.shutdownOutput()

                ack = VaultProtocol.readAck(in);
            }

            assertFalse(ack.isOk(), "Server must NOT send OK ACK when sender never closes write side");
            assertEquals(VaultProtocol.ACK_ERROR, ack.status());

            ExecutionException ex = assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof SocketTimeoutException);
            assertEquals(new String(oldContent, StandardCharsets.UTF_8), Files.readString(existingFile));
            assertNoTempFiles(receiverDir);
            assertThrows(SocketTimeoutException.class, () -> udpListener.awaitNotification(300));
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest(name = "Rejects unsafe filename: {0}")
    @ValueSource(strings = {
        "../escape.vault",
        "..\\escape.vault",
        "sub/escape.vault",
        "sub\\escape.vault",
        "C:\\escape.vault",
        "/etc/escape.vault",
        ".vault",
        "..vault",
        "bad..name.vault",
        "movie.mp4",
        "movie.vault.exe",
        "CON.vault",
        "evil.vault:stream",
        " leading.vault",
        "trailing.vault "
    })
    @DisplayName("Path traversal and invalid filenames are rejected both locally and over TCP")
    void rejectsPathTraversalAndInvalidFileNames(String unsafeName, @TempDir Path tempDir) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> VaultProtocol.validateSafeVaultFileName(unsafeName));

        Path receiverDir = tempDir.resolve("sandbox").resolve("dest");
        Files.createDirectories(receiverDir);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int port = server.getLocalPort();
            ReceiveConfig config = noUdpConfig(port, receiverDir, 10_000);
            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

            Ack ack;
            try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                client.setSoTimeout(5_000);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                byte[] payload = createPayload(32);
                writeRequestHeader(out, unsafeName, payload.length);
                out.write(payload);
                out.writeLong(crc32Of(payload));
                out.flush();
                client.shutdownOutput();
                ack = VaultProtocol.readAck(in);
            }

            assertFalse(ack.isOk(), "Unsafe filename must receive ERROR ACK: " + unsafeName);
            assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));

            // Nothing should be written in destDir or its parent sandbox dir
            try (var destFiles = Files.list(receiverDir)) {
                assertEquals(0L, destFiles.count());
            }
            assertFalse(Files.exists(tempDir.resolve("sandbox").resolve("escape.vault")));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Rejects non-protocol traffic (e.g. HTTP) and enforces socket read timeout")
    void rejectsBadMagicAndEnforcesTimeout(@TempDir Path tempDir) throws Exception {
        Path receiverDir = tempDir.resolve("receiver");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 1. Bad magic (HTTP request) -> rejected cleanly
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = noUdpConfig(port, receiverDir, 10_000);
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                Ack ack;
                try (Socket client = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    client.setSoTimeout(5_000);
                    client.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    client.getOutputStream().flush();
                    DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                    ack = VaultProtocol.readAck(in);
                }
                assertFalse(ack.isOk());
                assertThrows(ExecutionException.class, () -> serverFuture.get(10, TimeUnit.SECONDS));
            }

            // 2. Silent client triggers IO timeout
            try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
                int port = server.getLocalPort();
                ReceiveConfig config = new ReceiveConfig(
                        VaultProtocol.DEFAULT_TCP_HOST, port, receiverDir,
                        10_000, 3_000, 250,
                        false, VaultProtocol.DEFAULT_UDP_GROUP, VaultProtocol.DEFAULT_UDP_PORT, null
                );
                Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));

                try (Socket silentClient = new Socket(VaultProtocol.DEFAULT_TCP_HOST, port)) {
                    assertTrue(silentClient.isConnected());
                    ExecutionException ex = assertThrows(
                            ExecutionException.class,
                            () -> serverFuture.get(5, TimeUnit.SECONDS)
                    );
                    assertTrue(ex.getCause() instanceof SocketTimeoutException);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("UDP multicast failure is reported separately and never invalidates a completed TCP transfer")
    void udpFailureDoesNotInvalidateCompletedTcpTransfer(@TempDir Path tempDir) throws Exception {
        Path source = tempDir.resolve("sender").resolve("resilient.vault");
        Path receiverDir = tempDir.resolve("receiver");
        Files.createDirectories(source.getParent());
        Files.write(source, createPayload(8_765));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket server = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int port = server.getLocalPort();
            // Intentionally specify a non-existent multicast interface so UDP publishing fails
            ReceiveConfig config = new ReceiveConfig(
                    VaultProtocol.DEFAULT_TCP_HOST,
                    port,
                    receiverDir,
                    VaultProtocol.DEFAULT_MAX_FILE_SIZE,
                    5_000,
                    5_000,
                    true,
                    VaultProtocol.DEFAULT_UDP_GROUP,
                    VaultProtocol.DEFAULT_UDP_PORT,
                    "nonexistent_iface_for_test_xyz"
            );

            Future<ReceiveResult> serverFuture = pool.submit(() -> VaultTransfer.receiveOnce(server, config));
            SendResult sent = VaultTransfer.sendFile(VaultProtocol.DEFAULT_TCP_HOST, port, source);
            ReceiveResult received = serverFuture.get(10, TimeUnit.SECONDS);

            assertEquals("OK", sent.ackMessage());
            assertEquals(-1L, Files.mismatch(source, received.savedFile()));
            assertFalse(received.udpNotified());
            assertNull(received.udpMessage());
            assertNotNull(received.udpError());
            assertFalse(received.udpError().isBlank());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("UDP listener ignores unrelated datagrams and stops cleanly on finite timeout")
    void udpListenerIgnoresUnrelatedPacketsAndTimesOut() throws Exception {
        try (ListenerSession session = VaultNotifier.openListener(VaultProtocol.DEFAULT_UDP_GROUP, 0, null)) {
            int port = session.getLocalPort();
            NetworkInterface nif = session.getNetworkInterface();

            // Send an unrelated datagram to the same multicast group & port
            try (MulticastSocket noiseSender = new MulticastSocket()) {
                if (nif != null) {
                    noiseSender.setNetworkInterface(nif);
                }
                noiseSender.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
                byte[] junk = "OTHER_PROTOCOL_PACKET".getBytes(StandardCharsets.UTF_8);
                noiseSender.send(new DatagramPacket(
                        junk, junk.length, InetAddress.getByName(VaultProtocol.DEFAULT_UDP_GROUP), port
                ));
            }

            long startMs = System.currentTimeMillis();
            assertThrows(SocketTimeoutException.class, () -> session.awaitNotification(350));
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(elapsedMs >= 250 && elapsedMs < 3_000,
                    "Timeout should be finite and bounded, got " + elapsedMs + " ms");
        }
    }

    @Test
    @DisplayName("CLI supports receive, send, listen end-to-end and rejects invalid commands or non-.vault inputs")
    void cliEndToEndAndValidation(@TempDir Path tempDir) throws Exception {
        Path senderDir = tempDir.resolve("cli_send");
        Path receiverDir = tempDir.resolve("cli_recv");
        Files.createDirectories(senderDir);
        Path vaultFile = senderDir.resolve("cli_demo.vault");
        Files.write(vaultFile, createPayload(2_500));

        // 1. Validation errors return exit code != 0
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int badCmd = VaultTransfer.runCli(
                new String[]{"unknown-cmd"},
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, badCmd);

        Path badExtFile = senderDir.resolve("not_a_vault.mp4");
        Files.write(badExtFile, createPayload(100));
        errBuf.reset();
        int badSend = VaultTransfer.runCli(
                new String[]{"send", "127.0.0.1", "10001", badExtFile.toString()},
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, badSend);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains(".vault"));

        // 2. Real CLI end-to-end: receive (dynamic port via pre-checked free port) + send + listen
        int freeTcpPort = findFreeTcpPort();
        int freeUdpPort = findFreeUdpPort();

        ByteArrayOutputStream listenOut = new ByteArrayOutputStream();
        ByteArrayOutputStream listenErr = new ByteArrayOutputStream();
        ByteArrayOutputStream recvOut = new ByteArrayOutputStream();
        ByteArrayOutputStream recvErr = new ByteArrayOutputStream();
        ByteArrayOutputStream sendOut = new ByteArrayOutputStream();
        ByteArrayOutputStream sendErr = new ByteArrayOutputStream();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> listenFuture = pool.submit(() -> VaultTransfer.runCli(
                    new String[]{"listen", String.valueOf(freeUdpPort), "--timeout-ms", "8000"},
                    new PrintStream(listenOut, true, StandardCharsets.UTF_8),
                    new PrintStream(listenErr, true, StandardCharsets.UTF_8)
            ));
            Future<Integer> recvFuture = pool.submit(() -> VaultTransfer.runCli(
                    new String[]{
                        "receive", String.valueOf(freeTcpPort), receiverDir.toString(),
                        "--udp-port", String.valueOf(freeUdpPort),
                        "--accept-timeout-ms", "8000", "--io-timeout-ms", "5000"
                    },
                    new PrintStream(recvOut, true, StandardCharsets.UTF_8),
                    new PrintStream(recvErr, true, StandardCharsets.UTF_8)
            ));

            // Wait briefly until both CLI threads print their ready banner
            waitUntilContains(listenOut, "[UDP] Dang nghe", 3_000);
            waitUntilContains(recvOut, "[TCP] Dang cho", 3_000);

            int sendExit = VaultTransfer.runCli(
                    new String[]{"send", "127.0.0.1", String.valueOf(freeTcpPort), vaultFile.toString()},
                    new PrintStream(sendOut, true, StandardCharsets.UTF_8),
                    new PrintStream(sendErr, true, StandardCharsets.UTF_8)
            );
            int recvExit = recvFuture.get(10, TimeUnit.SECONDS);
            int listenExit = listenFuture.get(10, TimeUnit.SECONDS);

            assertEquals(0, sendExit, sendErr.toString(StandardCharsets.UTF_8));
            assertEquals(0, recvExit, recvErr.toString(StandardCharsets.UTF_8));
            assertEquals(0, listenExit, listenErr.toString(StandardCharsets.UTF_8));

            assertEquals(-1L, Files.mismatch(vaultFile, receiverDir.resolve("cli_demo.vault")));
            assertTrue(sendOut.toString(StandardCharsets.UTF_8).contains("[TCP] Gui thanh cong"));
            assertTrue(recvOut.toString(StandardCharsets.UTF_8).contains("[TCP] Nhan thanh cong"));
            assertTrue(recvOut.toString(StandardCharsets.UTF_8).contains("[UDP] Da phat thong bao"));
            assertTrue(listenOut.toString(StandardCharsets.UTF_8).contains("VAULT_READY|file=cli_demo.vault|bytes=2500"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("T-02: Sender enforces ioTimeoutMs on stalled TCP write/flush without closing receiver")
    void t02_senderTimesOutWhenReceiverStopsReadingWithoutClosingSocket(@TempDir Path tempDir)
            throws Exception {
        // 8 MiB payload guarantees kernel TCP send + receive buffers fill up when receiver stops reading
        Path bigVault = tempDir.resolve("stalled_8mb.vault");
        byte[] payload = new byte[8 * 1024 * 1024];
        for (int i = 0; i < payload.length; i += 4096) {
            payload[i] = (byte) (i & 0xFF);
        }
        Files.write(bigVault, payload);

        CountDownLatch receiverReadFourBytes = new CountDownLatch(1);
        CountDownLatch releaseReceiver = new CountDownLatch(1);

        try (ServerSocket stalledServer = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            int port = stalledServer.getLocalPort();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            Future<?> serverTask = pool.submit(() -> {
                try (Socket client = stalledServer.accept()) {
                    // Read only first 4 magic bytes, then keep socket open and stop reading
                    byte[] magic = new byte[4];
                    int read = 0;
                    while (read < 4) {
                        int n = client.getInputStream().read(magic, read, 4 - read);
                        if (n == -1) {
                            break;
                        }
                        read += n;
                    }
                    receiverReadFourBytes.countDown();
                    releaseReceiver.await(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // Expected on test teardown
                }
            });

            try {
                long startNanos = System.nanoTime();
                java.net.SocketTimeoutException ex = assertThrows(
                        java.net.SocketTimeoutException.class,
                        () -> VaultTransfer.sendFile(
                                VaultProtocol.DEFAULT_TCP_HOST,
                                port,
                                bigVault,
                                5_000,
                                250,
                                16L * 1024L * 1024L
                        )
                );
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue(receiverReadFourBytes.await(2, TimeUnit.SECONDS),
                        "Receiver must have accepted and read the first 4 bytes");
                assertTrue(elapsedMs < 3_000L,
                        "Sender must time out promptly without hanging in write; elapsed=" + elapsedMs + " ms");
                assertTrue(ex.getMessage().contains("250"),
                        "Timeout message should report configured ioTimeoutMs: " + ex.getMessage());
                // Receiver was NEVER closed to unblock sender — release it only AFTER sender already exited!
                assertFalse(serverTask.isDone(), "Receiver socket must still be open when sender timed out");
            } finally {
                releaseReceiver.countDown();
                serverTask.get(5, TimeUnit.SECONDS);
                pool.shutdownNow();
            }
        }
    }

    private static ReceiveConfig noUdpConfig(int port, Path destDir, long maxFileSize) {
        return new ReceiveConfig(
                VaultProtocol.DEFAULT_TCP_HOST,
                port,
                destDir,
                maxFileSize,
                5_000,
                5_000,
                false,
                VaultProtocol.DEFAULT_UDP_GROUP,
                VaultProtocol.DEFAULT_UDP_PORT,
                null
        );
    }

    private static void writeRequestHeader(DataOutputStream out, String fileName, long fileSize) throws IOException {
        byte[] nameBytes = fileName.getBytes(StandardCharsets.UTF_8);
        out.write(VaultProtocol.MAGIC_REQUEST);
        out.writeInt(nameBytes.length);
        out.write(nameBytes);
        out.writeLong(fileSize);
    }

    private static byte[] createPayload(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        return data;
    }

    private static long crc32Of(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static void assertNoTempFiles(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "No .tmp staging files should remain in " + dir);
        }
    }

    private static int findFreeTcpPort() throws IOException {
        try (ServerSocket s = VaultTransfer.openServer(VaultProtocol.DEFAULT_TCP_HOST, 0)) {
            return s.getLocalPort();
        }
    }

    private static int findFreeUdpPort() throws IOException {
        try (MulticastSocket s = new MulticastSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void waitUntilContains(ByteArrayOutputStream buf, String expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (buf.toString(StandardCharsets.UTF_8).contains(expected)) {
                return;
            }
            Thread.sleep(25);
        }
    }
}
