package com.cinevault.benchmark;

import com.cinevault.benchmark.GzipBatchBenchmark.BenchmarkReport;
import com.cinevault.benchmark.GzipBatchBenchmark.BatchIoMetrics;
import com.cinevault.benchmark.GzipBatchBenchmark.GzipMetrics;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration tests for {@link GzipBatchBenchmark} (TV1-07 / MEAS-01).
 * Never assumes buffered I/O or GZIP must win; verifies exact byte identity, honest size ratios
 * (including negative savings when GZIP expands incompressible data), and raw/summary artifacts.
 */
class GzipBatchBenchmarkTest {

    @Test
    @DisplayName("TV1-07 / MEAS-01: High-entropy incompressible .vault preserves >100% GZIP ratio honestly and matches byte-for-byte")
    void highEntropyVaultPreservesGrowthRatioAndMatchesEveryByte(@TempDir Path tempDir)
            throws IOException {
        Path vaultFile = tempDir.resolve("incompressible.vault");
        byte[] highEntropy = new byte[12_345];
        new Random(20261226L).nextBytes(highEntropy);
        Files.write(vaultFile, highEntropy);

        Path workDir = tempDir.resolve("work");
        Path outDir = tempDir.resolve("out");

        GzipBatchBenchmark benchmark = new GzipBatchBenchmark();
        BenchmarkReport report = benchmark.runBenchmark(vaultFile, workDir, 1, 5, 4096, 4096);

        GzipMetrics gz = report.gzipMetrics();
        assertEquals(12_345L, gz.originalBytes());
        assertTrue(gz.compressedBytes() > gz.originalBytes(),
                "Random high-entropy bytes must expand slightly under GZIP");
        assertTrue(gz.deltaBytes() > 0L);
        assertTrue(gz.sizeRatioPercent() > 100.0, "Ratio >100% must be preserved honestly");
        assertTrue(gz.savingPercent() < 0.0, "Negative space saving must not be clamped to 0");
        assertTrue(gz.roundTripByteMatched());
        assertEquals(5, gz.compressTiming().rawTimesMs().size());
        assertEquals(5, gz.decompressTiming().rawTimesMs().size());

        BatchIoMetrics bio = report.batchIoMetrics();
        assertEquals(12_345L, bio.dataBytes());
        assertEquals(100, bio.chunkSizeBytes());
        assertEquals(4096, bio.bufferSizeBytes());
        assertTrue(bio.outputsByteMatched());
        assertEquals(5, bio.directTiming().rawTimesMs().size());
        assertEquals(5, bio.bufferedTiming().rawTimesMs().size());
        assertFalse(Double.isNaN(bio.speedupRatio()));

        // Source file must remain untouched and temp dir under workDir must be cleaned
        assertEquals(12_345L, Files.size(vaultFile));
        try (var stream = Files.list(workDir)) {
            assertEquals(0L, stream.count(), "Per-run temp directory must be cleaned after benchmark");
        }

        GzipBatchBenchmark.writeReportFiles(report, outDir, "test-gzip-cmd");
        Path rawCsv = outDir.resolve("gzip_batch_raw.csv");
        Path summaryMd = outDir.resolve("gzip_batch_summary.md");
        assertTrue(Files.isRegularFile(rawCsv));
        assertTrue(Files.isRegularFile(summaryMd));

        List<String> rawLines = Files.readAllLines(rawCsv, StandardCharsets.UTF_8);
        assertEquals(1 + 4 * 5, rawLines.size(), "Expected 1 header + 20 raw rows (4 series x 5 runs)");
        String md = Files.readString(summaryMd, StandardCharsets.UTF_8);
        assertTrue(md.contains("4096 byte"));
        assertTrue(md.contains("100 byte"));
        assertTrue(md.contains("tăng thêm"));
    }

