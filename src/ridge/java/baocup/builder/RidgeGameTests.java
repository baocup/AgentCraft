package baocup.builder;

import baocup.builder.agent.*;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.EmptyBlockGetter;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** 按实测 ID 和同 ID 的设计属性回放。仅显式启用，测试夹具不随发行包分发。 */
@GameTestHolder(BuilderMod.MODID)
@PrefixGameTestTemplate(false)
public final class RidgeGameTests {
    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void recordedRidge(GameTestHelper helper) throws IOException {
        Path folder = Path.of("../reports/builder");
        var observed = new ArrayList<Bounds>();
        var preview = new ArrayList<Placement>();
        var overlay = new HashMap<Long,VoxelWorld.Voxel>();
        JsonArray furniture = new JsonArray();
        int previewOnly = 0;
        try (var rows = Files.newBufferedReader(folder.resolve("ridge.tsv"))) {
            String row;
            while ((row = rows.readLine()) != null) {
                String[] t = row.split("\\t",-1);
                if (t[0].equals("box")) {
                    observed.add(Bounds.fromArray(Arrays.stream(t).skip(1).mapToInt(Integer::parseInt).toArray()));
                    continue;
                }
                var p = new Placement(Integer.parseInt(t[1]),Integer.parseInt(t[2]),Integer.parseInt(t[3]),t[4],t[5]);
                if (t[0].equals("relief")) previewOnly++;
                p.sampledWorld = t[0].equals("world") || t[0].equals("terrain") || t[0].equals("relief");
                preview.add(p);
                if (t[0].equals("world") || t[0].equals("built")) {
                    overlay.put(p.key(), new VoxelWorld.Voxel(p.x,p.y,p.z,p.block,p.state));
                    String kind = p.block.substring(p.block.indexOf(':')+1);
                    if (kind.endsWith("_bed") && p.state.contains("part=foot")) kind = "bed";
                    if (Set.of("bed","crafting_table","furnace","chest").contains(kind)) {
                        JsonObject target = new JsonObject();
                        target.addProperty("kind",kind);
                        target.addProperty("name",kind+"-"+furniture.size());
                        target.add("pos",Json.GSON.toJsonTree(new int[]{p.x,p.y,p.z}));
                        furniture.add(target);
                    }
                }
            }
        }
        helper.assertTrue(!overlay.isEmpty() && observed.size()==3,"fixture missing");
        Bounds bounds = new Bounds(-270,58,-408,-60,218,-96);
        var args = Json.GSON.fromJson("""
            {start:[-155,70,-99],targets:[[-155,117,-160],[-161,179,-298]],includePaths:true,maxNodes:200000}
            """,JsonObject.class);
        JsonObject result = new JsonObject();
        for (boolean jump : new boolean[]{false,true}) {
            args.addProperty("jump",jump);
            var walk = new Walkability(EmptyBlockGetter.INSTANCE,
                    p -> observed.stream().anyMatch(b -> b.contains(p.getX(),p.getY(),p.getZ())),bounds,overlay,args);
            walk.advance(Long.MAX_VALUE);
            JsonObject report = walk.report();
            result.add(jump ? "jump" : "walk",report);
            helper.assertTrue(report.get("pass").getAsBoolean() && report.get("checked").getAsInt()==2,
                    "gate / observation deck unreachable");
            JsonObject deck = report.getAsJsonArray("routes").get(1).getAsJsonObject();
            for (String key : List.of("outbound","return")) {
                JsonArray path = deck.getAsJsonArray(key);
                for (int[] pos : List.of(new int[]{-155,70,-99},new int[]{-155,117,-160},
                        new int[]{-155,121,-225},new int[]{-161,179,-298})) {
                    helper.assertTrue(path.contains(Json.GSON.toJsonTree(pos)),"missing crossing "+key+Arrays.toString(pos));
                }
            }
            helper.assertTrue(!deck.get("requiresJump").getAsBoolean()
                    && (!jump || deck.get("usesJump").getAsBoolean()),"跳跃可选，绕行路径存在");
        }
        Files.writeString(folder.resolve("ridge-access.json"),Json.PRETTY.toJson(result));
        args.addProperty("includePaths",false);
        args.addProperty("jump",false);
        args.add("targets",furniture);
        var use = new Walkability(EmptyBlockGetter.INSTANCE,
                p -> observed.stream().anyMatch(b -> b.contains(p.getX(),p.getY(),p.getZ())),bounds,overlay,args);
        use.advance(Long.MAX_VALUE);
        var interactions = use.report();
        helper.assertTrue(interactions.get("checked").getAsInt()==82 && furniture.size()==82
                && interactions.get("pass").getAsBoolean(),"unreachable furniture");
        Files.writeString(folder.resolve("ridge-interactions.json"),Json.PRETTY.toJson(interactions));
        var poses = List.of(
            CameraPose.lookingAt("overview","远景",-255,256,81,-155,121,-219,"山城与山路"),
            CameraPose.lookingAt("entry","入口",-155,124,-136,-155,128,-186,"门洞"),
            CameraPose.lookingAt("court","庭院",-188,165,-218,-158,143,-266,"水庭"),
            CameraPose.lookingAt("ridge","山脊",-335,228,-388,-155,150,-264,"观景层"));
        poses.get(0).orthographic = true;
        poses.get(0).orthoWidth = 245;
        poses.get(1).fov = 75;
        poses.get(3).orthographic = true;
        poses.get(3).orthoWidth = 147;
        for (var pose : poses) pose.groundGrid = false;
        var batch = VisualInspection.capture("ridge",7,bounds,preview,poses,folder.resolve("ridge"),
                1280,800,"ridge",true,(int)preview.stream().filter(p -> p.sampledWorld).count(),0);
        helper.assertTrue(batch.views.size()==4 && batch.views.values().stream().allMatch(
                frame -> frame.placeholderPixels == 0 && frame.blockPixels > 0),"missing views");
        Files.writeString(folder.resolve("ridge-views.txt"),"离线回放，含读回范围外的计划方块和按高程补绘的 "
                +previewOnly+" 格坡面，未用于通行检查。\n"+batch.localReport);
        helper.succeed();
    }
}
