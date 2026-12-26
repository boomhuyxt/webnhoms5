package com.cinevault.core;

import com.cinevault.core.HevcVideoService.FfmpegNotFoundException;
import com.cinevault.core.HevcVideoService.HevcTimeoutException;
import com.cinevault.core.HevcVideoService.HevcTranscodeException;
import com.cinevault.core.HevcVideoService.TranscodeResult;
import com.cinevault.core.HevcVideoService.VerificationResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kiểm thử đơn vị và kiểm thử tích hợp cho {@link HevcVideoService}.
 *
 * <p>Bộ kiểm thử cơ bản chạy hoàn toàn độc lập bằng trình giả lập tiến trình Java (không yêu cầu cài FFmpeg).
 * Các ca kiểm thử FFmpeg thật sẽ tự chạy khi đặt biến {@code CINEVAULT_FFMPEG} hoặc có {@code ffmpeg} trên {@code PATH},
 * và tự động bỏ qua an toàn trên máy chưa cài FFmpeg.</p>
 */
class HevcVideoServiceTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @Test
    @DisplayName("Xác định đường dẫn FFmpeg từ biến môi trường CINEVAULT_FFMPEG hoặc mặc định 'ffmpeg'")
    void resolveFfmpegExecutableUsesEnvOrDefaultPath() {
        assertEquals(
                "C:\\tools\\ffmpeg.exe",
                HevcVideoService.resolveFfmpegExecutable(Map.of(HevcVideoService.ENV_FFMPEG, "  C:\\tools\\ffmpeg.exe  "))
        );
        assertEquals(
                HevcVideoService.DEFAULT_FFMPEG_COMMAND,
                HevcVideoService.resolveFfmpegExecutable(Map.of(HevcVideoService.ENV_FFMPEG, "   "))
        );
        assertEquals(
                HevcVideoService.DEFAULT_FFMPEG_COMMAND,
                HevcVideoService.resolveFfmpegExecutable(Map.of())
        );
        assertEquals(
                HevcVideoService.DEFAULT_FFMPEG_COMMAND,
                HevcVideoService.resolveFfmpegExecutable(null)
        );
    }

    @Test
    @DisplayName("Tạo lệnh ProcessBuilder từng tham số riêng với libx265, hvc1, yuv420p, âm thanh tùy chọn và giới hạn luồng")
    void buildTranscodeCommandUsesSeparateArgumentsAndValidatesConfig(@TempDir Path tempDir) {
        HevcVideoService service = new HevcVideoService("ffmpeg", Duration.ofSeconds(60), 2, "medium", 28);
        Path input = tempDir.resolve("input clip.mp4");
        Path output = tempDir.resolve("output hevc.mp4");

        List<String> cmd = service.buildTranscodeCommand(input, output);
        assertEquals("ffmpeg", cmd.get(0));
        assertTrue(cmd.contains("-xerror"), "Lenh chuyen ma phai bat -xerror de bat loi du lieu nguon hong");
        assertTrue(cmd.indexOf("-xerror") < cmd.indexOf("-i"), "-xerror phai dung truoc -i");
        assertTrue(cmd.contains("-i"));
        assertEquals(input.toAbsolutePath().normalize().toString(), cmd.get(cmd.indexOf("-i") + 1));
        assertEquals("0:v:0", cmd.get(cmd.indexOf("-map") + 1));
        assertTrue(cmd.contains("0:a?"));
        assertEquals("libx265", cmd.get(cmd.indexOf("-c:v") + 1));
        assertEquals("hvc1", cmd.get(cmd.indexOf("-tag:v") + 1));
        assertEquals("yuv420p", cmd.get(cmd.indexOf("-pix_fmt") + 1));
        assertEquals("2", cmd.get(cmd.indexOf("-threads") + 1));
        assertEquals("pools=2:frame-threads=2:log-level=error", cmd.get(cmd.indexOf("-x265-params") + 1));
        assertEquals("mp4", cmd.get(cmd.indexOf("-f") + 1));
        assertEquals(output.toAbsolutePath().normalize().toString(), cmd.get(cmd.size() - 1));

        // Tham số cấu hình sai phải bị từ chối rõ ràng
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("   "));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ZERO, 2));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ofSeconds(-1), 2));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ofSeconds(10), 0));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ofSeconds(10), 99));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ofSeconds(10), 2, "invalid", 28));
        assertThrows(IllegalArgumentException.class, () -> new HevcVideoService("ffmpeg", Duration.ofSeconds(10), 2, "medium", 60));
    }

    @Test
    @DisplayName("Từ chối đầu vào không hợp lệ và bảo vệ tệp nguồn (kể cả trùng đường dẫn hoặc hardlink)")
    void rejectsInvalidInputsAndProtectsSourceFile(@TempDir Path tempDir) throws IOException {
        HevcVideoService service = new HevcVideoService("ffmpeg");
        Path output = tempDir.resolve("out.mp4");

        // Tệp nguồn không tồn tại
        assertThrows(NoSuchFileException.class, () -> service.transcodeToHevc(tempDir.resolve("missing.mp4"), output));

        // Tệp nguồn là thư mục
        Path inputDir = tempDir.resolve("dir_as_input");
        Files.createDirectories(inputDir);
        assertThrows(IOException.class, () -> service.transcodeToHevc(inputDir, output));

        // Tệp nguồn rỗng 0 byte
        Path emptyInput = tempDir.resolve("empty.mp4");
        Files.write(emptyInput, new byte[0]);
        assertThrows(IOException.class, () -> service.transcodeToHevc(emptyInput, output));

        // Đích là thư mục
        Path validInput = tempDir.resolve("source.mp4");
        Files.write(validInput, createMinimalMp4("avc1"));
        assertThrows(IllegalArgumentException.class, () -> service.transcodeToHevc(validInput, inputDir));

        // Đích trùng tệp nguồn
        assertThrows(IllegalArgumentException.class, () -> service.transcodeToHevc(validInput, validInput));

        // Đích là hardlink trỏ tới tệp nguồn
        Path hardLink = tempDir.resolve("source_link.mp4");
        Files.createLink(hardLink, validInput);
        assertThrows(IllegalArgumentException.class, () -> service.transcodeToHevc(validInput, hardLink));
        assertTrue(Files.isSameFile(validInput, hardLink));
    }

    @Test
    @DisplayName("Thiếu FFmpeg ném FfmpegNotFoundException, giữ nguyên đích cũ và không để lại tệp tạm")
    void missingFfmpegPreservesDestinationAndCleansStaging(@TempDir Path tempDir) throws IOException {
        Path input = tempDir.resolve("input.mp4");
        Files.write(input, createMinimalMp4("avc1"));

        Path existingOut = tempDir.resolve("existing_hevc.mp4");
        byte[] oldBytes = "EXISTING-OUTPUT-KEEP-INTACT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingOut, oldBytes);
        Path witnessLink = tempDir.resolve("existing_witness.mp4");
        Files.createLink(witnessLink, existingOut);

        // 1. Đường dẫn cụ thể không tồn tại
        Path missingBinary = tempDir.resolve("tools").resolve("ffmpeg-missing.exe");
        HevcVideoService missingPathService = new HevcVideoService(missingBinary.toString());
        assertThrows(FfmpegNotFoundException.class, () -> missingPathService.transcodeToHevc(input, existingOut));

        // 2. Đường dẫn FFmpeg là thư mục
        Path dirBinary = tempDir.resolve("ffmpeg_dir");
        Files.createDirectories(dirBinary);
        HevcVideoService dirPathService = new HevcVideoService(dirBinary.toString());
        assertThrows(FfmpegNotFoundException.class, () -> dirPathService.transcodeToHevc(input, existingOut));

        // 3. Tên lệnh không tồn tại trên PATH
        HevcVideoService missingCmdService = new HevcVideoService("cinevault_definitely_missing_ffmpeg_9999");
        assertThrows(FfmpegNotFoundException.class, () -> missingCmdService.transcodeToHevc(input, existingOut));

        // Đích cũ giữ nguyên cả nội dung lẫn inode, không sót tệp tạm
        assertTrue(Files.isSameFile(existingOut, witnessLink));
        assertEquals(new String(oldBytes, StandardCharsets.UTF_8), Files.readString(existingOut, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);
    }

    @Test
    @DisplayName("Chuyển mã thành công qua tiến trình giả lập: kiểm tra tham số ProcessBuilder, ghi đè an toàn và giữ nguyên nguồn")
    void transcodeSucceedsWithMockFfmpeg(@TempDir Path tempDir) throws IOException {
        Path input = tempDir.resolve("clip_input.mp4");
        byte[] sourceBytes = createMinimalMp4("avc1");
        Files.write(input, sourceBytes);

        Path output = tempDir.resolve("nested").resolve("clip_hevc.mp4");
        Path argsLog = tempDir.resolve("captured_args.txt");
        Path mockFfmpeg = createMockFfmpegScript(tempDir, "success-hvc1", argsLog);

        HevcVideoService service = new HevcVideoService(mockFfmpeg.toString(), Duration.ofSeconds(15), 2);
        TranscodeResult result = service.transcodeToHevc(input, output);

        assertEquals(input.toAbsolutePath().normalize(), result.inputPath());
        assertEquals(output.toAbsolutePath().normalize(), result.outputPath());
        assertEquals(sourceBytes.length, result.inputBytes());
        assertTrue(result.outputBytes() > 0L);
        assertEquals("libx265", result.videoCodec());
        assertEquals("hvc1", result.codecTag());
        assertEquals("yuv420p", result.pixelFormat());
        assertEquals(2, result.maxThreads());
        assertTrue(Files.isRegularFile(output));

        // Tệp nguồn hoàn toàn nguyên vẹn
        assertEquals(sourceBytes.length, Files.size(input));
        assertNoStagingFiles(output.getParent());

        // Kiểm tra tiến trình con thực sự nhận đủ tham số riêng
        List<String> capturedArgs = Files.readAllLines(argsLog, StandardCharsets.UTF_8);
        assertTrue(capturedArgs.contains("libx265"));
        assertTrue(capturedArgs.contains("hvc1"));
        assertTrue(capturedArgs.contains("yuv420p"));
        assertTrue(capturedArgs.contains("0:a?"));
        assertTrue(capturedArgs.contains("pools=2:frame-threads=2:log-level=error"));
    }

    @Test
    @DisplayName("Tiến trình FFmpeg trả mã lỗi: ném ngoại lệ kèm log lỗi, xóa tệp tạm và bảo vệ tệp đích cũ")
    void processFailureCleansStagingAndPreservesOldDestination(@TempDir Path tempDir) throws IOException {
        Path input = tempDir.resolve("corrupt.mp4");
        Files.writeString(input, "not-a-valid-video", StandardCharsets.UTF_8);

        Path existingOut = tempDir.resolve("target_hevc.mp4");
        byte[] oldBytes = "OLD-VALID-OUTPUT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingOut, oldBytes);
        Path witness = tempDir.resolve("target_witness.mp4");
        Files.createLink(witness, existingOut);

        Path mockFfmpeg = createMockFfmpegScript(tempDir, "fail-after-partial-write", null);
        HevcVideoService service = new HevcVideoService(mockFfmpeg.toString(), Duration.ofSeconds(15), 2);

        HevcTranscodeException ex = assertThrows(
                HevcTranscodeException.class,
                () -> service.transcodeToHevc(input, existingOut)
        );
        assertEquals(1, ex.getExitCode());
        assertTrue(ex.getMessage().contains("Invalid data found"));
        assertTrue(Files.isSameFile(existingOut, witness));
        assertEquals("OLD-VALID-OUTPUT", Files.readString(existingOut, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);
    }

    @Test
    @DisplayName("Quá thời gian timeout: dừng cưỡng bức tiến trình, ném HevcTimeoutException, dọn tệp tạm và bảo vệ đích cũ")
    void timeoutKillsProcessCleansStagingAndPreservesOldDestination(@TempDir Path tempDir) throws IOException {
        Path input = tempDir.resolve("slow_input.mp4");
        Files.write(input, createMinimalMp4("avc1"));

        Path existingOut = tempDir.resolve("keep_me.mp4");
        Files.writeString(existingOut, "KEEP-AFTER-TIMEOUT", StandardCharsets.UTF_8);
        Path witness = tempDir.resolve("keep_me_witness.mp4");
        Files.createLink(witness, existingOut);

        Path mockFfmpeg = createMockFfmpegScript(tempDir, "sleep", null);
        HevcVideoService service = new HevcVideoService(mockFfmpeg.toString(), Duration.ofMillis(500), 2);

        long startNanos = System.nanoTime();
        HevcTimeoutException ex = assertThrows(
                HevcTimeoutException.class,
                () -> service.transcodeToHevc(input, existingOut)
        );
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(ex.getMessage().contains("vuot qua thoi gian cho"));
        assertTrue(elapsedMs < 10_000L, "Timeout phải kết thúc sớm, không chờ tiến trình treo 20s (thực tế: " + elapsedMs + " ms)");
        assertTrue(Files.isSameFile(existingOut, witness));
        assertEquals("KEEP-AFTER-TIMEOUT", Files.readString(existingOut, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);
    }

    @Test
    @DisplayName("Từ chối đầu ra rơi về H.264 (avc1), tệp đổi đuôi giả hoặc tệp rỗng, đồng thời bảo vệ đích cũ")
    void rejectsH264FallbackFakeRenameAndEmptyOutput(@TempDir Path tempDir) throws IOException {
        Path input = tempDir.resolve("src.mp4");
        Files.write(input, createMinimalMp4("avc1"));

        Path existingOut = tempDir.resolve("protected.mp4");
        Files.writeString(existingOut, "PROTECTED-DEST", StandardCharsets.UTF_8);
        Path witness = tempDir.resolve("protected_witness.mp4");
        Files.createLink(witness, existingOut);

        for (String mode : List.of("success-avc1", "success-fake-text", "success-empty")) {
            Path mockFfmpeg = createMockFfmpegScript(tempDir.resolve(mode), mode, null);
            HevcVideoService service = new HevcVideoService(mockFfmpeg.toString(), Duration.ofSeconds(15), 2);

            assertThrows(
                    HevcTranscodeException.class,
                    () -> service.transcodeToHevc(input, existingOut),
                    "Phải từ chối chế độ đầu ra không hợp lệ: " + mode
            );
            assertTrue(Files.isSameFile(existingOut, witness));
            assertEquals("PROTECTED-DEST", Files.readString(existingOut, StandardCharsets.UTF_8));
            assertNoStagingFiles(tempDir);
        }
    }

    @Test
    @DisplayName("Phân tích kết quả xác minh FFmpeg: chấp nhận HEVC/hvc1/yuv420p (có hoặc không có tiếng), từ chối H.264/hev1/10-bit")
    void parseVerificationOutputValidatesCodecTagAndPixelFormat(@TempDir Path tempDir) throws IOException {
        Path sample = tempDir.resolve("demo_hevc.mp4");

        String validWithAudio = """
                Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'demo_hevc.mp4':
                  Duration: 00:00:06.00, start: 0.000000, bitrate: 551 kb/s
                  Stream #0:0[0x1](und): Video: hevc (Main) (hvc1 / 0x31637668), yuv420p(tv, progressive), 640x360, 438 kb/s, 24 fps
                  Stream #0:1[0x2](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, mono, fltp, 101 kb/s
                Output #0, null, to 'pipe:':
                  Stream #0:0(und): Video: wrapped_avframe, yuv420p, 640x360
                """;
        VerificationResult withAudio = HevcVideoService.parseAndValidateVerificationOutput(sample, 413350L, validWithAudio);
        assertTrue(withAudio.decodedCleanly());
        assertTrue(withAudio.hasAudio());
        assertTrue(withAudio.videoStreamInfo().contains("hevc"));
        assertTrue(withAudio.audioStreamInfo().contains("aac"));

        String validVideoOnly = """
                Input #0, mov,mp4, from 'silent_hevc.mp4':
                  Stream #0:0[0x1](und): Video: hevc (Main) (hvc1 / 0x31637668), yuv420p(tv, progressive), 160x90, 65 kb/s, 10 fps
                Output #0, null, to 'pipe:':
                """;
        VerificationResult videoOnly = HevcVideoService.parseAndValidateVerificationOutput(sample, 11686L, validVideoOnly);
        assertTrue(videoOnly.decodedCleanly());
        assertFalse(videoOnly.hasAudio());
        assertNull(videoOnly.audioStreamInfo());

        String h264Output = """
                Input #0, mov,mp4, from 'h264.mp4':
                  Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p(progressive), 640x360
                """;
        assertThrows(
                HevcTranscodeException.class,
                () -> HevcVideoService.parseAndValidateVerificationOutput(sample, 100L, h264Output)
        );

        String wrongTagHev1 = """
                Input #0, mov,mp4, from 'hev1.mp4':
                  Stream #0:0[0x1](und): Video: hevc (Main) (hev1 / 0x31766568), yuv420p(tv), 640x360
                """;
        assertThrows(
                HevcTranscodeException.class,
                () -> HevcVideoService.parseAndValidateVerificationOutput(sample, 100L, wrongTagHev1)
        );

        String tenBitPixelFormat = """
                Input #0, mov,mp4, from '10bit.mp4':
                  Stream #0:0[0x1](und): Video: hevc (Main 10) (hvc1 / 0x31637668), yuv420p10le(tv), 640x360
                """;
        assertThrows(
                HevcTranscodeException.class,
                () -> HevcVideoService.parseAndValidateVerificationOutput(sample, 100L, tenBitPixelFormat)
        );
    }

    @Test
    @DisplayName("CLI trả mã 0 khi thành công và trả mã khác 0 kèm thông báo lỗi khi thất bại")
    void cliHandlesSuccessAndErrorExitCodes(@TempDir Path tempDir) throws IOException {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        // --help -> mã 0
        int helpCode = HevcVideoService.runCli(new String[] { "--help" }, Map.of(), printStream(outBuf), printStream(errBuf));
        assertEquals(0, helpCode);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("HevcVideoService <input.mp4> <output.mp4>"));

        // Thiếu tham số -> mã khác 0
        outBuf.reset();
        errBuf.reset();
        assertNotEquals(0, HevcVideoService.runCli(new String[0], Map.of(), printStream(outBuf), printStream(errBuf)));
        assertFalse(errBuf.toString(StandardCharsets.UTF_8).isBlank());

        // Chỉ truyền 1 đường dẫn -> mã khác 0
        errBuf.reset();
        assertNotEquals(0, HevcVideoService.runCli(new String[] { "only_one.mp4" }, Map.of(), printStream(outBuf), printStream(errBuf)));

        // Thiếu FFmpeg qua CINEVAULT_FFMPEG -> mã khác 0
        Path input = tempDir.resolve("cli_in.mp4");
        Path output = tempDir.resolve("cli_out.mp4");
        Files.write(input, createMinimalMp4("avc1"));
        errBuf.reset();
        int missingCode = HevcVideoService.runCli(
                new String[] { input.toString(), output.toString() },
                Map.of(HevcVideoService.ENV_FFMPEG, tempDir.resolve("no_ffmpeg.exe").toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertNotEquals(0, missingCode);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Loi chuyen ma HEVC"));
        assertFalse(Files.exists(output));

        // Đích trùng nguồn -> mã khác 0
        errBuf.reset();
        Path mockFfmpeg = createMockFfmpegScript(tempDir, "success-hvc1", null);
        int samePathCode = HevcVideoService.runCli(
                new String[] { input.toString(), input.toString() },
                Map.of(HevcVideoService.ENV_FFMPEG, mockFfmpeg.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertNotEquals(0, samePathCode);

        // Chuyển mã thành công qua biến môi trường CINEVAULT_FFMPEG -> mã 0
        outBuf.reset();
        errBuf.reset();
        int okCode = HevcVideoService.runCli(
                new String[] { input.toString(), output.toString() },
                Map.of(HevcVideoService.ENV_FFMPEG, mockFfmpeg.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertEquals(0, okCode, errBuf.toString(StandardCharsets.UTF_8));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("[HEVC]"));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("tag=hvc1"));
        assertTrue(Files.isRegularFile(output));

        // Chế độ verify bằng giả lập -> mã 0
        outBuf.reset();
        errBuf.reset();
        Path mockVerify = createMockFfmpegScript(tempDir.resolve("verify"), "verify-hevc", null);
        int verifyCode = HevcVideoService.runCli(
                new String[] { "verify", output.toString() },
                Map.of(HevcVideoService.ENV_FFMPEG, mockVerify.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertEquals(0, verifyCode, errBuf.toString(StandardCharsets.UTF_8));
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("[VERIFY]"));
    }

    @Test
    @DisplayName("Hồi quy H-FIX: CLI --verify xác minh tệp tạm trước khi công bố; lỗi verify giữ nguyên đích cũ và xóa tệp tạm")
    void cliVerifyValidatesStagingBeforePublishAndPreservesExistingDestinationOnFailure(@TempDir Path tempDir)
            throws IOException {
        Path input = tempDir.resolve("clip_src.mp4");
        Files.write(input, createMinimalMp4("avc1"));

        Path existingOut = tempDir.resolve("existing_dest.mp4");
        Files.writeString(existingOut, "OLD-DESTINATION-DATA", StandardCharsets.UTF_8);
        Path witness = tempDir.resolve("existing_dest_witness.mp4");
        Files.createLink(witness, existingOut);

        // 1. Giả lập success-hvc1: tạo được MP4 tạm nhưng bước verify sau đó thất bại -> trả 1, đích cũ nguyên vẹn, xóa tệp tạm
        Path failVerifyArgsLog = tempDir.resolve("verify_fail_args.txt");
        Path failVerifyMock = createMockFfmpegScript(tempDir.resolve("mock_fail"), "success-hvc1", failVerifyArgsLog);
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int failCode = HevcVideoService.runCli(
                new String[] { input.toString(), existingOut.toString(), "--verify" },
                Map.of(HevcVideoService.ENV_FFMPEG, failVerifyMock.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );

        assertEquals(1, failCode);
        assertEquals("", outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Loi chuyen ma HEVC"));
        assertTrue(Files.isSameFile(existingOut, witness));
        assertEquals("OLD-DESTINATION-DATA", Files.readString(existingOut, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);

        List<String> failedVerifyArgs = Files.readAllLines(failVerifyArgsLog, StandardCharsets.UTF_8);
        String verifiedInputPath = failedVerifyArgs.get(failedVerifyArgs.indexOf("-i") + 1);
        assertTrue(
                Path.of(verifiedInputPath).getFileName().toString().startsWith(".cinevault-hevc-"),
                "Phai xac minh tren tep tam truoc khi cong bo, thuc te: " + verifiedInputPath
        );

        // 2. Khi đích chưa tồn tại và verify lỗi -> không tạo tệp đích, không sót tệp tạm
        Path missingOut = tempDir.resolve("never_published.mp4");
        outBuf.reset();
        errBuf.reset();
        int missingOutCode = HevcVideoService.runCli(
                new String[] { input.toString(), missingOut.toString(), "--verify" },
                Map.of(HevcVideoService.ENV_FFMPEG, failVerifyMock.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertEquals(1, missingOutCode);
        assertFalse(Files.exists(missingOut));
        assertNoStagingFiles(tempDir);

        // 3. Khi verify tệp tạm thành công -> mới công bố đè đích cũ và in tên tệp đích thật
        Path okVerifyArgsLog = tempDir.resolve("verify_ok_args.txt");
        Path okVerifyMock = createMockFfmpegScript(tempDir.resolve("mock_ok"), "success-hvc1-verify", okVerifyArgsLog);
        outBuf.reset();
        errBuf.reset();
        int okCode = HevcVideoService.runCli(
                new String[] { input.toString(), existingOut.toString(), "--verify" },
                Map.of(HevcVideoService.ENV_FFMPEG, okVerifyMock.toString()),
                printStream(outBuf),
                printStream(errBuf)
        );
        assertEquals(0, okCode, errBuf.toString(StandardCharsets.UTF_8));
        String okOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(okOut.contains("[HEVC]"));
        assertTrue(okOut.contains("[VERIFY] file=" + existingOut.getFileName()));
        assertTrue(okOut.contains("decoded=true | hasAudio=true"));
        assertTrue(HevcVideoService.inspectMp4Container(existingOut).sampleEntries().contains("hvc1"));
        assertNoStagingFiles(tempDir);

        List<String> okVerifyArgs = Files.readAllLines(okVerifyArgsLog, StandardCharsets.UTF_8);
        String okVerifiedInput = okVerifyArgs.get(okVerifyArgs.indexOf("-i") + 1);
        assertTrue(Path.of(okVerifiedInput).getFileName().toString().startsWith(".cinevault-hevc-"));
    }

    @Test
    @DisplayName("Tích hợp FFmpeg thật (chạy khi máy có FFmpeg): chuyển mã sample_cinevault.mp4, xác minh HEVC và đóng gói/giải mã .vault khớp từng byte")
    void realFfmpegTranscodeVerifyAndVaultRoundTrip(@TempDir Path tempDir) throws IOException {
        String realFfmpeg = detectRealFfmpegOrNull();
        Assumptions.assumeTrue(
                realFfmpeg != null,
                "Bo qua ca tich hop FFmpeg that vi chua dat CINEVAULT_FFMPEG va khong co ffmpeg tren PATH."
        );

        Path repoSample = Path.of("shared_data", "sample_cinevault.mp4").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(repoSample), "Khong tim thay shared_data/sample_cinevault.mp4");

        // Làm việc trên bản sao trong thư mục tạm để không chạm shared_data/
        Path inputCopy = tempDir.resolve("sample_cinevault.mp4");
        Files.copy(repoSample, inputCopy);
        Path hevcOutput = tempDir.resolve("sample_cinevault_hevc.mp4");

        HevcVideoService hevcService = new HevcVideoService(realFfmpeg);
        TranscodeResult result = hevcService.transcodeToHevc(inputCopy, hevcOutput);

        assertTrue(Files.isRegularFile(hevcOutput));
        assertTrue(result.outputBytes() > 0L);
        assertEquals(-1L, Files.mismatch(repoSample, inputCopy), "Tep nguon phai giu nguyen tung byte");
        assertNotEquals(-1L, Files.mismatch(inputCopy, hevcOutput), "Ban HEVC phai la chuyen ma that, khong sao chep H.264");
        assertNoStagingFiles(tempDir);

        VerificationResult verified = hevcService.verifyHevcVideo(hevcOutput);
        assertTrue(verified.decodedCleanly());
        assertTrue(verified.hasAudio());
        assertTrue(verified.videoStreamInfo().toLowerCase(Locale.ROOT).contains("hevc"));
        assertTrue(verified.videoStreamInfo().toLowerCase(Locale.ROOT).contains("hvc1"));
        assertTrue(verified.videoStreamInfo().toLowerCase(Locale.ROOT).contains("yuv420p"));

        // Kiểm tra luồng chung với VideoCipherService: HEVC -> .vault -> HEVC phục hồi (khớp từng byte)
        VideoCipherService cipherService = new VideoCipherService(tempDir.resolve("vault_data"));
        Path vaultPath = tempDir.resolve("vault_data").resolve("sample_cinevault_hevc.vault");
        Path restoredHevcPath = tempDir.resolve("vault_data").resolve("decoded_sample_cinevault_hevc.mp4");

        cipherService.packVideoToVault(hevcOutput, vaultPath);
        assertNotEquals(-1L, Files.mismatch(hevcOutput, vaultPath));

        cipherService.decodeVaultToVideo(vaultPath, restoredHevcPath);
        assertEquals(-1L, Files.mismatch(hevcOutput, restoredHevcPath), "Ban HEVC phuc hoi tu .vault phai khop tung byte");

        VerificationResult verifiedRestored = hevcService.verifyHevcVideo(restoredHevcPath);
        assertTrue(verifiedRestored.decodedCleanly());
        assertTrue(verifiedRestored.hasAudio());

        // Chạy CLI với --verify trên video nguồn có âm thanh khi đích đã có dữ liệu cũ
        Path cliVerifiedOutput = tempDir.resolve("sample_cinevault_cli_verified.mp4");
        Files.writeString(cliVerifiedOutput, "OLD-BEFORE-CLI-VERIFY", StandardCharsets.UTF_8);
        ByteArrayOutputStream cliOutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErrBuf = new ByteArrayOutputStream();
        int cliCode = HevcVideoService.runCli(
                new String[] { inputCopy.toString(), cliVerifiedOutput.toString(), "--verify", "--preset", "veryfast" },
                Map.of(HevcVideoService.ENV_FFMPEG, realFfmpeg),
                printStream(cliOutBuf),
                printStream(cliErrBuf)
        );
        assertEquals(0, cliCode, cliErrBuf.toString(StandardCharsets.UTF_8));
        String cliOut = cliOutBuf.toString(StandardCharsets.UTF_8);
        assertTrue(cliOut.contains("[VERIFY] file=" + cliVerifiedOutput.getFileName()));
        assertTrue(cliOut.contains("decoded=true | hasAudio=true"));
        assertNoStagingFiles(tempDir);
    }

    @Test
    @DisplayName("Tích hợp FFmpeg thật (chạy khi máy có FFmpeg): xử lý video không có âm thanh và từ chối tệp hỏng mà vẫn giữ đích cũ")
    void realFfmpegHandlesVideoOnlyAndRejectsCorruptFile(@TempDir Path tempDir) throws IOException, InterruptedException {
        String realFfmpeg = detectRealFfmpegOrNull();
        Assumptions.assumeTrue(
                realFfmpeg != null,
                "Bo qua ca tich hop FFmpeg that vi chua dat CINEVAULT_FFMPEG va khong co ffmpeg tren PATH."
        );

        // 1. Tạo clip ngắn 1 giây chỉ có hình (không có âm thanh)
        Path videoOnlyH264 = tempDir.resolve("video_only_h264.mp4");
        Process gen = new ProcessBuilder(
                realFfmpeg,
                "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=10:duration=1",
                "-c:v", "libx264", "-pix_fmt", "yuv420p",
                videoOnlyH264.toString()
        ).redirectErrorStream(true).start();
        assertTrue(gen.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, gen.exitValue());

        HevcVideoService hevcService = new HevcVideoService(realFfmpeg);
        Path videoOnlyHevc = tempDir.resolve("video_only_hevc.mp4");
        hevcService.transcodeToHevc(videoOnlyH264, videoOnlyHevc);

        VerificationResult silentVerified = hevcService.verifyHevcVideo(videoOnlyHevc);
        assertTrue(silentVerified.decodedCleanly());
        assertFalse(silentVerified.hasAudio());

        // 2. Đầu vào hỏng không phải MP4 -> thất bại sạch, đích cũ vẫn nguyên vẹn
        Path corruptInput = tempDir.resolve("broken.mp4");
        Files.writeString(corruptInput, "this is definitely not a valid mp4 stream", StandardCharsets.UTF_8);
        Path existingDest = tempDir.resolve("existing_dest.mp4");
        Files.copy(videoOnlyHevc, existingDest);
        Path witness = tempDir.resolve("existing_dest_witness.mp4");
        Files.createLink(witness, existingDest);

        assertThrows(HevcTranscodeException.class, () -> hevcService.transcodeToHevc(corruptInput, existingDest));
        assertTrue(Files.isSameFile(existingDest, witness));
        assertEquals(-1L, Files.mismatch(videoOnlyHevc, existingDest));
        assertNoStagingFiles(tempDir);
    }

    @Test
    @DisplayName("H-02: Từ chối MP4 bị cắt cụt/hỏng một phần cả khi có và không có --verify, giữ nguyên đích cũ và dọn tệp tạm")
    void h02_rejectsTruncatedCorruptMp4WithAndWithoutVerifyPreservingOldOutput(@TempDir Path tempDir)
            throws Exception {
        String realFfmpeg = detectRealFfmpegOrNull();
        Assumptions.assumeTrue(
                realFfmpeg != null,
                "Bo qua ca hoi quy H-02 FFmpeg that vi chua dat CINEVAULT_FFMPEG va khong co ffmpeg tren PATH."
        );

        Path sampleMp4 = Path.of("shared_data", "sample_cinevault.mp4").toAbsolutePath().normalize();
        Path sourceForTruncate;
        int truncatedBytes;
        if (Files.isRegularFile(sampleMp4) && Files.size(sampleMp4) >= 725_645L) {
            sourceForTruncate = sampleMp4;
            truncatedBytes = 653_080;
        } else {
            sourceForTruncate = tempDir.resolve("gen_6s_h264.mp4");
            Process gen = new ProcessBuilder(
                    realFfmpeg,
                    "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=6",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=6",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-movflags", "+faststart",
                    sourceForTruncate.toString()
            ).redirectErrorStream(true).start();
            assertTrue(gen.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, gen.exitValue());
            truncatedBytes = (int) (Files.size(sourceForTruncate) * 9L / 10L);
        }

        // Tạo bản MP4 cắt cụt giữ đúng phần đầu (moov có ở đầu nhờ faststart nhưng mdat bị cụt cuối)
        byte[] fullBytes = Files.readAllBytes(sourceForTruncate);
        byte[] truncatedPayload = java.util.Arrays.copyOf(fullBytes, truncatedBytes);
        Path truncatedMp4 = tempDir.resolve("truncated_653080.mp4");
        Files.write(truncatedMp4, truncatedPayload);

        // Tạo đích cũ + liên kết cứng chứng kiến
        Path existingDest = tempDir.resolve("existing_dest.mp4");
        byte[] sentinelBytes = "OLD-VALID-DEST-SENTINEL".getBytes(StandardCharsets.UTF_8);
        Files.write(existingDest, sentinelBytes);
        Path witnessLink = tempDir.resolve("existing_dest_witness.mp4");
        Files.createLink(witnessLink, existingDest);

        // 1. CLI KHÔNG có --verify -> phải trả mã 1, giữ nguyên đích cũ và không sót tệp tạm
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int rcNoVerify = HevcVideoService.runCli(
                new String[] { truncatedMp4.toString(), existingDest.toString(), "--ffmpeg", realFfmpeg },
                printStream(out1),
                printStream(err1)
        );
        assertEquals(1, rcNoVerify, "MP4 cat cut phai that bai khi khong co --verify");
        assertTrue(Files.isSameFile(existingDest, witnessLink));
        assertEquals("OLD-VALID-DEST-SENTINEL", Files.readString(existingDest, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);

        // 2. CLI CÓ --verify -> phải trả mã 1, giữ nguyên đích cũ và không sót tệp tạm
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int rcWithVerify = HevcVideoService.runCli(
                new String[] { truncatedMp4.toString(), existingDest.toString(), "--ffmpeg", realFfmpeg, "--verify" },
                printStream(out2),
                printStream(err2)
        );
        assertEquals(1, rcWithVerify, "MP4 cat cut phai that bai khi co --verify");
        assertTrue(Files.isSameFile(existingDest, witnessLink));
        assertEquals("OLD-VALID-DEST-SENTINEL", Files.readString(existingDest, StandardCharsets.UTF_8));
        assertNoStagingFiles(tempDir);
    }

    private static String detectRealFfmpegOrNull() {
        String configured = System.getenv(HevcVideoService.ENV_FFMPEG);
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.trim());
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().normalize().toString();
            }
        }
        try {
            Process p = new ProcessBuilder(HevcVideoService.DEFAULT_FFMPEG_COMMAND, "-version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? HevcVideoService.DEFAULT_FFMPEG_COMMAND : null;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    private static void assertNoStagingFiles(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        try (var stream = Files.list(directory)) {
            assertTrue(
                    stream.noneMatch(p -> p.getFileName().toString().startsWith(".cinevault-hevc-")),
                    "Khong duoc de sot tep tam .cinevault-hevc-* trong " + directory
            );
        }
    }

    private static PrintStream printStream(ByteArrayOutputStream out) {
        return new PrintStream(out, true, StandardCharsets.UTF_8);
    }

    /**
     * Tạo tệp giả lập thực thi FFmpeg đa nền tảng (.cmd trên Windows, .sh trên Unix) gọi lớp {@link MockFfmpeg}.
     */
    private static Path createMockFfmpegScript(Path dir, String mode, Path argsLogFile) throws IOException {
        Files.createDirectories(dir);
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", IS_WINDOWS ? "java.exe" : "java");
        String classpath;
        try {
            classpath = Path.of(HevcVideoServiceTest.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath()
                    .normalize()
                    .toString();
        } catch (URISyntaxException ex) {
            throw new IOException("Khong xac dinh duoc classpath kiem thu", ex);
        }
        String logArg = argsLogFile != null ? argsLogFile.toAbsolutePath().normalize().toString() : "-";

        if (IS_WINDOWS) {
            Path script = dir.resolve("mock-ffmpeg-" + mode + ".cmd");
            String content = "@echo off\r\n\"" + javaBin + "\" -cp \"" + classpath + "\" "
                    + MockFfmpeg.class.getName() + " \"" + mode + "\" \"" + logArg + "\" %*\r\n"
                    + "exit /b %ERRORLEVEL%\r\n";
            Files.writeString(script, content, StandardCharsets.UTF_8);
            return script;
        } else {
            Path script = dir.resolve("mock-ffmpeg-" + mode + ".sh");
            String content = "#!/bin/sh\nexec \"" + javaBin + "\" -cp \"" + classpath + "\" "
                    + MockFfmpeg.class.getName() + " \"" + mode + "\" \"" + logArg + "\" \"$@\"\n";
            Files.writeString(script, content, StandardCharsets.UTF_8);
            script.toFile().setExecutable(true);
            return script;
        }
    }

    /**
     * Tạo mảng byte MP4 tối giản hợp lệ về cấu trúc hộp ({@code ftyp} + {@code moov/trak/mdia/minf/stbl/stsd/<codecTag>}).
     */
    static byte[] createMinimalMp4(String videoCodecTag) {
        byte[] ftypPayload = "isom\0\0\0\0isom".getBytes(StandardCharsets.ISO_8859_1);
        byte[] ftypBox = makeBox("ftyp", ftypPayload);

        byte[] sampleEntryBox = makeBox(videoCodecTag, new byte[16]);
        ByteArrayOutputStream stsdPayload = new ByteArrayOutputStream();
        stsdPayload.writeBytes(new byte[] { 0, 0, 0, 0, 0, 0, 0, 1 }); // version/flags + entry_count = 1
        stsdPayload.writeBytes(sampleEntryBox);

        byte[] stsdBox = makeBox("stsd", stsdPayload.toByteArray());
        byte[] stblBox = makeBox("stbl", stsdBox);
        byte[] minfBox = makeBox("minf", stblBox);
        byte[] mdiaBox = makeBox("mdia", minfBox);
        byte[] trakBox = makeBox("trak", mdiaBox);
        byte[] moovBox = makeBox("moov", trakBox);

        ByteArrayOutputStream mp4 = new ByteArrayOutputStream();
        mp4.writeBytes(ftypBox);
        mp4.writeBytes(moovBox);
        return mp4.toByteArray();
    }

    private static byte[] makeBox(String type, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(8 + payload.length);
        buf.put(type.getBytes(StandardCharsets.ISO_8859_1));
        buf.put(payload);
        return buf.array();
    }

    /**
     * Tiến trình giả lập FFmpeg phục vụ kiểm thử đơn vị mà không phụ thuộc cài đặt FFmpeg trên máy.
     */
    public static final class MockFfmpeg {
        public static void main(String[] args) throws Exception {
            if (args.length < 2) {
                System.err.println("Missing mock mode");
                System.exit(2);
            }
            String mode = args[0];
            String logPath = args[1];
            List<String> forwardedArgs = List.of(args).subList(2, args.length);
            if (!"-".equals(logPath)) {
                Files.write(Path.of(logPath), forwardedArgs, StandardCharsets.UTF_8);
            }

            String lastArg = forwardedArgs.isEmpty() ? null : forwardedArgs.get(forwardedArgs.size() - 1);
            Path outputTarget = (lastArg == null || "-".equals(lastArg)) ? null : Path.of(lastArg);

            switch (mode) {
                case "success-hvc1" -> {
                    if (outputTarget != null) {
                        Files.write(outputTarget, createMinimalMp4("hvc1"));
                    }
                }
                case "success-hvc1-verify" -> {
                    if (outputTarget != null) {
                        Files.write(outputTarget, createMinimalMp4("hvc1"));
                    } else {
                        printVerifyHevcInfo();
                    }
                }
                case "success-avc1" -> Files.write(outputTarget, createMinimalMp4("avc1"));
                case "success-fake-text" -> Files.writeString(outputTarget, "FAKE-NOT-MP4", StandardCharsets.UTF_8);
                case "success-empty" -> Files.write(outputTarget, new byte[0]);
                case "fail-after-partial-write" -> {
                    if (outputTarget != null) {
                        Files.writeString(outputTarget, "partial-corrupt-data", StandardCharsets.UTF_8);
                    }
                    System.err.println("Invalid data found when processing input");
                    System.exit(1);
                }
                case "sleep" -> {
                    if (outputTarget != null) {
                        try (var out = Files.newOutputStream(outputTarget)) {
                            out.write("partial-in-progress".getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            Thread.sleep(20_000L);
                        }
                    } else {
                        Thread.sleep(20_000L);
                    }
                }
                case "verify-hevc" -> printVerifyHevcInfo();
                default -> {
                    System.err.println("Unknown mock mode: " + mode);
                    System.exit(2);
                }
            }
        }

        private static void printVerifyHevcInfo() {
            System.err.println("Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'mock.mp4':");
            System.err.println("  Stream #0:0[0x1](und): Video: hevc (Main) (hvc1 / 0x31637668), yuv420p(tv, progressive), 640x360, 438 kb/s, 24 fps");
            System.err.println("  Stream #0:1[0x2](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, mono, fltp, 101 kb/s");
            System.err.println("Output #0, null, to 'pipe:':");
        }
    }
}