    @Test
    @DisplayName("TV1-07: Compressible payload reports positive GZIP savings and matches byte-for-byte")
    void compressiblePayloadReportsPositiveSavingsAndExactMatch(@TempDir Path tempDir)
            throws IOException {
        Path vaultFile = tempDir.resolve("compressible.vault");
        byte[] repetitive = new byte[20_005];
        for (int i = 0; i < repetitive.length; i++) {
            repetitive[i] = (byte) (i % 16);
        }
        Files.write(vaultFile, repetitive);

        GzipBatchBenchmark benchmark = new GzipBatchBenchmark();
        BenchmarkReport report = benchmark.runBenchmark(vaultFile, tempDir.resolve("work"), 1, 5, 8192, 8192);

        GzipMetrics gz = report.gzipMetrics();
        assertTrue(gz.compressedBytes() < gz.originalBytes());
        assertTrue(gz.sizeRatioPercent() < 100.0);
        assertTrue(gz.savingPercent() > 0.0);
        assertTrue(gz.roundTripByteMatched());
        assertTrue(report.batchIoMetrics().outputsByteMatched());
    }

    @Test
    @DisplayName("TV1-07: CLI runs on custom input file, writes artifacts, and rejects missing input cleanly")
    void cliExecutionAndErrorHandling(@TempDir Path tempDir) throws IOException {
        Path vaultFile = tempDir.resolve("cli_sample.vault");
        byte[] data = new byte[5_123];
        new Random(99L).nextBytes(data);
        Files.write(vaultFile, data);

        Path outDir = tempDir.resolve("cli_out");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int rc = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", vaultFile.toString(),
                    "--warmup", "1",
                    "--runs", "5",
                    "--buffer-size", "8192",
                    "--out-dir", outDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(outDir.resolve("gzip_batch_raw.csv")));
        assertTrue(Files.isRegularFile(outDir.resolve("gzip_batch_summary.md")));

        // Missing input file must return exit code 1
        ByteArrayOutputStream badErr = new ByteArrayOutputStream();
        int badRc = GzipBatchBenchmark.runCli(
                new String[] { "--input", tempDir.resolve("does_not_exist.vault").toString() },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(badErr, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, badRc);
    }

