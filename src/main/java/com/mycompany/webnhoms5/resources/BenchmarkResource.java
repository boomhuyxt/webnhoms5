package com.mycompany.webnhoms5.resources;

import com.cinevault.benchmark.FormatBenchmark;
import com.cinevault.benchmark.FormatBenchmark.BenchmarkReport;
import com.cinevault.benchmark.FormatBenchmark.FormatMetrics;
import com.cinevault.benchmark.GzipBatchBenchmark;
import com.cinevault.benchmark.GzipBatchBenchmark.BatchIoMetrics;
import com.cinevault.benchmark.GzipBatchBenchmark.GzipMetrics;
import com.cinevault.benchmark.GzipBatchBenchmark.TimingSummary;
import com.cinevault.net.TcpKeyLogServer;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * REST API cho Tab 7: Thuc nghiem do dac Chu de 5
 * (Chuong 1: CSV/JSON/XML &amp; Chuong 6: GZIP + Batch I/O).
 */
@Path("benchmarks")
@Produces(MediaType.APPLICATION_JSON)
public class BenchmarkResource {

    @GET
    @Path("samples")
    public Response getSamples() {
        java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
        JsonArrayBuilder vaults = Json.createArrayBuilder();
        JsonArrayBuilder allFiles = Json.createArrayBuilder();

        if (Files.isDirectory(sharedDir)) {
            try (Stream<java.nio.file.Path> stream = Files.list(sharedDir)) {
                List<java.nio.file.Path> files = stream
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().equalsIgnoreCase("server_log.txt"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
                for (java.nio.file.Path p : files) {
                    String name = p.getFileName().toString();
                    long size = Files.size(p);
                    JsonObject obj = Json.createObjectBuilder()
                            .add("name", name)
                            .add("sizeBytes", size)
                            .build();
                    allFiles.add(obj);
                    if (name.toLowerCase(Locale.ROOT).endsWith(".vault")) {
                        vaults.add(obj);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return Response.ok(Json.createObjectBuilder()
                .add("vaultFiles", vaults)
                .add("allFiles", allFiles)
                .add("defaultRecordCount", FormatBenchmark.DEFAULT_RECORD_COUNT)
                .add("defaultWarmupRuns", 2)
                .add("defaultMeasuredRuns", 5)
                .add("defaultBufferedSize", GzipBatchBenchmark.DEFAULT_BUFFERED_SIZE)
                .add("defaultGzipBufferSize", GzipBatchBenchmark.DEFAULT_GZIP_BUFFER_SIZE)
                .build()).build();
    }

    @POST
    @Path("format")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response runFormatBenchmark(String body) {
        java.nio.file.Path tempWorkDir = null;
        try {
            JsonObject req = parseJsonObject(body);
            int recordCount = clamp(req.getInt("recordCount", 5_000), 100, 50_000);
            int warmupRuns = clamp(req.getInt("warmupRuns", 2), 0, 10);
            int measuredRuns = clamp(req.getInt("measuredRuns", 5), 1, 15);

            tempWorkDir = Files.createTempDirectory("cinevault-web-ch1-");
            BenchmarkReport report = new FormatBenchmark().runBenchmark(
                    recordCount, warmupRuns, measuredRuns, tempWorkDir, false);

            JsonObjectBuilder metricsJson = Json.createObjectBuilder();
            for (Map.Entry<String, FormatMetrics> entry : report.metrics().entrySet()) {
                FormatMetrics m = entry.getValue();
                JsonArrayBuilder rawArr = Json.createArrayBuilder();
                for (double t : m.rawParseTimesMs()) {
                    rawArr.add(round3(t));
                }
                metricsJson.add(entry.getKey(), Json.createObjectBuilder()
                        .add("label", m.label())
                        .add("fileBytes", m.fileBytes())
                        .add("fileKb", round2(m.fileKb()))
                        .add("minMs", round3(m.minMs()))
                        .add("medianMs", round3(m.medianMs()))
                        .add("meanMs", round3(m.meanMs()))
                        .add("maxMs", round3(m.maxMs()))
                        .add("dataMatched", m.dataMatched())
                        .add("rawParseTimesMs", rawArr));
            }

            return Response.ok(Json.createObjectBuilder()
                    .add("recordCount", report.recordCount())
                    .add("warmupRuns", report.warmupRuns())
                    .add("measuredRuns", report.measuredRuns())
                    .add("datasetGenerationMs", round3(report.datasetGenerationMs()))
                    .add("exportAllMs", round3(report.exportAllMs()))
                    .add("includesDiskRead", report.includesDiskRead())
                    .add("metrics", metricsJson)
                    .add("environment", Json.createObjectBuilder()
                            .add("javaVersion", report.environment().javaVersion())
                            .add("osName", report.environment().osName())
                            .add("availableProcessors", report.environment().availableProcessors()))
                    .build()).build();
        } catch (IllegalArgumentException | JsonException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi chạy FormatBenchmark: " + e.getMessage());
        } finally {
            deleteQuietly(tempWorkDir);
        }
    }

    @POST
    @Path("gzip-batch")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response runGzipBatchBenchmark(String body) {
        java.nio.file.Path tempWorkDir = null;
        try {
            JsonObject req = parseJsonObject(body);
            String fileName = sanitizeFileName(req.getString("vaultFileName", "sample_cinevault.vault"));
            int warmupRuns = clamp(req.getInt("warmupRuns", 2), 0, 10);
            int measuredRuns = clamp(req.getInt("measuredRuns", 5), 1, 15);
            int bufferedSize = clamp(req.getInt("bufferedSize", GzipBatchBenchmark.DEFAULT_BUFFERED_SIZE), 512, 65_536);
            int gzipBufferSize = clamp(req.getInt("gzipBufferSize", GzipBatchBenchmark.DEFAULT_GZIP_BUFFER_SIZE), 512, 65_536);

            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path vaultPath = sharedDir.resolve(fileName).normalize();
            if (!vaultPath.startsWith(sharedDir) || !Files.isRegularFile(vaultPath)) {
                return error(Response.Status.BAD_REQUEST, "Không tìm thấy tệp trong shared_data: " + fileName);
            }

            tempWorkDir = Files.createTempDirectory(sharedDir, ".web-ch6-");
            GzipBatchBenchmark.BenchmarkReport report = new GzipBatchBenchmark().runBenchmark(
                    vaultPath, tempWorkDir, warmupRuns, measuredRuns, bufferedSize, gzipBufferSize);

            GzipMetrics gz = report.gzipMetrics();
            BatchIoMetrics io = report.batchIoMetrics();

            JsonObjectBuilder gzJson = Json.createObjectBuilder()
                    .add("originalBytes", gz.originalBytes())
                    .add("originalKb", round2(gz.originalKb()))
                    .add("compressedBytes", gz.compressedBytes())
                    .add("compressedKb", round2(gz.compressedKb()))
                    .add("deltaBytes", gz.deltaBytes())
                    .add("gzipBufferSize", gz.gzipBufferSize())
                    .add("compressTiming", timingJson(gz.compressTiming()))
                    .add("decompressTiming", timingJson(gz.decompressTiming()))
                    .add("roundTripByteMatched", gz.roundTripByteMatched());
            addFiniteOrNull(gzJson, "sizeRatioPercent", gz.sizeRatioPercent());
            addFiniteOrNull(gzJson, "savingPercent", gz.savingPercent());

            JsonObjectBuilder ioJson = Json.createObjectBuilder()
                    .add("dataBytes", io.dataBytes())
                    .add("chunkSizeBytes", io.chunkSizeBytes())
                    .add("bufferSizeBytes", io.bufferSizeBytes())
                    .add("directTiming", timingJson(io.directTiming()))
                    .add("bufferedTiming", timingJson(io.bufferedTiming()))
                    .add("outputsByteMatched", io.outputsByteMatched());
            addFiniteOrNull(ioJson, "speedupRatio", io.speedupRatio());

            return Response.ok(Json.createObjectBuilder()
                    .add("vaultFileName", fileName)
                    .add("warmupRuns", report.warmupRuns())
                    .add("measuredRuns", report.measuredRuns())
                    .add("gzipMetrics", gzJson)
                    .add("batchIoMetrics", ioJson)
                    .add("environment", Json.createObjectBuilder()
                            .add("javaVersion", report.environment().javaVersion())
                            .add("osName", report.environment().osName())
                            .add("availableProcessors", report.environment().availableProcessors()))
                    .build()).build();
        } catch (IllegalArgumentException | JsonException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi chạy GzipBatchBenchmark: " + e.getMessage());
        } finally {
            deleteQuietly(tempWorkDir);
        }
    }

    private static JsonObject timingJson(TimingSummary t) {
        JsonArrayBuilder arr = Json.createArrayBuilder();
        for (double v : t.rawTimesMs()) {
            arr.add(round3(v));
        }
        return Json.createObjectBuilder()
                .add("minMs", round3(t.minMs()))
                .add("medianMs", round3(t.medianMs()))
                .add("meanMs", round3(t.meanMs()))
                .add("maxMs", round3(t.maxMs()))
                .add("rawTimesMs", arr)
                .build();
    }

    private static void addFiniteOrNull(JsonObjectBuilder builder, String key, double value) {
        if (Double.isFinite(value)) {
            builder.add(key, round2(value));
        } else {
            builder.addNull(key);
        }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Tên tệp không được để trống.");
        }
        String base = raw.trim();
        if (base.contains("/") || base.contains("\\") || base.contains("..")) {
            throw new IllegalArgumentException("Tên tệp không hợp lệ.");
        }
        return base;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static JsonObject parseJsonObject(String body) {
        try (var reader = Json.createReader(new StringReader(body == null || body.isBlank() ? "{}" : body))) {
            return reader.readObject();
        }
    }

    private static void deleteQuietly(java.nio.file.Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<java.nio.file.Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static Response error(Response.Status status, String message) {
        return Response.status(status)
                .entity(Json.createObjectBuilder()
                        .add("error", message != null ? message : "Yêu cầu không hợp lệ")
                        .build())
                .build();
    }
}
