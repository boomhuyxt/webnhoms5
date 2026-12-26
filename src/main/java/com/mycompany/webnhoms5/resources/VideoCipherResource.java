package com.mycompany.webnhoms5.resources;

import com.cinevault.core.VideoCipherService;
import com.cinevault.core.VideoCipherService.DecodeResult;
import com.cinevault.core.VideoCipherService.TransferResult;
import com.cinevault.net.MulticastAlertService;
import com.cinevault.net.MulticastAlertService.BroadcastResult;
import com.cinevault.net.RmiCopyrightServer;
import com.cinevault.net.TcpKeyLogClient;
import com.cinevault.net.TcpKeyLogClient.FileChecksums;
import com.cinevault.net.TcpKeyLogClient.TcpSendResult;
import com.cinevault.net.TcpKeyLogServer;
import com.mycompany.webnhoms5.lifecycle.CineVaultM56LifecycleListener;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * REST API cho Module 1 (VideoCipherService: chia 100 byte, XOR .vault, giai ma .mp4)
 * va tich hop Buoc 6 (xac thuc Java RMI sayHello() truoc khi giai ma).
 */
@Path("cipher")
@Produces(MediaType.APPLICATION_JSON)
public class VideoCipherResource {

    private static final long MAX_UPLOAD_BYTES = 100L * 1024L * 1024L; // 100 MB
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final Set<String> PROTECTED_FILES = Set.of("server_log.txt", "employee.csv");

