package baocup.builder.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import baocup.builder.BuilderMod;
import baocup.builder.agent.Placement;
import baocup.builder.util.Json;

/** 磁盘备份层：任务 JSON、任务索引、完整方块图、照片目录、玩家选区。 */
public final class MemoryStore {
    private final Path root;
    private final Path tasks;
    private final Path blocksDir;
    private final Path capturesDir;
    private final Path selectionFile;
    private String worldId;
    private final Map<String, JsonObject> indexEntries = new java.util.TreeMap<>();
    private final java.util.Set<String> damaged = new java.util.HashSet<>();

    public String worldId() { return worldId; }
    public boolean damaged(String taskId) { return damaged.contains(taskId); }

    public MemoryStore(Path gameDir) {
        this.root = gameDir.resolve("config/agentcraft/memory");
        this.tasks = root.resolve("tasks");
        this.blocksDir = root.resolve("blocks");
        this.capturesDir = root.resolve("captures");
        this.selectionFile = root.resolve("selections.json");
    }

    public Path root() {
        return root;
    }

    /** 某个任务的照片目录：config/agentcraft/memory/captures/&lt;taskId&gt;/ */
    public Path captureDir(String taskId) {
        return capturesDir.resolve(AtomicFiles.id(taskId));
    }

    public void init() {
        try {
            Files.createDirectories(tasks);
            Files.createDirectories(blocksDir);
            Files.createDirectories(capturesDir);
            Path file = root.resolve("world.id");
            if (Files.notExists(file)) AtomicFiles.text(file, java.util.UUID.randomUUID().toString());
            worldId = java.util.UUID.fromString(Files.readString(file).trim()).toString();
        } catch (IOException e) {
            throw new UncheckedIOException("无法初始化建造存储", e);
        }
    }

