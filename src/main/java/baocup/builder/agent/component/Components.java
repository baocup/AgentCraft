package baocup.builder.agent.component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.agent.VoxelWorld;
import baocup.builder.agent.TerrainSurvey;
import baocup.builder.agent.CommitProtocol;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;

/** 所有构件先在隔离副本上生成，通过预算和范围检查后一次发布。 */
public final class Components {
    public static final int RULES = 2;

    /** 记录实际读取的列，重放时无需再读取已被工程改变的地形。 */
    public record Intent(String type, JsonObject args, long ts, int placed, JsonObject result,
                         long revision, int baseVersion, long seed, List<TerrainSurvey.Column> terrain,
                         String terrainHash, boolean sampled) {
        public Intent {
            if (!TYPES.contains(type) || args == null || ts <= 0 || revision < 0 || baseVersion < 0
                    || terrain == null || !CommitProtocol.fingerprint(Json.GSON.toJson(terrain)).equals(terrainHash)) {
                throw new IllegalArgumentException("构件日志字段缺失或地形指纹不符");
            }
            terrain = List.copyOf(terrain);
        }
    }

    /** 世界、维度、项目、任务、区域、权限和范围组成的稳定来源。 */
    public record Scope(String world,String dimension,String project,String task,String region,
                        String permission,List<Integer> bounds) {
        public Scope { bounds = List.copyOf(bounds); }
    }

    private record Log(int rules, Scope scope, List<Intent> intents) {}
    private record Envelope(Log log,String fingerprint) {}

    public static String encode(Scope scope, List<Intent> intents) {
        var log = new Log(RULES,scope,List.copyOf(intents));
        return Json.GSON.toJson(new Envelope(log,CommitProtocol.fingerprint(Json.GSON.toJson(log))));
    }

    public static List<Intent> decode(String raw, Scope expected, int head) {
        Envelope data = Json.GSON.fromJson(raw,Envelope.class);
        if (data == null || data.log == null || data.log.rules != RULES || !expected.equals(data.log.scope)
                || !CommitProtocol.fingerprint(Json.GSON.toJson(data.log)).equals(data.fingerprint)
                || data.log.intents.stream().anyMatch(intent -> intent.baseVersion > head)) {
            throw new IllegalArgumentException("意图日志来源、版本或内容校验失败，原文件已保留");
        }
        return List.copyOf(data.log.intents);
    }

    public static final List<String> TYPES = List.of(
            "wall", "roof", "stair", "terrace", "tower", "arch", "room", "floor");

    private Components() {
    }

    /** 统一 MCP 坐标数组与旧版对象参数。 */
    public static JsonObject normalize(JsonObject source) {
        JsonObject args = source.deepCopy();
        for (String key : List.of("center", "from", "to")) {
            if (!args.has(key) || !args.get(key).isJsonArray()) continue;
            JsonArray a = args.getAsJsonArray(key);
            if (a.size() != 3 && !(key.equals("center") && a.size() == 2)) {
                throw new IllegalArgumentException("构件坐标长度无效 " + key);
            }
            JsonObject p = new JsonObject();
            p.add("x", a.get(0));
            p.add("z", a.get(a.size() - 1));
            if (a.size() == 3) p.add("y", a.get(1));
            args.add(key, p);
        }
        return args;
    }

    public static JsonObject build(String type, JsonObject args, VoxelWorld world, Bounds bounds,
                                   ComponentContext.GroundSampler ground, int maxCells, List<Intent> intents) {
        return build(type,args,world,bounds,ground,maxCells,intents,0);
    }

