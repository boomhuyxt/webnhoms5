package com.cinevault.cau2;

import com.cinevault.cau1.VideoCipherService;
import com.cinevault.cau1.VideoCipherService.DecodeResult;
import com.cinevault.cau1.VideoCipherService.TransferResult;
import com.cinevault.cau2.EmployeeCsvService.AppendResult;
import com.cinevault.cau2.EmployeeCsvService.EmployeeRecord;
import com.cinevault.cau2.EmployeeCsvService.ValidationException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration tests for {@link EmployeeCsvService} with schema
 * {@code Mã nhân viên,Họ và tên,pass,Vai trò} (PBKDF2-HMAC-SHA256 hashed password).
 */
class EmployeeCsvServiceTest {

    private static final String SAMPLE_HASH =
            "pbkdf2_sha256$600000$000102030405060708090a0b0c0d0e0f$"
                    + "1111111111111111111111111111111111111111111111111111111111111111";

    @Test
    @DisplayName("CSV-01: Two separate console Scanner runs append to same file with single BOM, single header, hashed pass, and 4 columns")
    void twoConsoleRunsProduceSingleBomSingleHeaderAndTwoValidRecords(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("shared_custom");

        String turn1Input = String.join("\n",
                "  NV01  ",
                "  Nguyễn An  ",
                "Secret@123",
                "  Biên tập  "
        ) + "\n";

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int rc1 = EmployeeCsvService.runCli(
                new String[] { "--data-dir", dataDir.toString() },
                new ByteArrayInputStream(turn1Input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out1, true, StandardCharsets.UTF_8),
                new PrintStream(err1, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc1, err1.toString(StandardCharsets.UTF_8));
        assertTrue(out1.toString(StandardCharsets.UTF_8).contains("bomWritten=true"));
        assertTrue(out1.toString(StandardCharsets.UTF_8).contains("headerWritten=true"));
        assertFalse(out1.toString(StandardCharsets.UTF_8).contains("Secret@123"));

        String turn2Input = String.join("\n",
                "NV02",
                "  Trần \"Minh\", Hà  ",
                "Pass#456",
                "Kỹ thuật"
        ) + "\n";

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int rc2 = EmployeeCsvService.runCli(
                new String[] { "--data-dir", dataDir.toString() },
                new ByteArrayInputStream(turn2Input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out2, true, StandardCharsets.UTF_8),
                new PrintStream(err2, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc2, err2.toString(StandardCharsets.UTF_8));
        assertTrue(out2.toString(StandardCharsets.UTF_8).contains("bomWritten=false"));
        assertTrue(out2.toString(StandardCharsets.UTF_8).contains("headerWritten=false"));

        Path csvPath = dataDir.resolve("employee.csv");
        assertTrue(Files.isRegularFile(csvPath));

        byte[] rawBytes = Files.readAllBytes(csvPath);
        assertTrue(rawBytes.length >= 3);
        assertEquals((byte) 0xEF, rawBytes[0]);
        assertEquals((byte) 0xBB, rawBytes[1]);
        assertEquals((byte) 0xBF, rawBytes[2]);
        assertEquals(1, countByteSequence(rawBytes, EmployeeCsvService.UTF8_BOM),
                "UTF-8 BOM EF BB BF must appear exactly once at offset 0");

        String textWithoutBom = new String(rawBytes, 3, rawBytes.length - 3, StandardCharsets.UTF_8);
        assertFalse(textWithoutBom.contains("Secret@123"), "Plaintext password must never be saved to CSV");
        assertFalse(textWithoutBom.contains("Pass#456"), "Plaintext password must never be saved to CSV");

        String[] lines = textWithoutBom.split("\r\n");
        assertEquals(3, lines.length, "Expected exactly 1 header + 2 data rows");
        assertEquals("STT (Mã nhân viên),Họ và tên,pass,Vai trò", lines[0]);

        for (String line : lines) {
            assertEquals(4, EmployeeCsvService.parseCsvLine(line).size());
        }

        EmployeeCsvService service = new EmployeeCsvService(dataDir);
        List<EmployeeRecord> records = service.readAllEmployees();
        assertEquals(2, records.size());
        assertEquals("NV01", records.get(0).getEmployeeId());
        assertEquals("Nguyễn An", records.get(0).getFullName());
        assertTrue(records.get(0).getPass().startsWith("pbkdf2_sha256$600000$"));
        assertTrue(EmployeeCsvService.verifyPassword("Secret@123", records.get(0).getPass()));
        assertFalse(EmployeeCsvService.verifyPassword("wrongpass", records.get(0).getPass()));
        assertEquals("Biên tập", records.get(0).getRole());
        assertFalse(records.get(0).toString().contains(records.get(0).getPass()));

        assertEquals("NV02", records.get(1).getEmployeeId());
        assertEquals("Trần \"Minh\", Hà", records.get(1).getFullName());
        assertTrue(EmployeeCsvService.verifyPassword("Pass#456", records.get(1).getPass()));
        assertEquals("Kỹ thuật", records.get(1).getRole());
    }

    @Test
    @DisplayName("CSV-02: Commas and quotes preserved; blank fields, invalid pass, and invalid roles rejected while preserving prior CSV data")
    void invalidRowsRejectedAndPriorDataPreserved(@TempDir Path tempDir) throws IOException {
        EmployeeCsvService service = new EmployeeCsvService(tempDir.resolve("data"));

        AppendResult first = service.appendEmployee("NV01", "Nguyễn   Văn An", "First@123", "Kiểm duyệt");
        assertTrue(first.isCompleted());
        assertEquals("Nguyễn   Văn An", first.getRecord().getFullName(),
                "Internal spaces between words must be preserved");

        AppendResult second = service.appendEmployee("NV02", "Trần \"Minh\", Hà", SAMPLE_HASH, "Biên tập");
        assertTrue(second.isCompleted());
        // Raw input that looks like a hash must STILL be hashed (never passed through verbatim)
        assertFalse(SAMPLE_HASH.equals(second.getRecord().getPass()));
        assertTrue(EmployeeCsvService.verifyPassword(SAMPLE_HASH, second.getRecord().getPass()));

        byte[] snapshotBeforeInvalid = Files.readAllBytes(service.getCsvPath());

        // Blank fields & invalid passwords
        assertThrows(ValidationException.class, () -> service.appendEmployee("", "Lê B", "Valid@123", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("   ", "Lê B", "Valid@123", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "   ", "Valid@123", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "   ", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "12345", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "a".repeat(129), "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "Valid@123", ""));

        // Invalid roles
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "Valid@123", "Quản trị"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "Valid@123", "Admin"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "Valid@123", "Bien tap"));

        // Embedded newline injection
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê\nB", "Valid@123", "Biên tập"));
        assertThrows(ValidationException.class, () -> service.appendEmployee("NV03", "Lê B", "Valid\n123", "Biên tập"));

        // Direct EmployeeRecord append must reject plaintext pass
        assertThrows(ValidationException.class,
                () -> service.appendEmployee(new EmployeeRecord("NV03", "Lê B", "plaintext", "Biên tập")));

        byte[] snapshotAfterInvalid = Files.readAllBytes(service.getCsvPath());
        assertArrayEquals(snapshotBeforeInvalid, snapshotAfterInvalid,
                "Rejected rows must not modify existing employee.csv");

        List<EmployeeRecord> records = service.readAllEmployees();
        assertEquals(2, records.size());
        assertEquals("Trần \"Minh\", Hà", records.get(1).getFullName());
        assertTrue(EmployeeCsvService.verifyPassword("First@123", records.get(0).getPass()));
    }

    @Test
    @DisplayName("TV1-04: Console Scanner prompts retry on blank fields, short pass, and invalid roles until valid input is entered")
    void consolePromptsRetryOnBlankAndInvalidRole(@TempDir Path tempDir) throws IOException {
        EmployeeCsvService service = new EmployeeCsvService(tempDir.resolve("console_retry"));

        String interactiveStream = String.join("\n",
                "",               // invalid Mã nhân viên (empty)
                "   ",            // invalid Mã nhân viên (blank)
                "  NV03  ",       // valid Mã nhân viên
                "",               // invalid Họ và tên (empty)
                "  Lê \"Quốc\", Bảo  ", // valid Họ và tên
                "   ",            // invalid pass (blank)
                "123",            // invalid pass (too short)
                "MatKhau@99",     // valid pass
                "Quản lý",        // invalid Vai trò
                "",               // invalid Vai trò (empty)
                "  kiểm duyệt  "  // valid Vai trò
        ) + "\n";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        try (Scanner scanner = new Scanner(
                new ByteArrayInputStream(interactiveStream.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8)) {
            AppendResult result = service.promptAndAppend(
                    scanner,
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8)
            );
            assertTrue(result.isCompleted());
            assertEquals("NV03", result.getRecord().getEmployeeId());
            assertEquals("Lê \"Quốc\", Bảo", result.getRecord().getFullName());
            assertTrue(EmployeeCsvService.verifyPassword("MatKhau@99", result.getRecord().getPass()));
            assertEquals("Kiểm duyệt", result.getRecord().getRole());
        }

        String errors = errBuf.toString(StandardCharsets.UTF_8);
        assertTrue(errors.contains("Mã nhân viên không được để trống"));
        assertTrue(errors.contains("Họ và tên không được để trống"));
        assertTrue(errors.contains("pass không được để trống"));
        assertTrue(errors.contains("pass phải dài từ 6 đến 128 ký tự"));
        assertTrue(errors.contains("Vai trò không hợp lệ"));

        List<EmployeeRecord> saved = service.readAllEmployees();
        assertEquals(1, saved.size());
        assertEquals("Kiểm duyệt", saved.get(0).getRole());
    }

    @Test
    @DisplayName("TV1-04: Premature EOF during console entry fails cleanly without creating or mutating CSV")
    void prematureEofDoesNotCreateCsv(@TempDir Path tempDir) {
        EmployeeCsvService service = new EmployeeCsvService(tempDir.resolve("eof_test"));
        String incompleteInput = "NV09\nNguyễn Văn C\nValidPass1\nVai trò sai\n";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        try (Scanner scanner = new Scanner(
                new ByteArrayInputStream(incompleteInput.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8)) {
            assertThrows(
                    EOFException.class,
                    () -> service.promptAndAppend(
                            scanner,
                            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                            new PrintStream(errBuf, true, StandardCharsets.UTF_8)
                    )
            );
        }
        assertFalse(Files.exists(service.getCsvPath()), "Incomplete console input must not write CSV");
    }

    @Test
    @DisplayName("TV1-04: Existing empty (0-byte) CSV gets single BOM + header; existing file without trailing newline still appends on new line")
    void emptyFileAndMissingTrailingNewlineHandledCleanly(@TempDir Path tempDir) throws IOException {
        Path dirEmpty = tempDir.resolve("pre_empty");
        Files.createDirectories(dirEmpty);
        Path emptyCsv = dirEmpty.resolve("employee.csv");
        Files.createFile(emptyCsv);
        assertEquals(0L, Files.size(emptyCsv));

        EmployeeCsvService emptySvc = new EmployeeCsvService(dirEmpty);
        AppendResult r1 = emptySvc.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập");
        assertTrue(r1.isBomWritten());
        assertTrue(r1.isHeaderWritten());
        byte[] bytes = Files.readAllBytes(emptyCsv);
        assertEquals(1, countByteSequence(bytes, EmployeeCsvService.UTF8_BOM));
        assertEquals(1, emptySvc.readAllEmployees().size());

        Path dirNoNewline = tempDir.resolve("no_newline");
        Files.createDirectories(dirNoNewline);
        Path noNlCsv = dirNoNewline.resolve("employee.csv");
        ByteArrayOutputStream seed = new ByteArrayOutputStream();
        seed.write(EmployeeCsvService.UTF8_BOM);
        seed.write(("STT (Mã nhân viên),Họ và tên,pass,Vai trò\r\nNV01,Nguyễn An," + SAMPLE_HASH + ",Biên tập")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(noNlCsv, seed.toByteArray());

        EmployeeCsvService noNlSvc = new EmployeeCsvService(dirNoNewline);
        AppendResult r2 = noNlSvc.appendEmployee("NV02", "Trần \"Minh\", Hà", "PassTwo2", "Kỹ thuật");
        assertFalse(r2.isBomWritten());
        assertFalse(r2.isHeaderWritten());
        List<EmployeeRecord> all = noNlSvc.readAllEmployees();
        assertEquals(2, all.size());
        assertEquals("NV02", all.get(1).getEmployeeId());
    }

    @Test
    @DisplayName("TV1-04: PrintWriter write/close errors are detected via checkError() and reported as IOException")
    void printWriterErrorsThrowIoException(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("io_fail");

        EmployeeCsvService failingWriteService = new EmployeeCsvService(dataDir) {
            @Override
            OutputStream openAppendStream(Path path) {
                return new OutputStream() {
                    private int writes = 0;

                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("Simulated disk full during single-byte write");
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        writes++;
                        if (writes > 1) {
                            throw new IOException("Simulated disk full during PrintWriter flush");
                        }
                    }
                };
            }
        };

        IOException ex = assertThrows(
                IOException.class,
                () -> failingWriteService.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập")
        );
        assertTrue(ex.getMessage().contains("checkError"));

        Path dirAsFile = tempDir.resolve("dir_collision");
        Files.createDirectories(dirAsFile.resolve("employee.csv"));
        EmployeeCsvService dirCollisionService = new EmployeeCsvService(dirAsFile);
        assertThrows(
                IOException.class,
                () -> dirCollisionService.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập")
        );
    }

    @Test
    @DisplayName("INT-01: Both VideoCipherService and EmployeeCsvService work on custom dataDir without DB, Web, or Docker")
    void tv2AndTv3IntegrationContractOnCustomDataDir(@TempDir Path tempDir) throws IOException {
        EmployeeCsvService defaultCsvService = new EmployeeCsvService();
        assertEquals(
                EmployeeCsvService.DEFAULT_DATA_DIR.toAbsolutePath().normalize(),
                defaultCsvService.getDataDir()
        );
        assertEquals(
                EmployeeCsvService.DEFAULT_DATA_DIR.resolve("employee.csv").toAbsolutePath().normalize(),
                defaultCsvService.getCsvPath()
        );

        Path customSharedDir = tempDir.resolve("custom_shared_data");
        VideoCipherService videoService = new VideoCipherService(customSharedDir);
        EmployeeCsvService csvService = new EmployeeCsvService(customSharedDir);

        AppendResult csvRes = csvService.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập");
        assertTrue(csvRes.isCompleted());
        assertEquals(customSharedDir.resolve("employee.csv").toAbsolutePath().normalize(), csvService.getCsvPath());
        assertTrue(Files.isRegularFile(csvService.getCsvPath()));
        assertEquals(1, csvService.readAllEmployees().size());

        Path sourceMp4 = tempDir.resolve("movie_demo.mp4");
        byte[] sampleBytes = new byte[1_543];
        for (int i = 0; i < sampleBytes.length; i++) {
            sampleBytes[i] = (byte) ((i * 29 + 7) & 0xFF);
        }
        Files.write(sourceMp4, sampleBytes);

        TransferResult packRes = videoService.packVideoToVault(sourceMp4);
        assertTrue(packRes.isCompleted());
        assertEquals("movie_demo.vault", packRes.getOutputFileName());
        assertEquals(customSharedDir.resolve("movie_demo.vault").toAbsolutePath().normalize(), packRes.getOutputPath());
        assertEquals(1_543L, packRes.getTotalBytes());
        assertEquals(16, packRes.getTotalParts());
        assertFalse(packRes.getLogs().isEmpty());
        assertEquals("SECRET_KEY", VideoCipherService.DEFAULT_SECRET_KEY);

        DecodeResult decodeRes = videoService.decodeVaultToVideo(packRes.getOutputPath());
        assertTrue(decodeRes.isCompleted());
        assertEquals("decoded_movie_demo.mp4", decodeRes.getOutputFileName());
        assertEquals(customSharedDir.resolve("decoded_movie_demo.mp4").toAbsolutePath().normalize(), decodeRes.getOutputPath());
        assertEquals(1_543L, decodeRes.getTotalBytes());
        assertEquals(16, decodeRes.getTotalParts());
        assertEquals(-1L, Files.mismatch(sourceMp4, decodeRes.getOutputPath()));

        ByteArrayOutputStream listOut = new ByteArrayOutputStream();
        ByteArrayOutputStream listErr = new ByteArrayOutputStream();
        int listRc = EmployeeCsvService.runCli(
                new String[] { "list", "--data-dir", customSharedDir.toString() },
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(listOut, true, StandardCharsets.UTF_8),
                new PrintStream(listErr, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, listRc, listErr.toString(StandardCharsets.UTF_8));
        String listed = listOut.toString(StandardCharsets.UTF_8);
        assertTrue(listed.contains("count=1"));
        assertTrue(listed.contains("Nguyễn An"));
        assertTrue(listed.contains("***"));
        assertFalse(listed.contains("PassOne1"));
        assertFalse(listed.contains("pbkdf2_sha256$"));
    }

    @Test
    @DisplayName("B-FIX-01: Eight concurrent EmployeeCsvService instances on same new CSV produce 1 BOM, 1 header, and 8 valid rows")
    void bFix01_eightConcurrentServiceInstancesOnSameNewFileProduceOneBomOneHeaderAndEightRows(
            @TempDir Path tempDir
    ) throws Exception {
        final int threadCount = 8;
        final int readerCount = 2;
        final String[] roles = { "Biên tập", "Kỹ thuật", "Kiểm duyệt" };

        for (int round = 1; round <= 3; round++) {
            Path sharedDir = tempDir.resolve("concurrent_shared_" + round);
            CountDownLatch ready = new CountDownLatch(threadCount);
            CountDownLatch startGate = new CountDownLatch(1);
            AtomicBoolean writersDone = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(threadCount + readerCount);

            List<Future<AppendResult>> writerFutures = new ArrayList<>();
            List<Future<Void>> readerFutures = new ArrayList<>();
            Set<EmployeeRecord> expectedRecords = new HashSet<>();

            try {
                for (int i = 0; i < threadCount; i++) {
                    final int idx = i + 1;
                    final String id = String.format("NV%02d", idx);
                    final String name = (idx % 2 == 0)
                            ? ("Trần \"Minh " + idx + "\", Hà")
                            : ("Nguyễn An " + idx);
                    final String role = roles[i % roles.length];
                    final Path targetDir = (idx % 2 == 0)
                            ? sharedDir.resolve("sub").resolve("..")
                            : sharedDir;
                    final EmployeeRecord preHashed = new EmployeeRecord(id, name, SAMPLE_HASH, role);
                    expectedRecords.add(preHashed);

                    Callable<AppendResult> task = () -> {
                        EmployeeCsvService separateInstance = new EmployeeCsvService(targetDir);
                        ready.countDown();
                        assertTrue(startGate.await(10, TimeUnit.SECONDS));
                        return separateInstance.appendEmployee(preHashed);
                    };
                    writerFutures.add(pool.submit(task));
                }

                for (int r = 0; r < readerCount; r++) {
                    readerFutures.add(pool.submit(() -> {
                        EmployeeCsvService readerInstance = new EmployeeCsvService(sharedDir);
                        assertTrue(startGate.await(10, TimeUnit.SECONDS));
                        while (!writersDone.get()) {
                            List<EmployeeRecord> snapshot = readerInstance.readAllEmployees();
                            assertTrue(snapshot.size() <= threadCount);
                        }
                        return null;
                    }));
                }

                assertTrue(ready.await(10, TimeUnit.SECONDS));
                startGate.countDown();

                int bomWrittenCount = 0;
                int headerWrittenCount = 0;
                for (Future<AppendResult> f : writerFutures) {
                    AppendResult res = f.get(15, TimeUnit.SECONDS);
                    assertTrue(res.isCompleted());
                    if (res.isBomWritten()) {
                        bomWrittenCount++;
                    }
                    if (res.isHeaderWritten()) {
                        headerWrittenCount++;
                    }
                }
                writersDone.set(true);
                for (Future<Void> readerFuture : readerFutures) {
                    readerFuture.get(15, TimeUnit.SECONDS);
                }
                assertEquals(1, bomWrittenCount, "Exactly one thread must write UTF-8 BOM");
                assertEquals(1, headerWrittenCount, "Exactly one thread must write CSV header");
            } finally {
                writersDone.set(true);
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }

            Path csvPath = sharedDir.resolve("employee.csv");
            byte[] rawBytes = Files.readAllBytes(csvPath);
            assertEquals((byte) 0xEF, rawBytes[0]);
            assertEquals((byte) 0xBB, rawBytes[1]);
            assertEquals((byte) 0xBF, rawBytes[2]);
            assertEquals(1, countByteSequence(rawBytes, EmployeeCsvService.UTF8_BOM),
                    "File must contain exactly one UTF-8 BOM at offset 0");

            String textWithoutBom = new String(rawBytes, 3, rawBytes.length - 3, StandardCharsets.UTF_8);
            String[] lines = textWithoutBom.split("\r\n");
            assertEquals(1 + threadCount, lines.length, "Expected 1 header + 8 data rows");
            assertEquals(EmployeeCsvService.CSV_HEADER_LINE, lines[0]);

            for (int i = 0; i < lines.length; i++) {
                assertEquals(4, EmployeeCsvService.parseCsvLine(lines[i]).size(),
                        "Every CSV line must have exactly 4 columns (line " + (i + 1) + ")");
                if (i > 0) {
                    assertFalse(lines[i].equals(EmployeeCsvService.CSV_HEADER_LINE),
                            "Header must not repeat on line " + (i + 1));
                }
            }

            List<EmployeeRecord> records = new EmployeeCsvService(sharedDir).readAllEmployees();
            assertEquals(threadCount, records.size());
            assertEquals(expectedRecords, new HashSet<>(records),
                    "All 8 employee records must be preserved intact");
        }
    }

    @Test
    @DisplayName("B-FIX-02: Rejects Unicode line separators U+2028, U+2029, U+0085 while preserving existing CSV")
    void bFix02_rejectsUnicodeLineSeparatorsAndPreservesExistingCsv(@TempDir Path tempDir)
            throws IOException {
        EmployeeCsvService freshService = new EmployeeCsvService(tempDir.resolve("unicode_ls_fresh"));
        assertThrows(ValidationException.class,
                () -> freshService.appendEmployee("NV01", "Nguyễn\u2028An", "PassOne1", "Biên tập"));
        assertFalse(Files.exists(freshService.getCsvPath()),
                "Rejected input must not create employee.csv");

        EmployeeCsvService service = new EmployeeCsvService(tempDir.resolve("unicode_ls"));
        AppendResult seed = service.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập");
        byte[] snapshotBefore = Files.readAllBytes(service.getCsvPath());

        char[] forbidden = { '\u2028', '\u2029', '\u0085' };
        for (char sep : forbidden) {
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV02", "Nguyễn" + sep + "An", "PassOne1", "Biên tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV02", sep + "Nguyễn An", "PassOne1", "Biên tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV02", "Nguyễn An" + sep, "PassOne1", "Biên tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV" + sep + "02", "Nguyễn An", "PassOne1", "Biên tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV02", "Nguyễn An", "Pass" + sep + "One1", "Biên tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee("NV02", "Nguyễn An", "PassOne1", "Biên" + sep + "tập"));
            assertThrows(ValidationException.class,
                    () -> service.appendEmployee(new EmployeeRecord("NV02", "Nguyễn" + sep + "An", SAMPLE_HASH, "Biên tập")));
        }

        assertArrayEquals(snapshotBefore, Files.readAllBytes(service.getCsvPath()),
                "Rejected Unicode line-separator inputs must leave employee.csv untouched");

        List<EmployeeRecord> records = service.readAllEmployees();
        assertEquals(1, records.size());
        assertEquals(seed.getRecord(), records.get(0));
    }

    @Test
    @DisplayName("B-FIX-02: Console Scanner strips leading U+FEFF BOM from first input line (including BOM-only blank line)")
    void bFix02_consoleStripsLeadingBomFromFirstInputLine(@TempDir Path tempDir) throws IOException {
        Path dirA = tempDir.resolve("bom_stdin_a");
        ByteArrayOutputStream stdinWithBomA = new ByteArrayOutputStream();
        stdinWithBomA.write(EmployeeCsvService.UTF8_BOM);
        stdinWithBomA.write(String.join("\r\n",
                "  NV01  ",
                "Nguyễn An",
                "PassOne1",
                "Biên tập",
                "NV02",
                "Trần \"Minh\", Hà",
                "PassTwo2",
                "Kỹ thuật"
        ).getBytes(StandardCharsets.UTF_8));
        stdinWithBomA.write("\r\n".getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream outA = new ByteArrayOutputStream();
        ByteArrayOutputStream errA = new ByteArrayOutputStream();
        int rcA = EmployeeCsvService.runCli(
                new String[] { "--data-dir", dirA.toString(), "--count", "2" },
                new ByteArrayInputStream(stdinWithBomA.toByteArray()),
                new PrintStream(outA, true, StandardCharsets.UTF_8),
                new PrintStream(errA, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rcA, errA.toString(StandardCharsets.UTF_8));

        EmployeeCsvService serviceA = new EmployeeCsvService(dirA);
        List<EmployeeRecord> recsA = serviceA.readAllEmployees();
        assertEquals(2, recsA.size());
        assertEquals("NV01", recsA.get(0).getEmployeeId(),
                "Leading U+FEFF from console input must not leak into Mã nhân viên");
        assertEquals("NV02", recsA.get(1).getEmployeeId());
        assertTrue(EmployeeCsvService.verifyPassword("PassOne1", recsA.get(0).getPass()));
        assertTrue(EmployeeCsvService.verifyPassword("PassTwo2", recsA.get(1).getPass()));
        assertEquals(1, countByteSequence(Files.readAllBytes(serviceA.getCsvPath()), EmployeeCsvService.UTF8_BOM),
                "Only the file-level UTF-8 BOM at offset 0 may be present in employee.csv");

        Path dirB = tempDir.resolve("bom_stdin_b");
        EmployeeCsvService serviceB = new EmployeeCsvService(dirB);
        ByteArrayOutputStream stdinWithBomBlank = new ByteArrayOutputStream();
        stdinWithBomBlank.write(EmployeeCsvService.UTF8_BOM);
        stdinWithBomBlank.write("\r\nNV03\r\nLê C\r\nPassThree3\r\nKiểm duyệt\r\n".getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream outB = new ByteArrayOutputStream();
        ByteArrayOutputStream errB = new ByteArrayOutputStream();
        try (Scanner scanner = new Scanner(
                new ByteArrayInputStream(stdinWithBomBlank.toByteArray()),
                StandardCharsets.UTF_8)) {
            AppendResult resB = serviceB.promptAndAppend(
                    scanner,
                    new PrintStream(outB, true, StandardCharsets.UTF_8),
                    new PrintStream(errB, true, StandardCharsets.UTF_8)
            );
            assertEquals("NV03", resB.getRecord().getEmployeeId());
            assertEquals("Lê C", resB.getRecord().getFullName());
        }
        assertTrue(errB.toString(StandardCharsets.UTF_8).contains("Mã nhân viên không được để trống"));
    }

    @Test
    @DisplayName("B-03: readAllEmployees wraps invalid 4-column row (e.g. role Quản trị or plaintext pass) in IOException")
    void b03_readAllEmployeesWrapsInvalidRoleInIoException(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("bad_role_csv");
        Files.createDirectories(dataDir);
        Path csv = dataDir.resolve("employee.csv");
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.write(EmployeeCsvService.UTF8_BOM);
        content.write(("STT (Mã nhân viên),Họ và tên,pass,Vai trò\r\n"
                + "NV01,Nguyễn An," + SAMPLE_HASH + ",Biên tập\r\n"
                + "NV02,Lê Bình," + SAMPLE_HASH + ",Quản trị\r\n").getBytes(StandardCharsets.UTF_8));
        Files.write(csv, content.toByteArray());

        EmployeeCsvService service = new EmployeeCsvService(dataDir);
        IOException ex = assertThrows(IOException.class, service::readAllEmployees);
        assertTrue(ex.getMessage().contains("Dòng 3"), "Error message must report offending line number: " + ex.getMessage());
        assertTrue(ex.getCause() instanceof ValidationException,
                "IOException cause must preserve ValidationException");

        assertThrows(ValidationException.class,
                () -> service.validateEmployee("NV02", "Lê Bình", SAMPLE_HASH, "Quản trị"));
        assertThrows(ValidationException.class,
                () -> service.validateEmployee("NV02", "Lê Bình", "plaintext123", "Biên tập"));
    }

    @Test
    @DisplayName("CSV-03: exportForExcelVn generates regional semicolon CSV with BOM from canonical comma CSV without overwriting source")
    void csv03_exportForExcelVnPreservesCanonicalCsvAndExportsThreeRecords(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("excel_export_dir");
        EmployeeCsvService service = new EmployeeCsvService(dataDir);

        Map<String, String> hashes = new HashMap<>();
        hashes.put("NV01", service.appendEmployee("NV01", "Nguyễn An", "PassOne1", "Biên tập").getRecord().getPass());
        hashes.put("NV02", service.appendEmployee("NV02", "Trần \"Minh\", Hà", "PassTwo2", "Kỹ thuật").getRecord().getPass());
        hashes.put("NV03", service.appendEmployee("NV03", "Lê \"Hoàng\", Phúc", "PassThree3", "Kiểm duyệt").getRecord().getPass());

        byte[] canonicalBefore = Files.readAllBytes(service.getCsvPath());

        assertThrows(IllegalArgumentException.class, () -> service.exportForExcelVn(service.getCsvPath()));

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc = EmployeeCsvService.runCli(
                new String[] { "export-excel-vn", "--data-dir", dataDir.toString() },
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rc, errBuf.toString(StandardCharsets.UTF_8));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("records=3"));

        assertArrayEquals(canonicalBefore, Files.readAllBytes(service.getCsvPath()));

        Path exported = dataDir.resolve("excel-vn").resolve("employee.csv");
        assertTrue(Files.isRegularFile(exported));
        byte[] raw = Files.readAllBytes(exported);
        assertEquals((byte) 0xEF, raw[0]);
        assertEquals((byte) 0xBB, raw[1]);
        assertEquals((byte) 0xBF, raw[2]);
        assertEquals(1, countByteSequence(raw, EmployeeCsvService.UTF8_BOM));

        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        String[] lines = text.split("\r\n");
        assertEquals(4, lines.length, "Expected 1 header + 3 employee rows");
        assertEquals("\"STT (Mã nhân viên)\";\"Họ và tên\";\"pass\";\"Vai trò\"", lines[0]);
        assertEquals("\"NV01\";\"Nguyễn An\";\"" + hashes.get("NV01") + "\";\"Biên tập\"", lines[1]);
        assertEquals("\"NV02\";\"Trần \"\"Minh\"\", Hà\";\"" + hashes.get("NV02") + "\";\"Kỹ thuật\"", lines[2]);
        assertEquals("\"NV03\";\"Lê \"\"Hoàng\"\", Phúc\";\"" + hashes.get("NV03") + "\";\"Kiểm duyệt\"", lines[3]);
    }

    @Test
    @DisplayName("SEC-03: Concurrent writes across OS hardlinks to same CSV produce single BOM, single header, and all rows intact")
    void sec03_concurrentWritesAcrossHardlinksProduceSingleBomSingleHeaderAndAllRows(@TempDir Path tempDir)
            throws Exception {
        final int threadCount = 8;
        final String[] roles = { "Biên tập", "Kỹ thuật", "Kiểm duyệt" };

        boolean[] bomOnlyModes = { false, false, false, true, true };
        for (int round = 0; round < bomOnlyModes.length; round++) {
            boolean bomOnlySeed = bomOnlyModes[round];
            Path dirA = tempDir.resolve("hardlink_a_" + round);
            Path dirB = tempDir.resolve("hardlink_b_" + round);
            Files.createDirectories(dirA);
            Files.createDirectories(dirB);

            Path csvA = dirA.resolve("employee.csv");
            if (bomOnlySeed) {
                Files.write(csvA, EmployeeCsvService.UTF8_BOM);
            } else {
                Files.createFile(csvA);
            }
            Path csvB = dirB.resolve("employee.csv");
            Files.createLink(csvB, csvA);
            assertTrue(Files.isSameFile(csvA, csvB), "Test setup requires OS hardlink");

            CountDownLatch ready = new CountDownLatch(threadCount);
            CountDownLatch startGate = new CountDownLatch(1);
            AtomicBoolean writersDone = new AtomicBoolean(false);
            ExecutorService pool = Executors.newFixedThreadPool(threadCount + 2);
            List<Future<AppendResult>> writerFutures = new ArrayList<>();
            List<Future<Void>> readerFutures = new ArrayList<>();
            Set<EmployeeRecord> expectedRecords = new HashSet<>();

            try {
                for (int i = 0; i < threadCount; i++) {
                    final int idx = i + 1;
                    final String id = String.format("HL%02d", idx);
                    final String name = (idx % 2 == 0)
                            ? ("Trần \"Hardlink " + idx + "\", Hà")
                            : ("Nguyễn Hardlink " + idx);
                    final String role = roles[i % roles.length];
                    final Path targetDir = (i % 2 == 0) ? dirA : dirB;
                    final EmployeeRecord preHashed = new EmployeeRecord(id, name, SAMPLE_HASH, role);
                    expectedRecords.add(preHashed);

                    writerFutures.add(pool.submit(() -> {
                        EmployeeCsvService svc = new EmployeeCsvService(targetDir);
                        ready.countDown();
                        assertTrue(startGate.await(10, TimeUnit.SECONDS));
                        return svc.appendEmployee(preHashed);
                    }));
                }

                for (Path readDir : List.of(dirA, dirB)) {
                    readerFutures.add(pool.submit(() -> {
                        EmployeeCsvService reader = new EmployeeCsvService(readDir);
                        assertTrue(startGate.await(10, TimeUnit.SECONDS));
                        while (!writersDone.get()) {
                            List<EmployeeRecord> snapshot = reader.readAllEmployees();
                            assertTrue(snapshot.size() <= threadCount);
                        }
                        return null;
                    }));
                }

                assertTrue(ready.await(10, TimeUnit.SECONDS));
                startGate.countDown();

                int bomWrittenCount = 0;
                int headerWrittenCount = 0;
                for (Future<AppendResult> f : writerFutures) {
                    AppendResult res = f.get(15, TimeUnit.SECONDS);
                    assertTrue(res.isCompleted());
                    if (res.isBomWritten()) {
                        bomWrittenCount++;
                    }
                    if (res.isHeaderWritten()) {
                        headerWrittenCount++;
                    }
                }
                writersDone.set(true);
                for (Future<Void> rf : readerFutures) {
                    rf.get(15, TimeUnit.SECONDS);
                }

                assertEquals(bomOnlySeed ? 0 : 1, bomWrittenCount,
                        "Round " + round + ": unexpected BOM write count across hardlinks");
                assertEquals(1, headerWrittenCount,
                        "Round " + round + ": header must be written exactly once across hardlinks");
            } finally {
                writersDone.set(true);
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }

            byte[] rawBytes = Files.readAllBytes(csvA);
            assertEquals((byte) 0xEF, rawBytes[0]);
            assertEquals((byte) 0xBB, rawBytes[1]);
            assertEquals((byte) 0xBF, rawBytes[2]);
            assertEquals(1, countByteSequence(rawBytes, EmployeeCsvService.UTF8_BOM),
                    "Exactly one UTF-8 BOM allowed in hardlinked CSV");

            String textWithoutBom = new String(rawBytes, 3, rawBytes.length - 3, StandardCharsets.UTF_8);
            String[] lines = textWithoutBom.split("\r\n");
            assertEquals(1 + threadCount, lines.length,
                    "Expected exactly 1 header + 8 data rows without duplicate header");
            assertEquals(EmployeeCsvService.CSV_HEADER_LINE, lines[0]);
            for (int i = 1; i < lines.length; i++) {
                assertFalse(lines[i].equals(EmployeeCsvService.CSV_HEADER_LINE),
                        "Duplicate header detected on line " + (i + 1));
                assertEquals(4, EmployeeCsvService.parseCsvLine(lines[i]).size());
            }

            assertEquals(expectedRecords, new HashSet<>(new EmployeeCsvService(dirA).readAllEmployees()));
            assertEquals(expectedRecords, new HashSet<>(new EmployeeCsvService(dirB).readAllEmployees()));
        }
    }

    private static int countByteSequence(byte[] data, byte[] needle) {
        int count = 0;
        for (int i = 0; i <= data.length - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                count++;
                i += needle.length - 1;
            }
        }
        return count;
    }
}