    public Map<String, BuildMemory> loadAll() {
        Map<String, BuildMemory> out = new LinkedHashMap<>();
        indexEntries.clear();
        damaged.clear();
        if (!Files.isDirectory(tasks)) {
            return out;
        }
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(tasks)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(files::add);
        } catch (IOException e) {
            throw new UncheckedIOException("扫描记忆文件失败", e);
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path file : files) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                BuildMemory memory = Json.PRETTY.fromJson(text, BuildMemory.class);
                if (memory == null || !file.getFileName().toString().equals(AtomicFiles.id(memory.taskId) + ".json")
                        || !worldId.equals(memory.worldId)) {
                    throw new IllegalArgumentException("世界或任务标识不符，旧档仅允许只读导入");
                }
                ensureCollections(memory);
                memory.dirty = false;
                out.put(memory.taskId, memory);
                indexEntries.put(memory.taskId, indexEntry(memory));
            } catch (Exception e) {
                damaged.add(file.getFileName().toString().replaceFirst("[.]json$", ""));
                BuilderMod.LOGGER.warn("[建造] 已隔离记忆文件 {}：{}", file, e.getMessage());
            }
        }
        return out;
    }

    private static void ensureCollections(BuildMemory m) {
        if (m.instructions == null) m.instructions = new ArrayList<>();
        if (m.receipts == null) m.receipts = new LinkedHashMap<>();
        if (m.logs == null) m.logs = new ArrayList<>();
        if (m.versions == null) m.versions = new ArrayList<>();
        if (m.materials == null) m.materials = new LinkedHashMap<>();
        if (m.captures == null) m.captures = new ArrayList<>();
        if (m.status == null) m.status = "IDLE";
        if (m.stage == null) m.stage = "待命";
        if (m.userBrief == null) m.userBrief = "";
        m.linkMode = "external";
        m.ensureRegions();
        if (m.notes == null) m.notes = "";
        if (m.dimension == null) m.dimension = "minecraft:overworld";
    }

    public void save(BuildMemory memory) {
        ensureCollections(memory);
        if (damaged(memory.taskId) || !worldId.equals(memory.worldId)) {
            throw new IllegalStateException("任务记录异常或非本世界，禁止覆盖");
        }
        AtomicFiles.text(tasks.resolve(AtomicFiles.id(memory.taskId) + ".json"), Json.PRETTY.toJson(memory));
        memory.dirty = false;
        // tasks/<id>.json 是唯一版本指针。可重建的浏览索引不参与事务提交。
        try { indexEntries.put(memory.taskId, indexEntry(memory)); writeIndex(); }
        catch (RuntimeException e) { BuilderMod.LOGGER.warn("[建造] 索引稍后重建", e); }
    }

    private static JsonObject indexEntry(BuildMemory m) {
        JsonObject entry = new JsonObject();
        entry.addProperty("taskId", m.taskId);
        entry.addProperty("owner", m.ownerName);
        entry.addProperty("dimension", m.dimension);
        entry.addProperty("version", m.version);
        entry.addProperty("updatedAt", m.updatedAt);
        entry.addProperty("brief", m.userBrief);
        entry.addProperty("file", m.taskId + ".json");
        return entry;
    }

    private void writeIndex() {
        JsonObject index = new JsonObject();
        index.addProperty("version", 1);
        index.addProperty("updatedAt", System.currentTimeMillis());
        com.google.gson.JsonArray list = new com.google.gson.JsonArray();
        indexEntries.values().forEach(list::add);
        index.add("tasks", list);
        AtomicFiles.text(root.resolve("index.json"), Json.PRETTY.toJson(index));
    }

    /**
     * 归档完整方块图。先写临时文件 + fsync，再原子改名：
     * 崩溃在写一半时不会留下损坏的归档，否则「从归档恢复」这条路本身就不可靠。
     */
    public String savePlacements(String taskId, int version, List<Placement> placements) {
        if (damaged(taskId)) throw new IllegalStateException("已隔离任务禁止覆盖归档");
        return AtomicFiles.gzip(archive(taskId, version), placements);
    }

    public Path journalDir() { return root.resolve("journal-v2"); }

    private Path archive(String taskId, int version) {
        if (version < 0) throw new IllegalArgumentException("归档版本必须非负");
        return blocksDir.resolve(AtomicFiles.id(taskId) + "-v" + version + ".json.gz");
    }

    public boolean hasArchive(String taskId, int version) {
        return Files.isRegularFile(archive(taskId, version));
    }

    /** 仅文件存在不能说明已确认（例如版本指针发布前中断）。 */
    public String archiveHash(BuildMemory m, int version) {
        if (version <= 0 || version > m.version) return "";
        for (var v : m.versions) if (v.version == version && v.archived
                && v.archiveHash != null && v.archiveHash.matches("[a-f0-9]{64}")) return v.archiveHash;
        return "";
    }

    public boolean confirmed(BuildMemory m, int version) {
        return !archiveHash(m, version).isEmpty() && hasArchive(m.taskId, version);
    }

    public List<Placement> loadPlacements(String taskId, int version) {
        return loadPlacements(taskId,version,"");
    }

    public List<Placement> loadPlacements(String taskId, int version, String expectedHash) {
        if (version == 0) return List.of();
        Path file = archive(taskId, version);
        List<Placement> placements = AtomicFiles.read(file, new TypeToken<List<Placement>>() {}.getType(),expectedHash);
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (Placement p : placements) {
            if (p == null || p.block == null || p.block.isBlank() || !seen.add(p.key())) {
                throw new IllegalStateException("方块图损坏或坐标重复 " + file.getFileName());
            }
        }
        return placements;
    }

    public String loadSelections() {
        try {
            return Files.isRegularFile(selectionFile) ? Files.readString(selectionFile, StandardCharsets.UTF_8) : "{}";
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取玩家选区", e);
        }
    }

    public void saveSelections(String json) {
        AtomicFiles.text(selectionFile, json);
    }
}
