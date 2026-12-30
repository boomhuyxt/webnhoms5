package com.cinevault.cau1;

import com.cinevault.cau4.TcpKeyLogClient;
import com.cinevault.cau4.VaultProtocol;
import com.cinevault.cau5.MulticastAlertService;
import com.cinevault.cau6.RmiCopyrightClient;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import static com.cinevault.web.HttpIO.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Câu 1. Chỉ công bố tệp trong kho; không dùng thư mục này làm thư mục web tĩnh. */
public final class MovieFiles {
    private static final List<String> EXTENSIONS = List.of("mp4", "mkv", "vault", "png", "jpg", "jpeg", "pdf", "txt");
    private static final long PHYSICAL_LIMIT = 5L * 1024 * 1024;
    private final Path directory;
    private final VideoEncryptService encoder;
    private final VideoDecryptService decoder;

    public MovieFiles(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
        this.encoder = new VideoEncryptService(this.directory);
        this.decoder = new VideoDecryptService(this.directory);
    }

    public record Entry(String fileName, String extension, long sizeBytes) {}

    public List<Entry> list() throws IOException {
        var entries = new ArrayList<Entry>();
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String name = file.getFileName().toString();
                if (allowed(name)) entries.add(new Entry(name, ext(name), Files.size(file)));
            }
        }
        entries.sort(Comparator.comparing(Entry::fileName, String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    private static String ext(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean allowed(String name) {
        return name.lastIndexOf('.') > 0 && name.equals(name.strip()) && !name.startsWith(".")
                && !name.contains("..") && !name.matches("(?s).*[\\\\/:*?\"<>|\\p{Cntrl}].*")
                && !name.equalsIgnoreCase("server_log.txt") && name.getBytes(UTF_8).length <= 236
                && EXTENSIONS.contains(ext(name));
    }

    public Path source(String name) {
        if (!allowed(name)) throw new IllegalArgumentException("Tên hoặc định dạng tệp không hợp lệ.");
        Path file = directory.resolve(name).normalize();
        if (!directory.equals(file.getParent()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Không tìm thấy tệp đã chọn trong kho.");
        }
        return file;
    }

    public Path vault(String name) {
        VaultProtocol.validateSafeVaultFileName(name);
        return source(name);
    }

    public synchronized Entry upload(String name, InputStream in) throws IOException {
        if (!allowed(name) || name.getBytes(UTF_8).length > 200) {
            throw new IllegalArgumentException("Chọn MP4, MKV, VAULT, PDF, PNG, JPG hoặc TXT với tên tối đa 200 byte.");
        }
        String extension = ext(name);
        name = name.substring(0, name.lastIndexOf('.') + 1) + extension;
        if ("vault".equals(extension)) VaultProtocol.validateSafeVaultFileName(name);
        Path file = directory.resolve(name);
        Path stage = Files.createTempFile(directory, ".upload-", ".tmp");
        try {
            long bytes = 0;
            try (var out = Files.newOutputStream(stage)) {
                byte[] block = new byte[65536];
                int n;
                while ((n = in.read(block)) != -1) {
                    bytes += n;
                    if (bytes > VaultProtocol.DEFAULT_MAX_FILE_SIZE) {
                        throw new IllegalArgumentException("Dung lượng tối đa 512 MiB.");
                    }
                    out.write(block, 0, n);
                }
            }
            if (bytes == 0) throw new IllegalArgumentException("Tệp đã chọn đang trống.");
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.mismatch(file, stage) != -1) {
                    throw new IllegalArgumentException("Đã có tệp khác cùng tên. Hãy đổi tên trước khi tải lên.");
                }
            } else {
                Files.move(stage, file);
            }
            return new Entry(name, extension, bytes);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    public static String key(JsonObject body) {
        String key = body.has("secretKey") ? text(body, "secretKey") : VideoCipherService.DEFAULT_SECRET_KEY;
        if (key.isEmpty() || key.length() > 128 || key.indexOf('|') >= 0 || key.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Khóa đóng gói cần 1–128 ký tự, không chứa dấu | hoặc ký tự điều khiển.");
        }
        return key;
    }

    public synchronized Object pack(JsonObject body) throws IOException {
        String name = text(body, "fileName");
        Path input = source(name);
        boolean binary = "binary".equals(text(body, "mode"));
        boolean video = List.of("mp4", "mkv").contains(ext(name));
        if (!binary && !video) throw new IllegalArgumentException("Chọn MP4 hoặc MKV để đóng gói phim.");
        if ("vault".equals(ext(name))) throw new IllegalArgumentException("Chọn tệp nguồn thay cho gói .vault.");
        String key = key(body);
        long size = Files.size(input);
        boolean streaming = size > PHYSICAL_LIMIT;
        Path output = binary ? encoder.resolveDefaultReconstructedPath(input) : encoder.resolveDefaultVaultPath(input);
        String outputName = output.getFileName().toString();
        if (!allowed(outputName)) throw new IllegalArgumentException("Tên tệp kết quả quá dài.");
        if (!binary) VaultProtocol.validateSafeVaultFileName(outputName);
        if (Files.isSymbolicLink(output)) throw new IllegalArgumentException("Không ghi vào đường dẫn liên kết.");
        long start = System.nanoTime();
        var result = binary ? encoder.splitAndMergeFile(input, output, false, streaming)
                : encoder.packVideoToVault(input, output, key, false, streaming);
        var hashes = TcpKeyLogClient.computeFileChecksums(output);
        var info = new LinkedHashMap<String, Object>();
        info.put("outputFileName", outputName);
        info.put("totalParts", result.getTotalParts());
        info.put("totalBytes", result.getTotalBytes());
        info.put("sizeMatchesSource", size == result.getTotalBytes());
        info.put("xorApplied", !binary);
        info.put("chunkSizeBytes", VideoCipherService.CHUNK_SIZE);
        info.put("chunkStrategy", streaming ? "STREAMING_100B" : "PHYSICAL_PARTS");
        info.put("elapsedMs", (System.nanoTime() - start) / 1e6);
        info.put("vaultMd5", hashes.md5());
        info.put("vaultCrc32", hashes.crc32());
        if (binary) {
            info.put("matched", Files.mismatch(input, output) == -1);
        } else {
            var tcp = new TcpKeyLogClient().sendKeyLog(outputName, key, size, "PACKED_OK", hashes.md5(), hashes.crc32(), false);
            info.put("ack", tcp.acknowledged() && tcp.checksumValid());
            info.put("tcpResponse", tcp.serverResponse());
            if (tcp.acknowledged() && tcp.checksumValid()) {
                try {
                    info.put("multicast", MulticastAlertService.getInstance()
                            .broadcastAlert("PHIM MỚI · " + outputName + " đã sẵn sàng giải mã!"));
                } catch (IOException | IllegalStateException ex) {
                    info.put("warning", "Đã ghi TCP, chưa phát được Multicast. Hãy thử lại ở câu 5.");
                }
            } else {
                info.put("warning", "Đã tạo gói nhưng chưa nhận ACK. Kiểm tra TCP ở câu 4 trước khi phát tin.");
            }
        }
        return info;
    }

    public synchronized Object decode(JsonObject body) throws Exception {
        Path input = vault(text(body, "fileName"));
        String secret = key(body);
        long start = System.nanoTime();
        String reply = RmiCopyrightClient.sayHello();
        Path temp = Files.createTempFile(directory, ".decoded-", ".tmp");
        try {
            var decoded = decoder.decodeVaultToVideo(input, temp, secret);
            String type = detectVideo(temp);
            String name = input.getFileName().toString();
            String output = "decoded_" + name.substring(0, name.length() - 6) + "." + type;
            if (!allowed(output)) throw new IllegalArgumentException("Tên tệp kết quả quá dài.");
            Files.move(temp, directory.resolve(output), StandardCopyOption.REPLACE_EXISTING);
            return Map.of("outputFileName", output, "rmiResponse", reply, "rmiAuthorized", true,
                    "totalParts", decoded.getTotalParts(), "totalBytes", decoded.getTotalBytes(),
                    "sizeMatchesInput", decoded.getTotalBytes() == Files.size(input),
                    "elapsedMs", (System.nanoTime() - start) / 1e6);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String detectVideo(Path decoded) throws IOException {
        byte[] head;
        try (var in = Files.newInputStream(decoded)) { head = in.readNBytes(12); }
        if (head.length == 12) {
            if (head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p') return "mp4";
            if (head[0] == 0x1A && head[1] == 0x45 && head[2] == (byte) 0xDF && head[3] == (byte) 0xA3) return "mkv";
        }
        throw new IllegalArgumentException("Khóa không đúng hoặc gói không chứa video MP4/MKV hợp lệ.");
    }

    public void stream(HttpExchange e, String name) throws IOException {
        Path path = source(name);
        String mime = switch (ext(name)) {
            case "mp4" -> "video/mp4";
            case "mkv" -> "video/x-matroska";
            default -> throw new IllegalArgumentException("Chỉ phát trực tiếp video MP4 hoặc MKV.");
        };
        download(e, path, null, mime);
    }
}
