package baocup.builder.agent;

import baocup.builder.agent.VoxelWorld.Voxel;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.*;

/** 以整数站位表示双脚位置，半砖用实际表面高度。只读碰撞体，不移动玩家或改变世界。 */
public final class Walkability {
    private record Stand(double feet, boolean ladder, boolean water, Direction stair, boolean door, String problem) {
        boolean valid() { return problem == null; }
        static Stand blocked(String reason) { return new Stand(0, false, false, null, false, reason); }
    }
    private static final List<String> MODES = List.of("walk","stairs","drop","jump","ladder","swim","open_door");
    private static final int JUMP_MASK = 1 << MODES.indexOf("jump");
    static final int MAX_PATH_POINTS = 400_000;
    private record Step(BlockPos previous, int length, int modes) {
        static final Step START = new Step(null,1,0);
        Step next(BlockPos from, String mode) { return new Step(from,length+1,modes | (1 << MODES.indexOf(mode))); }
    }
    private record Goal(String name, BlockPos position, String kind) {}
    private final net.minecraft.world.level.BlockGetter level;
    private final java.util.function.Predicate<BlockPos> loaded;
    private final Bounds bounds;
    private final Map<Long, Voxel> overlay;
    private final Map<BlockPos, Stand> samples = new HashMap<>();
    private final Map<String,BlockState> parsed = new HashMap<>();
    private final Map<Goal,List<BlockPos>> interactions = new HashMap<>();
    private final Set<Long> unloaded = new HashSet<>();
    private final BlockPos start;
    private final List<Goal> goals = new ArrayList<>();
    private final Map<BlockPos, Step> forward = new HashMap<>(), back = new HashMap<>();
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final double width, height;
    private final boolean doors, water, ladders, jump, full;
    private final int maxNodes;
    private boolean reverse, finished, truncated;
    private final JsonObject walkingArgs;
    private Walkability noJump;
    private int expanded;

    public Walkability(Level level, Bounds bounds, Map<Long, Voxel> overlay, JsonObject args) {
        this(level,level::isLoaded,bounds,overlay,args);
    }

    /** 已知覆盖范围的只读快照与真实世界使用同一套碰撞与往返规则。 */
    public Walkability(net.minecraft.world.level.BlockGetter level, java.util.function.Predicate<BlockPos> loaded,
                       Bounds bounds, Map<Long,Voxel> overlay, JsonObject args) {
        this.level = Objects.requireNonNull(level);
        this.loaded = Objects.requireNonNull(loaded);
        this.bounds = Objects.requireNonNull(bounds);
        this.overlay = overlay;
        this.width = Json.dbl(args, "width", 0.6);
        this.height = Json.dbl(args, "height", 1.8);
        if (!(width >= 0.2 && width <= 1 && height >= 1 && height <= 2.5)) {
            throw new IllegalArgumentException("玩家宽度范围 0.2–1，高度范围 1–2.5");
        }
        doors = Json.bool(args, "doors", true);
        water = Json.bool(args, "water", false);
        ladders = Json.bool(args, "ladders", true);
        jump = Json.bool(args, "jump", false);
        full = Json.bool(args, "includePaths", false);
        walkingArgs = jump ? args.deepCopy() : null;
        if (walkingArgs!=null) {
            walkingArgs.addProperty("jump",false);
            walkingArgs.addProperty("includePaths",false);
        }
        maxNodes = Math.min(200_000, Math.max(1, Json.integer(args, "maxNodes", 50_000)));
        start = point(args.get("start"));
        JsonArray targets = args.getAsJsonArray("targets");
        if (targets == null || targets.isEmpty() || targets.size() > 128) throw new IllegalArgumentException("需要 1–128 个必达点");
        for (JsonElement e : targets) {
            JsonObject obj = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            String kind = Json.str(obj, "kind", "stand");
            if (!Set.of("stand", "bed", "chest", "crafting_table", "furnace", "exempt").contains(kind)) {
                throw new IllegalArgumentException("未知交互类型 " + kind);
            }
            goals.add(new Goal(Json.str(obj, "name", "target-" + (goals.size() + 1)),
                    point(e.isJsonObject() ? obj.get("pos") : e), kind));
        }
        if (stand(start).valid()) {
            forward.put(start, Step.START);
            queue.add(start);
        } else finished = true;
    }

