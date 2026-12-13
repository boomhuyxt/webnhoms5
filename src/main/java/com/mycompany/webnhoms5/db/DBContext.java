package com.mycompany.webnhoms5.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.naming.NoInitialContextException;
import javax.sql.DataSource;

/**
 * Provides JDBC connections to the MySQL {@code nhom5} database.
 */
public final class DBContext {

    public static final String DATA_SOURCE_JNDI = "java:global/jdbc/nhom5";

    private DBContext() {
    }

    /**
     * Opens a connection via the container DataSource, falling back to
     * DriverManager when invoked outside a Jakarta EE container.
     */
    public static Connection getConnection() throws SQLException {
        try {
            DataSource ds = InitialContext.doLookup(DATA_SOURCE_JNDI);
            return ds.getConnection();
        } catch (NoInitialContextException e) {
            return openDirectConnection();
        } catch (NamingException e) {
            throw new SQLException("Failed to look up DataSource: " + DATA_SOURCE_JNDI, e);
        }
    }

    private static Connection openDirectConnection() throws SQLException {
        String host = envOrDefault("DB_HOST", "localhost");
        String port = envOrDefault("DB_PORT", "3306");
        String dbName = envOrDefault("DB_NAME", "nhom5");
        String user = envOrDefault("DB_USER", "nhom5user");
        String password = envOrDefault("DB_PASSWORD", "123456");

        String url = String.format(
                "jdbc:mysql://%s:%s/%s?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8",
                host, port, dbName);
        return DriverManager.getConnection(url, user, password);
    }

    private static String envOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }
}
