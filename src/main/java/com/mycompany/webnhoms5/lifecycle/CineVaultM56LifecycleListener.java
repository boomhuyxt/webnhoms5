package com.mycompany.webnhoms5.lifecycle;

import com.cinevault.net.CopyrightRemoteService;
import com.cinevault.net.M56TcpControlServer;
import com.cinevault.net.MulticastAlertService;
import com.cinevault.net.RmiCopyrightServer;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tu dong khoi chay va dung Multicast listeners (Module 5 - 230.0.0.1:4446),
 * tuy chon embedded RMI Server (Module 6 - cong 1099), va M56TcpControlServer (cong 9095)
 * cung vong doi ung dung tren Payara Micro.
 */
@WebListener
public class CineVaultM56LifecycleListener implements ServletContextListener {

    private static final Logger LOGGER = Logger.getLogger(CineVaultM56LifecycleListener.class.getName());

    private static volatile M56TcpControlServer activeTcpServer;

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        try {
            MulticastAlertService.getInstance().startListeners();
            LOGGER.log(Level.INFO, "MulticastAlertService listeners started on {0}:{1}",
                    new Object[]{MulticastAlertService.DEFAULT_GROUP_IP, MulticastAlertService.DEFAULT_PORT});
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Khong the tu dong khoi chay Multicast listeners", e);
        }

        boolean autoRmi = shouldAutoStartRmi();
        if (autoRmi) {
            int port = parseIntEnv("RMI_PORT", CopyrightRemoteService.DEFAULT_PORT);
            try {
                RmiCopyrightServer.startEmbedded(port, "RMI-Master-Node");
                LOGGER.log(Level.INFO, "Embedded RmiCopyrightServer started on port {0}", port);
            } catch (Exception e) {
                LOGGER.log(Level.INFO, "Khong khoi chay embedded RMI: {0}", e.getMessage());
            }
        }

        if (shouldAutoStartTcpControl()) {
            int tcpPort = M56TcpControlServer.DEFAULT_PORT;
            String bindHost = M56TcpControlServer.DEFAULT_BIND_HOST;
            M56TcpControlServer tcpServer = new M56TcpControlServer(bindHost, tcpPort, autoRmi);
            try {
                tcpServer.start();
                activeTcpServer = tcpServer;
                LOGGER.log(Level.INFO, "M56TcpControlServer started on {0}:{1}",
                        new Object[]{bindHost, tcpServer.getPort()});
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Khong the khoi chay M56TcpControlServer tren cong " + tcpPort, e);
            }
        }
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        M56TcpControlServer tcpServer = activeTcpServer;
        activeTcpServer = null;
        if (tcpServer != null) {
            tcpServer.stop();
        }
        try {
            MulticastAlertService.getInstance().stopListeners();
        } catch (Exception ignored) {
        }
    }

    public static M56TcpControlServer getActiveTcpServer() {
        return activeTcpServer;
    }

    public static boolean shouldAutoStartRmi() {
        String env = System.getenv("RMI_AUTO_START");
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.trim());
        }
        String rmiHost = System.getenv("RMI_HOST");
        return rmiHost == null || rmiHost.isBlank()
                || "localhost".equalsIgnoreCase(rmiHost.trim())
                || "127.0.0.1".equalsIgnoreCase(rmiHost.trim());
    }

    public static boolean shouldAutoStartTcpControl() {
        String env = System.getenv("M56_TCP_AUTOSTART");
        return env == null || env.isBlank() || Boolean.parseBoolean(env.trim());
    }

    private static int parseIntEnv(String key, int fallback) {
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
}