    public static JsonObject build(String type, JsonObject args, VoxelWorld world, Bounds bounds,
                                   ComponentContext.GroundSampler ground, int maxCells, List<Intent> intents, int version) {
        String kind = type == null ? "" : type.trim().toLowerCase(java.util.Locale.ROOT);
        if (!TYPES.contains(kind)) return error("未知构件类型 " + type);
        return world.stage(work -> {
            JsonObject normalized = normalize(args);
            var ctx = new ComponentContext(work,bounds,ground);
            long revision = work.revision();
            JsonObject result = generate(kind,normalized,ctx,maxCells);
            if (!result.has("error") && intents != null) {
                var columns = ctx.sampled();
                String hash = CommitProtocol.fingerprint(Json.GSON.toJson(columns));
                result.addProperty("terrainHash",hash);
                result.addProperty("terrainColumns",columns.size());
                result.addProperty("rules",RULES);
                for (String key : List.of("agentId","taskId","detail","compact","runId")) normalized.remove(key);
                intents.add(new Intent(kind, normalized, System.currentTimeMillis(),ctx.result.placed,result.deepCopy(),
                        revision, version, Json.lng(normalized,"seed",0),columns,hash,ground!=null));
            }
            return result;
        });
    }

    private static JsonObject error(String message) {
        var failure = new JsonObject();
        failure.addProperty("error",message);
        return failure;
    }

    private static JsonObject generate(String kind, JsonObject args, ComponentContext ctx, int maxCells) {
        ctx.budget(maxCells);
        ctx.palette(args, kind);
        try {
            int[] fp = ComponentContext.footprint(args,"footprint");
            if (fp != null && ((long)fp[2]-fp[0]+1 > maxCells || (long)fp[3]-fp[1]+1 > maxCells
                    || ((long)fp[2]-fp[0]+1)*((long)fp[3]-fp[1]+1) > maxCells)) {
                throw new IllegalArgumentException("构件占地超过单次预算");
            }
            return geometry(kind,args,ctx);
        } catch (IllegalArgumentException ex) {
            var out = error(ex.getMessage());
            out.addProperty("rejected",ctx.result.rejections.size());
            out.add("rejections",ctx.result.rejectionJson());
            return out;
        }
    }

    private static JsonObject geometry(String kind, JsonObject args, ComponentContext ctx) {
        JsonObject out = switch (kind) {
            case "wall" -> Wall.build(ctx, args);
            case "roof" -> Roof.build(ctx, args);
            case "stair" -> Stair.build(ctx, args);
            case "terrace" -> Terrace.build(ctx, args);
            case "tower" -> Tower.build(ctx, args);
            case "arch" -> Arch.build(ctx, args);
            case "room" -> Room.build(ctx, args);
            default -> Floor.build(ctx, args);
        };
        if (out.has("error")) {
            return out;
        }
        out.addProperty("placed", ctx.result.placed);
        out.addProperty("removed", ctx.result.removed);
        out.addProperty("rejected", ctx.result.rejections.size());
        out.add("rejections", ctx.result.rejectionJson());
        out.add("actualBounds", ctx.result.actualBounds());
        return out;
    }

    /** 整本日志共用一个临时世界。任一记录失效即放弃全部变化。 */
    public static JsonObject replay(List<Intent> intents, VoxelWorld world, Bounds bounds, int maxCells) {
        return world.stage(work -> {
            Map<String,Integer> byType = new LinkedHashMap<>();
            int placed = 0;
            for (Intent intent : intents) {
                Map<Long,TerrainSurvey.Column> columns = new LinkedHashMap<>();
                for (var col : intent.terrain) columns.put(ComponentContext.columnKey(col.x(),col.z()),col);
                var ctx = new ComponentContext(work,bounds,intent.sampled ? ComponentContext.snapshot(columns) : null);
                var out = generate(intent.type,intent.args.deepCopy(),ctx,maxCells);
                if (out.has("error") || !ctx.sampled().equals(intent.terrain)) {
                    if (!out.has("error")) out = error("重放的采样列与原始快照不一致");
                    out.addProperty("failed",1);
                    out.addProperty("type",intent.type);
                    out.addProperty("replayed",0);
                    return out;
                }
                placed += ctx.result.placed;
                byType.merge(intent.type,1,Integer::sum);
            }
            JsonObject out = new JsonObject();
            out.addProperty("replayed",intents.size());
            out.addProperty("failed",0);
            out.addProperty("placed",placed);
            out.add("byType",Json.GSON.toJsonTree(byType));
            out.addProperty("rules",RULES);
            out.addProperty("source","recorded_terrain");
            return out;
        });
    }
}
