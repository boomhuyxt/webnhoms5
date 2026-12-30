package com.cinevault.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Bài 4 và 5. Đọc request có giới hạn, trả JSON, tài nguyên giao diện hoặc một khoảng byte của phim. */
public final class HttpIO {
    private static final Gson GSON = new Gson();
    private static final List<String> LESSONS = List.of(
            "cau1/phim", "cau2/nhan-su", "cau3/suat-tai", "cau4/tcp", "cau4/chat", "cau5/multicast", "cau6/rmi");

    private HttpIO() {}

    /** Ghép giao diện của sáu câu một lần khi khởi động, giữ nguyên đường dẫn #cau1 đến #cau6. */
    static byte[] dashboard() throws IOException {
        String page = html("index.html");
        for (String lesson : LESSONS) {
            String file = lesson + ".html";
            String marker = "<!-- " + file + " -->";
            if (!page.contains(marker)) throw new IOException("Thiếu vị trí " + file + " trong index.html");
            page = page.replace(marker, html(file).stripTrailing());
        }
        return page.getBytes(UTF_8);
    }

    private static String html(String file) throws IOException {
        try (var in = HttpIO.class.getResourceAsStream("/web/" + file)) {
            if (in == null) throw new IOException("Thiếu tệp giao diện " + file);
            return new String(in.readAllBytes(), UTF_8);
        }
    }

    public static byte[] body(HttpExchange e, int limit) throws IOException {
        byte[] bytes = e.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new IllegalArgumentException("Dữ liệu tải lên vượt dung lượng cho phép.");
        return bytes;
    }

    public static JsonObject json(HttpExchange e) throws IOException {
        String s = new String(body(e, 16384), UTF_8);
        if (s.isBlank()) return new JsonObject();
        var root = JsonParser.parseString(s);
        if (!root.isJsonObject()) throw new IllegalArgumentException("Cần gửi một đối tượng JSON.");
        return root.getAsJsonObject();
    }

    public static String text(JsonObject obj, String name) {
        if (!obj.has(name)) return "";
        var v = obj.get(name);
        if (!v.isJsonPrimitive()) throw new IllegalArgumentException("Trường " + name + " chưa hợp lệ.");
        return v.getAsString().strip();
    }

    static int number(JsonObject obj, String name, int fallback, int min, int max) {
        if (!obj.has(name)) return fallback;
        try {
            int n = Integer.parseInt(text(obj, name));
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("Giá trị " + name + " phải là số nguyên từ " + min + " đến " + max + ".");
    }

    public static String param(HttpExchange e, String key) {
        String query = e.getRequestURI().getRawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (pair.startsWith(key + "=")) return URLDecoder.decode(pair.substring(key.length() + 1), UTF_8);
            }
        }
        return "";
    }

    public static void ok(HttpExchange e, Object data) throws IOException {
        send(e, 200, "application/json; charset=UTF-8", GSON.toJson(data).getBytes(UTF_8));
    }

    public static void error(HttpExchange e, int status, String message) throws IOException {
        if (e.getResponseCode() < 0) send(e, status, "application/json; charset=UTF-8",
                GSON.toJson(Map.of("error", message)).getBytes(UTF_8));
    }

    static void send(HttpExchange e, int status, String type, byte[] bytes) throws IOException {
        e.getResponseHeaders().set("Content-Type", type);
        e.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
        boolean head = e.getRequestMethod().equals("HEAD");
        e.sendResponseHeaders(status, head || bytes.length == 0 ? -1 : bytes.length);
        if (!head && bytes.length > 0) e.getResponseBody().write(bytes);
    }

    static void asset(HttpExchange e, String path) throws IOException {
        String type = switch (path) {
            case "/css/cinevault.css", "/cau4/chat.css" -> "text/css; charset=UTF-8";
            case "/js/common.js", "/js/cinevault.js", "/js/do-dac.js", "/js/theme.js" -> "text/javascript; charset=UTF-8";
            case "/logo.svg" -> "image/svg+xml";
            case "/mau-tai-khoan.xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> LESSONS.stream().anyMatch(lesson -> path.equals("/" + lesson + ".js"))
                    ? "text/javascript; charset=UTF-8" : null;
        };
        if (type == null) {
            error(e, 404, "Không có đường dẫn này.");
            return;
        }
        try (var file = HttpIO.class.getResourceAsStream("/web" + path)) {
            if (file == null) {
                error(e, 404, "Thiếu tệp giao diện.");
                return;
            }
            if (path.endsWith(".xlsx")) attachment(e, "mau-tai-khoan.xlsx");
            send(e, 200, type, file.readAllBytes());
        }
    }

    private static void attachment(HttpExchange e, String name) {
        String encoded = URLEncoder.encode(name, UTF_8).replace("+", "%20");
        e.getResponseHeaders().set("Content-Disposition", "attachment; filename*=UTF-8''" + encoded);
    }

    public static void download(HttpExchange e, Path file, String name, String type) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            error(e, 404, "Chưa có tệp để tải.");
            return;
        }
        if (name != null) attachment(e, name);
        long size = Files.size(file);
        long start = 0, end = size - 1;
        var headers = e.getResponseHeaders();
        headers.set("Content-Type", type);
        headers.set("Accept-Ranges", "bytes");
        String range = e.getRequestHeaders().getFirst("Range");
        if (range != null) {
            try {
                if (!range.matches("bytes=[0-9]*-[0-9]*")) throw new NumberFormatException();
                String[] points = range.substring(6).split("-", -1);
                if (points[0].isEmpty()) {
                    start = Math.max(0, size - Long.parseLong(points[1]));
                } else {
                    start = Long.parseLong(points[0]);
                    if (!points[1].isEmpty()) end = Math.min(end, Long.parseLong(points[1]));
                }
                if (start > end || start >= size) throw new NumberFormatException();
                headers.set("Content-Range", "bytes " + start + "-" + end + "/" + size);
            } catch (NumberFormatException invalid) {
                headers.set("Content-Range", "bytes */" + size);
                e.sendResponseHeaders(416, -1);
                return;
            }
        }
        long left = end - start + 1;
        headers.set("Content-Length", Long.toString(left));
        boolean head = e.getRequestMethod().equals("HEAD");
        e.sendResponseHeaders(range == null ? 200 : 206, head || left == 0 ? -1 : left);
        if (head || left == 0) return;
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            in.skipNBytes(start);
            byte[] block = new byte[65536];
            while (left > 0) {
                int n = in.read(block, 0, (int) Math.min(block.length, left));
                if (n == -1) throw new IOException("Tệp đã bị thay đổi.");
                e.getResponseBody().write(block, 0, n);
                left -= n;
            }
        }
    }
}
