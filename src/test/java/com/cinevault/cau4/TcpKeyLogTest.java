package com.cinevault.cau4;

import com.cinevault.cau4.TcpKeyLogClient.FileChecksums;
import com.cinevault.cau4.TcpKeyLogClient.TcpSendResult;
import com.cinevault.cau4.TcpKeyLogServer.LogSnapshot;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpKeyLogTest {

    @TempDir
    Path tempDir;

    private Path logFile;
    private TcpKeyLogServer server;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        logFile = tempDir.resolve("server_log.txt");
        server = new TcpKeyLogServer("127.0.0.1", 0, logFile);
        server.start();
        port = server.getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void keyboardInputIsStoredVerbatimWithoutInterpretingMovieCommands() throws IOException {
        String input = "MOVIE|LIST ·  Ca tối   |  Đã nhận đủ phim";
        String reply = new TcpKeyLogClient("127.0.0.1", port).sendText(input);
        assertTrue(reply.startsWith("ACK|status=SAVED|"));
        assertTrue(Files.readString(logFile).stripTrailing().endsWith("payload=" + input));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new TcpKeyLogClient("127.0.0.1", port).sendText("dòng 1\ndòng 2"));
    }

    @Test
    void sendKeyLogFromVaultFileVerifiesChecksumAndWritesLog() throws IOException {
        Path vaultFile = tempDir.resolve("Teaser_4K.vault");
        byte[] sampleBytes = "CineVault XOR encrypted binary payload 0123456789".getBytes(StandardCharsets.UTF_8);
        Files.write(vaultFile, sampleBytes);

        FileChecksums expected = TcpKeyLogClient.computeFileChecksums(vaultFile);
        TcpKeyLogClient client = new TcpKeyLogClient("127.0.0.1", port);

        TcpSendResult result = client.sendKeyLogFromFile(vaultFile, "SECRET-KEY-99", "PACKED_OK", false);

        assertTrue(result.acknowledged());
        assertTrue(result.checksumValid());
        assertTrue(result.serverResponse().startsWith("ACK|"));
        assertEquals(expected.sizeBytes(), result.fileSizeBytes());
        assertEquals(expected.md5(), result.vaultMd5());
        assertEquals(expected.crc32(), result.vaultCrc32());
        assertEquals(1L, server.getTotalVerifiedOk());
        assertEquals(0L, server.getTotalChecksumMismatch());

        LogSnapshot snapshot = server.readRecentLogs(50);
        assertEquals(1, snapshot.totalLines());
        String line = snapshot.lines().get(0);
        assertTrue(line.contains("[VERIFIED_OK]"));
        assertTrue(line.contains("Teaser_4K.vault"));
        assertTrue(line.contains("SECRET-KEY-99"));
        assertTrue(line.contains(expected.md5()));
        assertTrue(line.contains(expected.crc32()));
    }

    @Test
    void corruptedTransmissionReturnsNackAndLogsMismatch() {
        TcpKeyLogClient client = new TcpKeyLogClient("127.0.0.1", port);
        TcpSendResult result = client.sendKeyLog("Demo.vault", "KEY-ERR", 2048L, "PACKED_OK", "N/A", "N/A", true);

        assertFalse(result.acknowledged());
        assertFalse(result.checksumValid());
        assertTrue(result.serverResponse().startsWith("NACK|"));
        assertTrue(result.serverResponse().contains("checksum=MISMATCH"));
        assertEquals(0L, server.getTotalVerifiedOk());
        assertEquals(1L, server.getTotalChecksumMismatch());

        LogSnapshot snapshot = server.readRecentLogs(10);
        assertEquals(1, snapshot.totalLines());
        assertTrue(snapshot.lines().get(0).contains("[CHECKSUM_MISMATCH]"));
    }

    @Test
    void rawPlainTextMessageStillAppendedAndAcknowledged() throws IOException {
        String response;
        try (Socket socket = new Socket("127.0.0.1", port);
             PrintWriter out = new PrintWriter(
                     new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            out.println("LegacyMovie.vault|KEY99|512");
            response = in.readLine();
        }

        assertNotNull(response);
        assertTrue(response.startsWith("ACK|status=SAVED|checksum=NONE"));
        LogSnapshot snapshot = server.readRecentLogs(10);
        assertEquals(1, snapshot.totalLines());
        assertTrue(snapshot.lines().get(0).contains("[RAW_MESSAGE]"));
        assertTrue(snapshot.lines().get(0).contains("LegacyMovie.vault"));
    }

    @Test
    void concurrentClientsWriteCompleteNonCorruptedLines() throws Exception {
        int clientCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(clientCount);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<TcpSendResult>> futures = new ArrayList<>();
        TcpKeyLogClient client = new TcpKeyLogClient("127.0.0.1", port);

        for (int i = 1; i <= clientCount; i++) {
            final int id = i;
            futures.add(pool.submit(() -> {
                gate.await();
                return client.sendKeyLog("Film_" + id + ".vault", "KEY-" + id, id * 1024L);
            }));
        }
        gate.countDown();

        for (Future<TcpSendResult> f : futures) {
            TcpSendResult r = f.get(10, TimeUnit.SECONDS);
            assertTrue(r.acknowledged(), "Expected ACK, got: " + r.serverResponse() + " / " + r.errorMessage());
            assertTrue(r.checksumValid());
        }
        pool.shutdown();

        LogSnapshot snapshot = server.readRecentLogs(100);
        assertEquals(clientCount, snapshot.totalLines());
        assertEquals(clientCount, server.getTotalVerifiedOk());
    }

    @Test
    void unreachablePortReturnsFailureResultGracefully() throws IOException {
        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0)) {
            closedPort = tmp.getLocalPort();
        }
        TcpKeyLogClient client = new TcpKeyLogClient("127.0.0.1", closedPort);
        TcpSendResult result = client.sendKeyLog("Offline.vault", "KEY-0", 100L);

        assertFalse(result.acknowledged());
        assertNotNull(result.errorMessage());
    }

    @Test
    void sanitizeFieldStripsControlCharactersAndPipes() {
        String cleaned = TcpKeyLogServer.sanitizeField("Movie|A\r\nFAKE\tENTRY");
        assertFalse(cleaned.contains("|"));
        assertFalse(cleaned.contains("\n"));
        assertFalse(cleaned.contains("\r"));
        assertFalse(cleaned.contains("\t"));
    }
}
