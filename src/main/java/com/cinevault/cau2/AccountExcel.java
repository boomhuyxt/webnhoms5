package com.cinevault.cau2;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipInputStream;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.WorkbookFactory;

/** Đọc Excel trong bộ nhớ, tách hẳn mật khẩu khỏi employee.csv của câu 2. */
public final class AccountExcel implements AutoCloseable {
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    public static final int MAX_ACCOUNTS = 100;
    private final List<RowData> rows = new ArrayList<>();
    private final DataFormatter formatter = new DataFormatter(Locale.ROOT);

    public record RowData(int line, String username, char[] password) {
        @Override public String toString() { return "Dòng " + line; }
    }

    private AccountExcel() {}

    public static AccountExcel read(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Chọn một tệp Excel có dữ liệu, dung lượng tối đa 2 MB.");
        }
        AccountExcel data = new AccountExcel();
        try {
            checkArchive(bytes);
            try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
                if (workbook.getNumberOfSheets() != 1) {
                    throw new InvalidSheet("Hãy dùng một trang tính duy nhất như file mẫu.");
                }
                var sheet = workbook.getSheetAt(0);
                Row header = sheet.getRow(0);
                if (header == null || !isName(data.value(header, 0)) || !isPassword(data.value(header, 1))) {
                    throw new InvalidSheet("Dòng 1 cần hai cột A và B lần lượt là Họ và tên (username) và password.");
                }
                var names = new HashMap<String, Integer>();
                for (Row row : sheet) {
                    int line = row.getRowNum() + 1;
                    for (Cell cell : row) {
                        if (cell.getColumnIndex() > 1 && !data.value(row, cell.getColumnIndex()).isBlank()) {
                            throw new InvalidSheet("Dòng " + line + " có dữ liệu ngoài cột A và B.");
                        }
                    }
                    if (line == 1) continue;
                    String user = Normalizer.normalize(data.value(row, 0).strip(), Normalizer.Form.NFC);
                    String password = data.value(row, 1);
                    if (user.isEmpty() && password.isBlank()) continue;
                    if (data.rows.size() >= MAX_ACCOUNTS) {
                        throw new InvalidSheet("Mỗi lần nhập tối đa " + MAX_ACCOUNTS + " tài khoản.");
                    }
                    if (user.isEmpty() || user.length() > 150
                            || user.chars().anyMatch(Character::isISOControl)) {
                        throw new InvalidSheet("Dòng " + line + " cần Họ và tên (username) dài 1–150 ký tự, không xuống dòng.");
                    }
                    if ("root".equalsIgnoreCase(user)) {
                        throw new InvalidSheet("Dòng " + line + " dùng tên root dành riêng cho quản trị viên.");
                    }
                    Integer first = names.putIfAbsent(user, line);
                    if (first != null) {
                        throw new InvalidSheet("Tên đăng nhập ở dòng " + line + " trùng dòng " + first + ".");
                    }
                    if (password.length() < 6 || password.length() > 128 || password.isBlank()
                            || password.chars().anyMatch(Character::isISOControl)) {
                        throw new InvalidSheet("Mật khẩu ở dòng " + line + " phải có 6–128 ký tự, không xuống dòng.");
                    }
                    data.rows.add(new RowData(line, user, password.toCharArray()));
                }
                if (data.rows.isEmpty()) throw new InvalidSheet("Thêm tài khoản vào file mẫu từ dòng 2.");
            }
            return data;
        } catch (InvalidSheet e) {
            data.close();
            throw e;
        } catch (IOException | RuntimeException e) {
            data.close();
            throw new IllegalArgumentException("Không đọc được Excel. Hãy dùng .xlsx hoặc .xls hợp lệ, không đặt mật khẩu mở tệp.");
        }
    }

    public List<RowData> rows() { return List.copyOf(rows); }

    @Override public void close() {
        for (var row : rows) Arrays.fill(row.password(), '\0');
        rows.clear();
    }

    private String value(Row row, int index) {
        Cell cell = row.getCell(index);
        if (cell == null) return "";
        switch (cell.getCellType()) {
            case BLANK: return "";
            case STRING: return cell.getStringCellValue();
            case NUMERIC:
                double n = cell.getNumericCellValue();
                if (!DateUtil.isCellDateFormatted(cell) && n >= 0 && n == Math.rint(n) && n < 1e15) {
                    String shown = formatter.formatCellValue(cell);
                    if (shown.matches("[0-9]+")) return shown;
                }
                break;
            default: break;
        }
        throw new InvalidSheet("Ô " + cell.getAddress() + " cần nhập dưới dạng văn bản, không dùng công thức hay ngày tháng.");
    }

    private static String label(String s) {
        return Normalizer.normalize(s.strip().toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replace('đ', 'd').replaceAll("[\\p{M}\\s_-]", "");
    }

    private static boolean isName(String s) {
        return List.of("username", "tendangnhap", "taikhoan", "tentaikhoan", "hovaten", "hoten").contains(label(s));
    }

    private static boolean isPassword(String s) {
        return List.of("password", "matkhau").contains(label(s));
    }

    // XLSX là tệp ZIP. Chặn tệp nén nhỏ nhưng bung ra quá lớn trước khi tạo workbook.
    private static void checkArchive(byte[] bytes) throws IOException {
        if (bytes.length < 2 || bytes[0] != 'P' || bytes[1] != 'K') return;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            byte[] buffer = new byte[8192];
            int total = 0, count = 0;
            while (zip.getNextEntry() != null) {
                if (++count > 250) throw new InvalidSheet("Tệp có quá nhiều thành phần. Hãy dùng file mẫu.");
                int n;
                while ((n = zip.read(buffer)) != -1) {
                    total += n;
                    if (total > 12 * 1024 * 1024) throw new InvalidSheet("Dữ liệu sau khi giải nén vượt 12 MB.");
                }
            }
        }
    }

    private static final class InvalidSheet extends IllegalArgumentException {
        InvalidSheet(String message) { super(message); }
    }
}
