package com.cinevault.net;

import java.nio.charset.StandardCharsets;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RmiAndM56ControlTest {

    @Test
    void rmiSayHelloAndParallelVerifyVideoHashWorkOverStub() throws Exception {
        RmiCopyrightServer.clearLogs();
        RmiCopyrightServer impl = new RmiCopyrightServer("Test-Worker-Node");
        Registry registry = LocateRegistry.createRegistry(0);
        try {
            registry.rebind(CopyrightRemoteService.SERVICE_NAME, impl);
            CopyrightRemoteService stub = (CopyrightRemoteService) registry.lookup(CopyrightRemoteService.SERVICE_NAME);

            String hello = stub.sayHello();
            assertTrue(hello.contains("Server đã được gọi từ xa"), "sayHello must contain exact PDF verification text");
            assertTrue(RmiCopyrightServer.getServerLogs().stream()
                    .anyMatch(line -> line.contains("Server đã được gọi từ xa")));

            List<byte[]> chunks = List.of(
                    "chunk-01-cinevault-payload".getBytes(StandardCharsets.UTF_8),
                    "chunk-02-cinevault-payload".getBytes(StandardCharsets.UTF_8),
                    "chunk-03-cinevault-payload".getBytes(StandardCharsets.UTF_8),
                    "chunk-04-cinevault-payload".getBytes(StandardCharsets.UTF_8)
            );
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<String>> futures = new ArrayList<>();
                for (byte[] chunk : chunks) {
                    futures.add(pool.submit(() -> stub.verifyVideoHash(chunk)));
                }
                for (int i = 0; i < chunks.size(); i++) {
                    String expectedHash = RmiCopyrightServer.computeSha256Hex(chunks.get(i));
                    String remoteResp = futures.get(i).get();
                    assertTrue(remoteResp.startsWith("HASH_OK"), "Expected HASH_OK prefix: " + remoteResp);
                    assertTrue(remoteResp.contains("sha256=" + expectedHash), "SHA-256 mismatch: " + remoteResp);
                    assertTrue(remoteResp.contains("bytes=" + chunks.get(i).length));
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(5L, RmiCopyrightServer.getCallCount());
        } finally {
            try {
                registry.unbind(CopyrightRemoteService.SERVICE_NAME);
            } catch (Exception ignored) {
            }
            UnicastRemoteObject.unexportObject(impl, true);
            UnicastRemoteObject.unexportObject(registry, true);
        }
    }

    @Test
    void m56TcpControlServerRespondsToHelpPingAndRmiVerifyCommand() throws Exception {
        M56TcpControlServer server = new M56TcpControlServer("127.0.0.1", 0, false);
        server.start();
        try {
            M56TcpControlClient client = new M56TcpControlClient("127.0.0.1", server.getPort());
            String ping = client.sendCommand("PING");
            assertTrue(ping.startsWith("OK|PONG|"), "Unexpected PING response: " + ping);

            String help = client.sendCommand("HELP");
            assertTrue(help.contains("MC_SEND"), "HELP must document MC_SEND");
            assertTrue(help.contains("RMI_HELLO"), "HELP must document RMI_HELLO");
            assertTrue(help.contains("RMI_VERIFY"), "HELP must document RMI_VERIFY");
        } finally {
            server.stop();
        }
    }
}
