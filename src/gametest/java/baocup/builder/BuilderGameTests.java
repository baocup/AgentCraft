package baocup.builder;

import baocup.builder.agent.*;
import baocup.builder.agent.component.Components;
import baocup.builder.agent.component.ComponentContext;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import java.util.Map;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder(BuilderMod.MODID)
@PrefixGameTestTemplate(false)
public final class BuilderGameTests {
    @GameTest(template = "empty")
    public static void voxelChanges(GameTestHelper helper) {
        VoxelWorld world = new VoxelWorld(new Bounds(0, 0, 0, 2, 10, 2));
        var writes = new VoxelWorld.WriteResult();
        world.write(writes, 0, 1, 0, "stone", "", false);
        long revision = world.revision();
        world.write(writes, 0, 1, 0, "minecraft:stone", "", false);
        helper.assertTrue(writes.placed == 1 && revision == world.revision(), "same value changed revision");
        world.write(writes, 0, 1, 0, "minecraft:dirt", "", false);
        helper.assertTrue(revision < world.revision() && world.size() == 1, "material replacement");
        world.write(writes, 0, 1, 1, "air", "", false);
        helper.assertTrue(world.realSize() == 1 && world.size() == 2, "explicit clear");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void structure(GameTestHelper helper) {
        var world = new VoxelWorld(new Bounds(0, 0, 0, 15, 10, 15));
        var result = new VoxelWorld.WriteResult();
        world.write(result, 2, 3, 2, "stone", "", false);
        world.write(result, 2, 4, 2, "stone", "", false);
        world.write(result, 3, 3, 2, "air", "", false);
        world.write(result, 4, 3, 2, "stone", "", false);
        var touched = world.snapshot();
        var check = StructureCheck.analyze(touched, StructureCheck.anchors(touched,
                (x, y, z, side, planned) -> x == 4 ? StructureCheck.Support.UNKNOWN : StructureCheck.Support.FREE));
        helper.assertTrue(check.components() == 2 && check.floating() == 2 && check.unknown() == 1,
                "air bridge / floating two layers / unknown support");
        world.clear();
        world.write(result, 2, 3, 2, "air", "", false);
        world.write(result, 2, 3, 3, "air", "", false);
        var clear = world.snapshot();
        helper.assertTrue(StructureCheck.analyze(clear, StructureCheck.anchors(clear, null)).components() == 0,
                "air component");
        world.write(result, 20, 1, 2, "air", "", false);
        helper.assertTrue(result.rejections.size() == 1, "clear outside");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void stairs(GameTestHelper helper) {
        var box = new Bounds(0, 0, 0, 19, 15, 19);
        for (String json : java.util.List.of(
                "{from:[2,10,2],to:[6,6,2]}",
                "{from:[2,2,2],to:[10,5,5],width:1}",
                "{kind:switchback,from:[2,2,2],to:[2,7,4],width:2}",
                "{kind:switchback,from:[4,10,2],to:[2,4,2],width:2}",
                "{kind:spiral,from:[6,2,5],to:[6,10,5],cx:5,cz:5,radius:1,stepsPerTurn:8}")) {
            var world = new VoxelWorld(box);
            var args = baocup.builder.util.Json.GSON.fromJson(json, com.google.gson.JsonObject.class);
            var result = baocup.builder.agent.component.Components.build("stair", args, world, box, null, 10000, null);
            helper.assertTrue(!result.has("error") && result.get("rejected").getAsInt() == 0, json + result);
            var start = baocup.builder.util.Json.GSON.fromJson(args.get("from"), int[].class);
            var end = baocup.builder.util.Json.GSON.fromJson(args.get("to"), int[].class);
            helper.assertTrue(world.get(start[0], start[1], start[2]) != null
                    && world.get(end[0], end[1], end[2]) != null, "missing endpoint " + json);
            if (json.startsWith("{from:[2,10")) {
                helper.assertTrue(world.get(2, 10, 2).state().contains("facing=west"), "descending facing");
            }
            var overlay = new java.util.HashMap<Long, VoxelWorld.Voxel>();
            for (var v : world.all()) {
                var p = helper.absolutePos(new net.minecraft.core.BlockPos(v.x(), v.y(), v.z()));
                var voxel = new VoxelWorld.Voxel(p.getX(), p.getY(), p.getZ(), v.block(), v.state());
                overlay.put(VoxelWorld.key(p.getX(), p.getY(), p.getZ()), voxel);
            }
            var from = helper.absolutePos(new net.minecraft.core.BlockPos(start[0], start[1]+1, start[2]));
            var to = helper.absolutePos(new net.minecraft.core.BlockPos(end[0], end[1]+1, end[2]));
            var nav = new com.google.gson.JsonObject();
            nav.add("start", xyz(from));
            var targets = new com.google.gson.JsonArray();
            targets.add(xyz(to));
            nav.add("targets", targets);
            var route = new Walkability(helper.getLevel(), absoluteBounds(helper), overlay, nav);
            route.advance(Long.MAX_VALUE);
            helper.assertTrue(route.report().get("pass").getAsBoolean(), "stair walk " + json + route.report());
        }
        helper.succeed();
    }

    private static Bounds absoluteBounds(GameTestHelper helper) {
        return Bounds.of(helper.absolutePos(net.minecraft.core.BlockPos.ZERO),
                helper.absolutePos(new net.minecraft.core.BlockPos(19,15,19)));
    }

    private static com.google.gson.JsonElement xyz(net.minecraft.core.BlockPos p) {
        return baocup.builder.util.Json.GSON.toJsonTree(new int[]{p.getX(),p.getY(),p.getZ()});
    }

    @GameTest(template = "empty")
    public static void access(GameTestHelper helper) {
        var bridge = new net.minecraft.core.BlockPos(3, 4, 4);
        for (int i = 0; i <= 9; i++) helper.setBlock(bridge.offset(i,0,0), net.minecraft.world.level.block.Blocks.STONE);
        var nav = new com.google.gson.JsonObject();
        nav.add("start", xyz(helper.absolutePos(bridge.above())));
        var targets = new com.google.gson.JsonArray();
        targets.add(xyz(helper.absolutePos(bridge.offset(9,1,0))));
        nav.add("targets", targets);
        var route = new Walkability(helper.getLevel(), absoluteBounds(helper), java.util.Map.of(), nav);
        route.advance(Long.MAX_VALUE);
        helper.assertTrue(route.report().get("pass").getAsBoolean(), "intact bridge " + route.report());
        helper.setBlock(bridge.offset(4,0,0), net.minecraft.world.level.block.Blocks.AIR);
        route = new Walkability(helper.getLevel(), absoluteBounds(helper), java.util.Map.of(), nav);
        route.advance(Long.MAX_VALUE);
        helper.assertTrue("FAIL".equals(route.report().get("result").getAsString()), "broken bridge");
        helper.succeed();
    }

    @GameTest(template = "empty", skyAccess = true)
    public static void terrain(GameTestHelper h) {
        var level = h.getLevel();
        var block = new BlockPos(3, 3, 3);
        for (int i=0; i<8; i++) h.setBlock(block.offset(i,0,0), Blocks.GRASS_BLOCK);
        h.setBlock(block.offset(5,1,0), Blocks.FERN);
        h.setBlock(block.offset(1,1,0), Blocks.PINK_PETALS);
        h.setBlock(block.offset(2,1,0), Blocks.BLUE_CARPET);
        h.setBlock(block.offset(3,1,0), Blocks.OAK_LOG.defaultBlockState()
                .setValue(BlockStateProperties.AXIS, Direction.Axis.X));
        h.setBlock(block.offset(4,1,0), Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.WATERLOGGED, true));
        h.setBlock(block.above(), Blocks.LAVA);
        h.setBlock(block.offset(6,1,0), Blocks.WATER);
        h.setBlock(block.offset(7,1,0), Blocks.STONE_SLAB);
        BlockPos p = h.absolutePos(block);
        Bounds area = Bounds.of(p.below(),p.offset(7,6,0));
        JsonObject out = new JsonObject();
        TerrainSurvey.columns(level,new JsonObject(),area,out);
        var support = out.getAsJsonArray("supportY").get(0).getAsJsonArray();
        var ground = out.getAsJsonArray("groundY").get(0).getAsJsonArray();
        h.assertTrue(!support.get(5).isJsonNull() && !support.get(1).isJsonNull() && support.get(5).getAsInt() == p.getY() && support.get(1).getAsInt() == p.getY(),
                "fern / petals " + out);
        h.assertTrue(support.get(2).isJsonNull() && support.get(3).isJsonNull()
                && out.get("protectedColumns").getAsInt() == 4, "carpet / log protection " + out);
        h.assertTrue(ground.get(4).getAsInt() == p.getY()+1 && out.get("waterColumns").getAsInt() == 2
                && out.get("lavaColumns").getAsInt() == 1, "waterlogged stairs " + out);
        h.assertTrue(out.getAsJsonArray("standY").get(0).getAsJsonArray().get(7).getAsDouble() == p.getY()+1.5,
                "slab face");
        JsonObject args = Json.GSON.fromJson("{maxColumns:3}", JsonObject.class);
        int offset = 0;
        for (int i=0; i<3; i++) {
            out = new JsonObject();
            args.addProperty("offset",offset);
            TerrainSurvey.columns(level,args,area,out);
            int read = out.get("sampledColumns").getAsInt();
            offset += read;
            h.assertTrue(i == 2 ? !out.get("hasMore").getAsBoolean() : out.get("nextOffset").getAsInt() == offset,
                    "page coverage " + out);
        }
        h.assertTrue(offset == 8, "column pagination");
        out = new JsonObject();
        args = Json.GSON.fromJson("{step:1,fixedStep:true,detail:compact}",JsonObject.class);
        TerrainSurvey.survey(level,area,args,out);
        h.assertTrue(!out.has("ascii") && !out.has("sections") && out.get("actualStep").getAsInt()==1
                && out.get("coverage").getAsDouble()==1 && out.get("biomeY").getAsInt()==p.getY()+1, "compact " + out);
        args.add("bounds",Json.GSON.toJsonTree(new int[]{p.getX()-1,p.getY(),p.getZ(),p.getX(),p.getY(),p.getZ()}));
        boolean blocked = false;
        try { TerrainSurvey.resolve(area,area,args); } catch (IllegalArgumentException e) { blocked = true; }
        h.assertTrue(blocked,"alternate bounds bypass");
        h.succeed();
    }

    private static JsonObject path(GameTestHelper h, BlockPos from, BlockPos target, String kind, int budget) {
        JsonObject nav = new JsonObject();
        nav.add("start",xyz(h.absolutePos(from)));
        nav.addProperty("maxNodes",budget);
        JsonArray targets = new JsonArray();
        JsonObject goal = new JsonObject();
        goal.add("pos",xyz(h.absolutePos(target)));
        goal.addProperty("kind",kind);
        targets.add(goal);
        nav.add("targets",targets);
        Walkability route = new Walkability(h.getLevel(),absoluteBounds(h),Map.of(),nav);
        route.advance(Long.MAX_VALUE);
        return route.report();
    }

    @GameTest(template = "empty")
    public static void ladderAndFurniture(GameTestHelper h) {
        BlockPos bottom = new BlockPos(5,4,5);
        h.setBlock(bottom.below(),Blocks.STONE);
        for (int i=0;i<6;i++) {
            h.setBlock(bottom.above(i).north(),Blocks.STONE);
            h.setBlock(bottom.above(i),Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING,Direction.SOUTH));
        }
        BlockPos exit = bottom.above(6).south();
        h.setBlock(exit.below(),Blocks.STONE);
        var ok = path(h,bottom,exit,"stand",1000);
        h.assertTrue(ok.get("pass").getAsBoolean(),"open ladder " + ok);
        h.assertTrue(path(h,bottom,exit,"stand",1).get("result").getAsString().equals("INCOMPLETE"),"node budget");
        h.setBlock(exit.north(),Blocks.STONE);
        var failure = path(h,bottom,exit,"stand",1000);
        h.assertTrue(!failure.get("pass").getAsBoolean(), "sealed exit " + failure);
        h.setBlock(exit.north(),Blocks.AIR);
        h.setBlock(exit.south().below(),Blocks.STONE);
        h.setBlock(exit.south(),Blocks.CHEST);
        h.assertTrue(path(h,bottom,exit.south(),"chest",1000).get("pass").getAsBoolean(),"open chest");
        h.setBlock(exit.south().above(),Blocks.STONE);
        h.assertTrue(path(h,bottom,exit.south(),"chest",1000).toString().contains("CHEST_LID_BLOCKED"),"chest lid");
        h.succeed();
    }

