package com.cinevault.cau4;

import com.cinevault.cau2.DBAccess.Account;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Câu 4. Hộp thoại riêng giữa Server và từng tài khoản Client, tách khỏi server_log.txt. */
final class ChatService {
    private static final int MAX_ROOMS = 512;
    private static final int MAX_MESSAGES = 100;
    private static final long ONLINE_MS = 10_000;
    private static final String INVALID = "NACK|Lệnh chat không hợp lệ.";
    private final Map<Integer, Room> rooms = new LinkedHashMap<>(16, 0.75f, true);
    private long nextId = 1;

    private record Message(long id, long time, boolean server, String text) {}

    private static final class Room {
        final Account client;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        long lastSeen;
        long lastIncoming;

        Room(Account client) {
            this.client = client;
        }
    }

    // Chụp kết quả trong khóa chung, sau đó MovieRequestService mới ghi ra Socket.
    synchronized String handle(Account owner, String[] fields) {
        String action = fields[1];
        long now = System.currentTimeMillis();
        try {
            if (fields.length == 4 && ("CHAT".equals(action) || "SEND".equals(action))) {
                // Client không được tự khai mã người gửi hoặc người nhận.
                Room room = rooms.computeIfAbsent(owner.stt(), id -> new Room(owner));
                if (rooms.size() > MAX_ROOMS) rooms.remove(rooms.keySet().iterator().next());
                room.lastSeen = now;
                return "CHAT".equals(action) ? history(room, fields[3]) : send(room, false, fields[3], now);
            }
            if (!"root".equals(owner.username())) return "NACK|FORBIDDEN";
            if (fields.length == 3 && "PEERS".equals(action)) return peers(now);
            if (fields.length == 5 && ("THREAD".equals(action) || "REPLY".equals(action))) {
                Room room = rooms.get(Integer.parseInt(fields[3]));
                if (room == null) return "NACK|Client chưa kết nối với phòng chat.";
                return "THREAD".equals(action) ? history(room, fields[4]) : send(room, true, fields[4], now);
            }
        } catch (IllegalArgumentException | CharacterCodingException e) {
            return INVALID;
        }
        return INVALID;
    }

    private String send(Room room, boolean server, String encoded, long now) throws CharacterCodingException {
        String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getDecoder().decode(encoded))).toString().strip();
        if (text.isBlank() || text.length() > 500 || text.chars().anyMatch(Character::isISOControl)) {
            return "NACK|Nhập tin nhắn một dòng, từ 1 đến 500 ký tự.";
        }
        Message message = new Message(nextId++, now, server, text);
        if (!server) room.lastIncoming = message.id();
        room.messages.addLast(message);
        if (room.messages.size() > MAX_MESSAGES) room.messages.removeFirst();
        return "ACK|SENT|" + message.id();
    }

    private String history(Room room, String cursor) {
        long after = Long.parseLong(cursor);
        if (after < 0) return INVALID;
        StringJoiner result = new StringJoiner("\n").add("ACK|CHAT");
        for (Message m : room.messages) {
            if (m.id() > after) result.add("MSG|" + m.id() + "|" + m.time() + "|"
                    + (m.server() ? "SERVER" : "CLIENT") + "|" + encode(m.text()));
        }
        return result.add("END").toString();
    }

    private String peers(long now) {
        StringJoiner result = new StringJoiner("\n").add("ACK|PEERS");
        for (Room room : rooms.values()) {
            Message last = room.messages.peekLast();
            String preview = last == null ? "" : (last.server() ? "Bạn · " : "") + last.text();
            if (preview.codePointCount(0, preview.length()) > 72) {
                preview = preview.substring(0, preview.offsetByCodePoints(0, 72)) + "…";
            }
            result.add("PEER|" + room.client.stt() + "|" + encode(room.client.username()) + "|"
                    + (now - room.lastSeen < ONLINE_MS ? "1" : "0") + "|"
                    + (last == null ? 0 : last.id()) + "|" + room.lastIncoming + "|" + encode(preview));
        }
        return result.add("END").toString();
    }

    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(UTF_8));
    }
}
