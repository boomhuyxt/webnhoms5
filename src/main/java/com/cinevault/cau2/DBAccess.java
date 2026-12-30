package com.cinevault.cau2;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** MySQL là nguồn dữ liệu duy nhất cho tất cả tài khoản (root, Client Excel và nhân viên). */
public final class DBAccess {
    private static final int PBKDF2_ITERATIONS = EmployeeCsvService.PBKDF2_ITERATIONS;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private final String url;
    private final String user;
    private final String password;

    public DBAccess() {
        Map<String, String> env = System.getenv();
        url = "jdbc:mysql://" + env.getOrDefault("DB_HOST", "127.0.0.1") + ":"
                + env.getOrDefault("DB_PORT", "3308") + "/" + env.getOrDefault("DB_NAME", "nhom5")
                + "?connectTimeout=3500&socketTimeout=10000&allowPublicKeyRetrieval=true&characterEncoding=UTF-8";
        user = env.getOrDefault("DB_USER", "nhom5user");
        password = env.get("DB_PASSWORD");
    }

    private Connection connect() throws SQLException {
        if (password == null || password.isBlank()) throw new SQLException("Thiếu cấu hình DB_PASSWORD.");
        return DriverManager.getConnection(url, user, password);
    }

    public void initialize() throws SQLException, IOException {
        try (var c = connect(); var sql = c.createStatement();
                var file = Objects.requireNonNull(DBAccess.class.getResourceAsStream("/taikhoan.sql"))) {
            sql.execute(new String(file.readAllBytes(), UTF_8));
            ensureColumn(c, "full_name", "VARCHAR(150) NOT NULL DEFAULT ''");
            ensureColumn(c, "role", "VARCHAR(32) NOT NULL DEFAULT 'Client'");
            try (var updateRoot = c.prepareStatement(
                    "UPDATE taikhoan SET full_name = 'Quản trị viên', role = 'Quản trị' "
                            + "WHERE username = 'root' AND full_name = '' AND role = 'Client'")) {
                updateRoot.executeUpdate();
            }
            String initial = System.getenv("APP_ADMIN_PASSWORD");
            if (initial == null || initial.isBlank() || exists(c, "root")) return;
            char[] secret = initial.toCharArray();
            try {
                insert(c, "root", secret, "Quản trị viên", "Quản trị");
            } finally {
                Arrays.fill(secret, '\0');
            }
        }
    }

    private static void ensureColumn(Connection c, String column, String definition) throws SQLException {
        boolean found;
        try (var check = c.prepareStatement(
                "SELECT 1 FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'taikhoan' AND COLUMN_NAME = ?")) {
            check.setString(1, column);
            try (var row = check.executeQuery()) {
                found = row.next();
            }
        }
        if (!found) {
            try (var alter = c.createStatement()) {
                alter.execute("ALTER TABLE taikhoan ADD COLUMN " + column + " " + definition);
            }
        }
    }

    public String checkConnection() throws SQLException {
        try (var c = connect(); var sql = c.prepareStatement("SELECT 1 FROM taikhoan LIMIT 1")) {
            sql.executeQuery().close();
            return c.getCatalog();
        }
    }

    public boolean dangNhap(String username, char[] secret) throws SQLException {
        if (username == null || username.isBlank() || username.length() > 64
                || secret == null || secret.length == 0 || secret.length > 128) return false;
        try (var c = connect(); var query = c.prepareStatement(
                "SELECT salt, password FROM taikhoan WHERE username = ?")) {
            query.setString(1, username);
            try (var row = query.executeQuery()) {
                boolean found = row.next();
                byte[] salt = found ? row.getBytes(1) : new byte[16];
                byte[] stored = found ? row.getBytes(2) : new byte[32];
                byte[] computed = hash(secret, salt);
                try {
                    return MessageDigest.isEqual(computed, stored) && found;
                } finally {
                    Arrays.fill(computed, (byte) 0);
                }
            }
        }
    }