    @GameTest(template = "empty", skyAccess = true)
    public static void projectCoverage(GameTestHelper h) {
        var project = new baocup.builder.memory.BuildMemory();
        project.taskId = "project";
        project.worldId = "world";
        project.resetRegions(absoluteBounds(h));
        var foreign = new baocup.builder.memory.BuildMemory();
        foreign.taskId = "other";
        foreign.worldId = "world";
        foreign.resetRegions(absoluteBounds(h));
        var blocks = new java.util.ArrayList<Placement>();
        var ids = new JsonArray();
        var seams = new JsonArray();
        JsonObject config = new JsonObject();
        config.addProperty("projectId",project.taskId);
        config.add("regions",ids);
        config.add("interfaces",seams);
        for (int i=0; i<4; i++) {
            BlockPos at = new BlockPos(3+i,3,6);
            h.setBlock(at.below(),Blocks.DIRT);
            h.setBlock(at,Blocks.STONE);
            BlockPos p = h.absolutePos(at);
            String key = "area-" + i;
            var r = new baocup.builder.memory.BuildRegion(key,"root",key,Bounds.of(p,p.above(3)));
            r.status = "DONE";
            r.progress = 100;
            r.confirmedVersion = ++project.version;
            project.safeRegions().add(r);
            JsonObject id = new JsonObject();
            id.addProperty("regionId",key);
            id.addProperty("version",r.confirmedVersion);
            ids.add(id);
            Placement b = new Placement(p.getX(),p.getY(),p.getZ(),"minecraft:stone");
            b.regionId = key;
            b.version = project.version;
            blocks.add(b);
            if (i>0) {
                JsonObject seam = new JsonObject();
                seam.addProperty("fromRegion","area-"+(i-1));
                seam.addProperty("toRegion",key);
                seam.add("from",xyz(p.west().above()));
                seam.add("to",xyz(p.above()));
                seams.add(seam);
            }
        }
        boolean[] missing = {false};
        var allTasks = Map.of(project.taskId,project,foreign.taskId,foreign);
        var reader = new ProjectReview.Reader() {
            public baocup.builder.memory.BuildMemory task(String id) {
                return allTasks.get(id);
            }
            public java.util.List<Placement> archive(baocup.builder.memory.BuildMemory m) {
                h.assertTrue(m==project,"foreign archive must not be read");
                return blocks;
            }
            public String actual(Placement p) { return missing[0] ? null
                    : BlockStates.full(h.getLevel().getBlockState(new BlockPos(p.x,p.y,p.z))); }
            public StructureCheck.Probe support() { return StructureCheck.live(h.getLevel()); }
            public String crossing(int[] from, int[] to, int step) {
                return Walkability.crossing(h.getLevel(),project.bounds,from,to,step);
            }
        };
        var plan = ProjectReview.plan(project,config,reader);
        var foreignPlan = config.deepCopy();
        foreignPlan.getAsJsonArray("regions").get(0).getAsJsonObject().addProperty("taskId","other");
        foreignPlan.getAsJsonArray("regions").get(0).getAsJsonObject().addProperty("regionId","root");
        boolean isolated = false;
        try { ProjectReview.plan(project,foreignPlan,reader); } catch (IllegalArgumentException ex) { isolated=true; }
        h.assertTrue(isolated,"unrelated project accepted");
        var ok = ProjectReview.review(project,plan,reader,4);
        h.assertTrue(ok.get("pass").getAsBoolean() && ok.get("interfacesChecked").getAsInt()==3, "coverage " + ok);
        h.assertTrue(!ProjectReview.review(project,null,reader,4).get("pass").getAsBoolean(),"zero coverage");
        h.assertTrue(ProjectReview.review(project,plan,reader,1).get("result").getAsString().equals("INCOMPLETE"),"budget");
        missing[0] = true;
        h.assertTrue(ProjectReview.review(project,plan,reader,4).get("result").getAsString().equals("INCOMPLETE"),"unloaded");
        missing[0] = false;
        project.region("area-1").confirmedVersion++;
        h.assertTrue(!ProjectReview.review(project,plan,reader,4).get("pass").getAsBoolean(),"stale region");
        project.region("area-1").confirmedVersion--;
        h.setBlock(new BlockPos(4,3,6),Blocks.AIR);
        h.assertTrue(ProjectReview.review(project,plan,reader,4).get("result").getAsString().equals("FAIL"),"broken seam");
        seams.remove(1);
        boolean refused = false;
        try { ProjectReview.plan(project,config,reader); } catch (IllegalArgumentException ex) { refused = true; }
        h.assertTrue(refused,"two disconnected components");
        h.succeed();
    }

