package com.cinevault.cau2;

import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Scanner;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Core employee CSV validation, console input ({@link Scanner}), and UTF-8 with BOM export service
 * ({@link PrintWriter} wrapping {@link OutputStreamWriter}) for CineVault Transfer (TV1-04).
 *
 * <p>Designed to stay completely independent from Jakarta EE, MySQL, Web frameworks, and Docker so
 * both the console demo and Web UI (TV3) can call the exact same validation and append methods on
 * any configured data directory (default {@code shared_data/}).</p>
 */
public class EmployeeCsvService {

    public static final Path DEFAULT_DATA_DIR = Path.of("shared_data");
    public static final String CSV_FILE_NAME = "employee.csv";
    public static final List<String> ALLOWED_ROLES = List.of("Biên tập", "Kỹ thuật", "Kiểm duyệt");
    public static final List<String> CSV_HEADERS = List.of("STT (Mã nhân viên)", "Họ và tên", "pass", "Vai trò");
    public static final String CSV_HEADER_LINE = "STT (Mã nhân viên),Họ và tên,pass,Vai trò";
    public static final int MIN_PASSWORD_LENGTH = 6;
    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int PBKDF2_ITERATIONS = 600_000;
    public static final String PASSWORD_HASH_PREFIX = "pbkdf2_sha256";
    public static final byte[] UTF8_BOM = new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF };

    private static final String CSV_CRLF = "\r\n";
    private static final Locale VI_LOCALE = Locale.forLanguageTag("vi-VN");
    private static final SecureRandom PASSWORD_RANDOM = new SecureRandom();
    private static final Pattern PASSWORD_HASH_PATTERN =
            Pattern.compile("^pbkdf2_sha256\\$([1-9][0-9]{0,7})\\$([0-9a-f]{32})\\$([0-9a-f]{64})$");
    private static final Object LOCK_REGISTRY_GUARD = new Object();
    private static final List<JvmFileLockEntry> ACTIVE_FILE_LOCKS = new ArrayList<>();

    private final Path dataDir;
    private final Path csvPath;

    /**
     * Creates a service using the default data directory ({@code shared_data/}).
     */
    public EmployeeCsvService() {
        this(DEFAULT_DATA_DIR);
    }

    /**
     * Creates a service using a caller-specified data directory.
     *
     * @param dataDir directory where {@value #CSV_FILE_NAME} will be stored
     */
    public EmployeeCsvService(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir must not be null");
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.csvPath = this.dataDir.resolve(CSV_FILE_NAME).normalize();
    }

    public Path getDataDir() {
        return dataDir;
    }

    /**
     * Returns the resolved path to {@code employee.csv} inside {@link #getDataDir()} (used by
     * TV3 Web UI for CSV download).
     */
    public Path getCsvPath() {
        return csvPath;
    }

    /**
     * Validates and normalizes all four stored employee fields without touching the filesystem.
     *
     * <p>The {@code pass} column stored in CSV must already be a valid PBKDF2-HMAC-SHA256 hash.
     * To accept a raw password from user input and hash it before storage, use
     * {@link #createEmployeeWithRawPassword(String, String, String, String)}.</p>
     */
    public EmployeeRecord validateEmployee(
            String employeeId,
            String fullName,
            String passHash,
            String role
    ) {
        String normalizedId = validateRequiredText(employeeId, "Mã nhân viên");
        String normalizedName = validateRequiredText(fullName, "Họ và tên");
        String normalizedPassHash = validatePasswordHash(passHash);
        String normalizedRole = validateRole(role);
        return new EmployeeRecord(normalizedId, normalizedName, normalizedPassHash, normalizedRole);
    }

    /**
     * Validates raw user input and hashes {@code rawPass} with PBKDF2-HMAC-SHA256 using a fresh
     * 16-byte random salt so plaintext passwords are never persisted.
     */
    public EmployeeRecord createEmployeeWithRawPassword(
            String employeeId,
            String fullName,
            String rawPass,
            String role
    ) {
        String normalizedId = validateRequiredText(employeeId, "Mã nhân viên");
        String normalizedName = validateRequiredText(fullName, "Họ và tên");
        String validatedRawPass = validatePassword(rawPass);
        String normalizedRole = validateRole(role);
        return new EmployeeRecord(normalizedId, normalizedName, hashPassword(validatedRawPass), normalizedRole);
    }

    /**
     * Validates a raw password: rejects null/blank values, control characters or line separators,
     * and enforces length between {@value #MIN_PASSWORD_LENGTH} and {@value #MAX_PASSWORD_LENGTH}.
     */
    public static String validatePassword(String rawPass) {
        if (rawPass == null || rawPass.isBlank()) {
            throw new ValidationException("pass", "pass không được để trống.");
        }
        if (containsForbiddenLineSeparatorOrNul(rawPass)
                || rawPass.chars().anyMatch(Character::isISOControl)) {
            throw new ValidationException(
                    "pass",
                    "pass không được chứa ký tự điều khiển hoặc ký tự xuống dòng."
            );
        }
        if (rawPass.length() < MIN_PASSWORD_LENGTH || rawPass.length() > MAX_PASSWORD_LENGTH) {
            throw new ValidationException(
                    "pass",
                    "pass phải dài từ " + MIN_PASSWORD_LENGTH + " đến " + MAX_PASSWORD_LENGTH + " ký tự."
            );
        }
        return rawPass;
    }

    /**
     * Validates that a stored {@code pass} value is in {@code pbkdf2_sha256$<iter>$<salt>$<hash>} format.
     */
    public static String validatePasswordHash(String passHash) {
        if (passHash == null || passHash.isBlank()) {
            throw new ValidationException("pass", "pass không được để trống.");
        }
        if (!PASSWORD_HASH_PATTERN.matcher(passHash).matches()) {
            throw new ValidationException(
                    "pass",
                    "pass lưu trữ phải là bản băm PBKDF2-HMAC-SHA256 hợp lệ."
            );
        }
        return passHash;
    }

    /**
     * Hashes a validated raw password with PBKDF2-HMAC-SHA256 ({@value #PBKDF2_ITERATIONS} rounds,
     * random 16-byte salt, 256-bit derived key).
     */
    public static String hashPassword(String rawPass) {
        String valid = validatePassword(rawPass);
        byte[] salt = new byte[16];
        PASSWORD_RANDOM.nextBytes(salt);
        char[] chars = valid.toCharArray();
        byte[] derived = null;
        try {
            derived = derivePbkdf2(chars, salt, PBKDF2_ITERATIONS);
            HexFormat hex = HexFormat.of();
            return PASSWORD_HASH_PREFIX + "$" + PBKDF2_ITERATIONS + "$"
                    + hex.formatHex(salt) + "$" + hex.formatHex(derived);
        } finally {
            Arrays.fill(chars, '\0');
            if (derived != null) {
                Arrays.fill(derived, (byte) 0);
            }
        }
    }

    /**
     * Verifies a raw password against a stored {@code pbkdf2_sha256$<iter>$<salt>$<hash>} value
     * in constant time.
     */
    public static boolean verifyPassword(String rawPass, String storedHash) {
        if (rawPass == null || rawPass.isEmpty() || storedHash == null) {
            return false;
        }
        Matcher matcher = PASSWORD_HASH_PATTERN.matcher(storedHash);
        if (!matcher.matches()) {
            return false;
        }
        int iterations = Integer.parseInt(matcher.group(1));
        HexFormat hex = HexFormat.of();
        byte[] salt = hex.parseHex(matcher.group(2));
        byte[] expected = hex.parseHex(matcher.group(3));
        char[] chars = rawPass.toCharArray();
        byte[] computed = null;
        try {
            computed = derivePbkdf2(chars, salt, iterations);
            return MessageDigest.isEqual(computed, expected);
        } finally {
            Arrays.fill(chars, '\0');
            if (computed != null) {
                Arrays.fill(computed, (byte) 0);
            }
        }
    }

    private static byte[] derivePbkdf2(char[] secret, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(secret, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("JDK thiếu PBKDF2WithHmacSHA256.", ex);
        } finally {
            spec.clearPassword();
        }
    }

    /**
     * Validates a single required text field: trims leading/trailing whitespace, preserves spaces
     * between words, and rejects blank values, NUL, or any ASCII/Unicode line terminator
     * ({@code \r}, {@code \n}, {@code U+0085}, {@code U+2028}, {@code U+2029}).
     */
    public static String validateRequiredText(String rawValue, String fieldName) {
        if (rawValue == null) {
            throw new ValidationException(fieldName, fieldName + " không được để trống.");
        }
        if (containsForbiddenLineSeparatorOrNul(rawValue)) {
            throw new ValidationException(
                    fieldName,
                    fieldName + " không được chứa ký tự xuống dòng (CR/LF/NEL/LS/PS) hoặc NUL."
            );
        }
        String normalized = Normalizer.normalize(rawValue.strip(), Normalizer.Form.NFC);
        if (normalized.isEmpty()) {
            throw new ValidationException(fieldName, fieldName + " không được để trống.");
        }
        return normalized;
    }

    /**
     * Validates a role against {@link #ALLOWED_ROLES} (case-insensitive in Vietnamese locale,
     * returning the canonical role spelling).
     */
    public static String validateRole(String rawRole) {
        String normalized = validateRequiredText(rawRole, "Vai trò");
        String lowered = normalized.toLowerCase(VI_LOCALE);
        for (String allowed : ALLOWED_ROLES) {
            if (allowed.toLowerCase(VI_LOCALE).equals(lowered)) {
                return allowed;
            }
        }
        throw new ValidationException(
                "Vai trò",
                "Vai trò không hợp lệ: '" + normalized
                        + "'. Chỉ chấp nhận: " + String.join(" / ", ALLOWED_ROLES) + "."
        );
    }

    /**
     * Validates the four fields, hashes {@code rawPass} with PBKDF2-HMAC-SHA256, and appends one
     * record to {@code employee.csv} using UTF-8 with BOM written once at the start of a new or
     * empty file and a single 4-column header row.
     */
    public AppendResult appendEmployee(
            String employeeId,
            String fullName,
            String rawPass,
            String role
    ) throws IOException {
        EmployeeRecord record = createEmployeeWithRawPassword(employeeId, fullName, rawPass, role);
        return appendEmployee(record);
    }

    /**
     * Appends a validated {@link EmployeeRecord} (with already-hashed {@code pass}) to
     * {@code employee.csv} using {@link PrintWriter} wrapping {@link OutputStreamWriter} (UTF-8)
     * and verifies {@link PrintWriter#checkError()} before reporting success.
     */
    public AppendResult appendEmployee(EmployeeRecord record) throws IOException {
        Objects.requireNonNull(record, "record must not be null");
        // Re-validate defensively in case a caller constructed EmployeeRecord directly.
        EmployeeRecord validated = validateEmployee(
                record.getEmployeeId(),
                record.getFullName(),
                record.getPass(),
                record.getRole()
        );

        try (JvmFileLockHandle ignored = acquireJvmFileLock(csvPath)) {
            if (Files.isDirectory(csvPath)) {
                throw new IOException("Đường dẫn CSV là một thư mục, không phải tệp: " + csvPath);
            }
            Path parentDir = csvPath.getParent();
            if (parentDir != null) {
                Files.createDirectories(parentDir);
            }

            boolean existed = Files.exists(csvPath);
            long existingSize = existed ? Files.size(csvPath) : 0L;
            boolean writeBom = !existed || existingSize == 0L;
            boolean writeHeader = writeBom || isBomOnlyFile(csvPath, existingSize);
            boolean needsLeadingNewline = !writeHeader && existingSize > 0L
                    && !endsWithNewline(csvPath, existingSize);

            String csvLine = formatCsvRow(validated);

            try (OutputStream out = openAppendStream(csvPath)) {
                if (writeBom) {
                    out.write(UTF8_BOM);
                    out.flush();
                }
                PrintWriter writer = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), false);
                boolean writerClosed = false;
                try {
                    if (needsLeadingNewline) {
                        writer.print(CSV_CRLF);
                    }
                    if (writeHeader) {
                        writer.print(CSV_HEADER_LINE);
                        writer.print(CSV_CRLF);
                    }
                    writer.print(csvLine);
                    writer.print(CSV_CRLF);
                    writer.flush();
                    if (writer.checkError()) {
                        throw new IOException("Lỗi ghi dữ liệu vào tệp CSV (PrintWriter.checkError=true): " + csvPath);
                    }
                    writer.close();
                    writerClosed = true;
                    if (writer.checkError()) {
                        throw new IOException("Lỗi đóng luồng ghi tệp CSV (PrintWriter.checkError=true): " + csvPath);
                    }
                } finally {
                    if (!writerClosed) {
                        writer.close();
                    }
                }
            }

            long finalSize = Files.exists(csvPath) ? Files.size(csvPath) : 0L;
            String logLine = String.format(
                    "[CSV_APPEND] file=%s | employeeId=%s | role=%s | bomWritten=%s | headerWritten=%s | bytes=%d",
                    csvPath.getFileName(),
                    validated.getEmployeeId(),
                    validated.getRole(),
                    writeBom,
                    writeHeader,
                    finalSize
            );
            return new AppendResult(csvPath, validated, writeBom, writeHeader, finalSize, true, logLine);
        }
    }

    /**
     * Reads all employee records from {@code employee.csv} line-by-line using {@link Scanner}
     * (UTF-8), stripping a leading UTF-8 BOM and header row when present.
     *
     * @return immutable list of parsed records (empty if the CSV file does not exist or is empty)
     * @throws IOException if reading fails or a data line does not contain 4 valid columns
     */
    public List<EmployeeRecord> readAllEmployees() throws IOException {
        try (JvmFileLockHandle ignored = acquireJvmFileLock(csvPath)) {
            if (!Files.exists(csvPath)) {
                return List.of();
            }
            if (Files.isDirectory(csvPath)) {
                throw new IOException("Đường dẫn CSV là một thư mục, không phải tệp: " + csvPath);
            }
            if (Files.size(csvPath) == 0L) {
                return List.of();
            }

            List<EmployeeRecord> records = new ArrayList<>();
            boolean firstLine = true;
            int lineNumber = 0;

            try (Scanner scanner = new Scanner(csvPath, StandardCharsets.UTF_8)) {
                while (scanner.hasNextLine()) {
                    lineNumber++;
                    String line = scanner.nextLine();
                    if (firstLine) {
                        firstLine = false;
                        line = stripLeadingBom(line);
                        if (line.isBlank()) {
                            continue;
                        }
                        List<String> headerCols = parseCsvLine(line);
                        if (headerCols.equals(CSV_HEADERS)) {
                            continue;
                        }
                    }
                    if (line.isBlank()) {
                        continue;
                    }
                    List<String> cols = parseCsvLine(line);
                    if (cols.size() != 4) {
                        throw new IOException(String.format(
                                "Dòng %d trong %s có %d cột (yêu cầu đúng 4 cột).",
                                lineNumber,
                                csvPath.getFileName(),
                                cols.size()
                        ));
                    }
                    try {
                        records.add(validateEmployee(cols.get(0), cols.get(1), cols.get(2), cols.get(3)));
                    } catch (ValidationException ex) {
                        throw new IOException(String.format(
                                "Dòng %d trong %s chứa dữ liệu không hợp lệ (%s): %s",
                                lineNumber,
                                csvPath.getFileName(),
                                ex.getFieldName(),
                                ex.getMessage()
                        ), ex);
                    }
                }
                if (scanner.ioException() != null) {
                    throw scanner.ioException();
                }
            }
            return Collections.unmodifiableList(records);
        }
    }

    /**
     * Exports the current records from canonical comma-delimited {@code employee.csv} into a
     * semicolon-delimited UTF-8 with BOM file at {@code <dataDir>/excel-vn/employee.csv} so
     * Microsoft Excel configured with Vietnamese/European regional settings ({@code ListSeparator=;})
     * opens all 4 columns directly on double-click without altering the shared RFC 4180 CSV.
     */
    public Path exportForExcelVn() throws IOException {
        return exportForExcelVn(dataDir.resolve("excel-vn").resolve(CSV_FILE_NAME));
    }

    /**
     * Exports the current records from {@code employee.csv} into {@code outputFile} using semicolon
     * ({@code ;}) delimiter and UTF-8 BOM for direct opening in {@code vi-VN} Excel.
     */
    public Path exportForExcelVn(Path outputFile) throws IOException {
        return exportForExcelLocale(outputFile, ';');
    }

    /**
     * Exports the current records from {@code employee.csv} into a separate regional Excel file
     * with UTF-8 BOM and the specified delimiter ({@code ';'} or {@code ','}).
     *
     * <p>Refuses to overwrite the canonical {@link #getCsvPath()} file and uses a staging temp file
     * plus {@link PrintWriter#checkError()} before publishing {@code outputFile}.</p>
     */
    public Path exportForExcelLocale(Path outputFile, char delimiter) throws IOException {
        Objects.requireNonNull(outputFile, "outputFile must not be null");
        if (delimiter != ';' && delimiter != ',') {
            throw new IllegalArgumentException("Chỉ hỗ trợ dấu phân cách ';' hoặc ',' khi xuất bản Excel.");
        }
        Path normalizedOut = outputFile.toAbsolutePath().normalize();
        if (Files.isDirectory(normalizedOut)) {
            throw new IOException("Đường dẫn đích xuất Excel là một thư mục: " + normalizedOut);
        }
        if (resolveLockKey(normalizedOut).equals(resolveLockKey(csvPath))
                || (Files.exists(normalizedOut) && Files.exists(csvPath) && Files.isSameFile(normalizedOut, csvPath))) {
            throw new IllegalArgumentException(
                    "Đường dẫn xuất Excel không được ghi đè tệp CSV dùng chung gốc: " + normalizedOut
            );
        }

        List<EmployeeRecord> records = readAllEmployees();
        return writeDelimitedCsv(records, normalizedOut, delimiter);
    }

    /**
     * Writes an arbitrary list of {@link EmployeeRecord} rows (e.g. queried directly from MySQL)
     * to {@code outputFile} with a single UTF-8 BOM and the specified delimiter ({@code ';'}
     * quoted for Vietnamese Excel, or {@code ','} RFC 4180).
     */
    public static Path writeDelimitedCsv(List<EmployeeRecord> records, Path outputFile, char delimiter)
            throws IOException {
        Objects.requireNonNull(records, "records must not be null");
        Objects.requireNonNull(outputFile, "outputFile must not be null");
        if (delimiter != ';' && delimiter != ',') {
            throw new IllegalArgumentException("Chỉ hỗ trợ dấu phân cách ';' hoặc ',' khi xuất CSV.");
        }
        Path normalizedOut = outputFile.toAbsolutePath().normalize();
        Path parent = normalizedOut.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path staging = Files.createTempFile(parent != null ? parent : DEFAULT_DATA_DIR, ".cinevault-excel-export-", ".tmp");
        boolean published = false;
        try {
            try (OutputStream out = new FileOutputStream(staging.toFile(), false)) {
                out.write(UTF8_BOM);
                out.flush();
                PrintWriter writer = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), false);
                boolean writerClosed = false;
                try {
                    if (delimiter == ';') {
                        writer.print(formatQuotedDelimitedRow(CSV_HEADERS, delimiter));
                        writer.print(CSV_CRLF);
                        for (EmployeeRecord rec : records) {
                            writer.print(formatQuotedDelimitedRow(
                                    List.of(rec.getEmployeeId(), rec.getFullName(), rec.getPass(), rec.getRole()),
                                    delimiter
                            ));
                            writer.print(CSV_CRLF);
                        }
                    } else {
                        writer.print(CSV_HEADER_LINE);
                        writer.print(CSV_CRLF);
                        for (EmployeeRecord rec : records) {
                            writer.print(formatCsvRow(rec));
                            writer.print(CSV_CRLF);
                        }
                    }
                    writer.flush();
                    if (writer.checkError()) {
                        throw new IOException("Lỗi ghi bản xuất CSV (PrintWriter.checkError=true): " + normalizedOut);
                    }
                    writer.close();
                    writerClosed = true;
                    if (writer.checkError()) {
                        throw new IOException("Lỗi đóng luồng bản xuất CSV (PrintWriter.checkError=true): " + normalizedOut);
                    }
                } finally {
                    if (!writerClosed) {
                        writer.close();
                    }
                }
            }
            Files.move(staging, normalizedOut, StandardCopyOption.REPLACE_EXISTING);
            published = true;
            return normalizedOut;
        } finally {
            if (!published) {
                Files.deleteIfExists(staging);
            }
        }
    }

    private static String formatQuotedDelimitedRow(List<String> fields, char delimiter) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                sb.append(delimiter);
            }
            sb.append('"').append(fields.get(i).replace("\"", "\"\"")).append('"');
        }
        return sb.toString();
    }

    /**
     * Interactively reads one employee record line-by-line from {@code scanner}, re-prompting on
     * blank fields or invalid roles, stripping a leading UTF-8 BOM ({@code U+FEFF}) on the first
     * input line if present, and appends the validated record to {@code employee.csv}.
     *
     * @param scanner input scanner (caller should construct with UTF-8)
     * @param out     output stream for prompts and confirmation
     * @param err     error stream for validation feedback
     * @return append result on success
     * @throws EOFException if the input ends before all four fields are validly entered
     * @throws IOException  if writing to {@code employee.csv} fails
     */
    public AppendResult promptAndAppend(Scanner scanner, PrintStream out, PrintStream err)
            throws IOException {
        return promptAndAppend(scanner, out, err, true);
    }

    private AppendResult promptAndAppend(
            Scanner scanner,
            PrintStream out,
            PrintStream err,
            boolean stripLeadingBomOnFirstLine
    ) throws IOException {
        Objects.requireNonNull(scanner, "scanner must not be null");
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");

        String employeeId = promptField(
                scanner,
                out,
                err,
                "Nhập STT (Mã nhân viên): ",
                raw -> validateRequiredText(raw, "Mã nhân viên"),
                stripLeadingBomOnFirstLine
        );
        String fullName = promptField(
                scanner,
                out,
                err,
                "Nhập Họ và tên (username): ",
                raw -> validateRequiredText(raw, "Họ và tên"),
                false
        );
        String rawPass = promptField(
                scanner,
                out,
                err,
                "Nhập pass (6-128 ký tự): ",
                EmployeeCsvService::validatePassword,
                false
        );
        String role = promptField(
                scanner,
                out,
                err,
                "Nhập Vai trò (Biên tập / Kỹ thuật / Kiểm duyệt): ",
                EmployeeCsvService::validateRole,
                false
        );

        AppendResult result = appendEmployee(employeeId, fullName, rawPass, role);
        out.println(result.getLogLine());
        return result;
    }

    /**
     * Formats an {@link EmployeeRecord} into a single RFC 4180 CSV line (without trailing CRLF).
     */
    public static String formatCsvRow(EmployeeRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        return String.join(
                ",",
                escapeCsvField(record.getEmployeeId()),
                escapeCsvField(record.getFullName()),
                escapeCsvField(record.getPass()),
                escapeCsvField(record.getRole())
        );
    }

    /**
     * Escapes a CSV field according to RFC 4180: wraps in double quotes whenever the field
     * contains a comma, double quote, CR, or LF, doubling any internal double quote.
     */
    public static String escapeCsvField(String value) {
        Objects.requireNonNull(value, "value must not be null");
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\r') >= 0
                || value.indexOf('\n') >= 0;
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /**
     * Parses a single RFC 4180 CSV line (supporting quoted fields with commas and doubled quotes).
     */
    public static List<String> parseCsvLine(String line) throws IOException {
        Objects.requireNonNull(line, "line must not be null");
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean quoteClosed = false;

        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                        quoteClosed = true;
                    }
                } else {
                    current.append(ch);
                }
            } else if (quoteClosed) {
                if (ch == ',') {
                    fields.add(current.toString());
                    current.setLength(0);
                    quoteClosed = false;
                } else {
                    throw new IOException("Định dạng CSV không hợp lệ sau dấu nháy đóng ở vị trí " + i);
                }
            } else {
                if (ch == ',') {
                    fields.add(current.toString());
                    current.setLength(0);
                } else if (ch == '"' && current.length() == 0) {
                    inQuotes = true;
                } else if (ch == '"') {
                    throw new IOException("Dấu nháy kép không hợp lệ trong trường chưa bao ngoặc ở vị trí " + i);
                } else {
                    current.append(ch);
                }
            }
        }

        if (inQuotes) {
            throw new IOException("Thiếu dấu nháy kép đóng trong dòng CSV.");
        }
        fields.add(current.toString());
        return fields;
    }

    /**
     * Opens an append {@link OutputStream} for {@code path}. Package-private so tests can simulate
     * underlying write/close errors and verify {@link PrintWriter#checkError()} handling.
     */
    OutputStream openAppendStream(Path path) throws IOException {
        return new FileOutputStream(path.toFile(), true);
    }

    private static String promptField(
            Scanner scanner,
            PrintStream out,
            PrintStream err,
            String prompt,
            Function<String, String> validator,
            boolean stripLeadingBomOnFirstLine
    ) throws IOException {
        boolean firstLine = stripLeadingBomOnFirstLine;
        while (true) {
            out.print(prompt);
            out.flush();
            if (!scanner.hasNextLine()) {
                throw new EOFException("Hết dữ liệu nhập trước khi hoàn tất trường: " + prompt.strip());
            }
            String line = scanner.nextLine();
            if (firstLine) {
                firstLine = false;
                line = stripLeadingBom(line);
            }
            try {
                return validator.apply(line);
            } catch (ValidationException ex) {
                err.println("Lỗi nhập liệu: " + ex.getMessage() + " Vui lòng nhập lại.");
            }
        }
    }

    private static String stripLeadingBom(String line) {
        if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
            return line.substring(1);
        }
        return line;
    }

    private static boolean containsForbiddenLineSeparatorOrNul(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r'
                    || ch == '\n'
                    || ch == '\u0085'
                    || ch == '\u2028'
                    || ch == '\u2029'
                    || ch == '\0') {
                return true;
            }
        }
        return false;
    }

    /**
     * Acquires a JVM-wide file lock unified across canonical paths, POSIX {@code fileKey}s, and
     * OS hardlinks ({@link Files#isSameFile(Path, Path)}, which resolves NTFS hardlinks on Windows
     * even when {@code BasicFileAttributes.fileKey()} is {@code null}).
     */
    private static JvmFileLockHandle acquireJvmFileLock(Path path) {
        Path canonicalPath = resolveLockKey(path);
        Object fileKey = readFileKeyQuietly(canonicalPath);

        JvmFileLockEntry entry = null;
        synchronized (LOCK_REGISTRY_GUARD) {
            for (JvmFileLockEntry candidate : ACTIVE_FILE_LOCKS) {
                if (candidate.matches(canonicalPath, fileKey)) {
                    entry = candidate;
                    break;
                }
            }
            if (entry == null) {
                entry = new JvmFileLockEntry(fileKey);
                ACTIVE_FILE_LOCKS.add(entry);
            } else if (entry.fileKey == null && fileKey != null) {
                entry.fileKey = fileKey;
            }
            entry.refCount++;
            entry.pathRefCounts.merge(canonicalPath, 1, Integer::sum);
        }

        entry.lock.lock();
        return new JvmFileLockHandle(entry, canonicalPath);
    }

    private static Object readFileKeyQuietly(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return Files.readAttributes(path, BasicFileAttributes.class).fileKey();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean isSameFileQuietly(Path first, Path second) {
        if (!Files.exists(first) || !Files.exists(second)) {
            return false;
        }
        try {
            return Files.isSameFile(first, second);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static final class JvmFileLockEntry {
        final ReentrantLock lock = new ReentrantLock();
        final Map<Path, Integer> pathRefCounts = new HashMap<>();
        Object fileKey;
        int refCount;

        JvmFileLockEntry(Object fileKey) {
            this.fileKey = fileKey;
        }

        boolean matches(Path canonicalPath, Object candidateFileKey) {
            if (pathRefCounts.containsKey(canonicalPath)) {
                return true;
            }
            if (candidateFileKey != null && candidateFileKey.equals(fileKey)) {
                return true;
            }
            if (!Files.exists(canonicalPath)) {
                return false;
            }
            for (Path existingPath : pathRefCounts.keySet()) {
                if (isSameFileQuietly(canonicalPath, existingPath)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final class JvmFileLockHandle implements AutoCloseable {
        private final JvmFileLockEntry entry;
        private final Path canonicalPath;
        private boolean closed;

        JvmFileLockHandle(JvmFileLockEntry entry, Path canonicalPath) {
            this.entry = entry;
            this.canonicalPath = canonicalPath;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                entry.lock.unlock();
            } finally {
                synchronized (LOCK_REGISTRY_GUARD) {
                    entry.refCount--;
                    Integer pathCount = entry.pathRefCounts.get(canonicalPath);
                    if (pathCount != null) {
                        if (pathCount <= 1) {
                            entry.pathRefCounts.remove(canonicalPath);
                        } else {
                            entry.pathRefCounts.put(canonicalPath, pathCount - 1);
                        }
                    }
                    if (entry.refCount <= 0) {
                        ACTIVE_FILE_LOCKS.remove(entry);
                    }
                }
            }
        }
    }

    private static Path resolveLockKey(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        List<Path> missingSegments = new ArrayList<>();
        Path cursor = normalized;
        while (cursor != null) {
            if (Files.exists(cursor)) {
                try {
                    Path resolved = cursor.toRealPath();
                    for (int i = missingSegments.size() - 1; i >= 0; i--) {
                        resolved = resolved.resolve(missingSegments.get(i));
                    }
                    return resolved.normalize();
                } catch (IOException ignored) {
                    // Path state may have changed concurrently; keep walking to parent.
                }
            }
            Path fileName = cursor.getFileName();
            if (fileName == null) {
                return normalized;
            }
            missingSegments.add(fileName);
            cursor = cursor.getParent();
        }
        return normalized;
    }

    private static boolean isBomOnlyFile(Path path, long existingSize) throws IOException {
        if (existingSize != UTF8_BOM.length) {
            return false;
        }
        byte[] content = Files.readAllBytes(path);
        return Arrays.equals(content, UTF8_BOM);
    }

    private static boolean endsWithNewline(Path path, long existingSize) throws IOException {
        if (existingSize <= 0L) {
            return true;
        }
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r")) {
            raf.seek(existingSize - 1L);
            int lastByte = raf.read();
            return lastByte == '\n' || lastByte == '\r';
        }
    }

    /**
     * Exception thrown when employee input fails validation (empty field, invalid role, etc.).
     */
    public static final class ValidationException extends IllegalArgumentException {
        private final String fieldName;

        public ValidationException(String fieldName, String message) {
            super(message);
            this.fieldName = fieldName;
        }

        public String getFieldName() {
            return fieldName;
        }
    }

    /**
     * Immutable employee record with four validated columns:
     * {@code STT (Mã nhân viên), Họ và tên (username), pass (PBKDF2 hash), Vai trò}.
     */
    public static final class EmployeeRecord {
        private final String employeeId;
        private final String fullName;
        private final String pass;
        private final String role;

        public EmployeeRecord(String employeeId, String fullName, String pass, String role) {
            this.employeeId = Objects.requireNonNull(employeeId, "employeeId must not be null");
            this.fullName = Objects.requireNonNull(fullName, "fullName must not be null");
            this.pass = Objects.requireNonNull(pass, "pass must not be null");
            this.role = Objects.requireNonNull(role, "role must not be null");
        }

        public String getEmployeeId() {
            return employeeId;
        }

        public String getFullName() {
            return fullName;
        }

        public String getPass() {
            return pass;
        }

        public String getRole() {
            return role;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof EmployeeRecord that)) {
                return false;
            }
            return employeeId.equals(that.employeeId)
                    && fullName.equals(that.fullName)
                    && pass.equals(that.pass)
                    && role.equals(that.role);
        }

        @Override
        public int hashCode() {
            return Objects.hash(employeeId, fullName, pass, role);
        }

        @Override
        public String toString() {
            return "EmployeeRecord{"
                    + "employeeId='" + employeeId + '\''
                    + ", fullName='" + fullName + '\''
                    + ", pass='***'"
                    + ", role='" + role + '\''
                    + '}';
        }
    }

    /**
     * Result returned after successfully appending an employee record to {@code employee.csv}.
     */
    public static final class AppendResult {
        private final Path csvPath;
        private final EmployeeRecord record;
        private final boolean bomWritten;
        private final boolean headerWritten;
        private final long fileSizeBytes;
        private final boolean completed;
        private final String logLine;

        public AppendResult(
                Path csvPath,
                EmployeeRecord record,
                boolean bomWritten,
                boolean headerWritten,
                long fileSizeBytes,
                boolean completed,
                String logLine
        ) {
            this.csvPath = csvPath;
            this.record = record;
            this.bomWritten = bomWritten;
            this.headerWritten = headerWritten;
            this.fileSizeBytes = fileSizeBytes;
            this.completed = completed;
            this.logLine = logLine;
        }

        public Path getCsvPath() {
            return csvPath;
        }

        public String getCsvFileName() {
            return csvPath.getFileName().toString();
        }

        public EmployeeRecord getRecord() {
            return record;
        }

        public boolean isBomWritten() {
            return bomWritten;
        }

        public boolean isHeaderWritten() {
            return headerWritten;
        }

        public long getFileSizeBytes() {
            return fileSizeBytes;
        }

        public boolean isCompleted() {
            return completed;
        }

        public String getLogLine() {
            return logLine;
        }
    }

    /**
     * Console entry point for keyboard entry ({@link Scanner}) into {@code employee.csv} (TV1-04).
     *
     * <p>Usage:</p>
     * <pre>
     *   EmployeeCsvService [--data-dir &lt;dir&gt;] [--count &lt;n&gt;]
     *   EmployeeCsvService prompt [--data-dir &lt;dir&gt;] [--count &lt;n&gt;]
     *   EmployeeCsvService list [--data-dir &lt;dir&gt;]
     * </pre>
     */
    public static void main(String[] args) {
        PrintStream utf8Out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream utf8Err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        int exitCode = runCli(args, System.in, utf8Out, utf8Err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Executes CLI arguments against the provided streams and returns {@code 0} on success or
     * {@code 1} on error.
     */
    public static int runCli(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return runCli(args, in, out, err, EmployeeCsvService::new);
    }

    static int runCli(
            String[] args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Function<Path, EmployeeCsvService> serviceFactory
    ) {
        String command = "prompt";
        int argStart = 0;

        if (args != null && args.length > 0) {
            if ("--help".equals(args[0]) || "-h".equals(args[0])) {
                printUsage(out);
                return 0;
            }
            if ("prompt".equals(args[0]) || "list".equals(args[0]) || "export-excel-vn".equals(args[0])) {
                command = args[0];
                argStart = 1;
            }
        }

        Path dataDir = DEFAULT_DATA_DIR;
        Path exportOutput = null;
        char exportDelimiter = ';';
        int count = 1;

        try {
            if (args != null) {
                for (int i = argStart; i < args.length; i++) {
                    switch (args[i]) {
                        case "--data-dir" -> {
                            if (i + 1 >= args.length) {
                                throw new IllegalArgumentException("Thiếu giá trị cho --data-dir");
                            }
                            dataDir = Path.of(args[++i]);
                        }
                        case "--output" -> {
                            if (i + 1 >= args.length) {
                                throw new IllegalArgumentException("Thiếu giá trị cho --output");
                            }
                            exportOutput = Path.of(args[++i]);
                        }
                        case "--delimiter" -> {
                            if (i + 1 >= args.length) {
                                throw new IllegalArgumentException("Thiếu giá trị cho --delimiter");
                            }
                            String rawDelim = args[++i];
                            if (rawDelim.length() != 1) {
                                throw new IllegalArgumentException("--delimiter phải là 1 ký tự (';' hoặc ',')");
                            }
                            exportDelimiter = rawDelim.charAt(0);
                        }
                        case "--count" -> {
                            if (i + 1 >= args.length) {
                                throw new IllegalArgumentException("Thiếu giá trị cho --count");
                            }
                            count = Integer.parseInt(args[++i]);
                            if (count < 1) {
                                throw new IllegalArgumentException("--count phải >= 1");
                            }
                        }
                        default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + args[i]);
                    }
                }
            }

            EmployeeCsvService service = serviceFactory.apply(dataDir);

            switch (command) {
                case "prompt" -> {
                    Scanner scanner = new Scanner(in, StandardCharsets.UTF_8);
                    for (int idx = 1; idx <= count; idx++) {
                        if (count > 1) {
                            out.println("--- Lượt nhập nhân sự " + idx + "/" + count + " ---");
                        }
                        service.promptAndAppend(scanner, out, err, idx == 1);
                    }
                    out.println("[DONE] Đã lưu vào: " + service.getCsvPath());
                }
                case "list" -> {
                    List<EmployeeRecord> records = service.readAllEmployees();
                    out.println("[CSV_LIST] file=" + service.getCsvPath() + " | count=" + records.size());
                    for (int i = 0; i < records.size(); i++) {
                        EmployeeRecord r = records.get(i);
                        out.printf("%d) %s | %s | %s | %s%n",
                                i + 1, r.getEmployeeId(), r.getFullName(), "***", r.getRole());
                    }
                }
                case "export-excel-vn" -> {
                    Path target = (exportOutput != null)
                            ? exportOutput
                            : service.getDataDir().resolve("excel-vn").resolve(CSV_FILE_NAME);
                    Path exported = service.exportForExcelLocale(target, exportDelimiter);
                    int totalRecords = service.readAllEmployees().size();
                    out.printf("[CSV_EXPORT_EXCEL] source=%s | output=%s | delimiter=%s | records=%d%n",
                            service.getCsvPath(), exported, exportDelimiter, totalRecords);
                }
                default -> {
                    printUsage(out);
                    return 1;
                }
            }
            return 0;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("Lỗi xử lý CSV: " + ex.getMessage());
            return 1;
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("Cách dùng EmployeeCsvService:");
        out.println("  EmployeeCsvService [--data-dir <dir>] [--count <n>]");
        out.println("  EmployeeCsvService prompt [--data-dir <dir>] [--count <n>]");
        out.println("  EmployeeCsvService list [--data-dir <dir>]");
        out.println("  EmployeeCsvService export-excel-vn [--data-dir <dir>] [--output <path>] [--delimiter <;|,>]");
    }
}
