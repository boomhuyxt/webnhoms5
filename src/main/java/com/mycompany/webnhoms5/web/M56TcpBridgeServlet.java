package com.mycompany.webnhoms5.web;

import com.cinevault.net.M56TcpControlClient;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * HTTP-to-TCP Socket bridge cho Web Dashboard.
 * Chuyen tiep lenh tu trinh duyet qua M56TcpControlClient toi M56TcpControlServer (TCP :9095).
 */
@WebServlet(name = "M56TcpBridgeServlet", urlPatterns = {"/m56-tcp"})
public class M56TcpBridgeServlet extends HttpServlet {

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handleCommand(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handleCommand(req, resp);
    }

    private void handleCommand(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        req.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentType("text/plain; charset=UTF-8");

        String cmd = req.getParameter("cmd");
        if (cmd == null || cmd.isBlank()) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            resp.getWriter().write("ERR|MISSING_CMD|Thieu tham so cmd");
            return;
        }

        M56TcpControlClient client = new M56TcpControlClient(
                M56TcpControlClient.DEFAULT_HOST,
                M56TcpControlClient.DEFAULT_PORT);
        try {
            String result = client.sendCommand(cmd.trim());
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.getWriter().write(result);
        } catch (IOException e) {
            resp.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
            resp.getWriter().write("ERR|TCP_UNREACHABLE|" + e.getMessage());
        }
    }
}
