package baocup.builder.agent;

import baocup.builder.agent.VoxelWorld.Voxel;
import baocup.builder.memory.BuildMemory;
import baocup.builder.memory.BuildRegion;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.*;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** 验收只遍历项目明确登记的区域。认领只是当前施工权限，不是项目的历史清单。 */
public final class ProjectReview {
    public interface Reader {
        BuildMemory task(String id);
        List<Placement> archive(BuildMemory m);
        default CompletableFuture<Map<String,List<Placement>>> regions(BuildMemory m) {
            return CompletableFuture.completedFuture(group(archive(m)));
        }
        String actual(Placement placement);
        StructureCheck.Probe support();
        String crossing(int[] from, int[] to, int maxStep);
    }

    private ProjectReview() {}

    public static JsonObject plan(BuildMemory project, JsonObject args, Reader reader) {
        if (!project.taskId.equals(Json.str(args, "projectId", ""))) {
            throw new IllegalArgumentException("请显式指定 get_context 返回的 projectId");
        }
        JsonArray regions = args.getAsJsonArray("regions");
        if (regions == null || regions.isEmpty()) throw new IllegalArgumentException("预期区域不能为空");
        Map<String, Bounds> areas = new LinkedHashMap<>();
        JsonObject plan = new JsonObject();
        plan.addProperty("projectId", project.taskId);
        plan.addProperty("worldId", project.worldId);
        plan.addProperty("dimension", project.dimension);
        plan.addProperty("permissionVersion", project.permissionVersion());
        JsonArray expected = new JsonArray();
        for (var item : regions) {
            JsonObject input = item.getAsJsonObject();
            String taskId = Json.str(input, "taskId", project.taskId);
            String regionId = Json.str(input, "regionId", "");
            BuildMemory m = reader.task(taskId);
            BuildRegion region = inProject(project, m) ? m.region(regionId) : null;
            if (region == null || region.bounds() == null || !project.bounds.contains(region.bounds())
                    || areas.putIfAbsent(regionId, region.bounds()) != null) {
                throw new IllegalArgumentException("区域缺失、重复或不属于本项目 " + regionId);
            }
            int version = Json.integer(input, "version", 0);
            if (version < 0) throw new IllegalArgumentException("版本无效");
            JsonObject entry = new JsonObject();
            entry.addProperty("taskId", taskId);
            entry.addProperty("regionId", regionId);
            entry.addProperty("version", version);
            entry.add("bounds", Json.GSON.toJsonTree(region.bounds));
            expected.add(entry);
        }
        JsonArray seams = args.has("interfaces") ? args.getAsJsonArray("interfaces").deepCopy() : new JsonArray();
        Map<String, Set<String>> neighbors = new HashMap<>();
        for (JsonElement item : seams) {
            JsonObject face = item.getAsJsonObject();
            String a = Json.str(face, "fromRegion", ""), b = Json.str(face, "toRegion", "");
            int[] from = point(face, "from"), to = point(face, "to");
            int step = Json.integer(face, "maxStep", 1);
            if (a.equals(b) || !inside(areas.get(a), from) || !inside(areas.get(b), to)
                    || step < 0 || step > 1 || Math.abs(from[0] - to[0]) + Math.abs(from[2] - to[2]) != 1) {
                throw new IllegalArgumentException("接口必须是不同区域内相邻的两个站位，maxStep 为 0 或 1");
            }
            neighbors.computeIfAbsent(a, key -> new HashSet<>()).add(b);
            neighbors.computeIfAbsent(b, key -> new HashSet<>()).add(a);
        }
        boolean independent = Json.bool(args, "independent", false);
        Set<String> connected = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(areas.keySet().iterator().next());
        while (!queue.isEmpty()) {
            String next = queue.removeFirst();
            if (connected.add(next)) queue.addAll(neighbors.getOrDefault(next, Set.of()));
        }
        if (!independent && !connected.containsAll(areas.keySet())) {
            throw new IllegalArgumentException("存在未声明接口的区域。独立建筑可显式指定 independent");
        }
        plan.add("regions", expected);
        plan.add("interfaces", seams);
        plan.addProperty("independent", independent);
        plan.addProperty("planId", CommitProtocol.fingerprint(Json.GSON.toJson(plan)));
        return plan;
    }

    private static boolean inside(Bounds area, int[] p) {
        return area != null && area.contains(p[0], p[1], p[2]);
    }

