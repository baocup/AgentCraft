package baocup.builder.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import baocup.builder.memory.AtomicFiles;
import baocup.builder.util.Json;

/**
 * 外部 Agent 身份表：agentId 由客户端本地分配，一个 Agent 独占一个 taskId。
 *
 * <p>只有服务端确认世界与玩家之后才读取该槽位表。磁盘身份可用于恢复，但不能替代有效租约。
 */
public final class AgentRegistry {
    /** 一个在线 Agent 的身份槽位。 */
    public static final class Slot {
        public final String agentId;
        public final String name;
        public final String taskId;
        /** true = 独占复用一个已有任务（例如手杖任务），false = 注册时新建任务。 */
        public final boolean attached;
        public String claimId = "";
        public String claimState = "";
        public long lastSeen = System.currentTimeMillis();

        Slot(String agentId, String name, String taskId, boolean attached) {
            this.agentId = agentId;
            this.name = name;
            this.taskId = taskId;
            this.attached = attached;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("agentId", agentId);
            o.addProperty("name", name);
            o.addProperty("taskId", taskId);
            o.addProperty("attached", attached);
            o.addProperty("claimId", claimId);
            o.addProperty("claimState", claimState);
            return o;
        }
    }

    private final Map<String, Slot> slots = new LinkedHashMap<>();
    private final Path directory;
    private Path file;
    private final java.util.function.IntSupplier limit;

    public AgentRegistry(Path gameDir) {
        this(gameDir, baocup.builder.BuilderConfig::maxConcurrentAgents);
    }

    AgentRegistry(Path gameDir, java.util.function.IntSupplier limit) {
        this.limit = limit;
        directory = gameDir == null ? null : gameDir.resolve("config/agentcraft/agents-v2");
    }

    public synchronized boolean bound() { return file != null; }

    public synchronized void bind(String worldId, String player) {
        Path path = directory.resolve(AtomicFiles.id(worldId)).resolve(AtomicFiles.id(player) + ".json");
        if (path.equals(file)) return;
        suspend();
        Map<String, Slot> loaded = new LinkedHashMap<>();
        if (!Files.notExists(path)) {
            JsonObject root = AtomicFiles.read(path, JsonObject.class);
            JsonArray list = root.getAsJsonArray("agents");
            if (list == null) throw new IllegalStateException("身份表缺少 agents，保留原文件");
            for (JsonElement element : list) {
                JsonObject o = element.getAsJsonObject();
                String id = AtomicFiles.id(Json.str(o, "agentId", ""));
                String task = AtomicFiles.id(Json.str(o, "taskId", ""));
                String name = Json.str(o, "name", "");
                if (name.isBlank() || loaded.values().stream().anyMatch(s -> s.taskId.equals(task))) {
                    throw new IllegalStateException("无效或重复的任务身份，保留原文件");
                }
                Slot slot = new Slot(id, name, task, Json.bool(o, "attached", false));
                slot.claimId = Json.str(o, "claimId", "");
                slot.claimState = "UNKNOWN";
                if (loaded.put(id, slot) != null) throw new IllegalStateException("重复代理标识，保留原文件");
            }
        }
        file = path;
        slots.putAll(loaded);
    }

    synchronized void suspend() {
        slots.clear();
        file = null;
    }

    private void save() {
        if (directory == null) return;
        if (file == null) throw new IllegalStateException("尚未确认世界与玩家");
        JsonObject root = new JsonObject();
        JsonArray list = new JsonArray();
        for (Slot slot : slots.values()) list.add(slot.toJson());
        root.add("agents", list);
        AtomicFiles.text(file, Json.PRETTY.toJson(root));
    }

    /**
     * 注册 Agent。同名身份已存在时复用原 agentId 与 taskId —— 这是「重启后认领能续租」的前提。
     *
     * @param attachTask 要独占复用的任务 id；为空则新建一个专属任务
     * @param attached   是否为复用已有任务
     * @return 身份槽位；目标任务已被别的 Agent 独占时返回 null
     */
    public synchronized Slot register(String name, String attachTask, boolean attached) {
        String clean = name == null || name.isBlank() ? "agent" : name.trim();
        for (Slot existing : slots.values()) {
            if (existing.name.equals(clean) && existing.attached == attached
                    && (!attached || existing.taskId.equals(attachTask))) {
                existing.lastSeen = System.currentTimeMillis();
                return existing;
            }
        }
        String taskId = attached ? attachTask : "agent-" + UUID.randomUUID();
        if (attached && taskTaken(taskId)) return null;
        // 准入控制：新身份才受并发上限约束；复用已有身份（重启续租）永远放行。
        if (slots.size() >= limit.getAsInt()) {
            return null;
        }
        String agentId = "agent-" + UUID.randomUUID();
        Slot slot = new Slot(agentId, clean, taskId, attached);
        slots.put(agentId, slot);
        try { save(); }
        catch (RuntimeException ex) { slots.remove(agentId); throw ex; }
        return slot;
    }

    public synchronized Slot get(String agentId) {
        return agentId == null ? null : slots.get(agentId);
    }

    public synchronized Slot byTask(String taskId) {
        if (taskId == null) {
            return null;
        }
        for (Slot slot : slots.values()) {
            if (taskId.equals(slot.taskId)) {
                return slot;
            }
        }
        return null;
    }

    public synchronized boolean taskTaken(String taskId) {
        return byTask(taskId) != null;
    }

    public synchronized void touch(String agentId) {
        Slot slot = get(agentId);
        if (slot != null) {
            slot.lastSeen = System.currentTimeMillis();
        }
    }

    /** 认领状态变化后落盘，重启才能续租。 */
    public synchronized void persist() {
        save();
    }

    public synchronized void leave(String agentId) {
        Slot removed = slots.remove(agentId);
        if (removed == null) return;
        try { save(); }
        catch (RuntimeException ex) { slots.put(agentId, removed); throw ex; }
    }

    public synchronized Collection<Slot> all() {
        return new ArrayList<>(slots.values());
    }

    public synchronized int size() {
        return slots.size();
    }

    public synchronized void clear() {
        slots.clear();
        save();
    }

    /** 最近注册且绑定过任务的 Agent，用于客户端重启后恢复默认会话。 */
    public synchronized Slot latest() {
        Slot best = null;
        for (Slot slot : slots.values()) {
            if (best == null || slot.lastSeen >= best.lastSeen) {
                best = slot;
            }
        }
        return best;
    }

    public synchronized List<String> taskIds() {
        List<String> out = new ArrayList<>();
        for (Slot slot : slots.values()) {
            out.add(slot.taskId);
        }
        return out;
    }
}