    @Test
    @DisplayName("C-01: Recorded CLI command includes --gzip-buffer-size, --work-dir, and quotes paths with spaces")
    void c01_recordedCommandIncludesGzipBufferSizeWorkDirAndQuotesSpaces(@TempDir Path tempDir)
            throws IOException {
        Path spacedDir = tempDir.resolve("dir with spaces");
        Files.createDirectories(spacedDir);
        Path inputVault = spacedDir.resolve("sample clip.vault");
        byte[] data = new byte[1_024];
        new Random(7L).nextBytes(data);
        Files.write(inputVault, data);

        Path workDir = tempDir.resolve("work with spaces");
        Path outDir = tempDir.resolve("out with spaces");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int rc = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", inputVault.toString(),
                    "--warmup", "0",
                    "--runs", "2",
                    "--buffer-size", "4096",
                    "--gzip-buffer-size", "4096",
                    "--work-dir", workDir.toString(),
                    "--out-dir", outDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));

        String md = Files.readString(outDir.resolve("gzip_batch_summary.md"), StandardCharsets.UTF_8);
        assertTrue(md.contains("--input '" + inputVault + "'"), "Missing quoted --input in summary: " + md);
        assertTrue(md.contains("--gzip-buffer-size 4096"), "Missing --gzip-buffer-size 4096 in summary: " + md);
        assertTrue(md.contains("--work-dir '" + workDir + "'"), "Missing quoted --work-dir in summary: " + md);
        assertTrue(md.contains("--out-dir '" + outDir + "'"), "Missing quoted --out-dir in summary: " + md);
    }

    @Test
    @DisplayName("C-02: Copy and GZIP helpers reject source == target (and hardlink) without truncating source")
    void c02_helpersRejectSameSourceAndTargetWithoutTruncatingSource(@TempDir Path tempDir)
            throws IOException {
        Path source = tempDir.resolve("protect_201.vault");
        byte[] original = new byte[201];
        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) (i * 13 + 5);
        }
        Files.write(source, original);
        Path hardLink = tempDir.resolve("protect_201_link.vault");
        Files.createLink(hardLink, source);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.copyDirect100ByteChunks(source, source)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.copyDirect100ByteChunks(source, hardLink)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.copyBuffered100ByteChunks(source, source, 4096)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.copyBuffered100ByteChunks(source, hardLink, 4096)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.gzipCompress(source, source, 4096)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.gzipDecompress(source, hardLink, 4096)
        );

        assertEquals(201L, Files.size(source), "Source must not be truncated on rejected same-file copy");
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, Files.readAllBytes(source));
    }

    @Test
    @DisplayName("MEAS-02: 0-byte input keeps real byte counts (0 -> 20), reports undefined ratio, and avoids media speculation")
    void meas02_emptyInputReportsUndefinedRatioWithoutVideoSpeculation(@TempDir Path tempDir)
            throws IOException {
        Path emptyFile = tempDir.resolve("empty.vault");
        Files.write(emptyFile, new byte[0]);

        GzipBatchBenchmark benchmark = new GzipBatchBenchmark();
        BenchmarkReport report = benchmark.runBenchmark(emptyFile, tempDir.resolve("work"), 0, 2, 4096, 4096);

        GzipMetrics gz = report.gzipMetrics();
        assertEquals(0L, gz.originalBytes());
        assertEquals(20L, gz.compressedBytes());
        assertEquals(20L, gz.deltaBytes());
        assertTrue(Double.isNaN(gz.sizeRatioPercent()), "Ratio must be undefined (NaN) for 0-byte input");
        assertTrue(Double.isNaN(gz.savingPercent()), "Saving must be undefined (NaN) for 0-byte input");
        assertTrue(gz.roundTripByteMatched());
        assertTrue(report.batchIoMetrics().outputsByteMatched());

        String md = GzipBatchBenchmark.formatMarkdownSummary(report, "test-empty");
        assertTrue(md.contains("Không xác định (tệp gốc 0 byte)"));
        assertFalse(md.contains("100.00%"), "Must not report bogus 100.00% for 0-byte input");
        assertFalse(md.contains("H.264"), "Must not speculate about video codec from file size");
    }

    @Test
    @DisplayName("SEC-04: Rejects report output paths colliding with input file directly or via hardlink without overwriting input")
    void sec04_rejectsReportPathsOverwritingInputDirectlyAndViaHardlink(@TempDir Path tempDir)
            throws IOException {
        byte[] originalPayload = new byte[1_024];
        new Random(2026L).nextBytes(originalPayload);

        // Case 1: --input is outDir/gzip_batch_raw.csv
        Path case1Dir = tempDir.resolve("collide_raw");
        Files.createDirectories(case1Dir);
        Path rawAsInput = case1Dir.resolve(GzipBatchBenchmark.RAW_CSV_FILE_NAME);
        Files.write(rawAsInput, originalPayload);
        Path rawWitness = tempDir.resolve("raw_witness.bin");
        Files.createLink(rawWitness, rawAsInput);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc1 = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", rawAsInput.toString(),
                    "--warmup", "0",
                    "--runs", "1",
                    "--out-dir", case1Dir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, rc1, "CLI must reject --input colliding with gzip_batch_raw.csv");
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("trùng tệp đầu vào"));
        assertTrue(Files.isSameFile(rawAsInput, rawWitness));
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(rawAsInput));
        assertFalse(Files.exists(case1Dir.resolve(GzipBatchBenchmark.SUMMARY_MD_FILE_NAME)));

        // Direct API writeReportFiles must also reject colliding raw CSV path
        GzipBatchBenchmark benchmark = new GzipBatchBenchmark();
        BenchmarkReport rawReport = benchmark.runBenchmark(rawAsInput, tempDir.resolve("work1"), 0, 1, 4096, 4096);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.writeReportFiles(rawReport, case1Dir, "cmd")
        );
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(rawAsInput));
        assertFalse(Files.exists(case1Dir.resolve(GzipBatchBenchmark.SUMMARY_MD_FILE_NAME)));

        // Case 2: --input is outDir/gzip_batch_summary.md (must neither overwrite summary nor create raw CSV)
        Path case2Dir = tempDir.resolve("collide_summary");
        Files.createDirectories(case2Dir);
        Path summaryAsInput = case2Dir.resolve(GzipBatchBenchmark.SUMMARY_MD_FILE_NAME);
        Files.write(summaryAsInput, originalPayload);

        outBuf.reset();
        errBuf.reset();
        int rc2 = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", summaryAsInput.toString(),
                    "--warmup", "0",
                    "--runs", "1",
                    "--out-dir", case2Dir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, rc2, "CLI must reject --input colliding with gzip_batch_summary.md");
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(summaryAsInput));
        assertFalse(Files.exists(case2Dir.resolve(GzipBatchBenchmark.RAW_CSV_FILE_NAME)));

        BenchmarkReport summaryReport = benchmark.runBenchmark(
                summaryAsInput, tempDir.resolve("work2"), 0, 1, 4096, 4096);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.writeReportFiles(summaryReport, case2Dir, "cmd")
        );
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(summaryAsInput));
        assertFalse(Files.exists(case2Dir.resolve(GzipBatchBenchmark.RAW_CSV_FILE_NAME)));

        // Case 3: outDir/gzip_batch_raw.csv or outDir/gzip_batch_summary.md is a HARDLINK to --input
        Path inputVault = tempDir.resolve("vault_real.vault");
        Files.write(inputVault, originalPayload);

        Path hardlinkRawDir = tempDir.resolve("hardlink_raw_out");
        Files.createDirectories(hardlinkRawDir);
        Files.createLink(hardlinkRawDir.resolve(GzipBatchBenchmark.RAW_CSV_FILE_NAME), inputVault);

        outBuf.reset();
        errBuf.reset();
        int rc3 = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", inputVault.toString(),
                    "--warmup", "0",
                    "--runs", "1",
                    "--out-dir", hardlinkRawDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, rc3, "CLI must reject hardlink collision with gzip_batch_raw.csv");
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(inputVault));
        assertFalse(Files.exists(hardlinkRawDir.resolve(GzipBatchBenchmark.SUMMARY_MD_FILE_NAME)));

        Path hardlinkSummaryDir = tempDir.resolve("hardlink_summary_out");
        Files.createDirectories(hardlinkSummaryDir);
        Files.createLink(hardlinkSummaryDir.resolve(GzipBatchBenchmark.SUMMARY_MD_FILE_NAME), inputVault);

        BenchmarkReport vaultReport = benchmark.runBenchmark(
                inputVault, tempDir.resolve("work3"), 0, 1, 4096, 4096);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> GzipBatchBenchmark.writeReportFiles(vaultReport, hardlinkSummaryDir, "cmd")
        );
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(inputVault));
        assertFalse(Files.exists(hardlinkSummaryDir.resolve(GzipBatchBenchmark.RAW_CSV_FILE_NAME)));

        // Case 4: --out-dir or --work-dir pointing directly to regular input file
        outBuf.reset();
        errBuf.reset();
        int rc4 = GzipBatchBenchmark.runCli(
                new String[] {
                    "--input", inputVault.toString(),
                    "--warmup", "0",
                    "--runs", "1",
                    "--out-dir", inputVault.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, rc4);
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(inputVault));

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> benchmark.runBenchmark(inputVault, inputVault, 0, 1, 4096, 4096)
        );
        org.junit.jupiter.api.Assertions.assertArrayEquals(originalPayload, Files.readAllBytes(inputVault));
    }
}
