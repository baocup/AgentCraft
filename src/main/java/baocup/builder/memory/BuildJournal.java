package baocup.builder.memory;

import baocup.builder.agent.CommitProtocol;
import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.util.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;

/**
 * 一笔事务一个目录。每个文件单独原子发布，崩溃后不需要猜测 JSONL 尾行是否完整。
 * 完整清单及全部前镜像落盘后才可改世界。检查点不参与正确性判断。
 */
public final class BuildJournal {
    public record Open(Header header, int[] bounds, String player, boolean archive, String beforeHash,
                       String preparedHash) {
        public Open(Header header, int[] bounds, String player, boolean archive, String beforeHash) {
            this(header, bounds, player, archive, beforeHash, "");
        }
        public Open {
            Objects.requireNonNull(header);
            if (bounds == null || bounds.length != 6 || bounds[0] > bounds[3] || bounds[1] > bounds[4]
                    || bounds[2] > bounds[5] || player == null || player.isBlank()
                    || beforeHash == null || !beforeHash.matches("(?:[a-f0-9]{64})?")
                    || preparedHash == null || !preparedHash.matches("(?:[a-f0-9]{64})?")
                    || !header.expectedWorldHash().isBlank() && !header.expectedWorldHash().equals(beforeHash)) {
                throw new IllegalArgumentException("事务日志头无效");
            }
            bounds = bounds.clone();
        }
        @Override public int[] bounds() { return bounds.clone(); }
        Open prepared(String hash) {
            if (!preparedHash.isEmpty() && !preparedHash.equals(hash)
                    || !beforeHash.isEmpty() && !beforeHash.equals(hash)) {
                throw new IllegalStateException("前镜像指纹与事务不一致");
            }
            return new Open(header, bounds, player, archive, beforeHash, hash);
        }
    }
    public record Before(List<Entry> entries, String hash) {
        public Before {
            entries = List.copyOf(entries);
            if (!CommitProtocol.hash(entries).equals(hash)) throw new IllegalArgumentException("前镜像校验失败");
        }
        public void check(List<Entry> after) {
            if (entries.size() != after.size()) throw new IllegalArgumentException("前镜像不完整");
            for (int i = 0; i < after.size(); i++) {
                if (entries.get(i).key() != after.get(i).key()) throw new IllegalArgumentException("前镜像坐标错位");
            }
        }
    }
    public record Recovered(Open open, Manifest manifest, Before before) {}

    private final Path dir;

    public BuildJournal(Path root, String taskId, String commitId) {
        dir = root.resolve(AtomicFiles.id(taskId)).resolve(AtomicFiles.id(commitId));
    }

    public void open(Open open) {
        if (Files.exists(dir.resolve("open.json"))) throw new IllegalStateException("事务日志已存在");
        AtomicFiles.text(dir.resolve("open.json"), Json.GSON.toJson(open));
    }

    public void batch(Batch batch) { AtomicFiles.gzip(part(batch.batchIndex()), batch); }
    public void before(List<Entry> entries) {
        Path file = dir.resolve("open.json");
        Open open = AtomicFiles.read(file, Open.class);
        if (open.header().total() != entries.size()) throw new IllegalArgumentException("前镜像数量不符");
        Before before = new Before(entries, CommitProtocol.hash(entries));
        Open sealed = open.prepared(before.hash());
        AtomicFiles.gzip(dir.resolve("before.json.gz"), before);
        // 标记与事务头同文件原子发布。此后即使前镜像或分片丢失也绝不重新采样世界。
        AtomicFiles.text(file, Json.GSON.toJson(sealed));
    }
    public void checkpoint(long consumed) { AtomicFiles.text(dir.resolve("progress"), Long.toString(consumed)); }

    private Path part(int index) { return dir.resolve("part-" + index + ".json.gz"); }

    public Recovered read() {
        Open open = AtomicFiles.read(dir.resolve("open.json"), Open.class);
        Header header = open.header();
        if (!dir.getFileName().toString().equals(header.commitId())
                || !dir.getParent().getFileName().toString().equals(header.taskId())) {
            throw new IllegalStateException("日志与任务标识不符");
        }
        Manifest manifest = new Manifest(header);
        for (int i = 0; i < header.batchCount(); i++) {
            if (Files.notExists(part(i))) continue;
            Batch batch = AtomicFiles.read(part(i), Batch.class);
            if (batch.batchIndex() != i) throw new IllegalStateException("日志分片错位");
            manifest.add(batch);
        }
        Before before = Files.notExists(dir.resolve("before.json.gz")) ? null
                : AtomicFiles.read(dir.resolve("before.json.gz"), Before.class);
        if ((!open.preparedHash().isEmpty() || !Files.notExists(dir.resolve("progress"))) && before == null) {
            throw new IllegalStateException("已准备的事务缺少前镜像");
        }
        if (before != null) {
            before.check(manifest.verify());
            Open sealed = open.prepared(before.hash());
            // 若在写完前镜像、替换事务头之前崩溃，先补齐标记再允许任何落块。
            if (open.preparedHash().isEmpty()) {
                AtomicFiles.text(dir.resolve("open.json"), Json.GSON.toJson(sealed));
                open = sealed;
            }
        } else if (manifest.complete()) manifest.verify();
        return new Recovered(open, manifest, before);
    }

    public static List<String> pending(Path root, String taskId) {
        Path task = root.resolve(AtomicFiles.id(taskId));
        if (Files.notExists(task)) return List.of();
        try (var stream = Files.list(task)) {
            return stream.filter(p -> Files.isDirectory(p) && containsRecord(p))
                    .map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean containsRecord(Path directory) {
        try (var files = Files.list(directory)) {
            return files.anyMatch(p -> !p.getFileName().toString().endsWith(".tmp"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 仅在版本指针和关联终态回执均已成功发布后调用。清理失败可在下一次启动重试。 */
    public void done() {
        if (Files.notExists(dir)) return;
        try (var stream = Files.list(dir)) {
            for (Path file : stream.toList()) {
                if (!file.getFileName().toString().equals("open.json")) Files.delete(file);
            }
            Files.deleteIfExists(dir.resolve("open.json"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try { Files.deleteIfExists(dir); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
