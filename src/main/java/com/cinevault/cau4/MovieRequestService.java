package com.cinevault.cau4;

import com.cinevault.benchmark.GzipBatchBenchmark;
import com.cinevault.cau1.VideoCipherService;
import com.cinevault.cau3.DownloadSlotSyncService;
import com.cinevault.cau6.RmiCopyrightClient;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Các lệnh của app dùng chung Socket với M4, tách khỏi bản tin KEYLOG. */
final class MovieRequestService {
    private final TcpKeyLogServer server;
    private final Path directory;
    private final MovieLoginService sessions;
    private final ChatService chat = new ChatService();
    private final DownloadSlotSyncService slots = new DownloadSlotSyncService();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new LinkedHashMap<>();

    private record Ticket(String id, String name, long size, String crc, String session) {}

    MovieRequestService(TcpKeyLogServer server, MovieLoginService sessions) {
        this.server = server;
        this.sessions = sessions;
        directory = server.getLogFilePath().getParent();
    }

    void handle(String message, Socket socket, BufferedReader in, PrintWriter out, String client) throws IOException {
        String[] fields = message.split("\\|", -1);
        if (fields.length == 4 && "LOGIN".equals(fields[1])) {
            out.println(sessions.login(fields[2], fields[3]));
            return;
        }
        String action = fields[1];
        boolean polling = "CHAT".equals(action) || "PEERS".equals(action) || "THREAD".equals(action);
        var owner = fields.length < 3 ? null : sessions.owner(fields[2], !polling);
        if (owner == null) {
            out.println(MovieLoginService.REQUIRED);
            return;
        }
        String session = fields[2];
        if (polling || "SEND".equals(action) || "REPLY".equals(action)) {
            out.println(chat.handle(owner, fields));
        } else if (fields.length == 3 && "LOGOUT".equals(fields[1])) {
            sessions.logout(session);
            synchronized (this) {
                tickets.values().removeIf(ticket -> ticket.session().equals(session));
            }
            out.println("ACK|LOGOUT");
        } else if (fields.length == 3 && "LIST".equals(fields[1])) {
            list(out);
        } else if (fields.length == 4 && "REQUEST".equals(fields[1])) {
            String name = fields[3];
            if (!available(name)) {
                out.println("NACK|Phim không có trong kho. Hãy tải lại danh sách.");
                return;
            }
            Path file = directory.resolve(name);
            String crc = VaultProtocol.formatCrc32(VaultProtocol.computeFileCrc32(file));
            Ticket ticket = new Ticket(UUID.randomUUID().toString(), name, Files.size(file), crc, session);
            if (!log("MOVIE_REQUEST", client, ticket)) {
                out.println("NACK|Không ghi được nhật ký yêu cầu.");
                return;
            }
            out.println("ACK|KEY|" + name + "|" + ticket.id() + "|" + issueKey(ticket));
        } else if (fields.length == 6 && "WATCH".equals(fields[1])) {
            Ticket ticket;
            synchronized (this) {
                ticket = tickets.get(fields[5]);
            }
            if (ticket == null || !ticket.session().equals(session)
                    || !ticket.id().equals(fields[4]) || !ticket.name().equals(fields[3])) {
                out.println("NACK|Key không đúng với thư này hoặc đã hết hiệu lực.");
                return;
            }
            if (!slots.tryAcquireSynchronized(0)) {
                out.println("NACK|Cả 10 suất tải đang bận. Hãy thử lại sau.");
                return;
            }
            try {
                sendMovie(ticket, socket, in, out, client);
            } finally {
                slots.release();
            }
        } else {
            out.println("NACK|Lệnh xem phim không hợp lệ.");
        }
    }

