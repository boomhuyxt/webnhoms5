package com.mycompany.webnhoms5.resources;

import com.cinevault.benchmark.FormatBenchmark;
import com.cinevault.core.EmployeeCsvService;
import com.cinevault.core.EmployeeCsvService.AppendResult;
import com.cinevault.core.EmployeeCsvService.EmployeeRecord;
import com.cinevault.net.TcpKeyLogServer;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;

/**
 * REST API cho Module 2: Quan ly Ky thuat vien &amp; Bien tap vien Kho Phim
 * su dung {@link Scanner} va {@link java.io.PrintWriter} (UTF-8 co BOM cho Excel).
 */
@Path("employees")
@Produces(MediaType.APPLICATION_JSON)
public class EmployeeCsvResource {

    private EmployeeCsvService service() {
        return new EmployeeCsvService(TcpKeyLogServer.resolveSharedDataDir());
    }

    @GET
    public Response listEmployees() {
        try {
            EmployeeCsvService csvService = service();
            java.nio.file.Path csvPath = csvService.getCsvPath();
            List<EmployeeRecord> records = csvService.readAllEmployees();
            long sizeBytes = Files.exists(csvPath) ? Files.size(csvPath) : 0L;
            boolean hasBom = checkUtf8Bom(csvPath);

            JsonArrayBuilder rows = Json.createArrayBuilder();
            for (EmployeeRecord r : records) {
                rows.add(toJson(r));
            }
            JsonArrayBuilder roles = Json.createArrayBuilder();
            for (String role : EmployeeCsvService.ALLOWED_ROLES) {
                roles.add(role);
            }

            return Response.ok(Json.createObjectBuilder()
                    .add("csvFileName", EmployeeCsvService.CSV_FILE_NAME)
                    .add("csvPath", csvPath.toAbsolutePath().normalize().toString())
                    .add("fileSizeBytes", sizeBytes)
                    .add("hasBom", hasBom)
                    .add("count", records.size())
                    .add("allowedRoles", roles)
                    .add("employees", rows)
                    .build()).build();
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Không đọc được employee.csv: " + e.getMessage());
        }
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response addEmployee(String body) {
        try {
            JsonObject req = parseJsonObject(body);
            EmployeeCsvService csvService = service();
            String rawLine = req.getString("rawLine", "").trim();

            if (!rawLine.isEmpty()) {
                List<AppendResult> added = new ArrayList<>();
                try (Scanner scanner = new Scanner(rawLine)) {
                    int lineIdx = 0;
                    while (scanner.hasNextLine()) {
                        lineIdx++;
                        String line = scanner.nextLine();
                        if (lineIdx == 1 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                            line = line.substring(1);
                        }
                        if (line.trim().isEmpty()) {
                            continue;
                        }
                        List<String> cols = parseScannerLine(line);
                        if (cols.size() != 4) {
                            return error(Response.Status.BAD_REQUEST,
                                    "Dòng " + lineIdx + " cần đúng 4 trường: Mã NV, Họ tên, Vai trò, Ca trực.");
                        }
                        EmployeeRecord validated = csvService.validateEmployee(
                                cols.get(0), cols.get(1), cols.get(2), cols.get(3));
                        added.add(csvService.appendEmployee(validated));
                    }
                }
                if (added.isEmpty()) {
                    return error(Response.Status.BAD_REQUEST, "Không có dòng dữ liệu nhân sự nào hợp lệ.");
                }
                JsonArrayBuilder addedJson = Json.createArrayBuilder();
                JsonArrayBuilder logs = Json.createArrayBuilder();
                for (AppendResult res : added) {
                    addedJson.add(toJson(res.getRecord()));
                    logs.add(res.getLogLine());
                }
                AppendResult last = added.get(added.size() - 1);
                return Response.ok(Json.createObjectBuilder()
                        .add("addedCount", added.size())
                        .add("scannerUsed", true)
                        .add("bomWritten", added.stream().anyMatch(AppendResult::isBomWritten))
                        .add("headerWritten", added.stream().anyMatch(AppendResult::isHeaderWritten))
                        .add("fileSizeBytes", last.getFileSizeBytes())
                        .add("csvPath", last.getCsvPath().toString())
                        .add("added", addedJson)
                        .add("logs", logs)
                        .build()).build();
            }

            String employeeId = req.getString("employeeId", "");
            String fullName = req.getString("fullName", "");
            String role = req.getString("role", "");
            String shift = req.getString("shift", "");

            AppendResult res = csvService.appendEmployee(employeeId, fullName, role, shift);
            return Response.ok(Json.createObjectBuilder()
                    .add("addedCount", 1)
                    .add("scannerUsed", false)
                    .add("bomWritten", res.isBomWritten())
                    .add("headerWritten", res.isHeaderWritten())
                    .add("fileSizeBytes", res.getFileSizeBytes())
                    .add("csvPath", res.getCsvPath().toString())
                    .add("added", Json.createArrayBuilder().add(toJson(res.getRecord())))
                    .add("logs", Json.createArrayBuilder().add(res.getLogLine()))
                    .build()).build();
        } catch (EmployeeCsvService.ValidationException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IllegalArgumentException | JsonException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Không ghi được employee.csv: " + e.getMessage());
        }
    }

    @GET
    @Path("export/{format}")
    public Response exportEmployees(@PathParam("format") String rawFormat) {
        String format = rawFormat == null ? "" : rawFormat.trim().toLowerCase(Locale.ROOT);
        EmployeeCsvService csvService = service();
        java.nio.file.Path tempFile = null;
        try {
            List<EmployeeRecord> records = csvService.readAllEmployees();
            byte[] bytes;
            String fileName;
            String mimeType;

            switch (format) {
                case "csv" -> {
                    java.nio.file.Path csvPath = csvService.getCsvPath();
                    if (!Files.exists(csvPath)) {
                        tempFile = Files.createTempFile("employee-empty-", ".csv");
                        FormatBenchmark.writeCsv(records, tempFile);
                        bytes = Files.readAllBytes(tempFile);
                    } else {
                        bytes = Files.readAllBytes(csvPath);
                    }
                    fileName = "employee.csv";
                    mimeType = "text/csv; charset=UTF-8";
                }
                case "excel-vn" -> {
                    tempFile = Files.createTempFile("employee-excel-vn-", ".csv");
                    csvService.exportForExcelVn(tempFile);
                    bytes = Files.readAllBytes(tempFile);
                    fileName = "employee_excel_vn.csv";
                    mimeType = "text/csv; charset=UTF-8";
                }
                case "json" -> {
                    tempFile = Files.createTempFile("employee-", ".json");
                    FormatBenchmark.writeJson(records, tempFile);
                    bytes = Files.readAllBytes(tempFile);
                    fileName = "employee.json";
                    mimeType = "application/json; charset=UTF-8";
                }
                case "xml" -> {
                    tempFile = Files.createTempFile("employee-", ".xml");
                    FormatBenchmark.writeXml(records, tempFile);
                    bytes = Files.readAllBytes(tempFile);
                    fileName = "employee.xml";
                    mimeType = "application/xml; charset=UTF-8";
                }
                default -> {
                    return error(Response.Status.BAD_REQUEST, "Định dạng export không hỗ trợ: " + format);
                }
            }

            return Response.ok(bytes, mimeType)
                    .header("Content-Disposition", "attachment; filename=\"" + fileName + "\"")
                    .header("Content-Length", bytes.length)
                    .build();
        } catch (IOException e) {
            return error(Response.Status.INTERNAL_SERVER_ERROR, "Lỗi xuất dữ liệu " + format + ": " + e.getMessage());
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static List<String> parseScannerLine(String line) throws IOException {
        if (line.contains("|") && !line.contains(",")) {
            return Arrays.stream(line.split("\\|", -1)).map(String::trim).toList();
        }
        if (line.contains(";") && !line.contains(",")) {
            return Arrays.stream(line.split(";", -1)).map(String::trim).toList();
        }
        return EmployeeCsvService.parseCsvLine(line);
    }

    private static boolean checkUtf8Bom(java.nio.file.Path file) throws IOException {
        if (!Files.exists(file) || Files.size(file) < 3) {
            return false;
        }
        byte[] head = new byte[3];
        try (InputStream in = Files.newInputStream(file)) {
            int n = in.read(head);
            return n == 3
                    && head[0] == EmployeeCsvService.UTF8_BOM[0]
                    && head[1] == EmployeeCsvService.UTF8_BOM[1]
                    && head[2] == EmployeeCsvService.UTF8_BOM[2];
        }
    }

    private static JsonObject toJson(EmployeeRecord r) {
        return Json.createObjectBuilder()
                .add("employeeId", r.getEmployeeId())
                .add("fullName", r.getFullName())
                .add("role", r.getRole())
                .add("shift", r.getShift())
                .build();
    }

    private static JsonObject parseJsonObject(String body) {
        try (var reader = Json.createReader(new StringReader(body == null || body.isBlank() ? "{}" : body))) {
            return reader.readObject();
        }
    }

    private static Response error(Response.Status status, String message) {
        return Response.status(status)
                .entity(Json.createObjectBuilder()
                        .add("error", message != null ? message : "Yêu cầu không hợp lệ")
                        .build())
                .build();
    }
}
