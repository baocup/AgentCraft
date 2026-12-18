package baocup.builder.client;

import baocup.builder.agent.BlockStates;
import baocup.builder.agent.CommitProtocol;
import baocup.builder.agent.Placement;
import baocup.builder.agent.PreviewIndex;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.*;

/** 先保证各列最上层覆盖，再按邻列高差补齐崖壁和树冠下方。预算不足时如实标注。 */
public final class TerrainCapture {
    private final Level level;
    final Bounds box;
    private final int budget;
    private final int[] heights;
    private final int[] depths;
    private final int nx;
    private int index, layer, loaded, unloaded, reads, maxLayer;
    private boolean truncated, indexed, partialProject;
    private int depthIndex, projectCursor, extraReads, extraBlocks, missingArchives, activeWrites, missingProject;
    private String projectSnapshot = "";
    private long[] offsets = new long[0];
    private final BitSet deeper = new BitSet();
    private final Set<String> chunks = new LinkedHashSet<>();
    final List<Placement> blocks = new ArrayList<>();

    public TerrainCapture(Level level, Bounds area, int budget) {
        this.level = Objects.requireNonNull(level);
        this.box = area.copy();
        this.budget = budget;
        if (area.sizeXLong() > 1_000_000L / area.sizeZLong()) throw new IllegalArgumentException("预览范围过大，请分区取景");
        nx = area.sizeX();
        heights = new int[nx * area.sizeZ()];
        depths = new int[heights.length];
        Arrays.fill(heights, Integer.MIN_VALUE);
    }

    public void project(JsonObject result) {
        if (index!=0 || layer!=0 || indexed) throw new IllegalStateException("采样已开始");
        offsets = PreviewIndex.decode(box,result,budget);
        projectSnapshot = Json.str(result,"projectSnapshot","");
        missingArchives = Json.integer(result,"missingArchives",0);
        activeWrites = Json.integer(result,"activeWrites",0);
        partialProject = Json.bool(result,"truncated",false);
        indexed = true;
    }

    public boolean advance(long deadline) {
        while (System.nanoTime() < deadline) {
            if (layer>0) {
                index = deeper.nextSetBit(index);
                if (index<0) index=heights.length;
            }
            if (index == heights.length) {
                if (layer == 0 && !calculateDepth(deadline)) return false;
                if (layer >= maxLayer) return supplement(deadline);
                layer++;
                index = 0;
                continue;
            }
            int i = index++;
            if (layer>0 && layer>=depths[i]) deeper.clear(i);
            int x = box.x1 + i%nx, z = box.z1 + i/nx;
            if (layer > depths[i]) continue;
            if (layer == 0) {
                if (!level.isLoaded(new BlockPos(x,box.y1,z))) {
                    unloaded++;
                    chunks.add((x >> 4)+","+(z >> 4));
                    continue;
                }
                loaded++;
                heights[i] = level.getHeight(Heightmap.Types.WORLD_SURFACE,x,z)-1;
            }
            if (heights[i] == Integer.MIN_VALUE) continue;
            int y = heights[i] - layer;
            if (y < level.getMinBuildHeight()) continue;
            if (blocks.size() >= budget || reads >= budget*8L) { truncated = true; return true; }
            var pos = new BlockPos(x,y,z);
            if (!level.isLoaded(pos)) {
                unloaded++;
                loaded--;
                heights[i] = Integer.MIN_VALUE;
                chunks.add((x >> 4)+","+(z >> 4));
                continue;
            }
            var state = level.getBlockState(pos);
            reads++;
            if (state.isAir()) continue;
            if (layer == 0 && (state.is(net.minecraft.tags.BlockTags.LEAVES)
                    || state.is(net.minecraft.tags.BlockTags.LOGS))) depths[i] = 24;
            Placement block = new CommitProtocol.Entry(x,y,z,BlockStates.full(state)).placement();
            block.sampledWorld = true;
            blocks.add(block);
        }
        return false;
    }