    private BlockPos point(JsonElement input) {
        int[] p = Json.GSON.fromJson(input, int[].class);
        if (p == null || p.length != 3 || !bounds.contains(p[0], p[1], p[2])) {
            throw new IllegalArgumentException("站位需要项目范围内的 [x,y,z]");
        }
        return new BlockPos(p[0], p[1], p[2]);
    }

    private BlockState state(BlockPos p) {
        if (!loaded.test(p)) {
            unloaded.add((long) (p.getX() >> 4) << 32 | (p.getZ() >> 4) & 0xffffffffL);
            return null;
        }
        Voxel planned = overlay.get(VoxelWorld.key(p.getX(), p.getY(), p.getZ()));
        return planned == null ? level.getBlockState(p) : parsed.computeIfAbsent(planned.fullState(),BlockStates::parse);
    }

    private Stand stand(BlockPos p) { return samples.computeIfAbsent(p, this::inspect); }

    private Stand inspect(BlockPos p) {
        if (!bounds.contains(p.getX(), p.getY(), p.getZ())) return Stand.blocked("OUTSIDE");
        BlockPos floor = p.below();
        BlockState support = state(floor), feetBlock = state(p);
        if (support == null || feetBlock == null) return Stand.blocked("UNLOADED");
        boolean ladder = ladders && feetBlock.is(BlockTags.CLIMBABLE);
        boolean swimming = water && feetBlock.getFluidState().is(FluidTags.WATER);
        double top = 0;
        Direction stair = null;
        if (support.getBlock() instanceof StairBlock && support.getValue(StairBlock.HALF)==Half.BOTTOM) {
            stair = support.getValue(StairBlock.FACING);
        }
        for (AABB box : support.getCollisionShape(level, floor).toAabbs()) {
            if (center(box)) top = Math.max(top, box.maxY);
        }
        if (top > 1.001) return Stand.blocked("FENCE");
        if (top <= 0 && !ladder && !swimming) return Stand.blocked("NO_FLOOR");
        if (danger(support)) return Stand.blocked("HAZARD");
        double feet = top == 0 ? p.getY() : floor.getY() + top;
        boolean door = false;
        for (int y = (int) Math.floor(feet); y < feet + height - 1e-6; y++) {
            BlockPos at = new BlockPos(p.getX(), y, p.getZ());
            BlockState s = state(at);
            if (s == null) return Stand.blocked("UNLOADED");
            if (danger(s)) return Stand.blocked("HAZARD");
            if (!water && s.getFluidState().is(FluidTags.WATER) && !s.isSolidRender(level, at)
                    && s.getCollisionShape(level, at).isEmpty()) return Stand.blocked("WATER");
            if (s.getBlock() instanceof DoorBlock d) {
                if (!s.getValue(DoorBlock.OPEN) && (!doors || !d.type().canOpenByHand())) return Stand.blocked("DOOR");
                door = true;
                s = s.setValue(DoorBlock.OPEN, true);
            }
            for (AABB box : s.getCollisionShape(level, at).toAabbs()) {
                if (center(box) && box.maxY + y > feet + 1e-6 && box.minY + y < feet + height - 1e-6) {
                    return Stand.blocked(y > p.getY() ? "HEADROOM" : "BLOCKED");
                }
            }
        }
        return new Stand(feet, ladder, swimming, stair, door, null);
    }