    @GameTest(template = "empty", skyAccess = true)
    public static void worldCapture(GameTestHelper helper) throws java.io.IOException {
        var pose = CameraPose.lookingAt("test","test",0.5,0.5,-4,0.5,0.5,0.5,"front");
        pose.orthographic = true;
        pose.orthoWidth = 2;
        pose.groundGrid = false;
        var bounds = new Bounds(0,0,0,1,1,1);
        Placement block = new Placement(0,0,0,"minecraft:stone");
        block.sampledWorld = true;
        var cube = VisualRenderer.render(pose,Map.of(block.key(),block),bounds,80,80);
        Placement slab = new Placement(0,0,0,"minecraft:stone_slab","type=bottom");
        var half = VisualRenderer.render(pose,Map.of(slab.key(),slab),bounds,80,80);
        helper.assertTrue(cube.blockPixels == cube.terrainPixels && cube.blockPixels == 2*half.blockPixels
                && half.terrainPixels == 0 && half.blockPixels > 0 && half.shapeFallbacks == 0, "slab pixels");
        Placement stair = new Placement(0,0,0,"minecraft:oak_stairs","facing=east");
        var stairs = VisualRenderer.render(pose,Map.of(stair.key(),stair),bounds,80,80);
        helper.assertTrue(stairs.blockPixels < cube.blockPixels && stairs.blockPixels > half.blockPixels,"stairs shape");
        Placement fence = new Placement(0,0,0,"minecraft:oak_fence");
        var rail = VisualRenderer.render(pose,Map.of(fence.key(),fence),bounds,80,80);
        helper.assertTrue(rail.blockPixels > 0 && rail.blockPixels < half.blockPixels,"fence shape");
        Placement frontChest = new Placement(0,0,0,"minecraft:chest","facing=north");
        Placement backChest = new Placement(0,0,0,"minecraft:chest","facing=south");
        var front = VisualRenderer.render(pose,Map.of(frontChest.key(),frontChest),bounds,80,80);
        var back = VisualRenderer.render(pose,Map.of(backChest.key(),backChest),bounds,80,80);
        helper.assertTrue(front.blockPixels==back.blockPixels && !java.util.Arrays.equals(front.png,back.png),
                "chest interaction face should be visible");
        Placement red = new Placement(0,0,0,"minecraft:red_bed","part=foot,facing=north");
        Placement blue = new Placement(0,0,0,"minecraft:blue_bed","part=foot,facing=north");
        var redBed = VisualRenderer.render(pose,Map.of(red.key(),red),bounds,80,80);
        var blueBed = VisualRenderer.render(pose,Map.of(blue.key(),blue),bounds,80,80);
        helper.assertTrue(redBed.blockPixels>0 && !java.util.Arrays.equals(redBed.png,blueBed.png),"bed dye missing");
        pose.pitch = 45;
        var empty = VisualRenderer.render(pose,Map.of(),bounds,80,80);
        helper.assertTrue(empty.skyPixels == 6400 && empty.placeholderPixels == 0,"no world checkerboard");
        var world = new VoxelWorld(bounds);
        world.write(new VoxelWorld.WriteResult(),0,0,0,"air","",false);
        var args = Json.GSON.fromJson("{view:none,cameras:[{x:0.5,y:0.5,z:-4,lookAt:[0.5,0.5,0.5]}]}",JsonObject.class);
        var engine = new ToolExecutor("visual", bounds,world,java.nio.file.Path.of("test-captures"),0);
        var output = engine.captureWithTerrain(args,java.util.List.of(block),bounds,0);
        var report = Json.GSON.fromJson(output.result,JsonObject.class);
        helper.assertTrue(report.get("terrainSampled").getAsBoolean() && !report.get("terrainVisible").getAsBoolean()
                && report.getAsJsonArray("cameras").get(0).getAsJsonObject().get("placeholderPixels").getAsInt()==0,
                "explicit clear " + report);
        args.addProperty("includeDraft",false);
        var actual = engine.captureWithTerrain(args,java.util.List.of(block),bounds,0);
        var onSite = Json.GSON.fromJson(actual.result,JsonObject.class);
        helper.assertTrue(onSite.get("terrainVisible").getAsBoolean() && !onSite.get("includeDraft").getAsBoolean(),
                "现场预览混入了草稿中的删除操作");
        world.write(new VoxelWorld.WriteResult(),0,0,0,"stone_slab","type=bottom",false);
        var gaps = Json.GSON.fromJson("{view:none,cameras:[{x:0.5,y:0.75,z:0.5,lookAt:[0.5,0.1,0.6]}]}",JsonObject.class);
        var view = engine.captureWithTerrain(gaps,java.util.List.of(block),bounds,0);
        var clear = Json.GSON.fromJson(view.result,JsonObject.class);
        var camera = clear.getAsJsonArray("cameras").get(0).getAsJsonObject();
        helper.assertTrue(clear.get("relocatedCameras").getAsInt()==0 && !camera.get("insideSolid").getAsBoolean()
                && camera.get("blockPixels").getAsInt()>0,"摄影机在半砖上方时不应被抬升或丢失半砖");
        helper.succeed();
    }

