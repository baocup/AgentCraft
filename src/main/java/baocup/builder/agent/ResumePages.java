package baocup.builder.agent;

import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

import java.util.*;

/** 每名访问者每任务最多一个固定快照。切换版本、权限或范围后旧游标不可用。 */
public final class ResumePages {
    public record Scope(String player, String world, String task, String region, int head, int version,
                        String mode, String permission, String bounds) {}
    public record Snapshot(List<Placement> blocks, String source, int scanned, int unloaded, boolean truncated) {
        public Snapshot { blocks = List.copyOf(blocks); }
    }

    /** 真实世界回退必须扫描整列。按 tick 让出执行权，预算不足时禁止换入草稿。 */
    public static final class WorldScan {
        private final ServerLevel level;
        private final Bounds box;
        private final int max;
        private final List<Placement> matches = new ArrayList<>();
        private final Map<net.minecraft.world.level.block.state.BlockState,String> states = new HashMap<>();
        private final BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
        private int x, y, z, scanned, unloaded, cells;

        public WorldScan(ServerLevel level, Bounds box, int max) {
            this.level = level;
            this.box = box;
            this.max = max;
            x = box.x1;
            y = box.y1;
            z = box.z1;
        }

        public Snapshot advance(long deadline) {
            while (x <= box.x2) {
                if (System.nanoTime() >= deadline) return null;
                if (cells >= max || y==box.y1 && scanned+unloaded>=max) {
                    return new Snapshot(matches,"world",scanned,unloaded,true);
                }
                position.set(x,y,z);
                if (!level.isLoaded(position)) {
                    unloaded++;
                    nextColumn();
                    continue;
                }
                var state = level.getBlockState(position);
                cells++;
                if (!state.isAir()) {
                    matches.add(new CommitProtocol.Entry(x,y,z,states.computeIfAbsent(state,BlockStates::full)).placement());
                }
                if (++y > box.y2) {
                    scanned++;
                    nextColumn();
                }
            }
            return new Snapshot(matches,"world",scanned,unloaded,false);
        }

        private void nextColumn() {
            y = box.y1;
            if (++z > box.z2) { x++; z=box.z1; }
        }

        public int reads() { return cells; }
    }
    private record Page(Scope scope, Snapshot snapshot, String cursor, int offset, long expires) {}
    private final Map<String, Page> pages = new HashMap<>();

    public void clear() { pages.clear(); }
    public void expire(long now) { pages.values().removeIf(p -> now >= p.expires()); }

    public void read(Scope scope, Bounds bounds, JsonObject args, JsonObject out,
                     java.util.function.Supplier<Snapshot> loader) {
        long now = System.currentTimeMillis();
        expire(now);
        int limit = Math.max(1, Math.min(8192, Json.integer(args, "limit", 4096)));
        int offset = Json.integer(args, "offset", 0);
        String key = scope.player() + "|" + scope.task();
        Snapshot snapshot;
        if (offset == 0 && !args.has("cursor")) {
            pages.remove(key);
            snapshot = loader.get();
        } else {
            Page page = pages.get(key);
            if (page == null || !page.scope().equals(scope) || page.offset() != offset
                    || !page.cursor().equals(Json.str(args, "cursor", ""))) {
                throw new IllegalArgumentException("恢复游标失效，任务、版本、模式或边界已变化");
            }
            snapshot = page.snapshot();
        }
        int total = snapshot.blocks().size(), end = Math.min(total, offset + limit);
        JsonArray blocks = new JsonArray();
        for (int i = offset; i < end; i++) {
            Placement p = snapshot.blocks().get(i);
            JsonArray row = new JsonArray();
            row.add(p.x); row.add(p.y); row.add(p.z); row.add(p.fullState());
            blocks.add(row);
        }
        out.addProperty("source", snapshot.source());
        out.addProperty("mode", scope.mode());
        out.addProperty("scannedColumns", snapshot.scanned());
        out.addProperty("unloadedColumns", snapshot.unloaded());
        out.addProperty("truncated", snapshot.truncated());
        out.addProperty("headVersion", scope.head());
        out.addProperty("version", scope.version());
        out.addProperty("regionId", scope.region());
        out.addProperty("total", total);
        out.addProperty("offset", offset);
        out.addProperty("count", end - offset);
        out.addProperty("nextOffset", end);
        out.addProperty("hasMore", end < total);
        out.add("bounds", Json.GSON.toJsonTree(bounds.toArray()));
        out.add("blocks", blocks);
        if (end < total && !snapshot.truncated() && snapshot.unloaded() == 0) {
            String token = UUID.randomUUID().toString();
            pages.put(key, new Page(scope, snapshot, token, end, now + 120_000));
            out.addProperty("nextCursor", token);
        } else pages.remove(key);
    }
}