    private boolean center(AABB box) {
        double half = width / 2;
        return box.maxX > 0.5 - half && box.minX < 0.5 + half
                && box.maxZ > 0.5 - half && box.minZ < 0.5 + half;
    }

    private static boolean danger(BlockState state) {
        return state.getFluidState().is(FluidTags.LAVA) || state.is(BlockTags.FIRE)
                || state.is(net.minecraft.world.level.block.Blocks.CACTUS)
                || state.is(net.minecraft.world.level.block.Blocks.SWEET_BERRY_BUSH)
                || state.is(net.minecraft.world.level.block.Blocks.WITHER_ROSE)
                || state.getBlock() instanceof net.minecraft.world.level.block.CampfireBlock
                    && state.getValue(net.minecraft.world.level.block.CampfireBlock.LIT)
                || state.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                || state.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW);
    }

    /** 门扇开启后仍占据格子的一侧，不能沿门扇法线从被挡住的边穿过。 */
    private boolean doorEdge(BlockPos pos, int dx, int dz) {
        BlockState s = state(pos);
        if (s == null) return false;
        if (!(s.getBlock() instanceof DoorBlock)) return true;
        for (AABB box : s.setValue(DoorBlock.OPEN,true).getCollisionShape(level,pos).toAabbs()) {
            if (dx<0 && box.minX<EPSILON && box.maxX<0.5 || dx>0 && box.maxX>1-EPSILON && box.minX>0.5
                    || dz<0 && box.minZ<EPSILON && box.maxZ<0.5 || dz>0 && box.maxZ>1-EPSILON && box.minZ>0.5) {
                return false;
            }
        }
        return true;
    }
    private static final double EPSILON = 1e-6;

    private boolean headroom(BlockPos lower, double bottom, double top) {
        for (int y = (int) Math.floor(bottom); y < top - 1e-6; y++) {
            BlockPos at = new BlockPos(lower.getX(), y, lower.getZ());
            BlockState state = state(at);
            if (state == null) return false;
            for (AABB box : state.getCollisionShape(level, at).toAabbs()) {
                if (center(box) && y + box.minY < top - 1e-6 && y + box.maxY > bottom + 1e-6) return false;
            }
        }
        return true;
    }

    private String movement(BlockPos from, BlockPos to) {
        Stand a = stand(from), b = stand(to);
        if (!a.valid() || !b.valid()) return null;
        double rise = b.feet - a.feet;
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (Math.abs(rise) > 1.001) return null;
        if (dx == 0 && dz == 0) {
            if (a.ladder && b.ladder) return "ladder";
            if (a.water && b.water) return "swim";
            return null;
        }
        if (Math.abs(dx) + Math.abs(dz) != 1) return null;
        BlockPos lower = rise > 0 ? from : to;
        if (Math.abs(rise) > 0.01 && !headroom(lower, Math.min(a.feet, b.feet) + height,
                Math.max(a.feet, b.feet) + height)) return null;
        if (a.door || b.door) {
            if (Math.abs(rise) > 0.6 || a.door && !doorEdge(from,dx,dz) || b.door && !doorEdge(to,-dx,-dz)) return null;
            return "open_door";
        }
        if (a.ladder || b.ladder) return "ladder";
        if (a.water || b.water) return "swim";
        if (rise > 0.601) {
            if (b.stair != null && b.stair.getStepX() == dx && b.stair.getStepZ() == dz) return "stairs";
            return jump && headroom(from, a.feet + height, a.feet + height + 1.25) ? "jump" : null;
        }
        if (rise < -0.601) return a.stair == null ? "drop" : "stairs";
        return "walk";
    }

    /** 项目接口要求相邻站位可以双向穿越，不能用绕路连通替代。 */
    public static String crossing(Level level, Bounds bounds, int[] from, int[] to, int maxStep) {
        JsonObject args = new JsonObject();
        args.add("start", Json.GSON.toJsonTree(from));
        args.add("targets", Json.GSON.toJsonTree(new int[][] {to}));
        Walkability w = new Walkability(level, bounds, Map.of(), args);
        BlockPos a = w.start, b = w.goals.getFirst().position;
        Stand s = w.stand(a), t = w.stand(b);
        if (!w.unloaded.isEmpty()) return "INCOMPLETE";
        if (!s.valid() || !t.valid()) return "GAP";
        if (Math.abs(s.feet - t.feet) > maxStep + 0.001) return "HEIGHT";
        boolean pass = w.movement(a, b) != null && w.movement(b, a) != null;
        return !w.unloaded.isEmpty() ? "INCOMPLETE" : pass ? "PASS" : "BLOCKED";
    }

    private void visit(BlockPos from, BlockPos to) {
        Map<BlockPos, Step> reached = reverse ? back : forward;
        if (reached.containsKey(to) || !bounds.contains(to.getX(), to.getY(), to.getZ())) return;
        String mode = reverse ? movement(to, from) : movement(from, to);
        if (mode == null) return;
        if (reached.size() >= maxNodes) { truncated = true; return; }
        reached.put(to, reached.get(from).next(from,mode));
        queue.addLast(to);
    }

    /** 每次只扩展一小批节点。倒向遍历的是反向边，避免把只能下跳的路线当作往返。 */
    public boolean advance(long deadline) {
        int visited = 0;
        while (!finished && (visited++ == 0 || System.nanoTime() < deadline)) {
            if (queue.isEmpty() || ++expanded % 64 == 0 && allReached(reverse ? back : forward)) {
                if (reverse) { finished = true; break; }
                reverse = true;
                queue.clear();
                queue.add(start);
                back.put(start, Step.START);
                continue;
            }
            BlockPos p = queue.removeFirst();
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos neighbor = p.relative(d);
                visit(p, neighbor);
                visit(p, neighbor.above());
                visit(p, neighbor.below());
            }
            if (stand(p).ladder || stand(p).water) {
                visit(p, p.above());
                visit(p, p.below());
            }
        }
        if (!finished) return false;
        // 最短路用到了跳跃不代表没有可步行的绕行路径。只在确实用到跳跃时复核。
        if (jump && noJump==null) {
            for (Goal goal : goals) {
                if (goal.kind.equals("exempt")) continue;
                BlockPos end = reachable(goal);
                if (end != null && ((forward.get(end).modes | back.get(end).modes) & JUMP_MASK)!=0) {
                    noJump = new Walkability(level,loaded,bounds,overlay,walkingArgs);
                    break;
                }
            }
        }
        return noJump==null || noJump.advance(deadline);
    }

    private BlockPos reachable(Goal goal) {
        return neighbors(goal).stream().filter(p -> forward.containsKey(p) && back.containsKey(p)).findFirst().orElse(null);
    }

    private boolean allReached(Map<BlockPos, Step> visited) {
        for (Goal goal : goals) {
            if (goal.kind.equals("exempt")) continue;
            if (goal.kind.equals("stand")) {
                if (!visited.containsKey(goal.position)) return false;
            } else if (neighbors(goal).stream().noneMatch(p -> visited.containsKey(p)
                    && (!reverse || forward.containsKey(p)))) return false;
        }
        return true;
    }

    private List<BlockPos> neighbors(Goal goal) {
        if (goal.kind.equals("stand")) return List.of(goal.position);
        return interactions.computeIfAbsent(goal,this::interactionPositions);
    }

    private List<BlockPos> interactionPositions(Goal goal) {
        List<BlockPos> result = new ArrayList<>();
        boolean bed = goal.kind.equals("bed");
        List<BlockPos> parts = new ArrayList<>();
        parts.add(goal.position);
        BlockState target = state(goal.position);
        if (bed && target != null && target.getBlock() instanceof BedBlock) {
            parts.add(goal.position.relative(BedBlock.getConnectedDirection(target)));
        }
        for (BlockPos part : parts) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                var side = part.relative(d);
                if (parts.contains(side)) continue;
                // 地毯和半砖会改变脚底标高。双层熔炉上层可从低一格的同一走道操作。
                for (int dy : new int[]{0,1,-1}) {
                    BlockPos candidate = side.above(dy);
                    Stand s = stand(candidate);
                    if (!s.valid() || s.ladder || s.water || s.feet > part.getY()+0.6
                            || s.feet < part.getY()-(bed ? 0.6 : 1.1)) continue;
                    BlockState floor = state(candidate.below());
                    if (bed && (floor == null || floor.getBlock() instanceof BedBlock)) continue;
                    if (s.door && !doorEdge(candidate,-d.getStepX(),-d.getStepZ())) continue;
                    result.add(candidate);
                }
            }
        }
        return result;
    }

    private String interaction(Goal goal) {
        if (goal.kind.equals("stand")) return null;
        BlockState s = state(goal.position);
        if (s == null) return "UNLOADED";
        String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
        if (!id.equals(goal.kind) && !id.endsWith("_" + goal.kind)) return "MISSING_INTERACTION";
        if (goal.kind.equals("bed")) {
            if (!(s.getBlock() instanceof BedBlock)) return "MISSING_INTERACTION";
            BlockState other = state(goal.position.relative(BedBlock.getConnectedDirection(s)));
            if (other == null) return "UNLOADED";
            if (other.getBlock() != s.getBlock() || other.getValue(BedBlock.PART)==s.getValue(BedBlock.PART)
                    || other.getValue(BedBlock.FACING)!=s.getValue(BedBlock.FACING)) return "INCOMPLETE_BED";
        }
        if (goal.kind.equals("chest")) {
            BlockPos lid = goal.position.above();
            BlockState above = state(lid);
            if (above == null) return "UNLOADED";
            if (!above.getCollisionShape(level, lid).isEmpty()) return "CHEST_LID_BLOCKED";
        }
        return null;
    }

    private static JsonElement xyz(BlockPos pos) {
        return Json.GSON.toJsonTree(new int[]{pos.getX(), pos.getY(), pos.getZ()});
    }

    private static void route(JsonObject item, String key, BlockPos end, Map<BlockPos, Step> map, boolean reverseOrder) {
        JsonArray path = new JsonArray();
        ArrayDeque<BlockPos> points = new ArrayDeque<>();
        for (BlockPos pos=end; pos!=null; pos=map.get(pos).previous) {
            if (reverseOrder) points.addFirst(pos);
            else points.addLast(pos);
        }
        for (BlockPos pos : points) path.add(xyz(pos));
        item.add(key,path);
    }

    private void locate(JsonObject out, Goal goal, Map<BlockPos, Step> map) {
        BlockPos target = goal.position;
        BlockPos near = map.keySet().stream().min(Comparator.comparingInt(target::distManhattan)).orElse(start);
        out.add("nearest", xyz(near));
        int dx = Integer.signum(target.getX() - near.getX()), dz = Integer.signum(target.getZ() - near.getZ());
        int dy = Integer.signum(target.getY() - near.getY());
        BlockPos next = near.offset(dx, 0, dx == 0 ? dz : 0);
        if (dx == 0 && dz == 0) next = near.offset(0, dy, 0);
        if (!stand(start).valid()) next = start;
        String reason = stand(next).problem;
        if ("HEADROOM".equals(reason)) next = next.above();
        if ("NO_FLOOR".equals(reason)) next = next.below();
        out.add("blocker", xyz(next));
        out.addProperty("reason", reason == null ? "STEP_OR_CLEARANCE" : reason);
    }

    public JsonObject report() {
        if (!finished || noJump!=null && !noJump.finished) throw new IllegalStateException("通行搜索未结束");
        JsonObject out = new JsonObject();
        JsonArray results = new JsonArray();
        int failed = 0, incomplete = 0, passed = 0, exempt = 0, pathPoints = 0;
        boolean pathsTruncated = false;
        for (Goal g : goals) {
            JsonObject item = new JsonObject();
            results.add(item);
            item.addProperty("name", g.name);
            item.add("target", xyz(g.position));
            if (g.kind.equals("exempt")) { item.addProperty("result", "EXEMPT"); exempt++; continue; }
            String problem = interaction(g);
            List<BlockPos> candidates = neighbors(g);
            BlockPos end = reachable(g);
            if (problem == null && end != null) {
                Step there = forward.get(end), backAgain = back.get(end);
                item.addProperty("outboundLength",there.length);
                item.addProperty("returnLength",backAgain.length);
                if (full && pathPoints+there.length+backAgain.length <= MAX_PATH_POINTS) {
                    route(item, "outbound", end, forward, true);
                    route(item, "return", end, back, false);
                    pathPoints += there.length+backAgain.length;
                } else if (full) {
                    item.addProperty("pathsTruncated",true);
                    pathsTruncated = true;
                }
                int bits = there.modes | backAgain.modes;
                var modes = new JsonArray();
                for (int i=0; i<MODES.size(); i++) if ((bits & (1 << i))!=0) modes.add(MODES.get(i));
                item.add("modes", modes);
                boolean usedJump = (bits & JUMP_MASK)!=0;
                item.addProperty("usesJump",usedJump);
                if (!usedJump) item.addProperty("requiresJump",false);
                else if (noJump!=null && noJump.reachable(g)!=null) {
                    item.addProperty("requiresJump",false);
                    item.addProperty("jumpRequirement","OPTIONAL");
                } else if (noJump==null || noJump.truncated || !noJump.unloaded.isEmpty()) {
                    item.addProperty("jumpRequirement","UNKNOWN");
                } else {
                    item.addProperty("requiresJump",true);
                    item.addProperty("jumpRequirement","REQUIRED");
                }
                item.addProperty("result", "PASS");
                passed++;
            } else {
                boolean oneWay = candidates.stream().anyMatch(forward::containsKey)
                        != candidates.stream().anyMatch(back::containsKey);
                if (problem != null) {
                    item.add("blocker", xyz("CHEST_LID_BLOCKED".equals(problem) ? g.position.above() : g.position));
                    item.addProperty("reason", problem);
                } else {
                    locate(item, g, candidates.stream().anyMatch(forward::containsKey) ? back : forward);
                }
                item.addProperty("oneWay", oneWay);
                boolean unknown = "UNLOADED".equals(problem) || problem == null && (!unloaded.isEmpty() || truncated);
                item.addProperty("result", unknown ? "INCOMPLETE" : "FAIL");
                if (unknown) incomplete++; else failed++;
            }
        }
        String result = failed > 0 ? "FAIL" : incomplete > 0 || passed == 0 || truncated || pathsTruncated ? "INCOMPLETE" : "PASS";
        out.addProperty("result", result);
        out.addProperty("pass", "PASS".equals(result));
        out.addProperty("checked", passed + failed + incomplete);
        out.addProperty("failedRoutes", failed);
        out.addProperty("incompleteRoutes", incomplete);
        out.addProperty("exempt", exempt);
        out.addProperty("visited", forward.size() + back.size());
        out.addProperty("unloadedChunks", unloaded.size());
        out.addProperty("truncated", truncated || pathsTruncated);
        if (pathsTruncated) {
            out.addProperty("pathsTruncated",true);
            out.addProperty("next","split_targets");
        }
        if (noJump!=null) {
            out.addProperty("walkOnlyVisited",noJump.forward.size()+noJump.back.size());
            out.addProperty("walkOnlyTruncated",noJump.truncated);
            out.addProperty("walkOnlyUnloadedChunks",noJump.unloaded.size());
        }
        out.add("routes", results);
        return out;
    }
}
