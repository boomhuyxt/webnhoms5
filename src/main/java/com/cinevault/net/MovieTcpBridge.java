package com.cinevault.net;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.zip.CRC32;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Web là client TCP của M4. Chỉ chuyển tiếp ba lệnh xem phim, mỗi lần một dòng. */
public final class MovieTcpBridge {
    private MovieTcpBridge() {}

    public static void forward(String host, int port, String command, OutputStream response) throws IOException {
        if (!valid(command)) {
            response.write("NACK|Lệnh xem phim không hợp lệ.\n".getBytes(UTF_8));
            return;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3000);
            socket.setSoTimeout(30000);
            PrintWriter tcp = new PrintWriter(socket.getOutputStream(), true, UTF_8);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            tcp.println(command);
            if (!command.startsWith("MOVIE|WATCH|")) {
                in.transferTo(response);
                return;
            }
            // Chỉ đọc đúng dòng tiêu đề, tránh đọc lẫn các byte đầu của .vault.
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != '\n') {
                if (b == -1 || header.size() >= 8192) throw new IOException("Thiếu tiêu đề gói phim.");
                if (b != '\r') header.write(b);
            }
            header.writeTo(response);
            response.write('\n');
            String[] fields = header.toString(UTF_8).split("\\|", -1);
            if (fields.length != 6 || !"ACK".equals(fields[0]) || !"VAULT".equals(fields[1])) return;
            CRC32 crc = new CRC32();
            long count = 0;
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) != -1) {
                response.write(buffer, 0, n);
                crc.update(buffer, 0, n);
                count += n;
            }
            response.flush();
            String checksum = VaultProtocol.formatCrc32(crc.getValue());
            boolean ok = Long.toString(count).equals(fields[3]) && checksum.equals(fields[4]);
            tcp.println(ok ? "ACK|" + count + "|" + checksum : "NACK");
        }
    }

    private static boolean valid(String command) {
        if ("MOVIE|LIST".equals(command)) return true;
        if (command.contains("\n") || command.contains("\r")) return false;
        String[] fields = command.split("\\|", -1);
        if (fields.length < 3 || !"MOVIE".equals(fields[0])) return false;
        try {
            VaultProtocol.validateSafeVaultFileName(fields[2]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return (fields.length == 3 && "REQUEST".equals(fields[1]))
                || (fields.length == 5 && "WATCH".equals(fields[1])
                && fields[3].matches("[0-9a-f-]{36}") && fields[4].matches("[0-9]{6}"));
    }
}
