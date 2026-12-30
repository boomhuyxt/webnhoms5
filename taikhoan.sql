-- Tương thích với volume nhom5 hiện có. Tài khoản do DBAccess tạo qua JDBC.
CREATE TABLE IF NOT EXISTS taikhoan (
    username VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    salt BINARY(16) NOT NULL,
    password BINARY(32) NOT NULL,
    full_name VARCHAR(150) NOT NULL DEFAULT '',
    role VARCHAR(32) NOT NULL DEFAULT 'Client',
    PRIMARY KEY (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
