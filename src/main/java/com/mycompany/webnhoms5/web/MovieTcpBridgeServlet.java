package com.mycompany.webnhoms5.web;

import com.cinevault.net.MovieTcpBridge;
import com.cinevault.net.TcpKeyLogServer;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Tương tự /m56-tcp. Đích TCP lấy từ cấu hình web. Key chỉ đi trong nội dung POST. */
@WebServlet(name = "MovieTcpBridgeServlet", urlPatterns = "/movie-tcp")
public class MovieTcpBridgeServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_COMMAND = 1024;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        relay("MOVIE|LIST", response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!"application/octet-stream".equalsIgnoreCase(request.getContentType())) {
            response.sendError(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
            return;
        }
        byte[] bytes = request.getInputStream().readNBytes(MAX_COMMAND + 1);
        if (bytes.length > MAX_COMMAND) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        relay(new String(bytes, UTF_8), response);
    }

    private void relay(String command, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "private, no-store, no-transform");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType(command.startsWith("MOVIE|WATCH|")
                ? "application/octet-stream" : "text/plain;charset=UTF-8");
        try {
            MovieTcpBridge.forward(TcpKeyLogServer.resolveEnvClientHost(), TcpKeyLogServer.resolveEnvPort(),
                    command, response.getOutputStream());
        } catch (IOException e) {
            if (response.isCommitted()) throw e;
            response.resetBuffer();
            response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
            response.getOutputStream().write("NACK|Web không kết nối được TCP M4.\n".getBytes(UTF_8));
        }
    }
}
