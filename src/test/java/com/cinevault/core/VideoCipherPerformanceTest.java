package com.cinevault.core;

import com.cinevault.core.VideoCipherService.DecodeResult;
import com.cinevault.core.VideoCipherService.TransferResult;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoCipherPerformanceTest {

    private static final int TEN_MIB = 10 * 1024 * 1024; // 10,485,760 bytes

    @Test
    void packAndDecode10MbMp4CompletesQuicklyAndMatchesByteForByte(@TempDir Path tempDir) throws IOException {
        Path source = tempDir.resolve("clip_10mb.mp4");
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(source), 65_536)) {
            byte[] block = new byte[65_536];
            for (int i = 0; i < block.length; i++) {
                block[i] = (byte) ((i * 31 + 17) & 0xFF);
            }
            int remaining = TEN_MIB;
            while (remaining > 0) {
                int len = Math.min(block.length, remaining);
                out.write(block, 0, len);
                remaining -= len;
            }
        }

        VideoCipherService service = new VideoCipherService(tempDir.resolve("data"));
        Path vault = service.resolveDefaultVaultPath(source);
        Path decoded = service.resolveDefaultDecodedPath(vault);

        long packStart = System.nanoTime();
        TransferResult packResult = service.packVideoToVault(source, vault, "SECRET_KEY", false);
        double packMs = (System.nanoTime() - packStart) / 1_000_000.0;

        assertTrue(packResult.isCompleted());
        assertTrue(packResult.isStreamingMode());
        assertTrue(packResult.isTempPartsCleaned());
        assertEquals(104_858, packResult.getTotalParts());
        assertEquals(TEN_MIB, packResult.getTotalBytes());
        assertFalse(Files.exists(packResult.getTempPartDirectory()));
        assertEquals(0L, Files.mismatch(source, vault));
        assertTrue(packMs < 5_000.0, "10MB pack took too long: " + packMs + " ms");

        long decodeStart = System.nanoTime();
        DecodeResult decodeResult = service.decodeVaultToVideo(vault, decoded, "SECRET_KEY");
        double decodeMs = (System.nanoTime() - decodeStart) / 1_000_000.0;

        assertTrue(decodeResult.isCompleted());
        assertEquals(104_858, decodeResult.getTotalParts());
        assertEquals(TEN_MIB, decodeResult.getTotalBytes());
        assertEquals(-1L, Files.mismatch(source, decoded));
        assertTrue(decodeMs < 5_000.0, "10MB decode took too long: " + decodeMs + " ms");

        double packMBps = (TEN_MIB / (1024.0 * 1024.0)) / Math.max(0.0001, packMs / 1000.0);
        double decodeMBps = (TEN_MIB / (1024.0 * 1024.0)) / Math.max(0.0001, decodeMs / 1000.0);
        System.out.printf("[PERF-10MB] pack=%.2f ms (%.1f MB/s) | decode=%.2f ms (%.1f MB/s) | parts=%d%n",
                packMs, packMBps, decodeMs, decodeMBps, packResult.getTotalParts());
    }

    @Test
    void streamingModeMatchesPhysicalPartsByteForByteAndHandlesEdgeCases(@TempDir Path tempDir) throws IOException {
        Path source = tempDir.resolve("parity_sample.mp4");
        byte[] payload = new byte[2_543];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 73 + 5) & 0xFF);
        }
        Files.write(source, payload);

        VideoCipherService service = new VideoCipherService(tempDir.resolve("data"));
        Path physicalVault = tempDir.resolve("data").resolve("physical.vault");
        Path streamingVault = tempDir.resolve("data").resolve("streaming.vault");

        TransferResult phys = service.packVideoToVault(source, physicalVault, "KEY_123", false, false);
        TransferResult strm = service.packVideoToVault(source, streamingVault, "KEY_123", false, true);

        assertFalse(phys.isStreamingMode());
        assertTrue(strm.isStreamingMode());
        assertEquals(phys.getTotalParts(), strm.getTotalParts());
        assertEquals(phys.getTotalBytes(), strm.getTotalBytes());
        assertEquals(-1L, Files.mismatch(physicalVault, streamingVault));

        assertThrows(IllegalArgumentException.class,
                () -> service.packVideoToVault(source, streamingVault, "KEY_123", true, true));

        Path empty = tempDir.resolve("empty.mp4");
        Files.write(empty, new byte[0]);
        Path emptyVault = tempDir.resolve("data").resolve("empty.vault");
        TransferResult emptyResult = service.packVideoToVault(empty, emptyVault, "SECRET_KEY", false, true);
        assertEquals(0, emptyResult.getTotalParts());
        assertEquals(0L, emptyResult.getTotalBytes());
        assertEquals(0L, Files.size(emptyVault));
    }
}
