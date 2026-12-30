package com.cinevault.cau6;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Bài 10. Mỗi worker chạy trong một JVM có registry riêng và cùng giao diện Remote. */
public final class RmiWorker {
    private RmiWorker() {}

    public static void main(String[] args) throws Exception {
        RmiCopyrightServer.main(args);
    }

    public record Part(int index, String host, int bytes, String sha256, boolean matched) {}
    public record Result(String fileName, long bytes, String sha256, int workers, int chunkSize,
                         int chunks, boolean allMatched, double elapsedMs, List<Part> parts) {}

    public static Result verify(Path file, int blockSize) throws Exception {
        String master = RmiCopyrightServer.resolveEnvRmiHost();
        String[] hosts = System.getenv().getOrDefault("RMI_WORKERS", master).split(",");
        var workers = new ArrayList<CopyrightRemoteService>();
        for (String host : hosts) {
            workers.add(RmiCopyrightServer.lookupStub(host.strip(), RmiCopyrightServer.resolveEnvRmiPort(), false));
        }
        long size = Files.size(file);
        if (size < 1 || blockSize < 1024 || blockSize > 1048576) {
            throw new IllegalArgumentException("Cỡ khối RMI phải từ 1 KiB đến 1 MiB, tệp phải có dữ liệu.");
        }
        // Giới hạn bộ nhớ và số dòng báo cáo. Mỗi lần chỉ giữ một khối cho từng worker.
        int chunkSize = Math.max(blockSize, (int) Math.ceil(size / 512.0));
        var parts = new ArrayList<Part>();
        var pool = Executors.newFixedThreadPool(workers.size());
        MessageDigest full = MessageDigest.getInstance("SHA-256");
        long start = System.nanoTime();
        try (var in = Files.newInputStream(file)) {
            int number = 0;
            while (true) {
                List<Future<Part>> round = new ArrayList<>();
                for (int i = 0; i < workers.size(); i++) {
                    byte[] chunk = in.readNBytes(chunkSize);
                    if (chunk.length == 0) break;
                    full.update(chunk);
                    var stub = workers.get(i);
                    String host = hosts[i];
                    int index = ++number;
                    round.add(pool.submit(() -> {
                        String expected = RmiCopyrightServer.computeSha256Hex(chunk);
                        String reply = stub.verifyVideoHash(chunk);
                        boolean ok = reply.contains("sha256=" + expected) && reply.contains("bytes=" + chunk.length + " |");
                        return new Part(index, host, chunk.length, expected, ok);
                    }));
                }
                if (round.isEmpty()) break;
                for (var future : round) parts.add(future.get());
            }
        } finally {
            pool.shutdownNow();
        }
        double elapsed = (System.nanoTime() - start) / 1_000_000.0;
        boolean matched = parts.stream().allMatch(Part::matched)
                && parts.stream().mapToLong(Part::bytes).sum() == size;
        int used = (int) parts.stream().map(Part::host).distinct().count();
        RmiCopyrightServer.recordExternalLog("verifyVideoHash · " + file.getFileName()
                + " · " + parts.size() + " khối · " + used + " worker · " + (matched ? "khớp" : "sai"));
        return new Result(file.getFileName().toString(), size, HexFormat.of().formatHex(full.digest()),
                used, chunkSize, parts.size(), matched, elapsed, parts);
    }
}
