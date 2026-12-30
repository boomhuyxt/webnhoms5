package com.cinevault.cau2;

import com.cinevault.benchmark.FormatBenchmark;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.Semaphore;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.cinevault.web.HttpIO.*;

/** Câu 2. employee.csv chứa nhân sự. Excel chỉ dùng để cấp tài khoản Client trong MySQL. */
public final class NhanSu {
    private static final String MASKED_PASS = "••••••";
    private final DBAccess db;
    private final EmployeeCsvService csv;
    private final Semaphore importing = new Semaphore(1);

    public NhanSu(Path shared, DBAccess db) {
        this.db = db;
        this.csv = new EmployeeCsvService(shared);
    }

    public List<EmployeeCsvService.EmployeeRecord> list() throws IOException {
        return csv.readAllEmployees();
    }

    public List<Map<String, String>> listMasked() throws IOException {
        return list().stream().map(NhanSu::maskedView).toList();
    }

    private static Map<String, String> maskedView(EmployeeCsvService.EmployeeRecord r) {
        var view = new LinkedHashMap<String, String>();
        view.put("employeeId", r.getEmployeeId());
        view.put("fullName", r.getFullName());
        view.put("pass", MASKED_PASS);
        view.put("role", r.getRole());
        return view;
    }

    public synchronized Object add(HttpExchange e) throws IOException {
        var body = json(e);
        String employeeId = EmployeeCsvService.validateRequiredText(text(body, "employeeId"), "Mã nhân viên");
        String fullName = EmployeeCsvService.validateRequiredText(text(body, "fullName"), "Họ và tên");
        String rawPass = body.has("pass") && body.get("pass").isJsonPrimitive()
                ? body.get("pass").getAsString() : "";
        String validatedPass = EmployeeCsvService.validatePassword(rawPass);
        String role = EmployeeCsvService.validateRole(text(body, "role"));
        if (list().stream().anyMatch(r -> r.getEmployeeId().equalsIgnoreCase(employeeId))) {
            throw new IllegalArgumentException("Mã nhân viên này đã tồn tại.");
        }
        for (String field : List.of(employeeId, fullName, role)) {
            if (field.length() > 150 || "=+-@".indexOf(field.charAt(0)) >= 0) {
                throw new IllegalArgumentException("Mỗi ô tối đa 150 ký tự và không bắt đầu bằng dấu công thức.");
            }
        }
        var values = List.of(employeeId, fullName, validatedPass, role);
        try (var scanner = new Scanner(String.join("\n", values) + "\n");
                var sink = new PrintStream(OutputStream.nullOutputStream())) {
            var result = csv.promptAndAppend(scanner, sink, sink);
            return Map.of("record", maskedView(result.getRecord()), "bytes", result.getFileSizeBytes(),
                    "employees", listMasked());
        }
    }

    public void export(HttpExchange e, String format) throws IOException {
        if (list().isEmpty()) throw new IllegalArgumentException("Danh sách nhân sự đang trống.");
        if ("csv".equals(format) || "excel-vn".equals(format)) {
            Path file = "csv".equals(format) ? csv.getCsvPath() : csv.exportForExcelVn();
            download(e, file, "csv".equals(format) ? "employee-comma.csv" : "employee.csv", "text/csv; charset=UTF-8");
            return;
        }
        if (!"json".equals(format) && !"xml".equals(format)) {
            throw new IllegalArgumentException("Định dạng xuất không hợp lệ.");
        }
        Path tmp = Files.createTempFile("employees-", "." + format);
        try {
            if ("json".equals(format)) FormatBenchmark.writeJson(list(), tmp);
            else FormatBenchmark.writeXml(list(), tmp);
            download(e, tmp, "employee." + format, "application/" + format + "; charset=UTF-8");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public void importExcel(HttpExchange e) throws IOException, SQLException {
        if (!importing.tryAcquire()) {
            error(e, 409, "Đang xử lý một tệp Excel. Hãy thử lại sau.");
            return;
        }
        try {
            if (!admin(e)) {
                error(e, 403, "Mật khẩu quản trị CineVault chưa đúng.");
                return;
            }
            String filename = param(e, "fileName").toLowerCase(Locale.ROOT);
            if (!filename.endsWith(".xlsx") && !filename.endsWith(".xls")) {
                throw new IllegalArgumentException("Hãy chọn tệp Excel .xlsx hoặc .xls.");
            }
            byte[] bytes = body(e, AccountExcel.MAX_BYTES);
            try (var excel = AccountExcel.read(bytes)) {
                var rows = excel.rows();
                db.createClients(rows);
                ok(e, Map.of("created", rows.size(), "usernames", rows.stream().map(AccountExcel.RowData::username).toList()));
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        } finally {
            importing.release();
        }
    }

    private boolean admin(HttpExchange e) throws SQLException {
        String auth = e.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Basic ") || auth.length() > 1024) return false;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(auth.substring(6));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        char[] password = null;
        try {
            var chars = UTF_8.decode(java.nio.ByteBuffer.wrap(bytes));
            if (!chars.toString().startsWith("root:")) return false;
            chars.position(5);
            password = new char[chars.remaining()];
            chars.get(password);
            if (chars.hasArray()) Arrays.fill(chars.array(), '\0');
            return db.dangNhap("root", password);
        } finally {
            Arrays.fill(bytes, (byte) 0);
            if (password != null) Arrays.fill(password, '\0');
        }
    }
}
