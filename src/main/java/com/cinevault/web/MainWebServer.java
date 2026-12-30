package com.cinevault.web;

import com.cinevault.benchmark.FormatBenchmark;
import com.cinevault.benchmark.GzipBatchBenchmark;
import com.cinevault.cau1.MovieFiles;
import com.cinevault.cau2.DBAccess;
import com.cinevault.cau2.NhanSu;
import com.cinevault.cau3.DownloadSlotSyncService;
import com.cinevault.cau4.MovieTcpBridge;
import com.cinevault.cau4.TcpKeyLogClient;
import com.cinevault.cau4.TcpKeyLogServer;
import com.cinevault.cau5.MulticastAlertService;
import com.cinevault.cau6.RmiCopyrightClient;
import com.cinevault.cau6.RmiCopyrightServer;
import com.cinevault.cau6.RmiWorker;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Executors;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.cinevault.web.HttpIO.*;

/** Mục 4 đặc tả. Một HttpServer của JDK nối 6 bài thực hành và tab đo đạc với giao diện web. */
public final class MainWebServer {
    private final DBAccess database = new DBAccess();
    private final Path shared = TcpKeyLogServer.resolveSharedDataDir();
    private final MovieFiles films = new MovieFiles(shared);
    private final NhanSu staff = new NhanSu(shared, database);
    private final MulticastAlertService group = MulticastAlertService.getInstance();
    private final byte[] index;

    public MainWebServer() throws IOException {
        index = HttpIO.dashboard();
    }