    @GET
    @Path("files")
    public Response listFiles() {
        java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
        JsonArrayBuilder filesJson = Json.createArrayBuilder();

        if (Files.isDirectory(sharedDir)) {
            try (Stream<java.nio.file.Path> stream = Files.list(sharedDir)) {
                List<java.nio.file.Path> files = stream
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().equalsIgnoreCase("server_log.txt"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
                for (java.nio.file.Path p : files) {
                    String name = p.getFileName().toString();
                    long size = 0L;
                    long lastModified = 0L;
                    try {
                        size = Files.size(p);
                        lastModified = Files.getLastModifiedTime(p).toMillis();
                    } catch (IOException ignored) {
                    }
                    String ext = getExtension(name);
                    filesJson.add(Json.createObjectBuilder()
                            .add("name", name)
                            .add("relativePath", "shared_data/" + name)
                            .add("fullPath", p.toAbsolutePath().normalize().toString())
                            .add("sizeBytes", size)
                            .add("extension", ext)
                            .add("category", categorize(ext))
                            .add("protected", PROTECTED_FILES.contains(name.toLowerCase(Locale.ROOT)))
                            .add("lastModifiedMs", lastModified));
                }
            } catch (IOException e) {
                return error(Response.Status.INTERNAL_SERVER_ERROR, "Không thể đọc shared_data: " + e.getMessage());
            }
        }

        String dirStr = sharedDir.toString();
        String envHostDir = System.getenv("HOST_SHARED_DATA_DIR");
        String storageMode = resolveStorageMode(sharedDir, envHostDir);

        return Response.ok(Json.createObjectBuilder()
                .add("sharedDataDir", dirStr)
                .add("storageMode", storageMode)
                .add("hostSharedDataDir", envHostDir != null ? envHostDir.trim() : "")
                .add("tempDirCount", countTempSubdirs(sharedDir))
                .add("chunkSizeBytes", VideoCipherService.CHUNK_SIZE)
                .add("defaultSecretKey", VideoCipherService.DEFAULT_SECRET_KEY)
                .add("files", filesJson)
                .build()).build();
    }

    @DELETE
    @Path("files/{fileName}")
    public Response deleteFile(@PathParam("fileName") String rawFileName) {
        try {
            String safeName = sanitizeFileName(rawFileName);
            if (PROTECTED_FILES.contains(safeName.toLowerCase(Locale.ROOT))) {
                return error(Response.Status.BAD_REQUEST,
                        "Không thể xóa tệp hệ thống được bảo vệ: " + safeName);
            }
            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path target = resolveExistingFile(sharedDir, safeName);
            if (Files.isSymbolicLink(target)) {
                return error(Response.Status.BAD_REQUEST, "Từ chối xóa symbolic link: " + safeName);
            }
            long removedBytes = Files.size(target);
            Files.deleteIfExists(target);
            return Response.ok(Json.createObjectBuilder()
                    .add("deleted", true)
                    .add("fileName", safeName)
                    .add("removedBytes", removedBytes)
                    .build()).build();
        } catch (IllegalArgumentException e) {
            return error(Response.Status.NOT_FOUND, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Không thể xóa tệp: " + e.getMessage());
        }
    }

    @DELETE
    @Path("temp")
    public Response cleanupTempDirs() {
        java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
        java.nio.file.Path tempRoot = sharedDir.resolve("tmp").normalize();
        if (!tempRoot.startsWith(sharedDir) || !Files.exists(tempRoot, LinkOption.NOFOLLOW_LINKS)) {
            return Response.ok(Json.createObjectBuilder()
                    .add("deletedDirs", 0)
                    .add("deletedFiles", 0)
                    .add("remainingTempDirs", 0)
                    .build()).build();
        }
        if (Files.isSymbolicLink(tempRoot) || !Files.isDirectory(tempRoot, LinkOption.NOFOLLOW_LINKS)) {
            return error(Response.Status.BAD_REQUEST, "Thư mục shared_data/tmp không hợp lệ.");
        }

        long[] counts = new long[]{0L, 0L}; // [deletedDirs, deletedFiles]
        try {
            java.nio.file.Path realTempRoot = tempRoot.toRealPath();
            try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(tempRoot)) {
                for (java.nio.file.Path entry : entries) {
                    BasicFileAttributes attrs = Files.readAttributes(
                            entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink() || attrs.isOther()) {
                        continue;
                    }
                    if (attrs.isRegularFile()) {
                        if (entry.toRealPath().startsWith(realTempRoot)) {
                            Files.deleteIfExists(entry);
                            counts[1]++;
                        }
                    } else if (attrs.isDirectory()) {
                        java.nio.file.Path entryReal = entry.toRealPath();
                        if (!entryReal.startsWith(realTempRoot) || entryReal.equals(realTempRoot)) {
                            continue;
                        }
                        Files.walkFileTree(entryReal, new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult visitFile(java.nio.file.Path file, BasicFileAttributes fileAttrs)
                                    throws IOException {
                                if (!fileAttrs.isSymbolicLink()) {
                                    Files.deleteIfExists(file);
                                    counts[1]++;
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult postVisitDirectory(java.nio.file.Path dir, IOException exc)
                                    throws IOException {
                                if (exc != null) {
                                    throw exc;
                                }
                                if (dir.startsWith(realTempRoot) && !dir.equals(realTempRoot)) {
                                    Files.deleteIfExists(dir);
                                    counts[0]++;
                                }
                                return FileVisitResult.CONTINUE;
                            }
                        });
                    }
                }
            }
            return Response.ok(Json.createObjectBuilder()
                    .add("deletedDirs", counts[0])
                    .add("deletedFiles", counts[1])
                    .add("remainingTempDirs", countTempSubdirs(sharedDir))
                    .build()).build();
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Không thể dọn thư mục tạm: " + e.getMessage());
        }
    }

    @POST
    @Path("upload")
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    public Response uploadFile(@QueryParam("fileName") String rawFileName, InputStream bodyStream) {
        try {
            String safeName = sanitizeFileName(rawFileName);
            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            Files.createDirectories(sharedDir);
            java.nio.file.Path target = sharedDir.resolve(safeName).normalize();
            if (!target.startsWith(sharedDir)) {
                return error(Response.Status.BAD_REQUEST, "Tên tệp không hợp lệ.");
            }
            java.nio.file.Path tempFile = Files.createTempFile(sharedDir, ".upload-", ".tmp");
            long totalBytes = 0L;
            try {
                try (var out = new BufferedOutputStream(Files.newOutputStream(tempFile), STREAM_BUFFER_SIZE)) {
                    byte[] buffer = new byte[STREAM_BUFFER_SIZE];
                    int n;
                    while ((n = bodyStream.read(buffer)) != -1) {
                        totalBytes += n;
                        if (totalBytes > MAX_UPLOAD_BYTES) {
                            return error(Response.Status.REQUEST_ENTITY_TOO_LARGE,
                                    "Tệp vượt quá giới hạn upload " + (MAX_UPLOAD_BYTES / (1024 * 1024)) + " MB.");
                        }
                        out.write(buffer, 0, n);
                    }
                }
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempFile);
            }

            JsonObjectBuilder uploadResp = Json.createObjectBuilder()
                    .add("uploaded", true)
                    .add("fileName", safeName)
                    .add("sizeBytes", totalBytes)
                    .add("category", categorize(getExtension(safeName)))
                    .add("suggestedMode", suggestPackMode(getExtension(safeName)));
            addLocationFields(uploadResp, target, sharedDir);
            return Response.ok(uploadResp.build()).build();
        } catch (IllegalArgumentException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi lưu tệp upload: " + e.getMessage());
        }
    }

    @POST
    @Path("pack")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response packOrSplit(String body) {
        try {
            JsonObject req = parseJsonObject(body);
            String sourceName = sanitizeFileName(req.getString("fileName", ""));
            String mode = req.getString("mode", "pack").trim().toLowerCase(Locale.ROOT);
            String secretKey = req.getString("secretKey", VideoCipherService.DEFAULT_SECRET_KEY);
            boolean keepTempParts = req.getBoolean("keepTempParts", false);
            boolean sendTcpLog = req.getBoolean("sendTcpLog", false);
            boolean broadcastMulticast = req.getBoolean("broadcastMulticast", false);
            String requestedOutput = req.getString("outputName", "").trim();
            String chunkStrategy = req.getString("chunkStrategy", "auto").trim().toLowerCase(Locale.ROOT);

            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path sourcePath = resolveExistingFile(sharedDir, sourceName);
            long sourceSize = Files.size(sourcePath);

            boolean effectiveStreaming = switch (chunkStrategy) {
                case "streaming" -> !keepTempParts;
                case "physical" -> false;
                default -> !keepTempParts && sourceSize > VideoCipherService.AUTO_STREAMING_THRESHOLD_BYTES;
            };

            VideoCipherService cipherService = new VideoCipherService(sharedDir);
            java.nio.file.Path outputPath;
            if (!requestedOutput.isEmpty()) {
                outputPath = sharedDir.resolve(sanitizeFileName(requestedOutput)).normalize();
            } else if ("binary".equals(mode)) {
                outputPath = cipherService.resolveDefaultReconstructedPath(sourcePath);
            } else {
                outputPath = cipherService.resolveDefaultVaultPath(sourcePath);
            }

            long startNanos = System.nanoTime();
            TransferResult result = "binary".equals(mode)
                    ? cipherService.splitAndMergeFile(sourcePath, outputPath, keepTempParts, effectiveStreaming)
                    : cipherService.packVideoToVault(sourcePath, outputPath, secretKey, keepTempParts, effectiveStreaming);
            double elapsedMs = round2((System.nanoTime() - startNanos) / 1_000_000.0);
            double throughputMBps = elapsedMs > 0.0
                    ? round2((result.getTotalBytes() / (1024.0 * 1024.0)) / (elapsedMs / 1000.0))
                    : 0.0;

            FileChecksums checksums = TcpKeyLogClient.computeFileChecksums(result.getOutputPath());
            String outputFileName = result.getOutputFileName();
            String encodedName = urlEncode(outputFileName);

            JsonArrayBuilder logs = Json.createArrayBuilder();
            for (String line : result.getLogs()) {
                logs.add(line);
            }

            JsonObjectBuilder resp = Json.createObjectBuilder()
                    .add("mode", "binary".equals(mode) ? "binary" : "pack")
                    .add("chunkSizeBytes", VideoCipherService.CHUNK_SIZE)
                    .add("sourceFileName", sourceName)
                    .add("sourceSizeBytes", sourceSize)
                    .add("outputFileName", outputFileName)
                    .add("totalParts", result.getTotalParts())
                    .add("totalBytes", result.getTotalBytes())
                    .add("sizeMatchesSource", result.getTotalBytes() == sourceSize)
                    .add("xorApplied", result.isXorApplied())
                    .add("completed", result.isCompleted())
                    .add("tempPartsCleaned", result.isTempPartsCleaned())
                    .add("chunkStrategy", result.isStreamingMode() ? "STREAMING_100B" : "PHYSICAL_PARTS")
                    .add("throughputMBps", throughputMBps)
                    .add("elapsedMs", elapsedMs)
                    .add("vaultMd5", checksums.md5())
                    .add("vaultCrc32", checksums.crc32())
                    .add("downloadUrl", "resources/cipher/download/" + encodedName)
                    .add("logs", logs);
            addLocationFields(resp, result.getOutputPath(), sharedDir);

            if (result.hasCleanupWarning()) {
                resp.add("cleanupWarning", result.getCleanupWarning());
            } else {
                resp.addNull("cleanupWarning");
            }

            if (sendTcpLog && result.isXorApplied()) {
                JsonObjectBuilder tcpJson = Json.createObjectBuilder();
                try {
                    TcpKeyLogClient client = new TcpKeyLogClient(
                            TcpKeyLogServer.resolveEnvClientHost(),
                            TcpKeyLogServer.resolveEnvPort());
                    TcpSendResult tcpResult = client.sendKeyLog(
                            outputFileName,
                            secretKey,
                            result.getTotalBytes(),
                            "PACKED_OK",
                            checksums.md5(),
                            checksums.crc32(),
                            false);
                    tcpJson.add("ok", tcpResult.acknowledged())
                            .add("status", tcpResult.status())
                            .add("serverResponse", tcpResult.serverResponse() != null ? tcpResult.serverResponse() : "")
                            .add("roundTripMs", tcpResult.roundTripMs());
                } catch (Exception tcpErr) {
                    tcpJson.add("ok", false)
                            .add("error", tcpErr.getMessage() != null ? tcpErr.getMessage() : "TCP error");
                }
                resp.add("tcpResult", tcpJson);
            }

            if (broadcastMulticast && result.isXorApplied()) {
                JsonObjectBuilder mcJson = Json.createObjectBuilder();
                try {
                    String alertMsg = "PHIM MOI: " + outputFileName + " da san sang giai ma!";
                    BroadcastResult mcRes = MulticastAlertService.getInstance().broadcastAlert(alertMsg);
                    mcJson.add("ok", true)
                            .add("group", mcRes.groupIp() + ":" + mcRes.port())
                            .add("message", mcRes.message())
                            .add("bytes", mcRes.byteLength())
                            .add("packets", mcRes.packetsSent());
                } catch (Exception mcErr) {
                    mcJson.add("ok", false)
                            .add("error", mcErr.getMessage() != null ? mcErr.getMessage() : "Multicast error");
                }
                resp.add("multicastResult", mcJson);
            }

            return Response.ok(resp.build()).build();
        } catch (IllegalArgumentException | JsonException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi xử lý đóng gói video: " + e.getMessage());
        }
    }

    @POST
    @Path("decode")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response decodeVault(String body) {
        try {
            JsonObject req = parseJsonObject(body);
            String vaultName = sanitizeFileName(req.getString("fileName", ""));
            String secretKey = req.getString("secretKey", VideoCipherService.DEFAULT_SECRET_KEY);
            boolean requireRmi = req.getBoolean("requireRmi", true);
            String requestedOutput = req.getString("outputName", "").trim();

            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path vaultPath = resolveExistingFile(sharedDir, vaultName);
            long inputSize = Files.size(vaultPath);

            String rmiHost = RmiCopyrightServer.resolveEnvRmiHost();
            int rmiPort = RmiCopyrightServer.resolveEnvRmiPort();
            String rmiResponse = null;
            double rmiElapsedMs = 0.0;
            boolean rmiAuthorized = false;

            if (requireRmi) {
                long rmiStart = System.nanoTime();
                try {
                    boolean autoStart = CineVaultM56LifecycleListener.shouldAutoStartRmi();
                    rmiResponse = RmiCopyrightServer.callRemoteSayHello(rmiHost, rmiPort, autoStart);
                    rmiElapsedMs = round2((System.nanoTime() - rmiStart) / 1_000_000.0);
                    rmiAuthorized = true;
                    if (!RmiCopyrightServer.isEmbeddedRunning()) {
                        RmiCopyrightServer.recordExternalLog(rmiResponse);
                    }
                } catch (Exception rmiErr) {
                    return error(Response.Status.SERVICE_UNAVAILABLE,
                            "Xác thực bản quyền RMI (" + rmiHost + ":" + rmiPort + ") thất bại: "
                                    + (rmiErr.getMessage() != null ? rmiErr.getMessage() : rmiErr.getClass().getSimpleName()));
                }
            }

            VideoCipherService cipherService = new VideoCipherService(sharedDir);
            java.nio.file.Path outputPath = !requestedOutput.isEmpty()
                    ? sharedDir.resolve(sanitizeFileName(requestedOutput)).normalize()
                    : cipherService.resolveDefaultDecodedPath(vaultPath);

            long startNanos = System.nanoTime();
            DecodeResult decoded = cipherService.decodeVaultToVideo(vaultPath, outputPath, secretKey);
            double elapsedMs = round2((System.nanoTime() - startNanos) / 1_000_000.0);

            String outputFileName = decoded.getOutputFileName();
            String encodedName = urlEncode(outputFileName);

            JsonArrayBuilder logs = Json.createArrayBuilder();
            if (rmiAuthorized && rmiResponse != null) {
                logs.add("[RMI] " + rmiResponse);
            }
            for (String line : decoded.getLogs()) {
                logs.add(line);
            }

            JsonObjectBuilder decodeResp = Json.createObjectBuilder()
                    .add("rmiRequired", requireRmi)
                    .add("rmiAuthorized", rmiAuthorized)
                    .add("rmiEndpoint", rmiHost + ":" + rmiPort)
                    .add("rmiResponse", rmiResponse != null ? rmiResponse : "")
                    .add("rmiExactLog", RmiCopyrightServer.REMOTE_CALLED_MESSAGE)
                    .add("rmiElapsedMs", rmiElapsedMs)
                    .add("inputVaultName", vaultName)
                    .add("inputSizeBytes", inputSize)
                    .add("outputFileName", outputFileName)
                    .add("totalParts", decoded.getTotalParts())
                    .add("totalBytes", decoded.getTotalBytes())
                    .add("sizeMatchesInput", decoded.getTotalBytes() == inputSize)
                    .add("completed", decoded.isCompleted())
                    .add("elapsedMs", elapsedMs)
                    .add("streamUrl", "resources/cipher/stream/" + encodedName)
                    .add("downloadUrl", "resources/cipher/download/" + encodedName)
                    .add("logs", logs);
            addLocationFields(decodeResp, decoded.getOutputPath(), sharedDir);
            return Response.ok(decodeResp.build()).build();
        } catch (IllegalArgumentException | JsonException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi giải mã .vault: " + e.getMessage());
        }
    }

    @GET
    @Path("download/{fileName}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    public Response downloadFile(@PathParam("fileName") String rawFileName) {
        try {
            String safeName = sanitizeFileName(rawFileName);
            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path file = resolveExistingFile(sharedDir, safeName);
            long size = Files.size(file);

            StreamingOutput stream = out -> Files.copy(file, out);
            return Response.ok(stream, detectMimeType(safeName))
                    .header("Content-Disposition", "attachment; filename=\"" + safeName + "\"")
                    .header("Content-Length", size)
                    .build();
        } catch (IllegalArgumentException e) {
            return error(Response.Status.NOT_FOUND, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @GET
    @Path("stream/{fileName}")
    public Response streamMedia(
            @PathParam("fileName") String rawFileName,
            @HeaderParam("Range") String rangeHeader) {
        try {
            String safeName = sanitizeFileName(rawFileName);
            java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
            java.nio.file.Path file = resolveExistingFile(sharedDir, safeName);
            long fileLength = Files.size(file);
            String mimeType = detectMimeType(safeName);

            if (rangeHeader == null || rangeHeader.isBlank() || !rangeHeader.startsWith("bytes=")) {
                StreamingOutput full = out -> Files.copy(file, out);
                return Response.ok(full, mimeType)
                        .header("Accept-Ranges", "bytes")
                        .header("Content-Length", fileLength)
                        .build();
            }

            String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
            long start;
            long end;
            int dash = spec.indexOf('-');
            if (dash < 0) {
                return Response.status(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header("Content-Range", "bytes */" + fileLength).build();
            }
            String startStr = spec.substring(0, dash).trim();
            String endStr = spec.substring(dash + 1).trim();
            if (startStr.isEmpty()) {
                long suffix = Long.parseLong(endStr);
                start = Math.max(0, fileLength - suffix);
                end = fileLength - 1;
            } else {
                start = Long.parseLong(startStr);
                end = endStr.isEmpty() ? fileLength - 1 : Math.min(fileLength - 1, Long.parseLong(endStr));
            }
            if (start < 0 || start >= fileLength || start > end) {
                return Response.status(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header("Content-Range", "bytes */" + fileLength).build();
            }

            long contentLength = end - start + 1;
            StreamingOutput partial = out -> {
                try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                    raf.seek(start);
                    byte[] buffer = new byte[STREAM_BUFFER_SIZE];
                    long remaining = contentLength;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buffer.length, remaining);
                        int read = raf.read(buffer, 0, toRead);
                        if (read < 0) {
                            break;
                        }
                        out.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
            };
            return Response.status(Response.Status.PARTIAL_CONTENT)
                    .type(mimeType)
                    .entity(partial)
                    .header("Accept-Ranges", "bytes")
                    .header("Content-Range", "bytes " + start + "-" + end + "/" + fileLength)
                    .header("Content-Length", contentLength)
                    .build();
        } catch (NumberFormatException e) {
            return Response.status(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE).build();
        } catch (IllegalArgumentException e) {
            return error(Response.Status.NOT_FOUND, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    private static java.nio.file.Path resolveExistingFile(java.nio.file.Path sharedDir, String safeName) {
        java.nio.file.Path resolved = sharedDir.resolve(safeName).normalize();
        if (!resolved.startsWith(sharedDir) || !Files.isRegularFile(resolved)) {
            throw new IllegalArgumentException("Không tìm thấy tệp trong shared_data: " + safeName);
        }
        return resolved;
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Tên tệp không được để trống.");
        }
        String trimmed = raw.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String base = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        if (base.isEmpty() || base.equals(".") || base.equals("..") || base.contains("..")
                || base.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Tên tệp không hợp lệ: " + raw);
        }
        return base;
    }

    private static String getExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String categorize(String ext) {
        return switch (ext) {
            case "mp4", "mkv", "webm", "mov", "avi" -> "video";
            case "vault", "gz" -> "vault";
            case "png", "jpg", "jpeg", "webp", "gif" -> "image";
            case "pdf" -> "pdf";
            case "csv", "json", "xml", "txt" -> "data";
            default -> "other";
        };
    }

    private static String detectMimeType(String fileName) {
        return switch (getExtension(fileName)) {
            case "mp4" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mkv" -> "video/x-matroska";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "pdf" -> "application/pdf";
            case "csv" -> "text/csv; charset=UTF-8";
            case "json" -> "application/json; charset=UTF-8";
            case "xml" -> "application/xml; charset=UTF-8";
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    private static JsonObject parseJsonObject(String body) {
        try (var reader = Json.createReader(new StringReader(body == null || body.isBlank() ? "{}" : body))) {
            return reader.readObject();
        }
    }

    private static String urlEncode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static void addLocationFields(
            JsonObjectBuilder builder,
            java.nio.file.Path filePath,
            java.nio.file.Path sharedDir
    ) {
        java.nio.file.Path normalizedFile = filePath.toAbsolutePath().normalize();
        java.nio.file.Path normalizedDir = sharedDir.toAbsolutePath().normalize();
        String fileName = normalizedFile.getFileName().toString();
        String relativePath = "shared_data/" + fileName;
        String envHostDir = System.getenv("HOST_SHARED_DATA_DIR");
        String storageMode = resolveStorageMode(normalizedDir, envHostDir);
        String hostPathHint;
        if (envHostDir != null && !envHostDir.isBlank()) {
            String trimmed = envHostDir.trim();
            String sep = trimmed.contains("\\") ? "\\" : "/";
            hostPathHint = (trimmed.endsWith("/") || trimmed.endsWith("\\"))
                    ? trimmed + fileName
                    : trimmed + sep + fileName;
        } else if ("DOCKER_MOUNT".equals(storageMode)) {
            hostPathHint = relativePath;
        } else {
            hostPathHint = normalizedFile.toString();
        }
        builder.add("outputPath", normalizedFile.toString())
                .add("relativePath", relativePath)
                .add("sharedDataDir", normalizedDir.toString())
                .add("storageMode", storageMode)
                .add("hostPathHint", hostPathHint);
    }

    private static String resolveStorageMode(java.nio.file.Path sharedDir, String envHostDir) {
        if (envHostDir != null && !envHostDir.isBlank()) {
            return "DOCKER_MOUNT";
        }
        String unixPath = sharedDir.toAbsolutePath().normalize().toString().replace('\\', '/');
        return "/app/shared_data".equals(unixPath) ? "DOCKER_MOUNT" : "LOCAL_FS";
    }

    private static int countTempSubdirs(java.nio.file.Path sharedDir) {
        java.nio.file.Path tempRoot = sharedDir.resolve("tmp").normalize();
        if (!tempRoot.startsWith(sharedDir) || !Files.isDirectory(tempRoot, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(tempRoot)) {
            for (java.nio.file.Path entry : entries) {
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    count++;
                }
            }
        } catch (IOException ignored) {
        }
        return count;
    }

    private static String suggestPackMode(String ext) {
        return switch (ext) {
            case "vault" -> "decode";
            case "png", "jpg", "jpeg", "webp", "gif", "pdf" -> "binary";
            default -> "pack";
        };
    }

    private static Response error(Response.Status status, String message) {
        return Response.status(status)
                .entity(Json.createObjectBuilder()
                        .add("error", message != null ? message : "Yêu cầu không hợp lệ")
                        .build())
                .build();
    }
}
