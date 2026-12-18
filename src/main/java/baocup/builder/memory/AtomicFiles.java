package baocup.builder.memory;

import baocup.builder.util.Json;

import java.io.*;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** 事务文件统一通过同目录临时文件发布。不能原子替换时向调用方报告失败，保留原文件。 */
public final class AtomicFiles {
    private AtomicFiles() {}

    public static String id(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("无效文件标识");
        }
        return value;
    }

    public static void text(Path target, String text) {
        replace(target, output -> output.write(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    public static String gzip(Path target, Object value) {
        MessageDigest digest = sha256();
        replace(target, output -> {
            // 关闭 Writer 才能冲刷编码器、压缩数据和 GZIP 尾部，外层文件在此后才能同步。
            try (Writer writer = new BufferedWriter(new OutputStreamWriter(
                    new GZIPOutputStream(new DigestOutputStream(output, digest) {
                        @Override public void close() throws IOException { flush(); }
                    }), StandardCharsets.UTF_8))) {
                Json.GSON.toJson(value, writer);
            }
        });
        return HexFormat.of().formatHex(digest.digest());
    }

    public static <T> T read(Path file, Type type) {
        return read(file,type,"");
    }

    public static <T> T read(Path file, Type type, String expected) {
        MessageDigest digest = sha256();
        try (var stream = new DigestInputStream(Files.newInputStream(file),digest);
             Reader reader = new BufferedReader(new InputStreamReader(
                    file.toString().endsWith(".gz") ? new GZIPInputStream(stream) : stream, StandardCharsets.UTF_8))) {
            T value = Json.GSON.fromJson(reader, type);
            if (value == null) throw new IOException("空文件");
            if (!expected.isEmpty()) {
                stream.transferTo(OutputStream.nullOutputStream());
                if (!expected.equals(HexFormat.of().formatHex(digest.digest()))) {
                    throw new IOException("归档内容与版本指纹不符");
                }
            }
            return value;
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("读取失败 " + file.getFileName(), ex);
        }
    }

    @FunctionalInterface
    interface Content { void write(OutputStream out) throws IOException; }

    static void replace(Path target, Content content) {
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            try {
                try (FileOutputStream output = new FileOutputStream(tmp.toFile())) {
                    content.write(output);
                    output.getFD().sync();
                }
                if (target.toString().endsWith(".gz")) {
                    // 读到 EOF，验证 CRC 与长度，损坏的压缩包不能成为新版本。
                    try (var input = new GZIPInputStream(Files.newInputStream(tmp))) {
                        input.transferTo(OutputStream.nullOutputStream());
                    }
                }
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("持久化失败 " + target.getFileName(), e);
        }
    }
}
