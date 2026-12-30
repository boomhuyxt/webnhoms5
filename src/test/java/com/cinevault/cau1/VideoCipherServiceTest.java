package com.cinevault.cau1;

import com.cinevault.cau1.VideoCipherService.DecodeResult;
import com.cinevault.cau1.VideoCipherService.MergeResult;
import com.cinevault.cau1.VideoCipherService.MissingPartException;
import com.cinevault.cau1.VideoCipherService.SplitResult;
import com.cinevault.cau1.VideoCipherService.TransferResult;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration tests for {@link VideoCipherService} covering TV1-01, TV1-02, TV1-03,
 * and acceptance matrix cases IO-01, IO-02, IO-03, IO-04, and INT-01.
 */
class VideoCipherServiceTest {

    @ParameterizedTest(name = "IO-01: size={0} bytes -> expectedParts={1}")
    @CsvSource({
        "0, 0",
        "1, 1",
        "99, 1",
        "100, 1",
        "101, 2",
        "200, 2",
        "1001, 11"
    })
    @DisplayName("IO-01: Boundary sizes produce exact part counts without trailing empty parts")
    void boundarySizesSplitAndMergeExactly(int size, int expectedParts, @TempDir Path tempDir)
            throws IOException {
        Path source = tempDir.resolve("boundary_" + size + ".bin");
        byte[] payload = createDeterministicPayload(size);
        Files.write(source, payload);

        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        SplitResult splitResult = service.splitFile(source);
        assertEquals(expectedParts, splitResult.getTotalParts());
        assertEquals((long) size, splitResult.getTotalBytes());
        assertEquals(expectedParts, splitResult.getPartFiles().size());

        try (var stream = Files.list(splitResult.getPartDirectory())) {
            assertEquals(expectedParts, stream.count(), "Physical .part file count must match expected");
        }

        for (int i = 0; i < expectedParts; i++) {
            Path part = splitResult.getPartFiles().get(i);
            assertTrue(part.getFileName().toString().endsWith(".part" + (i + 1)));
            long expectedPartSize = (i < expectedParts - 1)
                    ? VideoCipherService.CHUNK_SIZE
                    : (size % VideoCipherService.CHUNK_SIZE == 0
                            ? VideoCipherService.CHUNK_SIZE
                            : size % VideoCipherService.CHUNK_SIZE);
            assertEquals(expectedPartSize, Files.size(part));
        }

        Path merged = dataDir.resolve("merged_" + size + ".bin");
        MergeResult mergeResult = service.mergeParts(splitResult, merged, true);

        assertEquals(expectedParts, mergeResult.getTotalParts());
        assertEquals((long) size, mergeResult.getTotalBytes());
        assertTrue(Files.isRegularFile(merged));
        assertEquals((long) size, Files.size(merged));
        assertEquals(-1L, Files.mismatch(source, merged));
        assertFalse(Files.exists(splitResult.getPartDirectory()), "Run temp directory must be cleaned");
    }

    @Test
    @DisplayName("IO-02: 1,001 bytes with distinct per-part markers merges in numeric order (.part2 before .part10) and logs exact byte count")
    void distinct1001BytesNumericOrderAndNonDoubledLog(@TempDir Path tempDir) throws IOException {
        Path source = tempDir.resolve("distinct_1001.bin");
        byte[] payload = new byte[1001];
        for (int part = 0; part < 10; part++) {
            for (int offset = 0; offset < 100; offset++) {
                payload[part * 100 + offset] = (byte) ((part + 1) * 17 + offset);
            }
        }
        payload[1000] = (byte) 0x7E;
        Files.write(source, payload);

        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);
        Path output = dataDir.resolve("restored_1001.bin");

