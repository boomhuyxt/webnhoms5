package com.cinevault.cau6;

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

class RmiCopyrightTest {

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
}
