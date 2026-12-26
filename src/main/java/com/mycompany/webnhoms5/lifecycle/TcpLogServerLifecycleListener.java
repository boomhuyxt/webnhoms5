package com.mycompany.webnhoms5.lifecycle;

import com.cinevault.net.TcpKeyLogServer;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tự động khởi chạy và dừng {@link TcpKeyLogServer} (cổng 9999) cùng vòng đời
 * ứng dụng web trên Payara Micro.
 *
 * <p>Đặt biến môi trường {@code TCP_LOG_AUTOSTART=false} nếu muốn chạy
 * {@link TcpKeyLogServer} tách riêng trong container/tiến trình độc lập.
 */
@WebListener
public class TcpLogServerLifecycleListener implements ServletContextListener {

    private static final Logger LOGGER = Logger.getLogger(TcpLogServerLifecycleListener.class.getName());
    public static final String CONTEXT_ATTR_SERVER = "cinevault.tcpKeyLogServer";

    private static volatile TcpKeyLogServer activeServer;
    private static volatile boolean autostartEnabled = true;
    private static volatile String startupStatus = "NOT_STARTED";

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        String envAutostart = System.getenv("TCP_LOG_AUTOSTART");
        autostartEnabled = envAutostart == null || envAutostart.isBlank()
                || Boolean.parseBoolean(envAutostart.trim());

        if (!autostartEnabled) {
            startupStatus = "DISABLED_BY_ENV";
            LOGGER.info("TCP_LOG_AUTOSTART=false -> bỏ qua tự động khởi chạy TcpKeyLogServer nhúng.");
            return;
        }

        String bindHost = TcpKeyLogServer.resolveEnvBindHost();
        int port = TcpKeyLogServer.resolveEnvPort();
        Path logFile = TcpKeyLogServer.resolveDefaultLogFile();

        TcpKeyLogServer server = new TcpKeyLogServer(bindHost, port, logFile);
        try {
            server.start();
            activeServer = server;
            startupStatus = "RUNNING_EMBEDDED";
            sce.getServletContext().setAttribute(CONTEXT_ATTR_SERVER, server);
            LOGGER.log(Level.INFO, "TcpKeyLogServer started on {0}:{1} writing to {2}",
                    new Object[]{bindHost, server.getPort(), server.getLogFilePath()});
        } catch (BindException e) {
            startupStatus = "PORT_IN_USE_EXTERNAL";
            LOGGER.log(Level.WARNING,
                    "Cổng TCP {0} đã được sử dụng (có thể TcpKeyLogServer đang chạy độc lập): {1}",
                    new Object[]{port, e.getMessage()});
        } catch (IOException e) {
            startupStatus = "START_FAILED: " + e.getMessage();
            LOGGER.log(Level.SEVERE, "Không thể khởi chạy TcpKeyLogServer", e);
        }
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        TcpKeyLogServer server = activeServer;
        activeServer = null;
        if (server != null) {
            server.stop();
            startupStatus = "STOPPED";
        }
    }

    public static TcpKeyLogServer getActiveServer() {
        return activeServer;
    }

    public static boolean isAutostartEnabled() {
        return autostartEnabled;
    }

    public static String getStartupStatus() {
        return startupStatus;
    }
}
