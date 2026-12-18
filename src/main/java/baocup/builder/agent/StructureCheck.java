package baocup.builder.agent;

import baocup.builder.agent.VoxelWorld.Voxel;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;

import java.util.*;

/** 结构分析只遍历非空气体素。真实支撑面在游戏线程采样，图遍历仅访问快照。 */
public final class StructureCheck {
    public enum Support { SOLID, FREE, UNKNOWN }
    @FunctionalInterface public interface Probe {
        Support face(int x, int y, int z, Direction side, Voxel planned);
    }

    public record Anchors(Set<Long> solid, Set<Long> unknown, List<Voxel> invalidAttachments,
                          List<Voxel> unknownAttachments) {}
    public record Result(int components, int largest, int isolated, int floating, int unknown,
                         int attachments, List<Voxel> floatingSamples) {
        public void describe(JsonObject out) {
            out.addProperty("components", components);
            out.addProperty("largestComponent", largest);
            out.addProperty("isolatedBlocks", isolated);
            out.addProperty("floatingBlocks", floating);
            out.addProperty("supportUnknown", unknown);
            out.addProperty("invalidAttachments", attachments);
            out.add("floatingSamples", samples(floatingSamples));
        }
    }

    private StructureCheck() {}

    public static Probe live(Level level) {
        return (x, y, z, side, planned) -> {
            BlockPos p = new BlockPos(x, y, z);
            if (level == null || !level.isLoaded(p)) return Support.UNKNOWN;
            var state = planned == null ? level.getBlockState(p) : BlockStates.parse(planned.fullState());
            if (state == null) return Support.UNKNOWN;
            return state.isFaceSturdy(level, p, side) ? Support.SOLID : Support.FREE;
        };
    }

    private static Direction attachment(Voxel v) {
        String id = v.block();
        if (id.endsWith(":ladder") || id.endsWith("wall_torch") || id.endsWith("_wall_sign")) {
            String facing = BlockStates.properties(v.fullState()).getOrDefault("facing", "north");
            Direction face = Direction.byName(facing);
            return face == null ? Direction.NORTH : face;
        }
        if (id.endsWith(":lantern") || id.endsWith("_lantern") && !id.endsWith("sea_lantern")
                && !id.endsWith("jack_o_lantern")) {
            return v.fullState().contains("hanging=true") ? Direction.DOWN : Direction.UP;
        }
        if (id.endsWith(":sand") || id.endsWith(":red_sand") || id.endsWith(":gravel")
                || id.endsWith("_concrete_powder") || id.endsWith(":torch")) return Direction.UP;
        return null;
    }

    public static Anchors anchors(Map<Long, Voxel> touched, Probe probe) {
        AnchorScan scan = new AnchorScan(touched,probe);
        scan.advance(Long.MAX_VALUE);
        return scan.result();
    }

    public static final class AnchorScan {
        private final Map<Long,Voxel> touched;
        private final Probe probe;
        private final Iterator<Map.Entry<Long,Voxel>> entries;
        private final Set<Long> solid = new HashSet<>(), unknown = new HashSet<>();
        private final List<Voxel> invalid = new ArrayList<>(), uncertain = new ArrayList<>();

        public AnchorScan(Map<Long,Voxel> touched, Probe probe) {
            this.touched = touched;
            this.probe = probe;
            this.entries = touched.entrySet().iterator();
        }

        public boolean advance(long deadline) {
            while (entries.hasNext()) {
                if (System.nanoTime() >= deadline) return false;
                var entry = entries.next();
                Voxel v = entry.getValue();
                if (VoxelWorld.isAir(v)) continue;
                Direction face = attachment(v);
                Direction normal = face == null ? Direction.UP : face;
                int x = v.x() - normal.getStepX(), y = v.y() - normal.getStepY(), z = v.z() - normal.getStepZ();
                Voxel planned = touched.get(VoxelWorld.key(x, y, z));
                if (face == null && planned != null) continue;
                Support contact = VoxelWorld.isAir(planned) ? Support.FREE : probe.face(x, y, z, normal, planned);
                if (contact == Support.UNKNOWN) {
                    unknown.add(entry.getKey());
                    if (face != null) uncertain.add(v);
                } else if (contact == Support.SOLID && planned == null) solid.add(entry.getKey());
                else if (contact == Support.FREE && face != null) invalid.add(v);
            }
            return true;
        }

        public Anchors result() {
            if (entries.hasNext()) throw new IllegalStateException("支撑尚未采集完成");
            return new Anchors(solid,unknown,invalid,uncertain);
        }
    }

    public static Result analyze(Map<Long, Voxel> touched, Anchors anchors) {
        int components = 0, largest = 0, isolated = 0, floating = 0, unknown = 0;
        Set<Long> visited = new HashSet<>();
        ArrayDeque<Voxel> queue = new ArrayDeque<>();
        List<Voxel> examples = new ArrayList<>();
        Direction[] directions = Direction.values();
        for (var entry : touched.entrySet()) {
            if (VoxelWorld.isAir(entry.getValue()) || !visited.add(entry.getKey())) continue;
            int size = 0;
            boolean solid = false, uncertain = false;
            queue.add(entry.getValue());
            while (!queue.isEmpty()) {
                Voxel v = queue.removeFirst();
                size++;
                long key = VoxelWorld.key(v.x(), v.y(), v.z());
                solid |= anchors.solid().contains(key);
                uncertain |= anchors.unknown().contains(key);
                for (Direction d : directions) {
                    long neighbor = VoxelWorld.key(v.x() + d.getStepX(), v.y() + d.getStepY(), v.z() + d.getStepZ());
                    Voxel n = touched.get(neighbor);
                    if (n != null && !VoxelWorld.isAir(n) && visited.add(neighbor)) queue.add(n);
                }
            }
            components++;
            largest = Math.max(largest, size);
            if (size == 1) isolated++;
            if (!solid && uncertain) unknown += size;
            if (!solid && !uncertain) {
                floating += size;
                if (examples.size() < 3) examples.add(entry.getValue());
            }
        }
        return new Result(components, largest, isolated, floating,
                Math.max(unknown, anchors.unknownAttachments().size()), anchors.invalidAttachments().size(), examples);
    }

    public static JsonArray samples(List<Voxel> voxels) {
        JsonArray result = new JsonArray();
        for (Voxel v : voxels) {
            if (result.size() == 3) break;
            result.add(Json.GSON.toJsonTree(new int[]{v.x(), v.y(), v.z()}));
        }
        return result;
    }
}
