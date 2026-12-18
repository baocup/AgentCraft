package baocup.builder.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;

import static baocup.builder.client.BuilderRegression.check;

public final class AtomicFilesRegression {
    public static void run() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("."), "full-");
        Path file = directory.resolve("pointer");
        AtomicFiles.text(file, "confirmed");
        try {
            AtomicFiles.replace(file, output -> {
                output.write(42);
                throw new IOException("No space left on device");
            });
            throw new AssertionError("未传播部分写入后的磁盘满错误");
        } catch (UncheckedIOException expected) {
            check(Files.readString(file).equals("confirmed"), "磁盘满保留原指针");
        }
        try (var files = Files.list(directory)) {
            check(files.count() == 1, "写入中断清理临时文件");
        }
        MemoryStore store = new MemoryStore(directory);
        store.init();
        Path legacy = store.root().resolve("tasks/pilot.json");
        String record = "{\"taskId\":\"pilot\",\"version\":7}";
        Files.writeString(legacy, record);
        check(store.loadAll().isEmpty() && store.damaged("pilot"), "未知来源的旧档只读隔离");
        BuildMemory m = new BuildMemory();
        m.worldId = store.worldId();
        m.taskId = "pilot";
        try {
            store.save(m);
            throw new AssertionError("覆盖了旧任务");
        } catch (IllegalStateException expected) {
            check(Files.readString(legacy).equals(record), "旧任务原件不变");
        }
        try {
            store.savePlacements("pilot", 7, java.util.List.of());
            throw new AssertionError("覆盖了旧归档");
        } catch (IllegalStateException expected) {
            check(!store.hasArchive("pilot", 7), "隔离的归档禁止覆盖");
        }
    }
}
