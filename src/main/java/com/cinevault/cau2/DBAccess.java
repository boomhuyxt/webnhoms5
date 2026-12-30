package com.cinevault.cau2;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * MySQL là nguồn dữ liệu duy nhất cho tất cả tài khoản (root, Client Excel và nhân viên).
 * Cột {@code stt} (khóa chính tự tăng) chính là Mã nhân viên; cột {@code username} lưu Họ và tên
 * (riêng tài khoản quản trị giữ nguyên {@code root}).
 */
public final class DBAccess {
    private static final int PBKDF2_ITERATIONS = EmployeeCsvService.PBKDF2_ITERATIONS;
    private static final int MAX_USERNAME_LENGTH = 150;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private final String url;
    private final String user;
    private final String password;

    private record LegacyRow(String oldUsername, String fullName, String role) {}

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
            ensureColumn(c, "role", "VARCHAR(32) NOT NULL DEFAULT 'Client'");
            migrateToSttSchema(c);
            try (var updateRoot = c.prepareStatement(
                    "UPDATE taikhoan SET role = 'Quản trị' WHERE username = 'root' AND role = 'Client'")) {
                updateRoot.executeUpdate();
            }
            String initial = System.getenv("APP_ADMIN_PASSWORD");
            if (initial == null || initial.isBlank() || exists(c, "root")) return;
            char[] secret = initial.toCharArray();
            try {
                insert(c, "root", secret, "Quản trị");
            } finally {
                Arrays.fill(secret, '\0');
            }
        }
    }

    /**
     * Nâng cấp bảng taikhoan cũ (PRIMARY KEY username, có full_name) sang:
     * {@code stt INT NOT NULL AUTO_INCREMENT PRIMARY KEY} (Mã nhân viên) và {@code username VARCHAR(150)} (Họ và tên).
     * Riêng tài khoản quản trị {@code root} luôn giữ nguyên {@code username = 'root'}.
     */
    private static void migrateToSttSchema(Connection c) throws SQLException {
        boolean hasStt = hasColumn(c, "stt");
        boolean hasFullName = hasColumn(c, "full_name");

        if (columnMaxLength(c, "username") < MAX_USERNAME_LENGTH) {
            try (var alter = c.createStatement()) {
                alter.execute("ALTER TABLE taikhoan MODIFY COLUMN username "
                        + "VARCHAR(" + MAX_USERNAME_LENGTH + ") CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL");
            }
        }

        if (!hasStt) {
            List<LegacyRow> existing = readLegacyRows(c, hasFullName);
            try (var alter = c.createStatement()) {
                alter.execute("ALTER TABLE taikhoan ADD COLUMN stt INT NULL FIRST");
            }

            var usedIds = new HashSet<Integer>();
            var assigned = new ArrayList<Integer>(existing.size());
            for (LegacyRow row : existing) {
                Integer preferred = parsePositiveInt(row.oldUsername());
                if (preferred != null && usedIds.add(preferred)) {
                    assigned.add(preferred);
                } else {
                    assigned.add(null);
                }
            }
            int nextId = 1;
            for (int i = 0; i < existing.size(); i++) {
                if (assigned.get(i) == null) {
                    while (!usedIds.add(nextId)) {
                        nextId++;
                    }
                    assigned.set(i, nextId);
                }
            }

            try (var setStt = c.prepareStatement("UPDATE taikhoan SET stt = ? WHERE username = ?")) {
                for (int i = 0; i < existing.size(); i++) {
                    setStt.setInt(1, assigned.get(i));
                    setStt.setString(2, existing.get(i).oldUsername());
                    setStt.executeUpdate();
                }
            }

            // Đổi khóa chính sang stt trước khi gán username = full_name để tránh đụng PK nếu trùng tên.
            try (var alter = c.createStatement()) {
                alter.execute("ALTER TABLE taikhoan DROP PRIMARY KEY, "
                        + "MODIFY COLUMN stt INT NOT NULL AUTO_INCREMENT PRIMARY KEY");
            }

            if (hasFullName) {
                promoteFullNameIntoUsername(c);
                try (var alter = c.createStatement()) {
                    alter.execute("ALTER TABLE taikhoan DROP COLUMN full_name");
                }
            }
        } else if (hasFullName) {
            promoteFullNameIntoUsername(c);
            try (var alter = c.createStatement()) {
                alter.execute("ALTER TABLE taikhoan DROP COLUMN full_name");
            }
        }
    }

    private static List<LegacyRow> readLegacyRows(Connection c, boolean hasFullName) throws SQLException {
        String sql = hasFullName
                ? "SELECT username, full_name, role FROM taikhoan ORDER BY (username = 'root') ASC, username ASC"
                : "SELECT username, '' AS full_name, role FROM taikhoan ORDER BY (username = 'root') ASC, username ASC";
        var list = new ArrayList<LegacyRow>();
        try (var query = c.prepareStatement(sql); var rows = query.executeQuery()) {
            while (rows.next()) {
                list.add(new LegacyRow(rows.getString(1), rows.getString(2), rows.getString(3)));
            }
        }
        return list;
    }

    private static void promoteFullNameIntoUsername(Connection c) throws SQLException {
        try (var select = c.prepareStatement("SELECT stt, username, full_name FROM taikhoan");
                var rows = select.executeQuery();
                var update = c.prepareStatement("UPDATE taikhoan SET username = ? WHERE stt = ?")) {
            while (rows.next()) {
                int stt = rows.getInt(1);
                String currentUser = rows.getString(2);
                String fullName = rows.getString(3);
                if ("root".equalsIgnoreCase(currentUser) || fullName == null) {
                    continue;
                }
                String normalized = Normalizer.normalize(fullName.strip(), Normalizer.Form.NFC);
                if (!normalized.isEmpty() && normalized.length() <= MAX_USERNAME_LENGTH
                        && !"root".equalsIgnoreCase(normalized)) {
                    update.setString(1, normalized);
                    update.setInt(2, stt);
                    update.executeUpdate();
                }
            }
        }
    }

    private static Integer parsePositiveInt(String text) {
        if (text == null || !text.matches("[1-9][0-9]{0,8}")) {
            return null;
        }
        return Integer.parseInt(text);
    }

    private static boolean hasColumn(Connection c, String column) throws SQLException {
        try (var check = c.prepareStatement(
                "SELECT 1 FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'taikhoan' AND COLUMN_NAME = ?")) {
            check.setString(1, column);
            try (var row = check.executeQuery()) {
                return row.next();
            }
        }
    }

    private static long columnMaxLength(Connection c, String column) throws SQLException {
        try (var check = c.prepareStatement(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'taikhoan' AND COLUMN_NAME = ?")) {
            check.setString(1, column);
            try (var row = check.executeQuery()) {
                return row.next() ? row.getLong(1) : 0L;
            }
        }
    }

    private static void ensureColumn(Connection c, String column, String definition) throws SQLException {
        if (!hasColumn(c, column)) {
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
        return authenticate(username, secret) != null;
    }

    /** Định danh đã xác thực. Hai nhân viên trùng họ tên vẫn có mã khác nhau. */
    public record Account(int stt, String username) {}

    public Account authenticate(String username, char[] secret) throws SQLException {
        if (username == null || secret == null || secret.length == 0 || secret.length > 128) return null;
        String normalized = Normalizer.normalize(username.strip(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > MAX_USERNAME_LENGTH) return null;
        try (var c = connect(); var query = c.prepareStatement(
                "SELECT salt, password, stt, username FROM taikhoan WHERE username = ? ORDER BY stt")) {
            query.setString(1, normalized);
            try (var row = query.executeQuery()) {
                boolean found = false;
                Account matched = null;
                while (row.next()) {
                    found = true;
                    byte[] salt = row.getBytes(1);
                    byte[] stored = row.getBytes(2);
                    byte[] computed = hash(secret, salt);
                    try {
                        if (MessageDigest.isEqual(computed, stored) && matched == null) {
                            matched = new Account(row.getInt(3), row.getString(4));
                        }
                    } finally {
                        Arrays.fill(computed, (byte) 0);
                    }
                }
                if (!found) {
                    byte[] dummy = hash(secret, new byte[16]);
                    Arrays.fill(dummy, (byte) 0);
                }
                return matched;
            }
        }
    }

    /** Lấy toàn bộ tài khoản từ MySQL: stt là Mã nhân viên, username là Họ và tên. */
    public List<EmployeeCsvService.EmployeeRecord> listAccounts() throws SQLException {
        var result = new ArrayList<EmployeeCsvService.EmployeeRecord>();
        try (var c = connect(); var query = c.prepareStatement(
                "SELECT stt, username, salt, password, role FROM taikhoan "
                        + "ORDER BY (username = 'root') DESC, stt ASC");
                var rows = query.executeQuery()) {
            while (rows.next()) {
                int stt = rows.getInt(1);
                String username = rows.getString(2);
                byte[] salt = rows.getBytes(3);
                byte[] digest = rows.getBytes(4);
                String role = rows.getString(5);
                String passHash = EmployeeCsvService.PASSWORD_HASH_PREFIX + "$" + PBKDF2_ITERATIONS
                        + "$" + HEX.formatHex(salt) + "$" + HEX.formatHex(digest);
                result.add(new EmployeeCsvService.EmployeeRecord(
                        String.valueOf(stt),
                        username == null ? "" : username,
                        passHash,
                        role == null || role.isBlank() ? "Client" : role
                ));
            }
        }
        return List.copyOf(result);
    }

    /** Thêm một tài khoản nhân viên mới vào MySQL; stt (Mã nhân viên) tự tăng, username là Họ và tên. */
    public EmployeeCsvService.EmployeeRecord createAccount(
            String fullName, char[] secret, String role) throws SQLException {
        if ("root".equalsIgnoreCase(fullName)) {
            throw new IllegalArgumentException("Tên đăng nhập root dành riêng cho quản trị viên.");
        }
        try (var c = connect()) {
            c.setAutoCommit(false);
            try {
                InsertedAccount inserted = insert(c, fullName, secret, role);
                c.commit();
                return new EmployeeCsvService.EmployeeRecord(
                        String.valueOf(inserted.stt()), fullName, inserted.passHash(), role);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** Một lần nhập Excel là một giao dịch. stt (Mã nhân viên) tự tăng; username lưu Họ và tên. */
    public void createClients(List<AccountExcel.RowData> rows) throws SQLException {
        try (var c = connect()) {
            c.setAutoCommit(false);
            try {
                for (var row : rows) {
                    if ("root".equalsIgnoreCase(row.username())) {
                        throw new IllegalArgumentException(
                                "Dòng " + row.line() + " dùng tên root dành riêng cho quản trị viên.");
                    }
                }
                for (var row : rows) {
                    insert(c, row.username(), row.password(), "Client");
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static boolean exists(Connection c, String name) throws SQLException {
        try (var query = c.prepareStatement("SELECT 1 FROM taikhoan WHERE username = ?")) {
            query.setString(1, name);
            try (var row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    private record InsertedAccount(int stt, String passHash) {}

    private static InsertedAccount insert(
            Connection c, String username, char[] secret, String role) throws SQLException {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] digest = hash(secret, salt);
        try (var sql = c.prepareStatement(
                "INSERT INTO taikhoan (username, salt, password, role) VALUES (?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            sql.setString(1, username);
            sql.setBytes(2, salt);
            sql.setBytes(3, digest);
            sql.setString(4, role);
            sql.executeUpdate();
            int stt = 0;
            try (var keys = sql.getGeneratedKeys()) {
                if (keys.next()) {
                    stt = keys.getInt(1);
                }
            }
            if (stt <= 0) {
                throw new SQLException("MySQL không trả về mã STT tự tăng cho tài khoản mới.");
            }
            String passHash = EmployeeCsvService.PASSWORD_HASH_PREFIX + "$" + PBKDF2_ITERATIONS
                    + "$" + HEX.formatHex(salt) + "$" + HEX.formatHex(digest);
            return new InsertedAccount(stt, passHash);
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
