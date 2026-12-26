package com.cinevault.benchmark;

import com.cinevault.benchmark.FormatBenchmark.BenchmarkReport;
import com.cinevault.benchmark.FormatBenchmark.FormatMetrics;
import com.cinevault.core.EmployeeCsvService.EmployeeRecord;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration tests for {@link FormatBenchmark} (TV1-06 / MEAS-01).
 * Never assumes any format must be faster than another; verifies exact data fidelity,
 * positive timings, statistics, and raw/summary outputs.
 */
class FormatBenchmarkTest {

    @Test
    @DisplayName("TV1-06: Same Vietnamese dataset with quotes, commas, and XML chars round-trips identically across CSV, JSON, and XML")
    void csvJsonXmlRoundTripMatchesFieldByField(@TempDir Path tempDir) throws IOException {
        List<EmployeeRecord> expected = FormatBenchmark.generateEmployeeDataset(120);
        assertEquals(120, expected.size());
        assertTrue(expected.stream().anyMatch(r -> r.getFullName().contains("\"") && r.getFullName().contains(",")));
        assertTrue(expected.stream().anyMatch(r -> r.getFullName().contains("&") && r.getFullName().contains("<")));

        Path csv = tempDir.resolve("employees.csv");
        Path json = tempDir.resolve("employees.json");
        Path xml = tempDir.resolve("employees.xml");

        FormatBenchmark.writeCsv(expected, csv);
        FormatBenchmark.writeJson(expected, json);
        FormatBenchmark.writeXml(expected, xml);

        assertEquals(expected, FormatBenchmark.readCsv(csv));
        assertEquals(expected, FormatBenchmark.readJson(json));
        assertEquals(expected, FormatBenchmark.readXml(xml));

        assertTrue(Files.size(csv) > 0);
        assertTrue(Files.size(json) > 0);
        assertTrue(Files.size(xml) > 0);
    }

    @Test
    @DisplayName("TV1-06 / MEAS-01: Benchmark records >= 5 raw runs, median, exact sizes, disk-read scope, and cleans temp dir")
    void benchmarkProducesRawRunsSummaryAndCleansTempFiles(@TempDir Path tempDir) throws IOException {
        Path workDir = tempDir.resolve("work");
        Path outDir = tempDir.resolve("out");

        FormatBenchmark benchmark = new FormatBenchmark();
        BenchmarkReport report = benchmark.runBenchmark(200, 1, 5, workDir, false);

        assertEquals(200, report.recordCount());
        assertEquals(1, report.warmupRuns());
        assertEquals(5, report.measuredRuns());
        assertTrue(report.includesDiskRead());
        assertEquals(3, report.metrics().size());

        for (String key : List.of("CSV", "JSON", "XML")) {
            FormatMetrics m = report.metrics().get(key);
            assertTrue(m.dataMatched());
            assertTrue(m.fileBytes() > 0L);
            assertEquals(m.fileBytes() / 1024.0, m.fileKb(), 1e-9);
            assertEquals(5, m.rawParseTimesMs().size());
            assertTrue(m.minMs() >= 0.0 && m.medianMs() >= m.minMs() && m.maxMs() >= m.medianMs());
            assertFalse(Double.isNaN(m.meanMs()));
        }

        // Temp run dir under workDir must be cleaned up
        try (var stream = Files.list(workDir)) {
            assertEquals(0L, stream.count(), "Per-run temp benchmark directory must be cleaned");
        }

        FormatBenchmark.writeReportFiles(report, outDir, "test-cmd");
        Path rawCsv = outDir.resolve("format_benchmark_raw.csv");
        Path summaryMd = outDir.resolve("format_benchmark_summary.md");
        assertTrue(Files.isRegularFile(rawCsv));
        assertTrue(Files.isRegularFile(summaryMd));

        List<String> rawLines = Files.readAllLines(rawCsv, StandardCharsets.UTF_8);
        assertEquals(1 + 3 * 5, rawLines.size(), "Expected 1 header + 15 raw rows (3 formats x 5 runs)");
        String md = Files.readString(summaryMd, StandardCharsets.UTF_8);
        assertTrue(md.contains("1 KB = 1.024 byte"));
        assertTrue(md.contains("CÓ tính thời gian đọc đĩa"));
        assertTrue(md.contains("KHỚP 100%"));
    }

    @Test
    @DisplayName("TV1-06: Median calculation works for odd and even counts and CLI validates arguments")
    void medianMathAndCliExecution(@TempDir Path tempDir) {
        assertEquals(5.0, FormatBenchmark.computeMedian(List.of(9.0, 1.0, 5.0)), 1e-9);
        assertEquals(4.5, FormatBenchmark.computeMedian(List.of(10.0, 2.0, 4.0, 5.0)), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> FormatBenchmark.generateEmployeeDataset(0));

        Path workDir = tempDir.resolve("cli_work");
        Path outDir = tempDir.resolve("cli_out");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int rc = FormatBenchmark.runCli(
                new String[] {
                    "--records", "50",
                    "--warmup", "1",
                    "--runs", "5",
                    "--work-dir", workDir.toString(),
                    "--out-dir", outDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(outDir.resolve("format_benchmark_raw.csv")));
        assertTrue(Files.isRegularFile(outDir.resolve("format_benchmark_summary.md")));

        // Invalid argument must fail with exit code 1
        ByteArrayOutputStream badErr = new ByteArrayOutputStream();
        int badRc = FormatBenchmark.runCli(
                new String[] { "--records", "0" },
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(badErr, true, StandardCharsets.UTF_8)
        );
        assertEquals(1, badRc);
    }

    @Test
    @DisplayName("C-01: Recorded CLI command preserves --work-dir, --keep-files, and quotes paths with spaces")
    void c01_recordedCommandPreservesAllFlagsAndQuotesSpaces(@TempDir Path tempDir) throws IOException {
        Path workDir = tempDir.resolve("work with spaces");
        Path outDir = tempDir.resolve("out with spaces");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int rc = FormatBenchmark.runCli(
                new String[] {
                    "--records", "25",
                    "--warmup", "0",
                    "--runs", "2",
                    "--work-dir", workDir.toString(),
                    "--out-dir", outDir.toString(),
                    "--keep-files"
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));

        String md = Files.readString(outDir.resolve("format_benchmark_summary.md"), StandardCharsets.UTF_8);
        assertTrue(md.contains("--work-dir '" + workDir + "'"), "Missing quoted --work-dir in summary: " + md);
        assertTrue(md.contains("--out-dir '" + outDir + "'"), "Missing quoted --out-dir in summary: " + md);
        assertTrue(md.contains("--keep-files"), "Missing --keep-files flag in summary: " + md);
    }
}
