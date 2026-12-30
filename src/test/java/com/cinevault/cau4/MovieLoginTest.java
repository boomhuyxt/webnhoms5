package com.cinevault.cau4;

import com.cinevault.cau2.DBAccess.Account;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MovieLoginTest {
    private static final String USER = encode("client01");
    private static final String SECRET = encode("00|Việt");
    private static final MovieLoginService.Verifier VERIFY =
            (u, p) -> "client01".equals(u) && "00|Việt".equals(new String(p)) ? new Account(1, u) : null;

    private static String encode(String input) {
        return Base64.getEncoder().encodeToString(input.getBytes(UTF_8));
    }

    private static class TestClock extends Clock {
        long time;
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(time); }
    }

    @Test void sessionsAreDistinctExpireWhenIdleAndCanBeRevoked() {
        var clock = new TestClock();
        var service = new MovieLoginService(VERIFY, clock);
        assertEquals("NACK|LOGIN_FAILED", service.login(USER, "!!"));
        assertEquals("NACK|LOGIN_FAILED", service.login(USER, encode("bad")));
        String first = service.login(USER, SECRET).split("\\|")[2];
        String second = service.login(USER, SECRET).split("\\|")[2];
        assertNotEquals(first, second);
        clock.time += MovieLoginService.TIMEOUT_MS - 1;
        assertTrue(service.active(first));
        clock.time += 2;
        assertFalse(service.active(second));
        assertTrue(service.active(first));
        service.logout(first);
        assertFalse(service.active(first));
    }

    @Test void tcpRefusesUnidentifiedCommandsAndDoesNotLogSecrets(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("server_log.txt");
        var server = new TcpKeyLogServer("127.0.0.1", 0, log, VERIFY);
        server.start();
        try {
            int port = server.getPort();
            for (String request : List.of("LIST", "REQUEST|test.vault", "WATCH|test.vault|id|000000",
                    "LIST|unknown", "REQUEST|unknown|film.vault", "WATCH|unknown|film.vault|id|123456")) {
                assertEquals(MovieLoginService.REQUIRED, command(port, request));
            }
            String token = command(port, "LOGIN|" + USER + "|" + SECRET).split("\\|")[2];
            assertEquals("ACK|LIST", command(port, "LIST|" + token));
            assertEquals("ACK|LOGOUT", command(port, "LOGOUT|" + token));
            assertEquals(MovieLoginService.REQUIRED, command(port, "LIST|" + token));
            assertEquals("", Files.readString(log));
        } finally {
            server.stop();
        }
    }

    private static String command(int port, String payload) throws Exception {
        try (var socket = new Socket("127.0.0.1", port);
             var out = new PrintWriter(socket.getOutputStream(), true, UTF_8);
             var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8))) {
            socket.setSoTimeout(3000);
            out.println("MOVIE|" + payload);
            return in.readLine();
        }
    }
}
