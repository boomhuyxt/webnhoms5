package com.cinevault.web;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Kiểm tra gói giao diện bằng máy chủ thật trên cổng trống, không cần MySQL hay Docker. */
class DashboardTest {
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void eachLessonHasOneSectionAndALoadableScript() throws Exception {
        var web = new MainWebServer();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", web::handle);
        server.start();
        try {
            URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            String page = get(root, "text/html");
            assertEquals(page, get(root.resolve("index.html"), "text/html"));
            assertTrue(page.contains("id=\"theme-toggle\""));
            assertTrue(page.contains("src=\"js/theme.js\""));
            String themeScript = get(root.resolve("js/theme.js"), "text/javascript");
            assertTrue(themeScript.contains("cinevault-theme"));
            String css = get(root.resolve("css/cinevault.css"), "text/css");
            assertTrue(css.contains(":root[data-theme=\"light\"]"));
            String nav = get(root.resolve("js/cinevault.js"), "text/javascript");
            var names = List.of("phim", "nhan-su", "suat-tai", "tcp", "multicast", "rmi");
            for (int i = 0; i < names.size(); i++) {
                String id = "cau" + (i + 1);
                String section = "<section id=\"" + id + "\"";
                assertTrue(page.contains("href=\"#" + id + "\""), id);
                assertTrue(page.contains(section), id);
                assertEquals(page.indexOf(section), page.lastIndexOf(section), id);
                String script = id + "/" + names.get(i) + ".js";
                assertTrue(nav.contains("../" + script), script);
                assertFalse(get(root.resolve(script), "text/javascript").isBlank(), script);
            }
        } finally {
            server.stop(0);
        }
    }

    private String get(URI uri, String type) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
        var result = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, result.statusCode(), uri.toString());
        assertTrue(result.headers().firstValue("Content-Type").orElse("").startsWith(type), uri.toString());
        return result.body();
    }
}