    private static int[] point(JsonObject args, String field) {
        JsonArray values = args.getAsJsonArray(field);
        if (values == null || values.size() != 3) throw new IllegalArgumentException("接口需要三维站位 " + field);
        return new int[]{Json.exactInteger(values.get(0)), Json.exactInteger(values.get(1)), Json.exactInteger(values.get(2))};
    }

    private static boolean inProject(BuildMemory project, BuildMemory m) {
        return m != null && project.taskId.equals(m.project()) && project.worldId.equals(m.worldId)
                && project.ownerUuid.equals(m.ownerUuid) && project.dimension.equals(m.dimension);
    }

    /** 一个任务只装载和分组一次。缺档保留为空，不能从认领信息猜测完成。 */
    public static Map<String,List<Placement>> group(List<Placement> placements) {
        if (placements == null) return Map.of();
        Map<String,List<Placement>> index = new HashMap<>();
        for (Placement p : placements) index.computeIfAbsent(p.regionId, key -> new ArrayList<>()).add(p);
        return index;
    }

    public static JsonObject review(BuildMemory project, JsonObject plan, Reader reader, int budget) {
        Job job = new Job(project,plan,reader,budget,Runnable::run);
        while (!job.advance(Long.MAX_VALUE)) Thread.onSpinWait();
        return job.report();
    }

    /** 归档异步分组。主线程分时读世界和支撑，连通图仅在完整快照上计算。 */
    public static final class Job {
        private final JsonObject out = new JsonObject();
        private final JsonArray regions = new JsonArray(), seams = new JsonArray(), issues = new JsonArray();
        private final Map<String, CompletableFuture<Map<String,List<Placement>>>> archives = new HashMap<>();
        private final List<Area> areas = new ArrayList<>();
        private final Set<String> checkedAreas = new HashSet<>();
        private final Map<Long,Voxel> built = new LinkedHashMap<>();
        private final Reader reader;
        private final Executor io;
        private final int budget;
        private final JsonArray interfaces;
        private int scanned, unfinished, unloaded, conflicts, gaps, heights, unchecked, nextArea, nextSeam;
        private boolean hit, done;
        private StructureCheck.AnchorScan anchors;
        private CompletableFuture<StructureCheck.Result> analysis;

        private static final class Area {
            final String taskId, id;
            final Bounds box;
            final int version;
            final JsonObject result;
            boolean valid;
            List<Placement> entries;
            int index, count, blocks;

            Area(JsonObject expected, BuildRegion region) {
                result = expected.deepCopy();
                taskId = Json.str(expected,"taskId","");
                id = Json.str(expected,"regionId","");
                box = region == null ? null : region.bounds();
                version = region == null ? 0 : region.confirmedVersion;
                int required = Json.integer(expected,"version",0);
                valid = region != null && box != null && version > 0 && (required==0 || required==version)
                        && Json.GSON.toJsonTree(region.bounds).equals(expected.get("bounds"))
                        && BuildRegion.DONE.equals(region.status) && region.progress==100;
                if (region!=null) result.addProperty("confirmedVersion",version);
            }
        }

        public Job(BuildMemory project, JsonObject plan, Reader reader, int budget, Executor io) {
            this.reader = reader;
            this.io = io;
            this.budget = budget;
            out.addProperty("projectId",project.taskId);
            out.addProperty("dimension",project.dimension);
            out.add("regions",regions);
            out.add("seams",seams);
            out.add("issues",issues);
            if (plan == null || !project.taskId.equals(Json.str(plan,"projectId",""))
                    || !project.worldId.equals(Json.str(plan,"worldId",""))
                    || !project.permissionVersion().equals(Json.str(plan,"permissionVersion",""))) {
                interfaces = new JsonArray();
                issues.add("PROJECT_PLAN_MISSING_OR_STALE");
                return;
            }
            out.addProperty("planId",Json.str(plan,"planId",""));
            interfaces = plan.getAsJsonArray("interfaces");
            for (var item : plan.getAsJsonArray("regions")) {
                JsonObject expected = item.getAsJsonObject();
                BuildMemory task = reader.task(Json.str(expected,"taskId",""));
                Area area = new Area(expected, inProject(project,task) ? task.region(Json.str(expected,"regionId","")) : null);
                regions.add(area.result);
                areas.add(area);
                if (area.valid) archives.computeIfAbsent(area.taskId, key -> reader.regions(task));
            }
        }

