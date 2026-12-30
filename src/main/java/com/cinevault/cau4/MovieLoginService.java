package com.cinevault.cau4;

import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Bài 6 và 8. Mỗi lệnh dùng một Socket. Phiên do máy chủ TCP kiểm tra và thu hồi. */
final class MovieLoginService {
    @FunctionalInterface
    interface Verifier {
        boolean authenticate(String username, char[] password) throws SQLException;
    }

    static final String REQUIRED = "NACK|LOGIN_REQUIRED";
    static final long TIMEOUT_MS = Duration.ofMinutes(30).toMillis();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> sessions = new LinkedHashMap<>();
    private final Verifier verifier;
    private final Clock clock;

    MovieLoginService(Verifier verifier, Clock clock) {
        this.verifier = verifier;
        this.clock = clock;
    }

    String login(String user64, String password64) {
        byte[] bytes = null;
        char[] password = null;
        try {
            var decoder = Base64.getDecoder();
            String user = new String(decoder.decode(user64), StandardCharsets.UTF_8).strip();
            bytes = decoder.decode(password64);
            CharBuffer decoded = StandardCharsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes));
            password = new char[decoded.remaining()];
            decoded.get(password);
            if (decoded.hasArray()) Arrays.fill(decoded.array(), '\0');
            if (!verifier.authenticate(user, password)) return "NACK|LOGIN_FAILED";
            return "ACK|LOGIN|" + create();
        } catch (IllegalArgumentException e) {
            return "NACK|LOGIN_FAILED";
        } catch (SQLException e) {
            return "NACK|Không kết nối được MySQL. Hãy kiểm tra dịch vụ db.";
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    private synchronized String create() {
        long now = clock.millis();
        sessions.values().removeIf(until -> until <= now);
        if (sessions.size() >= 512) sessions.remove(sessions.keySet().iterator().next());
        byte[] id = new byte[32];
        random.nextBytes(id);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(id);
        sessions.put(token, now + TIMEOUT_MS);
        return token;
    }

    synchronized boolean active(String token) {
        long now = clock.millis();
        if (sessions.getOrDefault(token, 0L) <= now) {
            sessions.remove(token);
            return false;
        }
        sessions.put(token, now + TIMEOUT_MS);
        return true;
    }

    synchronized void logout(String token) {
        sessions.remove(token);
    }
}