    public static void main(String[] args) throws Exception {
        var app = new MainWebServer();
        Files.createDirectories(app.shared);
        app.database.initialize();
        int port = Integer.parseInt(System.getenv().getOrDefault("WEB_PORT", "8080"));
        String bind = System.getenv().getOrDefault("WEB_BIND", "127.0.0.1");
        HttpServer server = HttpServer.create(new InetSocketAddress(bind, port), 32);
        var pool = Executors.newFixedThreadPool(16);
        server.setExecutor(pool);
        server.createContext("/", app::handle);
        // Docker chạy TCP ở container riêng. Có thể chạy cùng JVM khi học trên NetBeans.
        TcpKeyLogServer local = new TcpKeyLogServer("127.0.0.1", TcpKeyLogServer.resolveEnvPort(),
                TcpKeyLogServer.resolveDefaultLogFile());
        if (!System.getenv().containsKey("TCP_LOG_HOST")) local.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            pool.shutdownNow();
            app.group.stopListeners();
            local.stop();
        }));
        server.start();
        System.out.println("CineVault Transfer · HttpServer " + bind + ":" + port);
    }

    void handle(HttpExchange e) throws IOException {
        try (e) {
            var response = e.getResponseHeaders();
            response.set("Cache-Control", "no-store");
            response.set("X-Content-Type-Options", "nosniff");
            response.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
            response.set("Referrer-Policy", "no-referrer");
            String path = e.getRequestURI().getPath();
            try {
                switch (e.getRequestMethod()) {
                    case "GET", "HEAD" -> get(e, path);
                    case "POST" -> {
                        var headers = e.getRequestHeaders();
                        String origin = headers.getFirst("Origin");
                        if ("cross-site".equals(headers.getFirst("Sec-Fetch-Site"))
                                || origin != null && !headers.getFirst("Host").equalsIgnoreCase(URI.create(origin).getAuthority())) {
                            error(e, 403, "Hãy gửi yêu cầu từ trang CineVault.");
                        } else post(e, path);
                    }
                    default -> error(e, 405, "Phương thức không được hỗ trợ.");
                }
            } catch (JsonParseException badJson) {
                error(e, 400, "Dữ liệu JSON không hợp lệ.");
            } catch (IllegalArgumentException invalid) {
                error(e, 400, invalid.getMessage() == null ? "Dữ liệu không hợp lệ." : invalid.getMessage());
            } catch (SQLException sql) {
                error(e, 503, "Không thể truy cập bảng tài khoản trong MySQL.");
            } catch (Exception failure) {
                if (e.getResponseCode() < 0) {
                    System.err.println("CineVault " + path + " · " + failure.getClass().getSimpleName());
                    error(e, 503, "Chưa xử lý được yêu cầu. Hãy kiểm tra kết nối Docker và dịch vụ đang dùng.");
                }
            }
        }
    }

    private void get(HttpExchange e, String path) throws Exception {
        if (path.startsWith("/resources/cipher/download/")) {
            String name = path.substring("/resources/cipher/download/".length());
            download(e, films.source(name), name, "application/octet-stream");
        } else if (path.startsWith("/resources/cipher/stream/")) {
            films.stream(e, path.substring("/resources/cipher/stream/".length()));
        } else if (path.startsWith("/resources/employees/export/")) {
            staff.export(e, path.substring("/resources/employees/export/".length()));
        } else switch (path) {
            case "/", "/index.html" -> send(e, 200, "text/html; charset=UTF-8", index);
            case "/movie-tcp" -> send(e, 200, "text/plain; charset=UTF-8", "ACK|LOGIN_REQUIRED\n".getBytes(UTF_8));
            case "/resources/db" -> ok(e, Map.of("status", "connected", "database", database.checkConnection()));
            case "/resources/cipher/files" -> ok(e, Map.of("files", films.list()));
            case "/resources/employees" -> ok(e, Map.of("employees", staff.listMasked()));
            case "/resources/tcp-log/logs" -> ok(e, TcpKeyLogServer.readRecentLogsFromFile(
                    TcpKeyLogServer.resolveDefaultLogFile(), 100));
            case "/resources/multicast" -> ok(e, multicastStatus());
            case "/resources/rmi" -> ok(e, Map.of("logs", RmiCopyrightServer.getServerLogs(),
                    "calls", RmiCopyrightServer.getCallCount(), "host", RmiCopyrightServer.resolveEnvRmiHost(),
                    "port", RmiCopyrightServer.resolveEnvRmiPort()));
            default -> asset(e, path);
        }
    }

    private void post(HttpExchange e, String path) throws Exception {
        switch (path) {
            case "/movie-tcp" -> {
                String command = new String(body(e, 4096), UTF_8);
                e.getResponseHeaders().set("Content-Type", "application/octet-stream");
                e.sendResponseHeaders(200, 0);
                MovieTcpBridge.forward(TcpKeyLogServer.resolveEnvClientHost(), TcpKeyLogServer.resolveEnvPort(),
                        command, e.getResponseBody());
            }
            case "/resources/accounts/import" -> staff.importExcel(e);
            case "/resources/employees" -> ok(e, staff.add(e));
            case "/resources/cipher/upload" -> ok(e, films.upload(param(e, "fileName"), e.getRequestBody()));
            case "/resources/cipher/pack" -> ok(e, films.pack(json(e)));
            case "/resources/cipher/decode" -> ok(e, films.decode(json(e)));
            case "/resources/slots/compare" -> ok(e, compare(json(e)));
            case "/resources/tcp-log/text" -> {
                var data = json(e);
                if (!data.has("message") || !data.get("message").isJsonPrimitive()) {
                    throw new IllegalArgumentException("Hãy nhập nội dung cần gửi.");
                }
                ok(e, Map.of("reply", new TcpKeyLogClient().sendText(data.get("message").getAsString())));
            }
            case "/resources/tcp-log/send" -> {
                JsonObject data = json(e);
                var file = films.vault(text(data, "fileName"));
                boolean corrupt = "true".equals(text(data, "simulateCorruption"));
                var result = new TcpKeyLogClient().sendKeyLogFromFile(file, MovieFiles.key(data), "PACKED_OK", corrupt);
                ok(e, result);
            }
            case "/resources/multicast/start" -> { group.startListeners(); ok(e, multicastStatus()); }
            case "/resources/multicast/stop" -> { group.stopListeners(); ok(e, multicastStatus()); }
            case "/resources/multicast/send" -> {
                String message = text(json(e), "message");
                if (message.isBlank() || message.length() > 500) {
                    throw new IllegalArgumentException("Thông báo cần từ 1 đến 500 ký tự.");
                }
                group.broadcastAlert(message);
                ok(e, multicastStatus());
            }
            case "/resources/rmi/hello" -> ok(e, Map.of("message", RmiCopyrightClient.sayHello(), "logs", RmiCopyrightServer.getServerLogs()));
            case "/resources/rmi/verify" -> {
                var data = json(e);
                ok(e, RmiWorker.verify(films.vault(text(data, "fileName")),
                        number(data, "chunkSize", 65536, 1024, 1048576)));
            }
            case "/resources/benchmarks/format" -> ok(e, formats(json(e)));
            case "/resources/benchmarks/gzip-batch" -> ok(e, gzip(json(e)));
            default -> error(e, 404, "Không có đường dẫn này.");
        }
    }

    private Map<String, Object> multicastStatus() {
        return Map.of("group", group.getGroupIp(), "port", group.getPort(), "running", group.isRunning(),
                "nodes", group.getNodeStatuses(), "sent", group.getBroadcastCount(), "logs", group.getAllLogs());
    }

    private synchronized Object compare(JsonObject data) {
        return DownloadSlotSyncService.compareAllModes(number(data, "initialSlots", 10, 1, 100),
                number(data, "requesterCount", 50, 1, 200), number(data, "delayMillis", 5, 0, 50),
                number(data, "poolSize", 16, 1, 64));
    }

    private synchronized Object formats(JsonObject data) throws IOException, SQLException {
        int count = number(data, "recordCount", 1000, 0, 10000);
        int runs = number(data, "measuredRuns", 5, 1, 20);
        var benchmark = new FormatBenchmark();
        if (count == 0) {
            var records = staff.list();
            if (records.isEmpty()) throw new IllegalArgumentException("Hãy nhập nhân sự ở câu 2 hoặc chọn dữ liệu mẫu.");
            return benchmark.measureEmployees(records, 1, runs, shared.resolve("tmp"));
        }
        return benchmark.runBenchmark(count, 1, runs, shared.resolve("tmp"), false);
    }

    private synchronized Object gzip(JsonObject data) throws IOException {
        var input = films.vault(text(data, "fileName"));
        // Dùng cùng hệ tệp cho cả đọc và ghi. Loại chi phí đọc volume Windows của Docker khỏi phép đo.
        Path work = Files.createTempDirectory("cinevault-io-");
        Path sample = work.resolve(input.getFileName());
        try {
            Files.copy(input, sample);
            var result = new GzipBatchBenchmark().runBenchmark(sample, work, 1,
                    number(data, "measuredRuns", 5, 1, 10), 65536, 65536);
            return Map.of("gzip", result.gzipMetrics(), "batch", result.batchIoMetrics(), "environment", result.environment(),
                    "warmupRuns", result.warmupRuns(), "measuredRuns", result.measuredRuns());
        } finally {
            Files.deleteIfExists(sample);
            Files.deleteIfExists(work);
        }
    }
}