    private boolean calculateDepth(long deadline) {
        while (depthIndex<heights.length) {
            if (System.nanoTime()>=deadline) return false;
            int i = depthIndex++;
            int y = heights[i];
            if (y == Integer.MIN_VALUE) continue;
            int low = y-1;
            if (i % nx != 0 && heights[i-1] != Integer.MIN_VALUE) low = Math.min(low,heights[i-1]);
            if (i % nx != nx-1 && heights[i+1] != Integer.MIN_VALUE) low = Math.min(low,heights[i+1]);
            if (i >= nx && heights[i-nx] != Integer.MIN_VALUE) low = Math.min(low,heights[i-nx]);
            if (i+nx < heights.length && heights[i+nx] != Integer.MIN_VALUE) low = Math.min(low,heights[i+nx]);
            depths[i] = Math.max(depths[i],Math.min(y - level.getMinBuildHeight(),y-low+1));
            if (depths[i]>0) deeper.set(i);
            maxLayer = Math.max(maxLayer,depths[i]);
        }
        return true;
    }

    // 已经从地表采过的格不重复读取。位于屋顶下方的楼板、楼梯和家具只从当前世界取样。
    private boolean supplement(long deadline) {
        while (projectCursor<offsets.length) {
            if (System.nanoTime()>=deadline) return false;
            long offset = offsets[projectCursor];
            int column = (int)(offset / box.sizeY()), y = box.y1 + (int)(offset % box.sizeY());
            int top = heights[column];
            if (top==Integer.MIN_VALUE) { missingProject++; projectCursor++; continue; }
            if (y<=top && y>=top-depths[column]) { projectCursor++; continue; }
            if (blocks.size()>=budget || reads>=budget*8L) { truncated = true; return true; }
            projectCursor++;
            int x = box.x1 + column%nx, z = box.z1 + column/nx;
            var pos = new BlockPos(x,y,z);
            if (!level.isLoaded(pos)) {
                heights[column] = Integer.MIN_VALUE;
                unloaded++;
                loaded--;
                missingProject++;
                chunks.add((x >> 4)+","+(z >> 4));
                continue;
            }
            reads++;
            extraReads++;
            var state = level.getBlockState(pos);
            if (!state.isAir()) {
                Placement block = new CommitProtocol.Entry(x,y,z,BlockStates.full(state)).placement();
                block.sampledWorld = true;
                blocks.add(block);
                extraBlocks++;
            }
        }
        return true;
    }

    int unloaded() { return unloaded; }

    public void describe(JsonObject out) {
        out.addProperty("sampledColumns",loaded);
        out.addProperty("unloadedColumns",unloaded);
        out.addProperty("requestedColumns",heights.length);
        out.addProperty("reads",reads);
        if (indexed) {
            out.addProperty("projectSnapshot",projectSnapshot);
            out.addProperty("projectPositions",offsets.length);
            out.addProperty("projectChecked",projectCursor-missingProject);
            out.addProperty("projectExtraReads",extraReads);
            out.addProperty("projectExtraBlocks",extraBlocks);
            out.addProperty("missingArchives",missingArchives);
            out.addProperty("activeWrites",activeWrites);
        }
        out.addProperty("truncated",truncated || partialProject);
        out.addProperty("coverage",loaded / (double) heights.length);
        out.add("missingChunks",Json.GSON.toJsonTree(chunks));
        out.add("terrainBounds",Json.GSON.toJsonTree(box.toArray()));
        boolean incomplete = truncated || partialProject || unloaded>0 || missingArchives>0 || activeWrites>0;
        out.addProperty("degraded",incomplete || Json.bool(out,"degraded",false));
        if (out.has("cameras")) for (var entry : out.getAsJsonArray("cameras")) {
            JsonObject info = entry.getAsJsonObject();
            info.addProperty("sampleCoverage",loaded / (double) heights.length);
            info.addProperty("unloadedColumns",unloaded);
            info.addProperty("truncated",truncated || partialProject);
            info.addProperty("degraded",incomplete || Json.bool(info,"degraded",false));
        }
    }
}