    /** Lấy toàn bộ tài khoản từ MySQL, biểu diễn mật khẩu dưới dạng chuỗi băm PBKDF2. */
    public List<EmployeeCsvService.EmployeeRecord> listAccounts() throws SQLException {
        var result = new ArrayList<EmployeeCsvService.EmployeeRecord>();
        try (var c = connect(); var query = c.prepareStatement(
                "SELECT username, salt, password, full_name, role FROM taikhoan "
                        + "ORDER BY (username = 'root') DESC, username ASC");
                var rows = query.executeQuery()) {
            while (rows.next()) {
                String username = rows.getString(1);
                byte[] salt = rows.getBytes(2);
                byte[] digest = rows.getBytes(3);
                String fullName = rows.getString(4);
                String role = rows.getString(5);
                String passHash = EmployeeCsvService.PASSWORD_HASH_PREFIX + "$" + PBKDF2_ITERATIONS
                        + "$" + HEX.formatHex(salt) + "$" + HEX.formatHex(digest);
                result.add(new EmployeeCsvService.EmployeeRecord(
                        username,
                        fullName == null ? "" : fullName,
                        passHash,
                        role == null || role.isBlank() ? "Client" : role
                ));
            }
        }
        return List.copyOf(result);
    }

    /** Thêm một tài khoản nhân viên mới vào MySQL (không ghi trực tiếp ra CSV). */
    public EmployeeCsvService.EmployeeRecord createAccount(
            String username, String fullName, char[] secret, String role) throws SQLException {
        if ("root".equalsIgnoreCase(username)) {
            throw new IllegalArgumentException("Tên đăng nhập root dành riêng cho quản trị viên.");
        }
        try (var c = connect()) {
            c.setAutoCommit(false);
            try {
                if (exists(c, username)) {
                    throw new IllegalArgumentException("Mã nhân viên / tên đăng nhập này đã tồn tại.");
                }
                String passHash;
                try {
                    passHash = insert(c, username, secret, fullName, role);
                } catch (SQLException e) {
                    if (e.getErrorCode() == 1062) {
                        throw new IllegalArgumentException("Mã nhân viên / tên đăng nhập này đã tồn tại.");
                    }
                    throw e;
                }
                c.commit();
                return new EmployeeCsvService.EmployeeRecord(username, fullName, passHash, role);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** Một lần nhập Excel là một giao dịch. Không thay đổi tài khoản đã tồn tại. */
    public void createClients(List<AccountExcel.RowData> rows) throws SQLException {
        try (var c = connect()) {
            c.setAutoCommit(false);
            try {
                for (var row : rows) {
                    if ("root".equalsIgnoreCase(row.username()) || exists(c, row.username())) {
                        throw duplicate(row.line());
                    }
                }
                for (var row : rows) {
                    try {
                        insert(c, row.username(), row.password(), "", "Client");
                    } catch (SQLException e) {
                        // Ràng buộc PRIMARY KEY bảo vệ cả hai lần nhập đồng thời.
                        if (e.getErrorCode() == 1062) throw duplicate(row.line());
                        throw e;
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static IllegalArgumentException duplicate(int line) {
        return new IllegalArgumentException("Dòng " + line + " có tên đăng nhập đã tồn tại. Chưa tạo tài khoản nào.");
    }

    private static boolean exists(Connection c, String name) throws SQLException {
        try (var query = c.prepareStatement("SELECT 1 FROM taikhoan WHERE username = ?")) {
            query.setString(1, name);
            try (var row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    private static String insert(
            Connection c, String username, char[] secret, String fullName, String role) throws SQLException {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] digest = hash(secret, salt);
        try (var sql = c.prepareStatement(
                "INSERT INTO taikhoan (username, salt, password, full_name, role) VALUES (?,?,?,?,?)")) {
            sql.setString(1, username);
            sql.setBytes(2, salt);
            sql.setBytes(3, digest);
            sql.setString(4, fullName);
            sql.setString(5, role);
            sql.executeUpdate();
            return EmployeeCsvService.PASSWORD_HASH_PREFIX + "$" + PBKDF2_ITERATIONS
                    + "$" + HEX.formatHex(salt) + "$" + HEX.formatHex(digest);
        } finally {
            Arrays.fill(digest, (byte) 0);
        }
    }

    private static byte[] hash(char[] secret, byte[] salt) {
        var spec = new PBEKeySpec(secret, salt, PBKDF2_ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("JDK thiếu PBKDF2WithHmacSHA256.", e);
        } finally {
            spec.clearPassword();
        }
    }
}
