package com.mycompany.webnhoms5.resources;

import com.cinevault.net.TcpKeyLogClient;
import com.cinevault.net.TcpKeyLogClient.TcpSendResult;
import com.cinevault.net.TcpKeyLogServer;
import com.cinevault.net.TcpKeyLogServer.LogSnapshot;
import com.mycompany.webnhoms5.lifecycle.TcpLogServerLifecycleListener;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonValue;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * REST API cho Module 4: Gửi Key giải mã &amp; Checksum MD5/CRC32 qua TCP Socket
 * và đọc Live Log từ {@code server_log.txt}.
 */
@Path("tcp-log")
@Produces(MediaType.APPLICATION_JSON)
public class TcpKeyLogResource {

    @GET
    @Path("status")
    public Response getStatus() {
        TcpKeyLogServer server = TcpLogServerLifecycleListener.getActiveServer();
        java.nio.file.Path logPath = server != null
                ? server.getLogFilePath()
                : TcpKeyLogServer.resolveDefaultLogFile();
        LogSnapshot snapshot = server != null
                ? server.readRecentLogs(1)
                : TcpKeyLogServer.readRecentLogsFromFile(logPath, 1);

        JsonArrayBuilder sharedFiles = Json.createArrayBuilder();
        java.nio.file.Path sharedDir = TcpKeyLogServer.resolveSharedDataDir();
        if (Files.isDirectory(sharedDir)) {
            try (Stream<java.nio.file.Path> stream = Files.list(sharedDir)) {
                List<java.nio.file.Path> files = stream
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().equalsIgnoreCase("server_log.txt"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()))
                        .toList();
                for (java.nio.file.Path p : files) {
                    long size = 0L;
                    try {
                        size = Files.size(p);
                    } catch (IOException ignored) {
                        // keep 0 if unreadable
                    }
                    sharedFiles.add(Json.createObjectBuilder()
                            .add("name", p.getFileName().toString())
                            .add("sizeBytes", size));
                }
            } catch (IOException ignored) {
                // return empty list if directory cannot be listed
            }
        }

