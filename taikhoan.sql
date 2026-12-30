-- Tương thích với volume nhom5 hiện có. Tài khoản do DBAccess tạo/di trú qua JDBC.
-- stt là Mã nhân viên (khóa chính tự tăng); username lưu Họ và tên (riêng quản trị giữ 'root').
CREATE TABLE IF NOT EXISTS taikhoan (
    stt INT NOT NULL AUTO_INCREMENT,
    username VARCHAR(150) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    salt BINARY(16) NOT NULL,
    password BINARY(32) NOT NULL,
    role VARCHAR(32) NOT NULL DEFAULT 'Client',
    PRIMARY KEY (stt)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