    private static TerrainSurvey.Column terrain(int x,int z,int ground) {
        return new TerrainSurvey.Column(x,z,ground,"minecraft:dirt",false,0,true,ground,false,false,
                ground,ground+1.0,"",0,'g',TerrainSurvey.NONE,1,1);
    }

    @GameTest(template = "empty")
    public static void componentReplay(GameTestHelper h) {
        Bounds bounds = new Bounds(0,0,0,19,19,19);
        var world = new VoxelWorld(bounds);
        var intents = new java.util.ArrayList<Components.Intent>();
        var args = Json.GSON.fromJson("{footprint:[4,4,8,8],y:5,foundation:true,seed:721,palette:{foundation:bricks}}",JsonObject.class);
        ComponentContext.GroundSampler ground = (x,z) -> terrain(x,z,1);
        var floor = Components.build("floor",args,world,bounds,ground,500,intents,3);
        h.assertTrue(!floor.has("error") && world.get(4,2,4).block().equals("minecraft:bricks")
                && floor.get("terrainColumns").getAsInt()==25,"foundation "+floor);
        args = Json.GSON.fromJson("{footprint:[4,4,8,8],overhang:1,style:gable}",JsonObject.class);
        var roof = Components.build("roof",args,world,bounds,null,500,intents,3);
        h.assertTrue(!roof.has("error"),"roof "+roof);
        long rev = world.revision();
        var expected = world.snapshot();
        var scope = new Components.Scope("world","dimension","project","task","area","permission",
                java.util.Arrays.stream(bounds.toArray()).boxed().toList());
        var raw = Components.encode(scope,intents);
        var records = Components.decode(raw,scope,3);
        h.assertTrue(records.getFirst().ts()==intents.getFirst().ts() && records.getFirst().seed()==721,"intent timestamp");
        var clean = new VoxelWorld(bounds);
        var replay = Components.replay(records,clean,bounds,500);
        h.assertTrue(!replay.has("error") && clean.snapshot().equals(expected),"saved terrain changed "+replay);
        Components.replay(records,world,bounds,500);
        h.assertTrue(world.snapshot().equals(expected) && world.revision()==rev,"replay changed revision");
        boolean invalid = false;
        try { Components.decode(raw.replace("bricks","stone"),scope,3); } catch (RuntimeException ex) { invalid=true; }
        h.assertTrue(invalid,"altered log");
        invalid = false;
        try { Components.decode(raw,new Components.Scope("other","dimension","project","task","area","permission",scope.bounds()),3); }
        catch (RuntimeException ex) { invalid=true; }
        h.assertTrue(invalid,"wrong world");
        var limited = new VoxelWorld(bounds,0,19,java.util.List.of(new Bounds(3,5,3,3,17,9)));
        var rejected = Components.replay(records,limited,bounds,500);
        h.assertTrue(rejected.has("error") && limited.size()==0 && limited.revision()==0,"partial replay "+rejected);
        var tiny = Components.build("floor",intents.getFirst().args(),world,bounds,ground,25,intents,3);
        h.assertTrue(tiny.has("error") && world.revision()==rev && intents.size()==2,"budget bypass "+tiny);
        h.succeed();
    }