        JsonObject payload = Json.createObjectBuilder()
                .add("running", server != null && server.isRunning())
                .add("autostart", TcpLogServerLifecycleListener.isAutostartEnabled())
                .add("startupStatus", TcpLogServerLifecycleListener.getStartupStatus())
                .add("clientHost", TcpKeyLogServer.resolveEnvClientHost())
                .add("bindHost", server != null ? server.getBindHost() : TcpKeyLogServer.resolveEnvBindHost())
                .add("port", server != null ? server.getPort() : TcpKeyLogServer.resolveEnvPort())
                .add("logFileName", logPath.getFileName().toString())
                .add("logFilePath", logPath.toString())
                .add("fileSizeBytes", snapshot.fileSizeBytes())
                .add("totalLines", snapshot.totalLines())
                .add("lastModifiedMs", snapshot.lastModifiedMs())
                .add("totalMessagesReceived", server != null ? server.getTotalMessagesReceived() : 0L)
                .add("totalVerifiedOk", server != null ? server.getTotalVerifiedOk() : 0L)
                .add("totalChecksumMismatch", server != null ? server.getTotalChecksumMismatch() : 0L)
                .add("sharedFiles", sharedFiles)
                .build();
        return Response.ok(payload).build();
    }

    @POST
    @Path("send")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response sendKeyLog(String body) {
        try {
            JsonObject req = DownloadSlotResource.parseJsonObject(body);
            String fileName = DownloadSlotResource.readString(req, "fileName", "");
            String key = DownloadSlotResource.readString(req, "key", "");
            String status = DownloadSlotResource.readString(req, "status", "PACKED_OK");
            boolean useSharedFile = DownloadSlotResource.readBoolean(req, "useSharedFile", false);
            boolean simulateCorruption = DownloadSlotResource.readBoolean(req, "simulateCorruption", false);

            TcpKeyLogServer activeServer = TcpLogServerLifecycleListener.getActiveServer();
            String host = TcpKeyLogServer.resolveEnvClientHost();
            int port = (activeServer != null && activeServer.isRunning())
                    ? activeServer.getPort()
                    : TcpKeyLogServer.resolveEnvPort();

            TcpKeyLogClient client = new TcpKeyLogClient(host, port);
            TcpSendResult result;

            if (useSharedFile) {
                java.nio.file.Path resolved = resolveSafeSharedFile(fileName);
                result = client.sendKeyLogFromFile(resolved, key, status, simulateCorruption);
            } else {
                long sizeBytes = readLong(req, "sizeBytes", 0L);
                String vaultMd5 = DownloadSlotResource.readString(req, "vaultMd5", "N/A");
                String vaultCrc32 = DownloadSlotResource.readString(req, "vaultCrc32", "N/A");
                result = client.sendKeyLog(fileName, key, sizeBytes, status, vaultMd5, vaultCrc32, simulateCorruption);
            }

            JsonObjectBuilder builder = Json.createObjectBuilder()
                    .add("acknowledged", result.acknowledged())
                    .add("checksumValid", result.checksumValid())
                    .add("host", result.host())
                    .add("port", result.port())
                    .add("fileName", result.fileName())
                    .add("encryptionKey", result.encryptionKey())
                    .add("fileSizeBytes", result.fileSizeBytes())
                    .add("status", result.status())
                    .add("vaultMd5", result.vaultMd5())
                    .add("vaultCrc32", result.vaultCrc32())
                    .add("msgMd5", result.msgMd5())
                    .add("msgCrc32", result.msgCrc32())
                    .add("sentPayload", result.sentPayload())
                    .add("serverResponse", result.serverResponse())
                    .add("corruptedSimulation", result.corruptedSimulation())
                    .add("roundTripMs", result.roundTripMs());

            if (result.errorMessage() != null) {
                builder.add("errorMessage", result.errorMessage());
            } else {
                builder.addNull("errorMessage");
            }
            return Response.ok(builder.build()).build();
        } catch (IllegalArgumentException | JsonException e) {
            return errorResponse(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return errorResponse(Response.Status.BAD_REQUEST, e.getMessage());
        }
    }

    @GET
    @Path("logs")
    public Response getLogs(@QueryParam("limit") @DefaultValue("200") int limit) {
        TcpKeyLogServer server = TcpLogServerLifecycleListener.getActiveServer();
        LogSnapshot snapshot = server != null
                ? server.readRecentLogs(limit)
                : TcpKeyLogServer.readRecentLogsFromFile(TcpKeyLogServer.resolveDefaultLogFile(), limit);

        JsonArrayBuilder lines = Json.createArrayBuilder();
        for (String line : snapshot.lines()) {
            lines.add(line);
        }

        JsonObject payload = Json.createObjectBuilder()
                .add("logFilePath", snapshot.logFilePath())
                .add("fileSizeBytes", snapshot.fileSizeBytes())
                .add("totalLines", snapshot.totalLines())
                .add("lastModifiedMs", snapshot.lastModifiedMs())
                .add("lines", lines)
                .build();
        return Response.ok(payload).build();
    }

    @DELETE
    @Path("logs")
    public Response clearLogs() {
        try {
            TcpKeyLogServer server = TcpLogServerLifecycleListener.getActiveServer();
            if (server != null) {
                server.clearLogFile();
            } else {
                java.nio.file.Path logPath = TcpKeyLogServer.resolveDefaultLogFile();
                if (Files.exists(logPath)) {
                    Files.writeString(logPath, "", StandardCharsets.UTF_8);
                }
            }
            return Response.ok(Json.createObjectBuilder()
                    .add("cleared", true)
                    .build()).build();
        } catch (IOException e) {
            return errorResponse(Response.Status.INTERNAL_SERVER_ERROR, "Không thể xóa log: " + e.getMessage());
        }
    }

    private static java.nio.file.Path resolveSafeSharedFile(String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new IllegalArgumentException("Tên tệp trong shared_data không hợp lệ");
        }
        java.nio.file.Path baseDir = TcpKeyLogServer.resolveSharedDataDir().toAbsolutePath().normalize();
        java.nio.file.Path resolved = baseDir.resolve(fileName).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("Truy cập tệp ngoài thư mục shared_data bị từ chối");
        }
        if (!Files.isRegularFile(resolved)) {
            throw new IllegalArgumentException("Không tìm thấy tệp trong shared_data: " + fileName);
        }
        return resolved;
    }

    private static long readLong(JsonObject obj, String key, long defaultValue) {
        if (!obj.containsKey(key) || obj.isNull(key)) {
            return defaultValue;
        }
        JsonValue val = obj.get(key);
        if (val.getValueType() == JsonValue.ValueType.NUMBER) {
            return ((JsonNumber) val).longValueExact();
        }
        return Long.parseLong(obj.getString(key).trim());
    }

    private static Response errorResponse(Response.Status status, String message) {
        JsonObject err = Json.createObjectBuilder()
                .add("error", message != null ? message : "Yêu cầu không hợp lệ")
                .build();
        return Response.status(status).entity(err).build();
    }
}