        public boolean advance(long deadline) {
            if (done) return true;
            while (nextArea < areas.size()) {
                if (System.nanoTime() >= deadline) return false;
                Area area = areas.get(nextArea);
                if (area.valid && !hit && area.entries==null) {
                    var future = archives.get(area.taskId);
                    if (!future.isDone()) return false;
                    area.entries = future.join().getOrDefault(area.id,List.of());
                }
                while (area.entries!=null && area.index < area.entries.size()) {
                    if (scanned >= budget) { hit=true; area.valid=false; break; }
                    if (System.nanoTime() >= deadline) return false;
                    Placement p = area.entries.get(area.index++);
                    if (p.version <= 0 || p.version > area.version || !area.box.contains(p.x,p.y,p.z)) {
                        area.valid=false;
                        continue;
                    }
                    scanned++;
                    area.count++;
                    if (!p.air()) area.blocks++;
                    String actual = reader.actual(p);
                    if (actual==null) unloaded++;
                    else if (BlockStates.compare(p,actual,false,false)!=BlockStates.Difference.MATCH) {
                        conflicts++;
                        if (issues.size()<3) issues.add("WORLD_MISMATCH "+p.x+","+p.y+","+p.z);
                    }
                    Voxel v = new Voxel(p.x,p.y,p.z,p.block,p.state);
                    Voxel previous = built.putIfAbsent(p.key(),v);
                    if (previous!=null && !previous.equals(v)) conflicts++;
                }
                area.valid &= area.count!=0;
                if (area.valid) checkedAreas.add(area.id);
                else {
                    unfinished++;
                    area.result.addProperty("issue","MISSING_STALE_OR_UNFINISHED");
                }
                area.result.addProperty("finished",area.valid);
                area.result.addProperty("builtBlocks",area.blocks);
                area.result.addProperty("clearOperations",area.count-area.blocks);
                area.entries = null;
                nextArea++;
            }
            archives.clear();
            while (nextSeam < interfaces.size()) {
                if (System.nanoTime() >= deadline) return false;
                JsonObject face = interfaces.get(nextSeam++).getAsJsonObject().deepCopy();
                int[] from = point(face,"from"), to = point(face,"to");
                int allowed = Json.integer(face,"maxStep",1);
                String verdict;
                if (!checkedAreas.contains(Json.str(face,"fromRegion",""))
                        || !checkedAreas.contains(Json.str(face,"toRegion",""))) verdict = "INCOMPLETE";
                else if (Math.abs(from[1]-to[1]) > allowed) verdict = "HEIGHT";
                else verdict = reader.crossing(from,to,allowed);
                switch (verdict) {
                    case "PASS" -> {}
                    case "HEIGHT" -> heights++;
                    case "INCOMPLETE" -> unchecked++;
                    default -> gaps++;
                }
                face.addProperty("verdict",verdict);
                seams.add(face);
            }
            boolean complete = !hit && unfinished==0 && !regions.isEmpty() && unloaded==0;
            StructureCheck.Result structure = null;
            if (complete) {
                if (anchors==null) anchors = new StructureCheck.AnchorScan(built,reader.support());
                if (analysis==null) {
                    if (!anchors.advance(deadline)) return false;
                    StructureCheck.Anchors snapshot = anchors.result();
                    analysis = CompletableFuture.supplyAsync(() -> StructureCheck.analyze(built,snapshot),io);
                }
                if (!analysis.isDone()) return false;
                structure = analysis.join();
                structure.describe(out);
            }
            int floating = complete ? structure.floating() : 0;
            boolean failed = conflicts+gaps+heights+floating>0 || complete && structure.attachments()>0;
            boolean incomplete = !complete || unchecked>0 || structure.unknown()>0 || scanned==0;
            String result = failed ? "FAIL" : incomplete ? "INCOMPLETE" : "PASS";
            out.addProperty("result",result);
            out.addProperty("pass",result.equals("PASS"));
            out.addProperty("scannedPlacements",scanned);
            out.addProperty("scanBudgetHit",hit);
            out.addProperty("unfinishedRegions",unfinished);
            out.addProperty("adjacentPairs",seams.size());
            out.addProperty("interfacesChecked",seams.size()-unchecked);
            out.addProperty("interfacesApplicable",!seams.isEmpty());
            out.addProperty("seamGapColumns",gaps);
            out.addProperty("seamHeightMismatchColumns",heights);
            out.addProperty("unloaded",unloaded);
            out.addProperty("conflicts",conflicts);
            out.addProperty("totalFloatingBlocks",floating);
            out.addProperty("geometryComplete",complete);
            done = true;
            return true;
        }

        public JsonObject report() {
            if (!done) throw new IllegalStateException("尚未完成审查");
            return out;
        }
    }
}
