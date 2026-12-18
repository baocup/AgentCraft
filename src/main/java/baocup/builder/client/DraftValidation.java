package baocup.builder.client;

import baocup.builder.agent.StructureCheck;
import baocup.builder.agent.VoxelWorld;
import baocup.builder.agent.component.Components;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/** 只读分析同一修订的草稿与支撑快照，后台校验不再读取实时客户端世界。 */
record DraftValidation(String taskId, String regionId, Bounds bounds, List<Bounds> forbiddenZones,
                       List<Components.Intent> intents, long revision, int baseVersion,
                       String permissionVersion, int changed) {
    JsonObject evaluate(JsonObject args, Map<Long, VoxelWorld.Voxel> touched, StructureCheck.Anchors anchors) {
        JsonObject out = new JsonObject();
        out.addProperty("taskId", taskId);
        out.addProperty("regionId", regionId);
        JsonArray errors = new JsonArray();
        JsonArray warnings = new JsonArray();
        List<VoxelWorld.Voxel> voxels = new ArrayList<>();
        Map<Long, VoxelWorld.Voxel> byKey = new HashMap<>();
        Bounds actual = Bounds.fromArray(VoxelWorld.occupiedBounds(touched.values()));
        int outside = 0;
        int forbidden = 0;
        JsonArray violationSamples = new JsonArray();
        JsonObject facings = new JsonObject();
        JsonObject axes = new JsonObject();
        for (VoxelWorld.Voxel voxel : touched.values()) {
            boolean invalid = !bounds.contains(voxel.x(), voxel.y(), voxel.z());
            if (!invalid) {
                for (Bounds zone : forbiddenZones) {
                    if (zone.contains(voxel.x(), voxel.y(), voxel.z())) {
                        forbidden++;
                        invalid = true;
                        break;
                    }
                }
            } else {
                outside++;
            }
            if (invalid && violationSamples.size() < 32) {
                violationSamples.add(Json.GSON.toJsonTree(new int[]{voxel.x(), voxel.y(), voxel.z()}));
            }
            if (VoxelWorld.isAir(voxel)) continue;
            voxels.add(voxel);
            byKey.put(VoxelWorld.key(voxel.x(), voxel.y(), voxel.z()), voxel);
            collectDirectionalProperty(facings, voxel, "facing");
            collectDirectionalProperty(axes, voxel, "axis");
        }
        if (touched.isEmpty()) {
            errors.add("当前区域没有可提交方块或清除操作");
        }
        if (outside > 0) {
            errors.add("有 " + outside + " 格超出当前区域");
        }
        if (forbidden > 0) {
            errors.add("有 " + forbidden + " 格落入禁建区");
        }
        Bounds expected = null;
        if (args != null && args.has("expectedBounds")) {
            try {
                expected = Bounds.fromArray(Json.GSON.fromJson(args.get("expectedBounds"), int[].class));
            } catch (Exception e) {
                errors.add("expectedBounds 无效：" + e.getMessage());
            }
            if (expected != null && (actual == null || !java.util.Arrays.equals(expected.toArray(), actual.toArray()))) {
                errors.add("实际包围盒与预期不一致；通常是原点、平移、+1 或镜像方向错误");
            }
        }
        String symmetry = args == null ? "NONE" : Json.str(args, "symmetry", "NONE").toUpperCase(java.util.Locale.ROOT);
        Bounds symmetryReference = expected != null ? expected : actual;
        if (symmetryReference != null && ("X".equals(symmetry) || "BOTH".equals(symmetry))) {
            symmetryErrors(byKey, symmetryReference, true, errors);
        }
        if (symmetryReference != null && ("Z".equals(symmetry) || "BOTH".equals(symmetry))) {
            symmetryErrors(byKey, symmetryReference, false, errors);
        }

        var structure = StructureCheck.analyze(touched, anchors);
        structure.describe(out);
        out.add("attachmentSamples", StructureCheck.samples(anchors.invalidAttachments()));
        int components = structure.components();
        int isolated = structure.isolated();
        if (structure.floating() > 0) errors.add("存在未接地结构，请检查 floatingSamples");
        if (structure.attachments() > 0) errors.add("附着面无效，请检查 attachmentSamples");
        if (structure.unknown() > 0) errors.add("支撑位置未加载或无法判定，请加载后复核");
        if (args != null && args.has("maxComponents")
                && components > Math.max(1, Json.integer(args, "maxComponents", 1))) {
            errors.add("连通分量 " + components + " 超过预期上限 " + Json.integer(args, "maxComponents", 1)
                    + "；可能存在断墙、漏块或错位碎片");
        } else if (components > 1) {
            warnings.add("检测到 " + components + " 个连通分量；若应为一个整体，请检查断点");
        }
        if (isolated > 0) {
            warnings.add("检测到 " + isolated + " 个孤立方块");
        }
        out.addProperty("touchedBlocks", touched.size());
        out.addProperty("clearOperations", touched.size() - voxels.size());
        developmentMetrics(voxels, actual, out);
        out.addProperty("valid", errors.size() == 0);
        out.addProperty("blocks", voxels.size());
        out.add("actualBounds", Json.GSON.toJsonTree(actual == null ? new int[0] : actual.toArray()));
        if (expected != null) {
            out.add("expectedBounds", Json.GSON.toJsonTree(expected.toArray()));
        }
        out.add("facings", facings);
        out.add("axes", axes);
        out.add("violationSamples", violationSamples);
        out.add("errors", errors);
        out.add("warnings", warnings);
        out.addProperty("next", errors.size() == 0
                ? "校验通过。提交前还需核对现场、通路与预览。"
                : "请先根据 errors、包围盒和朝向统计修正草稿。");
        out.addProperty("revision", revision);
        out.addProperty("changed", changed);
        out.addProperty("baseVersion", baseVersion);
        out.addProperty("permissionVersion", permissionVersion);
        return out;
    }

    /** 度量层：土地开发率（已建列/占地列、相对根选区）+ 构件完整度（意图日志统计），取代裸覆盖率。 */
    private void developmentMetrics(List<VoxelWorld.Voxel> voxels,
                                           Bounds actual, JsonObject out) {
        Set<Long> builtColumns = new HashSet<>();
        for (VoxelWorld.Voxel v : voxels) {
            builtColumns.add(((long) v.x() << 32) ^ (v.z() & 0xffffffffL));
        }
        int developed = builtColumns.size();
        long footprint = actual == null ? 0 : (long) actual.sizeX() * actual.sizeZ();
        long regionArea = (long) bounds.sizeX() * bounds.sizeZ();
        JsonObject metrics = new JsonObject();
        metrics.addProperty("developedColumns", developed);
        metrics.addProperty("footprintColumns", footprint);
        metrics.addProperty("regionColumns", regionArea);
        metrics.addProperty("developmentRate", footprint <= 0 ? 0 : ratio4((double) developed / footprint));
        metrics.addProperty("regionDevelopmentRate", regionArea <= 0 ? 0 : ratio4((double) developed / regionArea));
        JsonObject components = new JsonObject();
        boolean hasWall = false;
        boolean hasRoof = false;
        boolean hasFloor = false;
        if (intents != null) {
            for (Components.Intent intent : intents) {
                components.addProperty(intent.type(), Json.integer(components, intent.type(), 0) + 1);
                switch (intent.type()) {
                    case "wall", "tower" -> hasWall = true;
                    case "room" -> {
                        hasWall = true;
                        hasFloor = true;
                    }
                    case "roof" -> hasRoof = true;
                    case "floor", "terrace" -> hasFloor = true;
                    default -> { }
                }
            }
        }
        metrics.add("componentCounts", components);
        metrics.addProperty("source", components.size() == 0 ? "UNKNOWN" : "INTENTS");
        if (hasWall) metrics.addProperty("hasWall", true); else metrics.addProperty("hasWall", "UNKNOWN");
        if (hasRoof) metrics.addProperty("hasRoof", true); else metrics.addProperty("hasRoof", "UNKNOWN");
        if (hasFloor) metrics.addProperty("hasFloor", true); else metrics.addProperty("hasFloor", "UNKNOWN");
        out.add("development", metrics);
    }

    private static double ratio4(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private static void collectDirectionalProperty(JsonObject out, VoxelWorld.Voxel voxel, String property) {
        String full = voxel.fullState();
        int begin = full.indexOf('[');
        if (begin < 0 || !full.endsWith("]")) {
            return;
        }
        String block = full.substring(0, begin);
        String state = full.substring(begin + 1, full.length() - 1);
        for (String entry : state.split(",")) {
            String[] pair = entry.trim().split("=", 2);
            if (pair.length == 2 && property.equals(pair[0])) {
                JsonObject counts = out.getAsJsonObject(block);
                if (counts == null) {
                    counts = new JsonObject();
                    out.add(block, counts);
                }
                counts.addProperty(pair[1], Json.integer(counts, pair[1], 0) + 1);
            }
        }
    }

    private static void symmetryErrors(Map<Long, VoxelWorld.Voxel> voxels, Bounds reference,
                                       boolean mirrorX, JsonArray errors) {
        int missing = 0;
        JsonArray samples = new JsonArray();
        for (VoxelWorld.Voxel voxel : voxels.values()) {
            long mx = mirrorX ? (long) reference.x1 + reference.x2 - voxel.x() : voxel.x();
            long mz = mirrorX ? voxel.z() : (long) reference.z1 + reference.z2 - voxel.z();
            if (mx < Integer.MIN_VALUE || mx > Integer.MAX_VALUE || mz < Integer.MIN_VALUE || mz > Integer.MAX_VALUE) {
                continue;
            }
            VoxelWorld.Voxel other = voxels.get(VoxelWorld.key((int) mx, voxel.y(), (int) mz));
            if (other == null || !other.block().equals(voxel.block())) {
                missing++;
                if (samples.size() < 16) {
                    samples.add(Json.GSON.toJsonTree(new int[]{(int) mx, voxel.y(), (int) mz}));
                }
            }
        }
        if (missing > 0) {
            JsonObject detail = new JsonObject();
            detail.addProperty("axis", mirrorX ? "X" : "Z");
            detail.addProperty("missing", missing);
            detail.add("expectedSamples", samples);
            errors.add(detail);
        }
    }
}
