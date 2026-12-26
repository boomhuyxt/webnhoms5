package com.cinevault.net;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

/**
 * TCP Socket Client dieu khien Module 5 (MulticastSocket) va Module 6 (Java RMI)
 * thong qua {@link M56TcpControlServer} (mac dinh {@code 127.0.0.1:9095}).
 */
public class M56TcpControlClient {

    public static final String DEFAULT_HOST = envOrDefault("M56_TCP_HOST", "127.0.0.1");
    public static final int DEFAULT_PORT = envIntOrDefault("M56_TCP_PORT", M56TcpControlServer.DEFAULT_PORT);

    private final String host;
    private final int port;

    public M56TcpControlClient(String host, int port) {
        this.host = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        this.port = port;
    }

    public String sendCommand(String command) throws IOException {
        try (Socket socket = new Socket(host, port);
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true)) {

            socket.setSoTimeout(15000);
            readUntilEnd(in);

            out.println(command);
            String response = readUntilEnd(in);

            out.println("QUIT");
            readUntilEnd(in);
            return response;
        }
    }

    private static String readUntilEnd(BufferedReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if (M56TcpControlServer.END_MARKER.equals(line)) {
                break;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static String envOrDefault(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static int envIntOrDefault(String key, int fallback) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static void main(String[] args) throws Exception {
        M56TcpControlClient client = new M56TcpControlClient(DEFAULT_HOST, DEFAULT_PORT);

        if (args.length > 0) {
            String cmd = String.join(" ", args);
            System.out.println(client.sendCommand(cmd));
            return;
        }

        System.out.println("=== M56 TCP SOCKET CLIENT (" + DEFAULT_HOST + ":" + DEFAULT_PORT + ") ===");
        try (Socket socket = new Socket(DEFAULT_HOST, DEFAULT_PORT);
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
             Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8)) {

            System.out.println(readUntilEnd(in));
            System.out.println("Go HELP de xem danh sach lenh, QUIT de thoat.");

            while (true) {
                System.out.print("m56-tcp> ");
                if (!scanner.hasNextLine()) {
                    break;
                }
                String cmd = scanner.nextLine().trim();
                if (cmd.isEmpty()) {
                    continue;
                }
                out.println(cmd);
                System.out.println(readUntilEnd(in));
                if ("QUIT".equalsIgnoreCase(cmd) || "EXIT".equalsIgnoreCase(cmd)) {
                    break;
                }
            }
        }
    }
}