    @GameTest(template = "empty")
    public static void wallGate(GameTestHelper h) {
        Bounds bounds = new Bounds(0,0,0,19,19,19);
        VoxelWorld world = new VoxelWorld(bounds);
        var args = Json.GSON.fromJson("{path:[[2,7],[17,7]],gates:[[9,7]],gateWidth:4,gateHeight:3,thick:3,h:6}",JsonObject.class);
        var result = Components.build("wall",args,world,bounds,(x,z)->terrain(x,z,z==6?1:3),5000,null);
        h.assertTrue(!result.has("error") && world.get(4,2,6)!=null,"cross slope "+result);
        for (int x=6;x<=11;x++) for (int y=4;y<=6;y++) for (int z=6;z<=8;z++) {
            var cell = world.get(x,y,z);
            h.assertTrue(cell!=null && VoxelWorld.isAir(cell)==(x>=7&&x<=10),"gate clearance "+cell);
        }
        var saved = world.snapshot();
        args.addProperty("gateHeight",8);
        h.assertTrue(Components.build("wall",args,world,bounds,(x,z)->terrain(x,z,1),5000,null).has("error")
                && world.snapshot().equals(saved),"failed component changed draft");
        h.succeed();
    }

    @GameTest(template = "empty")
    public static void obstruction(GameTestHelper h) {
        BlockPos start = new BlockPos(4,4,4);
        for (int i=0;i<6;i++) h.setBlock(start.east(i).below(),Blocks.STONE);
        BlockPos goal = start.east(5);
        h.setBlock(start.east(2),Blocks.MAGMA_BLOCK);
        h.assertTrue(!path(h,start,goal,"stand",100).get("pass").getAsBoolean(),"magma accepted");
        h.setBlock(start.east(2),Blocks.OAK_FENCE);
        h.assertTrue(!path(h,start,goal,"stand",100).get("pass").getAsBoolean(),"fence accepted");
        h.setBlock(start.east(2),Blocks.AIR);
        h.setBlock(goal,Blocks.FURNACE);
        h.setBlock(goal.above(),Blocks.FURNACE);
        h.assertTrue(path(h,start,goal.above(),"furnace",100).get("pass").getAsBoolean(),"stacked furnace");
        h.setBlock(goal.west(),Blocks.OAK_FENCE);
        h.assertTrue(!path(h,start,goal.above(),"furnace",100).get("pass").getAsBoolean(),"sealed interaction");
        h.setBlock(goal.west(),Blocks.AIR);
        h.setBlock(start.east(2),Blocks.STONE_BRICK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING,Direction.EAST));
        h.setBlock(start.east(3),Blocks.STONE);
        h.assertTrue(path(h,start,start.east(3).above(),"stand",100).get("pass").getAsBoolean(),"stair");
        h.setBlock(start.east(2),Blocks.POLISHED_DIORITE);
        var result = path(h,start,start.east(3).above(),"stand",100);
        h.assertTrue(!result.get("pass").getAsBoolean() && result.toString().contains("blocker"),"paving over stair "+result);
        h.succeed();
    }

    @GameTest(template = "empty", skyAccess = true)
    public static void jumpAlternatives(GameTestHelper h) {
        var start = new BlockPos(4,5,5);
        var goal = start.east().above();
        h.setBlock(start.below(),Blocks.STONE);
        h.setBlock(goal.below(),Blocks.STONE);
        var request = Json.GSON.fromJson("{jump:true}",JsonObject.class);
        request.add("start",xyz(h.absolutePos(start)));
        var targets = new com.google.gson.JsonArray();
        targets.add(xyz(h.absolutePos(goal)));
        request.add("targets",targets);
        var limits = Bounds.of(h.absolutePos(start.below()),h.absolutePos(goal.south().above(3)));
        for (boolean detour : new boolean[]{false,true}) {
            if (detour) {
                h.setBlock(start.south().below(),Blocks.STONE);
                h.setBlock(start.south().east(),Blocks.STONE_BRICK_STAIRS.defaultBlockState()
                        .setValue(BlockStateProperties.HORIZONTAL_FACING,Direction.EAST));
            }
            var search = new Walkability(h.getLevel(),limits,Map.of(),request);
            while (!search.advance(System.nanoTime()+100_000L)) {}
            var report = search.report();
            var route = report.getAsJsonArray("routes").get(0).getAsJsonObject();
            h.assertTrue(report.get("pass").getAsBoolean() && route.get("usesJump").getAsBoolean()
                    && route.get("requiresJump").getAsBoolean()!=detour
                    && route.get("outboundLength").getAsInt()==2, "跳跃近路与必要性 "+report);
        }
        h.succeed();
    }
}