        TransferResult result = service.splitAndMergeFile(source, output, true);
        try {
            SplitResult split = result.getSplitResult();
            MergeResult merge = result.getMergeResult();

            assertEquals(11, split.getTotalParts());
            assertEquals(1001L, split.getTotalBytes());
            assertEquals(11, merge.getTotalParts());
            assertEquals(1001L, merge.getTotalBytes());
            assertEquals(11, result.getTotalParts());
            assertEquals(1001L, result.getTotalBytes());

            // Check exact chunk sizes: 10 chunks of 100 bytes + 1 final chunk of 1 byte
            for (int i = 0; i < 10; i++) {
                assertEquals(100L, Files.size(split.getPartFiles().get(i)));
            }
            assertEquals(1L, Files.size(split.getPartFiles().get(10)));

            // Verify .part2 is ordered before .part10 even if directory listing is lexicographical
            List<Path> lexSorted = new ArrayList<>(split.getPartFiles());
            lexSorted.sort(Comparator.comparing(p -> p.getFileName().toString()));
            assertTrue(lexSorted.get(1).getFileName().toString().endsWith(".part10"));
            assertTrue(lexSorted.get(3).getFileName().toString().endsWith(".part2"));

            List<Path> numericSorted = VideoCipherService.sortPartFilesNumerically(lexSorted);
            assertTrue(numericSorted.get(1).getFileName().toString().endsWith(".part2"));
            assertTrue(numericSorted.get(9).getFileName().toString().endsWith(".part10"));
            assertEquals(split.getPartFiles(), numericSorted);

            // Byte-for-byte identity
            assertEquals(-1L, Files.mismatch(source, output));

            // FIX-05: Check only per-stage bytes and totalBytes fields, never scanning path strings
            assertDistinct1001LogByteFields(result);
        } finally {
            service.cleanupPartDirectory(result.getTempPartDirectory());
            assertFalse(Files.exists(result.getTempPartDirectory()));
        }
    }

    @Test
    @DisplayName("FIX-05: IO-02 log assertion passes even when temp path contains '2002'")
    void fix05_distinct1001BytesPassesWhenTempPathContains2002(@TempDir Path tempDir) throws IOException {
        Path case2002Dir = tempDir.resolve("case-2002");
        Files.createDirectories(case2002Dir);

        Path source = case2002Dir.resolve("distinct_1001.bin");
        Files.write(source, createDeterministicPayload(1001));

        Path dataDir = case2002Dir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);
        Path output = dataDir.resolve("restored_1001.bin");

        TransferResult result = service.splitAndMergeFile(source, output, true);
        try {
            assertEquals(-1L, Files.mismatch(source, output));
            assertTrue(result.formatLogs().contains("2002"),
                    "Test setup must include '2002' inside path segments of the log");
            assertDistinct1001LogByteFields(result);
        } finally {
            service.cleanupPartDirectory(result.getTempPartDirectory());
            assertFalse(Files.exists(result.getTempPartDirectory()));
        }
    }

    @Test
    @DisplayName("IO-03: Missing middle part rejects merge cleanly and subsequent same-name run has zero stale-part contamination")
    void missingPartRejectedAndSameNameRerunIsolated(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        // Run 1: create 1,001-byte file named sample.bin, split, delete middle part .part5
        Path sourceRun1 = tempDir.resolve("run1").resolve("sample.bin");
        Files.createDirectories(sourceRun1.getParent());
        Files.write(sourceRun1, createDeterministicPayload(1001));

        SplitResult run1Split = service.splitFile(sourceRun1);
        Path missingPart = run1Split.getPartDirectory().resolve("sample.bin.part5");
        Files.delete(missingPart);

        Path failedOutput = dataDir.resolve("should_not_exist.bin");
        MissingPartException ex = assertThrows(
                MissingPartException.class,
                () -> service.mergeParts(run1Split, failedOutput, false)
        );
        assertEquals(List.of(5), ex.getMissingPartNumbers());
        assertEquals(List.of("sample.bin.part5"), ex.getMissingPartNames());
        assertTrue(ex.getMessage().contains("sample.bin.part5"));
        assertFalse(Files.exists(failedOutput), "Partial output must never be published on missing part");

        // Ensure no staging .tmp files were left behind in dataDir
        try (var files = Files.list(dataDir)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }

        // Run 2: SAME filename sample.bin with different size/content without manually deleting Run 1 temp dir
        Path sourceRun2 = tempDir.resolve("run2").resolve("sample.bin");
        Files.createDirectories(sourceRun2.getParent());
        byte[] run2Payload = new byte[550];
        for (int i = 0; i < run2Payload.length; i++) {
            run2Payload[i] = (byte) (0xA0 + (i % 31));
        }
        Files.write(sourceRun2, run2Payload);

        Path outputRun2 = dataDir.resolve("reconstructed_sample.bin");
        TransferResult run2Result = service.splitAndMergeFile(sourceRun2, outputRun2);

        assertTrue(run2Result.isCompleted());
        assertEquals(6, run2Result.getTotalParts());
        assertEquals(550L, run2Result.getTotalBytes());
        assertEquals(-1L, Files.mismatch(sourceRun2, outputRun2));
        assertNotEquals(run1Split.getPartDirectory(), run2Result.getTempPartDirectory());
        assertFalse(Files.exists(run2Result.getTempPartDirectory()), "Run 2 temp dir must be cleaned");
        assertTrue(Files.exists(run1Split.getPartDirectory()), "Run 2 cleanup must not delete Run 1 temp dir");

        // Clean up run 1 explicitly
        service.cleanupPartDirectory(run1Split.getPartDirectory());
        assertFalse(Files.exists(run1Split.getPartDirectory()));
    }

    @Test
    @DisplayName("TV1-02 / IO-04: Lossless split-merge preserves real PNG image and real PDF bytes and validity")
    void losslessRoundTripRealPngAndPdf(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        // 1. Real PNG image generated via Java ImageIO
        Path pngSource = tempDir.resolve("poster_demo.png");
        BufferedImage img = new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(20, 45, 95));
        g.fillRect(0, 0, 160, 90);
        g.setColor(new Color(240, 195, 40));
        g.fillOval(40, 15, 80, 60);
        g.dispose();
        assertTrue(ImageIO.write(img, "png", pngSource.toFile()));

        TransferResult pngResult = service.splitAndMergeFile(pngSource);
        assertTrue(pngResult.getOutputFileName().endsWith(".png"));
        assertNotEquals(pngSource.toAbsolutePath().normalize(), pngResult.getOutputPath());
        assertEquals(Files.size(pngSource), pngResult.getTotalBytes());
        assertEquals(-1L, Files.mismatch(pngSource, pngResult.getOutputPath()));
        assertTrue(pngResult.isTempPartsCleaned());

        BufferedImage decodedImg = ImageIO.read(pngResult.getOutputPath().toFile());
        assertNotNull(decodedImg);
        assertEquals(160, decodedImg.getWidth());
        assertEquals(90, decodedImg.getHeight());
        assertEquals(img.getRGB(80, 45), decodedImg.getRGB(80, 45));

        // 2. Real minimal valid PDF 1.4 document
        Path pdfSource = tempDir.resolve("spec_sample.pdf");
        Files.write(pdfSource, createMinimalValidPdfBytes());

        TransferResult pdfResult = service.splitAndMergeFile(pdfSource);
        assertTrue(pdfResult.getOutputFileName().endsWith(".pdf"));
        assertEquals(Files.size(pdfSource), pdfResult.getTotalBytes());
        assertEquals(-1L, Files.mismatch(pdfSource, pdfResult.getOutputPath()));
        String restoredPdfText = Files.readString(pdfResult.getOutputPath(), StandardCharsets.ISO_8859_1);
        assertTrue(restoredPdfText.startsWith("%PDF-1.4"));
        assertTrue(restoredPdfText.contains("%%EOF"));
    }

    @Test
    @DisplayName("TV1-03: Pack MP4 to XOR .vault and decode strictly from isolated .vault file")
    void packToVaultAndDecodeStrictlyFromVault(@TempDir Path tempDir) throws IOException {
        Path packDataDir = tempDir.resolve("pack_data");
        VideoCipherService packService = new VideoCipherService(packDataDir);

        // Synthetic MP4-like payload (non-multiple of 100 bytes) starting with ISO BMFF 'ftyp' box
        byte[] mp4Payload = createDeterministicPayload(25_437);
        byte[] ftypHeader = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
            'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00
        };
        System.arraycopy(ftypHeader, 0, mp4Payload, 0, ftypHeader.length);

        Path sourceMp4 = tempDir.resolve("trailer_demo.mp4");
        Files.write(sourceMp4, mp4Payload);

        TransferResult packResult = packService.packVideoToVault(sourceMp4);
        assertTrue(packResult.isCompleted());
        assertTrue(packResult.isXorApplied());
        assertTrue(packResult.isTempPartsCleaned());
        assertEquals("trailer_demo.vault", packResult.getOutputFileName());
        assertEquals(255, packResult.getTotalParts());
        assertEquals(25_437L, packResult.getTotalBytes());
        assertFalse(Files.exists(packResult.getTempPartDirectory()));
        assertTrue(packResult.formatLogs().contains("minh hoa bien doi byte"));

        // .vault must differ from original MP4 (XOR transforms every byte since SECRET_KEY has no 0x00)
        assertEquals(0L, Files.mismatch(sourceMp4, packResult.getOutputPath()));

        // Copy ONLY the .vault file into a completely isolated workspace without original MP4 or parts
        Path isolatedDecodeDir = tempDir.resolve("isolated_receiver");
        Files.createDirectories(isolatedDecodeDir);
        Path copiedVault = isolatedDecodeDir.resolve("trailer_demo.vault");
        Files.copy(packResult.getOutputPath(), copiedVault);

        // Delete original vault in packDataDir to prove zero back-reference
        Files.delete(packResult.getOutputPath());

        VideoCipherService decodeService = new VideoCipherService(isolatedDecodeDir);
        DecodeResult decodeResult = decodeService.decodeVaultToVideo(copiedVault);

        assertTrue(decodeResult.isCompleted());
        assertEquals("decoded_trailer_demo.mp4", decodeResult.getOutputFileName());
        assertEquals(255, decodeResult.getTotalParts());
        assertEquals(25_437L, decodeResult.getTotalBytes());
        assertEquals(-1L, Files.mismatch(sourceMp4, decodeResult.getOutputPath()));

        // Wrong key must not recover original MP4
        Path wrongDecoded = isolatedDecodeDir.resolve("wrong_key.mp4");
        decodeService.decodeVaultToVideo(copiedVault, wrongDecoded, "WRONG_KEY");
        assertNotEquals(-1L, Files.mismatch(sourceMp4, wrongDecoded));
    }

    @Test
    @DisplayName("TV1-03: Custom XOR key whose length does not divide 100 still round-trips byte-for-byte")
    void customNonDivisorKeyRoundTrips(@TempDir Path tempDir) throws IOException {
        Path source = tempDir.resolve("custom_key_clip.mp4");
        Files.write(source, createDeterministicPayload(1_234));

        VideoCipherService service = new VideoCipherService(tempDir.resolve("data"));
        Path vault = tempDir.resolve("data").resolve("custom_key_clip.vault");
        Path decoded = tempDir.resolve("data").resolve("decoded_custom_key_clip.mp4");

        service.packVideoToVault(source, vault, "KEY_123", false);
        assertNotEquals(-1L, Files.mismatch(source, vault));

        service.decodeVaultToVideo(vault, decoded, "KEY_123");
        assertEquals(-1L, Files.mismatch(source, decoded));
    }

    @Test
    @DisplayName("INT-01 & Safety: Default dataDir, custom dataDir, source overwrite guard, and cleanup boundary guard")
    void safetyGuardsAndConfiguration(@TempDir Path tempDir) throws IOException {
        VideoCipherService defaultService = new VideoCipherService();
        assertEquals(
                VideoCipherService.DEFAULT_DATA_DIR.toAbsolutePath().normalize(),
                defaultService.getDataDir()
        );

        Path customDir = tempDir.resolve("custom_shared_data");
        VideoCipherService service = new VideoCipherService(customDir);
        assertEquals(customDir.toAbsolutePath().normalize(), service.getDataDir());

        Path source = tempDir.resolve("protect_me.bin");
        Files.write(source, createDeterministicPayload(150));

        // Refuse overwriting source file
        assertThrows(IllegalArgumentException.class, () -> service.splitAndMergeFile(source, source));
        assertThrows(IllegalArgumentException.class, () -> service.packVideoToVault(source, source));
        assertThrows(IllegalArgumentException.class, () -> service.decodeVaultToVideo(source, source));

        // Refuse empty/null XOR key
        Path vault = customDir.resolve("protect_me.vault");
        assertThrows(IllegalArgumentException.class, () -> service.packVideoToVault(source, vault, "", false));
        assertThrows(IllegalArgumentException.class, () -> service.packVideoToVault(source, vault, null, false));

        // Refuse deleting directories outside managed per-run temp root
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(customDir));
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(service.getTempRootDir()));
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(tempDir));
    }

    @Test
    @DisplayName("CLI demo supports direct image/PDF path and roundtrip-video subcommand")
    void cliDemoExecution(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("cli_data");
        Path samplePdf = tempDir.resolve("cli_doc.pdf");
        Files.write(samplePdf, createMinimalValidPdfBytes());

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int exitBinary = VideoCipherService.runCli(
                new String[] { samplePdf.toString(), "--data-dir", dataDir.toString() },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, exitBinary, errBuf.toString(StandardCharsets.UTF_8));
        String binaryOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(binaryOut.contains("[VERIFY] Files.mismatch(source, output)=-1"));
        assertTrue(Files.isRegularFile(dataDir.resolve("reconstructed_cli_doc.pdf")));

        Path sampleVideo = tempDir.resolve("cli_clip.mp4");
        Files.write(sampleVideo, createDeterministicPayload(456));
        outBuf.reset();
        errBuf.reset();

        int exitVideo = VideoCipherService.runCli(
                new String[] { "roundtrip-video", sampleVideo.toString(), "--data-dir", dataDir.toString() },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, exitVideo, errBuf.toString(StandardCharsets.UTF_8));
        String videoOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(videoOut.contains("[VERIFY] Files.mismatch(source, vault)=0"));
        assertTrue(videoOut.contains("[VERIFY] Files.mismatch(source, decoded)=-1"));
        assertTrue(Files.isRegularFile(dataDir.resolve("cli_clip.vault")));
        assertTrue(Files.isRegularFile(dataDir.resolve("decoded_cli_clip.mp4")));
    }

    @Test
    @DisplayName("FIX-01: Rejects emptied, truncated, and oversized parts (including last part), preserves existing output, cleans staging, and still merges empty file")
    void fix01_rejectsCorruptedPartSizesPreservesOutputAndMergesEmptyFile(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("data");
        Files.createDirectories(dataDir);
        VideoCipherService service = new VideoCipherService(dataDir);

        byte[] existingContent = "ORIGINAL-DESTINATION-DO-NOT-CORRUPT".getBytes(StandardCharsets.UTF_8);
        Path existingOutput = dataDir.resolve("existing_target.bin");
        Files.write(existingOutput, existingContent);

        // Case 1 (exact Codex repro): 201 bytes -> 100, 100, 1; empty .part2 -> must fail and preserve output
        Path source201 = tempDir.resolve("file_201.bin");
        Files.write(source201, createDeterministicPayload(201));
        SplitResult splitEmptiedMiddle = service.splitFile(source201);
        try {
            Files.write(splitEmptiedMiddle.getPartDirectory().resolve("file_201.bin.part2"), new byte[0]);
            IOException ex = assertThrows(
                    IOException.class,
                    () -> service.mergeParts(splitEmptiedMiddle, existingOutput, true)
            );
            assertTrue(ex.getMessage().contains("file_201.bin.part2"));
            assertEquals(
                    new String(existingContent, StandardCharsets.UTF_8),
                    Files.readString(existingOutput, StandardCharsets.UTF_8)
            );
            assertNoStagingTmpFiles(dataDir);
        } finally {
            service.cleanupPartDirectory(splitEmptiedMiddle.getPartDirectory());
        }

        // Case 2: Non-final part oversized (105 bytes instead of 100)
        SplitResult splitOversizedMiddle = service.splitFile(source201);
        try {
            Files.write(
                    splitOversizedMiddle.getPartDirectory().resolve("file_201.bin.part2"),
                    createDeterministicPayload(105)
            );
            IOException ex = assertThrows(
                    IOException.class,
                    () -> service.mergeParts(splitOversizedMiddle, existingOutput, true)
            );
            assertTrue(ex.getMessage().contains("file_201.bin.part2"));
            assertEquals(
                    new String(existingContent, StandardCharsets.UTF_8),
                    Files.readString(existingOutput, StandardCharsets.UTF_8)
            );
            assertNoStagingTmpFiles(dataDir);
        } finally {
            service.cleanupPartDirectory(splitOversizedMiddle.getPartDirectory());
        }

        // Case 3: Final part truncated (250 bytes -> 100, 100, 50; truncate .part3 to 20 bytes)
        Path source250 = tempDir.resolve("file_250.bin");
        Files.write(source250, createDeterministicPayload(250));
        SplitResult splitTruncatedLast = service.splitFile(source250);
        try {
            Files.write(
                    splitTruncatedLast.getPartDirectory().resolve("file_250.bin.part3"),
                    createDeterministicPayload(20)
            );
            IOException ex = assertThrows(
                    IOException.class,
                    () -> service.mergeParts(splitTruncatedLast, existingOutput, true)
            );
            assertTrue(ex.getMessage().contains("file_250.bin.part3"));
            assertEquals(
                    new String(existingContent, StandardCharsets.UTF_8),
                    Files.readString(existingOutput, StandardCharsets.UTF_8)
            );
            assertNoStagingTmpFiles(dataDir);
        } finally {
            service.cleanupPartDirectory(splitTruncatedLast.getPartDirectory());
        }

        // Case 4: Final part of 201-byte file emptied (0 bytes instead of 1) and oversized (5 bytes instead of 1)
        SplitResult splitCorruptLast201 = service.splitFile(source201);
        try {
            Path lastPart = splitCorruptLast201.getPartDirectory().resolve("file_201.bin.part3");
            Files.write(lastPart, new byte[0]);
            assertThrows(IOException.class, () -> service.mergeParts(splitCorruptLast201, existingOutput, true));
            assertEquals(
                    new String(existingContent, StandardCharsets.UTF_8),
                    Files.readString(existingOutput, StandardCharsets.UTF_8)
            );
            assertNoStagingTmpFiles(dataDir);

            Files.write(lastPart, createDeterministicPayload(5));
            assertThrows(IOException.class, () -> service.mergeParts(splitCorruptLast201, existingOutput, true));
            assertEquals(
                    new String(existingContent, StandardCharsets.UTF_8),
                    Files.readString(existingOutput, StandardCharsets.UTF_8)
            );
            assertNoStagingTmpFiles(dataDir);
        } finally {
            service.cleanupPartDirectory(splitCorruptLast201.getPartDirectory());
        }

        // Case 5: Empty 0-byte file still merges validly
        Path emptySource = tempDir.resolve("empty.bin");
        Files.write(emptySource, new byte[0]);
        SplitResult emptySplit = service.splitFile(emptySource);
        Path emptyOutput = dataDir.resolve("restored_empty.bin");
        MergeResult emptyMerge = service.mergeParts(emptySplit, emptyOutput, true);
        assertEquals(0, emptyMerge.getTotalParts());
        assertEquals(0L, emptyMerge.getTotalBytes());
        assertTrue(Files.isRegularFile(emptyOutput));
        assertEquals(0L, Files.size(emptyOutput));
        assertEquals(-1L, Files.mismatch(emptySource, emptyOutput));
        assertFalse(Files.exists(emptySplit.getPartDirectory()));
    }

    @Test
    @DisplayName("FIX-02: Rejects output inside cleanup directory (direct or nested subdirectory) before writing; valid output stays readable")
    void fix02_rejectsOutputInsideCleanupDirectoryAndSubdirectory(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        Path source = tempDir.resolve("fix02_201.bin");
        Files.write(source, createDeterministicPayload(201));
        SplitResult split = service.splitFile(source);

        // Direct child inside partDirectory with cleanupAfterMerge=true -> rejected before writing
        Path directInside = split.getPartDirectory().resolve("restored.bin");
        assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split, directInside, true));
        assertFalse(Files.exists(directInside), "Output inside cleanup dir must not be written");
        assertTrue(Files.isDirectory(split.getPartDirectory()), "Part dir must remain intact after rejection");
        assertNoStagingTmpFiles(split.getPartDirectory());

        // Nested subdirectory inside partDirectory with cleanupAfterMerge=true -> rejected before creating subdir
        Path nestedDir = split.getPartDirectory().resolve("nested");
        Path nestedInside = nestedDir.resolve("deep").resolve("restored.bin");
        assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split, nestedInside, true));
        assertFalse(Files.exists(nestedDir), "Subdirectory inside cleanup dir must not be created");
        assertTrue(Files.isDirectory(split.getPartDirectory()));

        // Part directory itself as output -> rejected
        assertThrows(
                IllegalArgumentException.class,
                () -> service.mergeParts(split, split.getPartDirectory(), true)
        );
        assertTrue(Files.isDirectory(split.getPartDirectory()));

        // Valid output outside partDirectory succeeds, cleans partDirectory, and remains readable
        Path validOutput = dataDir.resolve("valid_restored.bin");
        MergeResult result = service.mergeParts(split, validOutput, true);
        assertEquals(201L, result.getTotalBytes());
        assertEquals(3, result.getTotalParts());
        assertFalse(Files.exists(split.getPartDirectory()));
        assertTrue(Files.isRegularFile(validOutput));
        assertTrue(Files.isReadable(validOutput));
        assertEquals(201L, Files.size(validOutput));
        assertEquals(-1L, Files.mismatch(source, validOutput));
    }

    @Test
    @DisplayName("FIX-03: cleanupPartDirectory rejects foreign dirs under tmp/, preserves witness and other runs, supports error cleanup and second call")
    void fix03_cleanupGuardPreservesForeignDirsAndSupportsErrorAndIdempotentSecondCall(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        // Create witness file in unrelated folder INSIDE tempRootDir (tmp/unrelated/dummy.txt)
        Path unrelatedDir = service.getTempRootDir().resolve("unrelated");
        Files.createDirectories(unrelatedDir);
        Path witnessFile = unrelatedDir.resolve("dummy.txt");
        Files.writeString(witnessFile, "witness-keep-me", StandardCharsets.UTF_8);

        Path src1 = tempDir.resolve("run1.bin");
        Path src2 = tempDir.resolve("run2.bin");
        Files.write(src1, createDeterministicPayload(201));
        Files.write(src2, createDeterministicPayload(150));

        SplitResult split1 = service.splitFile(src1);
        SplitResult split2 = service.splitFile(src2);

        // Reject unrelated directory inside tempRootDir and keep witness + active runs intact
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(unrelatedDir));
        assertTrue(Files.isRegularFile(witnessFile));
        assertEquals("witness-keep-me", Files.readString(witnessFile, StandardCharsets.UTF_8));
        assertTrue(Files.isDirectory(split1.getPartDirectory()));
        assertTrue(Files.isDirectory(split2.getPartDirectory()));

        // Reject subdirectory inside a managed run directory (and also refuse deleting managed dir while foreign sub exists)
        Path subInsideManaged = split1.getPartDirectory().resolve("extra_sub");
        Files.createDirectories(subInsideManaged);
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(subInsideManaged));
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(split1.getPartDirectory()));
        assertTrue(Files.isDirectory(subInsideManaged));
        Files.delete(subInsideManaged);

        // Successful cleanup on run 1 deletes ONLY run 1, preserving run 2 and witness
        Path out1 = dataDir.resolve("out1.bin");
        MergeResult merge1 = service.mergeParts(split1, out1, true);
        assertEquals(201L, merge1.getTotalBytes());
        assertFalse(Files.exists(split1.getPartDirectory()));
        assertTrue(Files.isDirectory(split2.getPartDirectory()));
        assertTrue(Files.isRegularFile(witnessFile));

        // Second cleanup call on already-cleaned run 1 succeeds idempotently
        service.cleanupPartDirectory(split1.getPartDirectory());
        assertTrue(Files.isDirectory(split2.getPartDirectory()));
        assertTrue(Files.isRegularFile(witnessFile));

        // Cleanup after error on run 2 (missing part -> merge fails -> explicit cleanup succeeds)
        Files.delete(split2.getPartDirectory().resolve("run2.bin.part1"));
        Path out2 = dataDir.resolve("out2.bin");
        assertThrows(MissingPartException.class, () -> service.mergeParts(split2, out2, true));
        assertFalse(Files.exists(out2));
        assertTrue(Files.isDirectory(split2.getPartDirectory()));

        service.cleanupPartDirectory(split2.getPartDirectory());
        assertFalse(Files.exists(split2.getPartDirectory()));
        // Second cleanup call after error cleanup also succeeds idempotently
        service.cleanupPartDirectory(split2.getPartDirectory());
        assertTrue(Files.isRegularFile(witnessFile));
        assertEquals("witness-keep-me", Files.readString(witnessFile, StandardCharsets.UTF_8));

        // If an external directory is recreated at an old cleaned path, cleanup must reject it
        Files.createDirectories(split1.getPartDirectory());
        Path recreatedWitness = split1.getPartDirectory().resolve("recreated.txt");
        Files.writeString(recreatedWitness, "do-not-delete", StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(split1.getPartDirectory()));
        assertTrue(Files.isRegularFile(recreatedWitness));
    }

    @Test
    @DisplayName("FIX-04: roundtrip-video rejects output colliding with source or intermediate .vault before packing, preserving source and old .vault")
    void fix04_roundtripVideoRejectsCollidingPathsBeforePacking(@TempDir Path tempDir) throws IOException {
        Path dataDir = tempDir.resolve("cli_data");
        Files.createDirectories(dataDir);

        Path clip = tempDir.resolve("clip.mp4");
        byte[] clipBytes = createDeterministicPayload(321);
        Files.write(clip, clipBytes);
        Path clipWitnessLink = tempDir.resolve("clip_hardlink_witness.mp4");
        Files.createLink(clipWitnessLink, clip);

        Path existingVault = dataDir.resolve("clip.vault");
        byte[] oldVaultBytes = "EXISTING-VAULT-MUST-STAY-INTACT".getBytes(StandardCharsets.UTF_8);
        Files.write(existingVault, oldVaultBytes);
        Path vaultWitnessLink = tempDir.resolve("vault_hardlink_witness.vault");
        Files.createLink(vaultWitnessLink, existingVault);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        // Case 1 (exact Codex repro): roundtrip-video clip.mp4 --output clip.mp4
        int exitSameAsSource = VideoCipherService.runCli(
                new String[] {
                    "roundtrip-video", clip.toString(),
                    "--output", clip.toString(),
                    "--data-dir", dataDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, exitSameAsSource);
        assertFalse(errBuf.toString(StandardCharsets.UTF_8).isBlank());
        assertTrue(Files.isSameFile(clip, clipWitnessLink), "Source file inode must not be replaced");
        assertEquals(-1L, Files.mismatch(clip, clipWitnessLink));
        assertTrue(Files.isSameFile(existingVault, vaultWitnessLink), "Existing .vault must not be replaced");
        assertEquals(-1L, Files.mismatch(existingVault, vaultWitnessLink));

        // Case 2: --output points to hard link of source
        outBuf.reset();
        errBuf.reset();
        int exitHardLinkSource = VideoCipherService.runCli(
                new String[] {
                    "roundtrip-video", clip.toString(),
                    "--output", clipWitnessLink.toString(),
                    "--data-dir", dataDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, exitHardLinkSource);
        assertTrue(Files.isSameFile(clip, clipWitnessLink));
        assertTrue(Files.isSameFile(existingVault, vaultWitnessLink));

        // Case 3: --output collides with intermediate .vault
        outBuf.reset();
        errBuf.reset();
        int exitSameAsVault = VideoCipherService.runCli(
                new String[] {
                    "roundtrip-video", clip.toString(),
                    "--output", existingVault.toString(),
                    "--data-dir", dataDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, exitSameAsVault);
        assertFalse(errBuf.toString(StandardCharsets.UTF_8).isBlank());
        assertTrue(Files.isSameFile(clip, clipWitnessLink));
        assertTrue(Files.isSameFile(existingVault, vaultWitnessLink));
        assertEquals(
                new String(oldVaultBytes, StandardCharsets.UTF_8),
                Files.readString(existingVault, StandardCharsets.UTF_8)
        );

        // Case 4: source itself collides with default intermediate .vault path
        outBuf.reset();
        errBuf.reset();
        int exitSourceIsVault = VideoCipherService.runCli(
                new String[] {
                    "roundtrip-video", existingVault.toString(),
                    "--data-dir", dataDir.toString()
                },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        assertNotEquals(0, exitSourceIsVault);
        assertTrue(Files.isSameFile(existingVault, vaultWitnessLink));
    }

    @Test
    @DisplayName("FIX-04: CLI reports non-zero failure when restored output differs from source during verification")
    void fix04_cliReportsFailureWhenVerifiedRestoredDiffersFromSource(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("verify_fail_data");
        Path clip = tempDir.resolve("clip_verify.mp4");
        Files.write(clip, createDeterministicPayload(256));

        // 1. roundtrip-video with a service whose decoded output has a corrupted byte
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int roundtripExit = VideoCipherService.runCli(
                new String[] { "roundtrip-video", clip.toString(), "--data-dir", dataDir.toString() },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                dir -> new VideoCipherService(dir) {
                    @Override
                    public DecodeResult decodeVaultToVideo(Path vaultFile, Path outputVideoFile, String secretKey)
                            throws IOException {
                        DecodeResult decoded = super.decodeVaultToVideo(vaultFile, outputVideoFile, secretKey);
                        byte[] corrupted = Files.readAllBytes(decoded.getOutputPath());
                        corrupted[0] ^= (byte) 0xFF;
                        Files.write(decoded.getOutputPath(), corrupted);
                        return decoded;
                    }
                }
        );
        assertNotEquals(0, roundtripExit);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("[VERIFY] Files.mismatch(source, decoded)=0"));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Xac minh that bai"));

        // 2. binary command with a service whose reconstructed output has a corrupted byte
        outBuf.reset();
        errBuf.reset();
        int binaryExit = VideoCipherService.runCli(
                new String[] { "binary", clip.toString(), "--data-dir", dataDir.toString() },
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                dir -> new VideoCipherService(dir) {
                    @Override
                    public TransferResult splitAndMergeFile(Path sourceFile, Path outputFile, boolean keepTempParts)
                            throws IOException {
                        TransferResult merged = super.splitAndMergeFile(sourceFile, outputFile, keepTempParts);
                        byte[] corrupted = Files.readAllBytes(merged.getOutputPath());
                        corrupted[10] ^= (byte) 0xFF;
                        Files.write(merged.getOutputPath(), corrupted);
                        return merged;
                    }
                }
        );
        assertNotEquals(0, binaryExit);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("[VERIFY] Files.mismatch(source, output)=10"));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Xac minh that bai"));
    }

    @Test
    @DisplayName("A-06: Separates merge publication from temp cleanup failure (read-only .part1) and allows retrying cleanup")
    void a06_cleanupFailureAfterPublishReportsMergeSuccessAndAllowsRetryCleanup(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        Path source = tempDir.resolve("payload_201.bin");
        Files.write(source, createDeterministicPayload(201));

        Path output = dataDir.resolve("target_201.bin");
        Files.createDirectories(dataDir);
        Files.write(output, new byte[] { 1, 2, 3, 4 });

        SplitResult split = service.splitFile(source);
        Path part1 = split.getPartDirectory().resolve("payload_201.bin.part1");
        boolean markedReadOnly = setReadOnlyForTest(part1, true);
        try {
            MergeResult mergeResult = service.mergeParts(split, output, true);
            assertEquals(201L, mergeResult.getTotalBytes());
            assertEquals(3, mergeResult.getTotalParts());
            assertEquals(201L, Files.size(output));
            assertEquals(-1L, Files.mismatch(source, output));

            if (markedReadOnly && isWindowsOs()) {
                assertFalse(mergeResult.isTempPartsCleaned(),
                        "Temp cleanup must be reported as incomplete when .part1 is read-only on Windows");
                assertTrue(mergeResult.hasCleanupWarning());
                assertNotNull(mergeResult.getCleanupError());
                assertTrue(Files.exists(split.getPartDirectory()),
                        "Run directory remains until caller retries cleanup");

                // Clear read-only and verify retry cleanup succeeds cleanly and idempotently
                setReadOnlyForTest(part1, false);
                service.cleanupPartDirectory(split.getPartDirectory());
                assertFalse(Files.exists(split.getPartDirectory()));
                service.cleanupPartDirectory(split.getPartDirectory());
            } else {
                assertFalse(Files.exists(split.getPartDirectory()));
            }
        } finally {
            if (Files.exists(part1)) {
                setReadOnlyForTest(part1, false);
            }
            if (Files.exists(split.getPartDirectory())) {
                service.cleanupPartDirectory(split.getPartDirectory());
            }
        }
    }

    @Test
    @DisplayName("SEC-01: cleanupPartDirectory refuses to delete victim data when temp directory is replaced by another dir, foreign files, or Windows NTFS junction")
    void sec01_cleanupRefusesReplacedTempDirectorySwappedDirForeignFilesAndJunction(@TempDir Path tempDir)
            throws Exception {
        Path dataDir = tempDir.resolve("data");
        VideoCipherService service = new VideoCipherService(dataDir);

        Path source = tempDir.resolve("payload_201.bin");
        Files.write(source, createDeterministicPayload(201));

        // Case 1: Replace managed runDir with a pre-existing victim directory containing valuable files (and even a .part1 name)
        Path victimDir1 = tempDir.resolve("victim_dir_1");
        Files.createDirectories(victimDir1);
        Path victimSecret1 = victimDir1.resolve("important_user_data.txt");
        Path victimSamePartName = victimDir1.resolve("payload_201.bin.part1");
        Files.writeString(victimSecret1, "DO-NOT-DELETE-VICTIM-1", StandardCharsets.UTF_8);
        Files.writeString(victimSamePartName, "NOT-A-SPLIT-PART", StandardCharsets.UTF_8);

        SplitResult split1 = service.splitFile(source);
        Path movedOriginal1 = tempDir.resolve("moved_original_1");
        Files.move(split1.getPartDirectory(), movedOriginal1);
        Files.move(victimDir1, split1.getPartDirectory());

        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(split1.getPartDirectory()));
        assertTrue(Files.isRegularFile(split1.getPartDirectory().resolve("important_user_data.txt")));
        assertEquals("DO-NOT-DELETE-VICTIM-1",
                Files.readString(split1.getPartDirectory().resolve("important_user_data.txt"), StandardCharsets.UTF_8));
        assertEquals("NOT-A-SPLIT-PART",
                Files.readString(split1.getPartDirectory().resolve("payload_201.bin.part1"), StandardCharsets.UTF_8));

        // mergeParts(..., cleanupAfterMerge=true) must also reject the swapped temp directory before modifying destination
        Path existingOut = dataDir.resolve("existing_out.bin");
        Files.writeString(existingOut, "KEEP-EXISTING-OUT", StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split1, existingOut, true));
        assertEquals("KEEP-EXISTING-OUT", Files.readString(existingOut, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(split1.getPartDirectory().resolve("important_user_data.txt")));

        // Case 2: Delete managed runDir and immediately recreate a fresh directory at the exact same path with foreign file + subdir
        // (tests protection even under Windows 15-second NTFS creationTime tunneling)
        SplitResult split2 = service.splitFile(source);
        Path runDir2 = split2.getPartDirectory();
        deleteRecursivelyForTest(runDir2);
        Files.createDirectories(runDir2);
        Path recreatedForeignFile = runDir2.resolve("user_report.txt");
        Path recreatedNestedFile = runDir2.resolve("nested").resolve("keep.txt");
        Files.createDirectories(recreatedNestedFile.getParent());
        Files.writeString(recreatedForeignFile, "FOREIGN-FILE-KEEP", StandardCharsets.UTF_8);
        Files.writeString(recreatedNestedFile, "NESTED-FILE-KEEP", StandardCharsets.UTF_8);

        assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(runDir2));
        assertEquals("FOREIGN-FILE-KEEP", Files.readString(recreatedForeignFile, StandardCharsets.UTF_8));
        assertEquals("NESTED-FILE-KEEP", Files.readString(recreatedNestedFile, StandardCharsets.UTF_8));

        // Case 3: Windows NTFS directory junction (mklink /J) replacing managed runDir OR nested inside runDir
        // (Files.isSymbolicLink returns false for Windows junctions, so BasicFileAttributes.isOther / toRealPath must block it)
        if (isWindowsOs()) {
            Path junctionTarget = tempDir.resolve("junction_victim");
            Files.createDirectories(junctionTarget);
            Path junctionSecret = junctionTarget.resolve("secret.txt");
            Path junctionPartName = junctionTarget.resolve("payload_201.bin.part1");
            Files.writeString(junctionSecret, "JUNCTION-VICTIM-KEEP", StandardCharsets.UTF_8);
            Files.writeString(junctionPartName, "JUNCTION-PART-KEEP", StandardCharsets.UTF_8);

            // 3a: Replace runDir itself with NTFS junction -> victim directory
            SplitResult split3 = service.splitFile(source);
            Path runDir3 = split3.getPartDirectory();
            deleteRecursivelyForTest(runDir3);
            createWindowsJunctionForTest(runDir3, junctionTarget);
            try {
                assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(runDir3));
                assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split3, existingOut, true));
                assertEquals("JUNCTION-VICTIM-KEEP", Files.readString(junctionSecret, StandardCharsets.UTF_8));
                assertEquals("JUNCTION-PART-KEEP", Files.readString(junctionPartName, StandardCharsets.UTF_8));
            } finally {
                Files.deleteIfExists(runDir3);
            }

            // 3b: Place NTFS junction INSIDE legitimate managed runDir -> victim directory
            SplitResult split4 = service.splitFile(source);
            Path innerJunction = split4.getPartDirectory().resolve("escape_junction");
            createWindowsJunctionForTest(innerJunction, junctionTarget);
            try {
                assertThrows(IllegalArgumentException.class, () -> service.cleanupPartDirectory(split4.getPartDirectory()));
                assertEquals("JUNCTION-VICTIM-KEEP", Files.readString(junctionSecret, StandardCharsets.UTF_8));
                assertEquals("JUNCTION-PART-KEEP", Files.readString(junctionPartName, StandardCharsets.UTF_8));
            } finally {
                Files.deleteIfExists(innerJunction);
                service.cleanupPartDirectory(split4.getPartDirectory());
            }

            // 3c: Replace tempRootDir (tmp/) itself with NTFS junction -> victimParent containing same runDir name
            Path dataDir5 = tempDir.resolve("data_root_swap");
            VideoCipherService service5 = new VideoCipherService(dataDir5);
            SplitResult split5 = service5.splitFile(source);
            String runFolderName = split5.getPartDirectory().getFileName().toString();
            Path victimParent = tempDir.resolve("victim_tmp_parent");
            Path victimMatchingChild = victimParent.resolve(runFolderName);
            Files.createDirectories(victimMatchingChild);
            Path victimChildSecret = victimMatchingChild.resolve("payload_201.bin.part1");
            Files.writeString(victimChildSecret, "TMP-ROOT-SWAP-VICTIM-KEEP", StandardCharsets.UTF_8);

            Path movedTmpRoot = tempDir.resolve("moved_tmp_root");
            Files.move(service5.getTempRootDir(), movedTmpRoot);
            createWindowsJunctionForTest(service5.getTempRootDir(), victimParent);
            try {
                assertThrows(IllegalArgumentException.class, () -> service5.cleanupPartDirectory(split5.getPartDirectory()));
                assertEquals("TMP-ROOT-SWAP-VICTIM-KEEP", Files.readString(victimChildSecret, StandardCharsets.UTF_8));
            } finally {
                Files.deleteIfExists(service5.getTempRootDir());
            }
        }
    }

    @Test
    @DisplayName("SEC-02: mergeParts (all overloads) refuses to overwrite source or .partN files and rejects wrong-sized or extra parts")
    void sec02_mergePartsProtectsSourceAndPartFilesAndRejectsWrongSizedParts(@TempDir Path tempDir)
            throws IOException {
        Path dataDir = tempDir.resolve("data");
        Files.createDirectories(dataDir);
        VideoCipherService service = new VideoCipherService(dataDir);
        VideoCipherService otherServiceInstance = new VideoCipherService(dataDir);

        Path source250 = tempDir.resolve("movie_250.bin");
        byte[] sourceBytes = createDeterministicPayload(250);
        Files.write(source250, sourceBytes);
        Path sourceHardLink = tempDir.resolve("movie_250_hardlink.bin");
        Files.createLink(sourceHardLink, source250);

        SplitResult split = service.splitFile(source250);
        try {
            Path part1 = split.getPartDirectory().resolve("movie_250.bin.part1");
            byte[] part1Original = Files.readAllBytes(part1);
            Path part1HardLink = tempDir.resolve("part1_hardlink.bin");
            Files.createLink(part1HardLink, part1);

            // 1. 4-arg mergeParts must NOT overwrite original source file (same instance, other instance, or via hardlink)
            assertThrows(IllegalArgumentException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), split.getTotalParts(), source250));
            assertThrows(IllegalArgumentException.class, () -> otherServiceInstance.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), split.getTotalParts(), sourceHardLink));
            assertTrue(Files.isSameFile(source250, sourceHardLink), "Source inode must stay untouched");
            assertEquals(-1L, Files.mismatch(source250, sourceHardLink));

            // 2. Both mergeParts overloads must NOT overwrite any input .partN file (including cleanupAfterMerge=false and hardlink)
            assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split, part1, false));
            assertThrows(IllegalArgumentException.class, () -> service.mergeParts(split, part1HardLink, false));
            assertThrows(IllegalArgumentException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), split.getTotalParts(), part1));
            assertThrows(IllegalArgumentException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), split.getTotalParts(), part1HardLink));
            assertEquals(100L, Files.size(part1));
            org.junit.jupiter.api.Assertions.assertArrayEquals(part1Original, Files.readAllBytes(part1));

            // 3. Forged SplitResult with null sourceFile or tampered totalBytes must be rejected
            SplitResult nullSourceSplit = new SplitResult(
                    null, split.getPartDirectory(), split.getPartPrefix(), split.getPartFiles(),
                    split.getTotalParts(), split.getTotalBytes(), false, "");
            Path out = dataDir.resolve("safe_out.bin");
            Files.writeString(out, "EXISTING-SAFE-OUT", StandardCharsets.UTF_8);
            assertThrows(NullPointerException.class, () -> service.mergeParts(nullSourceSplit, out, false));

            SplitResult forgedBytesSplit = new SplitResult(
                    source250, split.getPartDirectory(), split.getPartPrefix(), split.getPartFiles(),
                    split.getTotalParts(), 220L, false, "");
            assertThrows(IOException.class, () -> service.mergeParts(forgedBytesSplit, out, false));
            assertEquals("EXISTING-SAFE-OUT", Files.readString(out, StandardCharsets.UTF_8));

            // 4. 4-arg mergeParts must reject wrong expectedPartCount (e.g., 2 instead of 3)
            assertThrows(IOException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), 2, out));
            assertEquals("EXISTING-SAFE-OUT", Files.readString(out, StandardCharsets.UTF_8));

            // 5. 4-arg mergeParts must reject truncated OR inflated final part (20 bytes or 90 bytes instead of 50)
            Path part3 = split.getPartDirectory().resolve("movie_250.bin.part3");
            byte[] part3Original = Files.readAllBytes(part3);
            Files.write(part3, createDeterministicPayload(20));
            assertThrows(IOException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), 3, out));
            assertThrows(IOException.class, () -> otherServiceInstance.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), 3, out));
            assertEquals("EXISTING-SAFE-OUT", Files.readString(out, StandardCharsets.UTF_8));
            assertNoStagingTmpFiles(dataDir);

            Files.write(part3, createDeterministicPayload(90));
            assertThrows(IOException.class, () -> service.mergeParts(
                    split.getPartDirectory(), split.getPartPrefix(), 3, out));
            assertEquals("EXISTING-SAFE-OUT", Files.readString(out, StandardCharsets.UTF_8));
            assertNoStagingTmpFiles(dataDir);

            // Restore exact part3 -> 4-arg mergeParts succeeds and matches source byte-for-byte
            Files.write(part3, part3Original);
            MergeResult ok = service.mergeParts(split.getPartDirectory(), split.getPartPrefix(), 3, out);
            assertEquals(250L, ok.getTotalBytes());
            assertEquals(-1L, Files.mismatch(source250, out));
        } finally {
            service.cleanupPartDirectory(split.getPartDirectory());
        }

        // 6. External (unmanaged) part directory: protects .part files, rejects extra parts, validates explicit expectedTotalBytes & non-final/final sizes
        Path extDir = tempDir.resolve("external_parts");
        Files.createDirectories(extDir);
        Path extPart1 = extDir.resolve("ext.bin.part1");
        Path extPart2 = extDir.resolve("ext.bin.part2");
        Path extPart3 = extDir.resolve("ext.bin.part3");
        Files.write(extPart1, createDeterministicPayload(100));
        Files.write(extPart2, createDeterministicPayload(50));
        Path extOut = dataDir.resolve("ext_out.bin");
        Files.writeString(extOut, "KEEP-EXT-OUT", StandardCharsets.UTF_8);

        // Refuses overwriting .part1
        assertThrows(IllegalArgumentException.class, () -> service.mergeParts(extDir, "ext.bin", 2, extPart1));
        assertEquals(100L, Files.size(extPart1));

        // 5-arg overload enforces exact final part size even on external directories
        assertThrows(IOException.class, () -> service.mergeParts(extDir, "ext.bin", 2, 160L, extOut));
        assertEquals("KEEP-EXT-OUT", Files.readString(extOut, StandardCharsets.UTF_8));
        MergeResult extExact = service.mergeParts(extDir, "ext.bin", 2, 150L, extOut);
        assertEquals(150L, extExact.getTotalBytes());

        // Rejects extra .part3 when expectedPartCount=2
        Files.write(extPart3, createDeterministicPayload(10));
        assertThrows(IOException.class, () -> service.mergeParts(extDir, "ext.bin", 2, extOut));
        Files.delete(extPart3);

        // Rejects oversized/undersized parts and path-traversal prefix
        Files.write(extPart2, createDeterministicPayload(101));
        assertThrows(IOException.class, () -> service.mergeParts(extDir, "ext.bin", 2, extOut));
        Files.write(extPart2, new byte[0]);
        assertThrows(IOException.class, () -> service.mergeParts(extDir, "ext.bin", 2, extOut));
        assertThrows(IllegalArgumentException.class, () -> service.mergeParts(extDir, "../evil", 1, extOut));
    }

    private static void createWindowsJunctionForTest(Path link, Path target) throws Exception {
        Process p = new ProcessBuilder(
                "cmd", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        assertEquals(0, rc, "mklink /J failed: " + output);
    }

    private static void deleteRecursivelyForTest(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static boolean isWindowsOs() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private static boolean setReadOnlyForTest(Path file, boolean readOnly) {
        try {
            if (isWindowsOs()) {
                Files.setAttribute(file, "dos:readonly", readOnly);
                return true;
            }
            return readOnly ? file.toFile().setReadOnly() : file.toFile().setWritable(true);
        } catch (IOException | UnsupportedOperationException ex) {
            return false;
        }
    }

    private static void assertDistinct1001LogByteFields(TransferResult result) {
        List<String> logs = result.getLogs();
        assertEquals(3, logs.size(), "Expected separate SPLIT, MERGE, and SUMMARY log entries");

        String splitLog = logs.get(0);
        String mergeLog = logs.get(1);
        String summaryLog = logs.get(2);

        assertTrue(splitLog.startsWith("[SPLIT] "));
        assertTrue(mergeLog.startsWith("[MERGE] "));
        assertTrue(summaryLog.startsWith("[SUMMARY:BINARY] "));

        Map<String, String> splitFields = parseLogFields(splitLog);
        Map<String, String> mergeFields = parseLogFields(mergeLog);
        Map<String, String> summaryFields = parseLogFields(summaryLog);

        assertEquals("11", splitFields.get("parts"));
        assertEquals("1001", splitFields.get("bytes"));
        assertEquals("11", mergeFields.get("parts"));
        assertEquals("1001", mergeFields.get("bytes"));
        assertEquals("11", summaryFields.get("totalParts"));
        assertEquals("1001", summaryFields.get("totalBytes"));

        for (String line : logs) {
            Map<String, String> fields = parseLogFields(line);
            if (fields.containsKey("bytes")) {
                assertEquals("1001", fields.get("bytes"), "Stage bytes field must not double byte count");
                assertNotEquals("2002", fields.get("bytes"));
            }
            if (fields.containsKey("totalBytes")) {
                assertEquals("1001", fields.get("totalBytes"), "Summary totalBytes field must not double byte count");
                assertNotEquals("2002", fields.get("totalBytes"));
            }
        }
    }

    private static Map<String, String> parseLogFields(String logLine) {
        int tagEnd = logLine.indexOf("] ");
        String body = tagEnd >= 0 ? logLine.substring(tagEnd + 2) : logLine;
        Map<String, String> fields = new LinkedHashMap<>();
        for (String segment : body.split("\\s*\\|\\s*")) {
            int eq = segment.indexOf('=');
            if (eq > 0) {
                String key = segment.substring(0, eq).trim();
                String value = segment.substring(eq + 1).trim();
                fields.put(key, value);
            }
        }
        return fields;
    }

    private static void assertNoStagingTmpFiles(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "No staging .tmp files may remain in " + directory);
        }
    }

    private static byte[] createDeterministicPayload(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 37 + 13) & 0xFF);
        }
        return data;
    }

    private static byte[] createMinimalValidPdfBytes() {
        String pdf = "%PDF-1.4\n"
                + "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n"
                + "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n"
                + "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 144] /Contents 4 0 R >>\nendobj\n"
                + "4 0 obj\n<< /Length 44 >>\nstream\nBT /F1 12 Tf 40 80 Td (CineVault Test) Tj ET\nendstream\nendobj\n"
                + "xref\n0 5\n0000000000 65535 f \n0000000009 00000 n \n0000000058 00000 n \n"
                + "0000000115 00000 n \n0000000202 00000 n \n"
                + "trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n296\n%%EOF\n";
        return pdf.getBytes(StandardCharsets.ISO_8859_1);
    }
}