    private void sendMovie(Ticket t, Socket socket, BufferedReader in, PrintWriter out, String client)
            throws IOException {
        Path file = directory.resolve(t.name());
        if (!available(t.name()) || Files.size(file) != t.size()
                || !VaultProtocol.formatCrc32(VaultProtocol.computeFileCrc32(file)).equals(t.crc())) {
            out.println("NACK|Phim đã đổi hoặc bị xóa. Hãy gửi yêu cầu mới.");
            return;
        }
        // M6 như bước giải mã trên web. Bản Docker gọi container RMI, bản Java dùng localhost.
        try {
            boolean auto = Boolean.parseBoolean(System.getenv().getOrDefault("RMI_AUTO_START", "true"));
            RmiCopyrightClient.callRemoteSayHello(auto);
        } catch (Exception e) {
            out.println("NACK|Không liên lạc được máy chủ bản quyền RMI. Hãy thử lại.");
            return;
        }
        String secret = packingKey(t);
        // Chủ đề 5. Gửi bản nén, kiểm tra CRC32 của gói gốc sau khi giải nén ở app.
        Path gzip = Files.createTempFile("cinevault-", ".vault.gz");
        try {
            GzipBatchBenchmark.gzipCompress(file, gzip, 65536);
            long wireSize = Files.size(gzip);
            String wireCrc = VaultProtocol.formatCrc32(VaultProtocol.computeFileCrc32(gzip));
            try (InputStream source = Files.newInputStream(gzip)) {
                out.println("ACK|VAULT|" + t.name() + "|" + t.size() + "|" + t.crc() + "|"
                        + secret + "|GZIP|" + wireSize + "|" + wireCrc);
                OutputStream data = socket.getOutputStream();
                source.transferTo(data);
                data.flush();
                socket.shutdownOutput();
            }
        } finally {
            Files.deleteIfExists(gzip);
        }
        String ack = TcpKeyLogServer.readBoundedLine(in, 128);
        boolean ok = ("ACK|" + t.size() + "|" + t.crc()).equals(ack);
        log(ok ? "MOVIE_ACK" : "MOVIE_NACK", client, t);
    }

    // Khóa đóng gói thuộc M1. Chỉ lấy bản ghi M4 đã xác minh của đúng tệp.
    private String packingKey(Ticket t) throws IOException {
        String key = VideoCipherService.DEFAULT_SECRET_KEY;
        try (BufferedReader in = Files.newBufferedReader(server.getLogFilePath())) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] parts = line.split(" \\| ", -1);
                if (parts.length >= 7 && parts[0].contains("] [VERIFIED_OK] client=")
                        && parts[1].equals("file=" + t.name()) && parts[2].startsWith("key=")
                        && parts[3].equals("size=" + t.size() + " bytes")
                        && parts[6].equalsIgnoreCase("vaultCRC32=" + t.crc())) {
                    key = parts[2].substring(4);
                }
            }
        }
        return key;
    }

    // Bài 8. Các luồng của M4 dùng chung bảng key trong bộ nhớ.
    private synchronized String issueKey(Ticket ticket) {
        String key;
        do {
            key = Integer.toString(100000 + random.nextInt(900000));
        } while (tickets.containsKey(key));
        if (tickets.size() == 1000) tickets.remove(tickets.keySet().iterator().next());
        tickets.put(key, ticket);
        return key;
    }

    private boolean log(String action, String client, Ticket ticket) {
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"));
        return server.appendLogLine("[" + now + "] [" + action + "] client=" + client
                + " | file=" + ticket.name() + " | size=" + ticket.size() + " bytes | vaultCRC32=" + ticket.crc());
    }

    private void list(PrintWriter out) throws IOException {
        List<String> rows = new ArrayList<>();
        try (var files = Files.newDirectoryStream(directory, "*.vault")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (available(name)) rows.add("FILE|" + name + "|" + Files.size(file));
            }
        }
        rows.sort(String.CASE_INSENSITIVE_ORDER);
        out.println("ACK|LIST");
        for (String row : rows) out.println(row);
        out.println("END");
    }

    private boolean available(String name) throws IOException {
        try {
            Path file = VaultProtocol.resolveSafeDestination(directory, name);
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file)
                    && Files.size(file) > 0 && Files.size(file) <= VaultProtocol.DEFAULT_MAX_FILE_SIZE;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
