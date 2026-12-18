package baocup.builder.agent;

import baocup.builder.BuilderMod;
import baocup.builder.ModItems;
import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.item.ItemData;
import baocup.builder.net.ModPackets.*;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** 只替代网络另一端。选区、身份、队列、真实 ServerLevel 与磁盘均使用发行版实现。 */
@GameTestHolder(BuilderMod.MODID)
@PrefixGameTestTemplate(false)
public final class SessionGameTests {
    static final class Play {
        final GameTestHelper helper;
        final ServerPlayer owner;
        final Path dir;
        final AgentManager manager;
        final String project;
        final Map<String,JsonObject> replies = new HashMap<>();
        final Map<String,JsonObject> states = new HashMap<>();
        final Map<String,String> agents = new HashMap<>(), claims = new HashMap<>();

        Play(GameTestHelper helper) throws Exception {
            this.helper = helper;
            owner = new FakePlayer(helper.getLevel(),new GameProfile(UUID.randomUUID(),"BuilderTester"));
            dir = Files.createTempDirectory(Path.of("."),"integration-");
            manager = new AgentManager(uuid -> owner.getUUID().equals(uuid) ? owner : null, (player,packet) -> {
                if (packet instanceof S2CQueryResult r) {
                    helper.assertTrue(r.last() && r.seq()==0,"unexpected large response");
                    replies.put(r.requestId(),json(r.json()));
                } else if (packet instanceof S2CState s) states.put(s.taskId(),json(s.json()));
            });
            restart();
            ItemStack wand = new ItemStack(ModItems.EXTERNAL_BUILD_WAND.get());
            project = ItemData.ensureTaskId(wand);
            owner.setItemInHand(InteractionHand.MAIN_HAND,wand);
            manager.handleAction(owner,new C2SAction(project,"sync","{}"));
            JsonObject args = area(1,15);
            manager.handleAction(owner,new C2SAction(project,"bounds",args.toString()));
            helper.assertTrue(ItemData.get(wand).hasSelection() && manager.memory(project).hasBounds,"wand scope");
            for (int x=1;x<=15;x++) helper.setBlock(new BlockPos(x,2,4),Blocks.DIRT);
        }

        void restart() { manager.start(helper.getLevel().getServer(),dir); }
        BlockPos p(int x,int y) { return helper.absolutePos(new BlockPos(x,y,4)); }
        JsonObject area(int left,int right) {
            var args = new JsonObject();
            Bounds b = Bounds.of(p(left,2).north(2),p(right,10).south(2));
            args.add("bounds",Json.GSON.toJsonTree(b.toArray()));
            return args;
        }
        void tick() { manager.tick(helper.getLevel().getServer()); }
        JsonObject send(String task,String tool,JsonObject args) {
            String id = "q"+UUID.randomUUID();
            if (agents.containsKey(task)) args.addProperty("agentId",agents.get(task));
            manager.applyClientQuery(owner,new C2SQuery(task,id,tool,args.toString()));
            for (int n=0;n<1000 && !replies.containsKey(id);n++) {
                tick();
                if (!replies.containsKey(id)) java.util.concurrent.locks.LockSupport.parkNanos(200_000);
            }
            var out = replies.get(id);
            helper.assertTrue(out!=null && task.equals(Json.str(out,"taskId","")),"query correlation "+tool+" "+out);
            return out;
        }
        JsonObject query(String task,String tool,JsonObject args) {
            var out = send(task,tool,args);
            helper.assertTrue(!out.has("error"),tool+" "+out);
            return out;
        }
        String agent(String id,int left,int right) {
            owner.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
            String task = "agent-"+UUID.randomUUID();
            agents.put(task,id);
            var registration = query(task,"register_agent",new JsonObject());
            helper.assertTrue(project.equals(registration.get("projectId").getAsString())
                    && area(1,15).get("bounds").equals(registration.get("rootBounds")),"unheld registration");
            var claim = query(task,"claim_bounds",area(left,right));
            helper.assertTrue(Json.str(claim,"state","").equals("ACTIVE"),"invalid claim "+claim);
            claims.put(task,claim.get("claimId").getAsString());
            query(task,"renew_claim",new JsonObject());
            return task;
        }
        List<Entry> blocks(int start,int end,String block) {
            List<Entry> rows = new ArrayList<>();
            for (int x=start;x<=end;x++) {
                var p = p(x,3);
                rows.add(new Entry(p.getX(),p.getY(),p.getZ(),block));
            }
            return rows;
        }
        Header submit(String task,List<Entry> rows) {
            var m = manager.memory(task);
            var parts = CommitProtocol.split(rows);
            var header = new Header(UUID.randomUUID().toString(), task,m.project(),m.worldId,m.dimension,m.activeRegionId,
                    m.permissionVersion(),claims.getOrDefault(task,""),m.version,1,parts.size(),rows.size(),
                    CommitProtocol.hash(rows),"integration");
            for (var batch : parts) manager.applyClientCommit(owner,
                    new C2SCommit(task,header.commitId(),Json.GSON.toJson(header),Json.GSON.toJson(batch)));
            return header;
        }
        JsonObject status(Header header) {
            var arg = new JsonObject();
            arg.addProperty("commitId",header.commitId());
            return query(header.taskId(),"get_build_status",arg);
        }
        void await(Header header) {
            for (int i=0;i<20 && manager.memory(header.taskId()).version==header.baseVersion();i++) tick();
            var result = status(header);
            helper.assertTrue(Json.str(result,"phase","").equals("ARCHIVED") && Json.bool(result,"done",false)
                    && header.deltaHash().equals(Json.str(result,"deltaHash",""))
                    && result.get("version").getAsInt()==header.baseVersion()+1 && result.get("pendingWrites").getAsInt()==0,
                    "commit did not complete "+result);
        }
        JsonObject done(String task) {
            var args = json("{status:DONE,progress:100}");
            args.addProperty("id",manager.memory(task).activeRegionId);
            query(task,"update_region",args);
            var entry = new JsonObject();
            entry.addProperty("taskId",task);
            entry.addProperty("regionId",manager.memory(task).activeRegionId);
            entry.addProperty("version",manager.memory(task).version);
            return entry;
        }
        JsonObject access(String task,int start,int end) {
            JsonObject request = new JsonObject();
            request.add("start",xyz(p(start,4)));
            var targets = new JsonArray();
            targets.add(xyz(p(end,4)));
            request.add("targets",targets);
            return query(task,"check_access",request);
        }
    }

    private static JsonObject json(String raw) { return Json.GSON.fromJson(raw,JsonObject.class); }
    private static JsonArray xyz(BlockPos p) { return Json.GSON.toJsonTree(new int[]{p.getX(),p.getY(),p.getZ()}).getAsJsonArray(); }

    @GameTest(template="empty",timeoutTicks=300)
    public static void wandFirstCommit(GameTestHelper h) throws Exception {
        var t = new Play(h);
        String id = t.project;
        var config = t.area(1,8);
        config.addProperty("name","path");
        t.query(id,"create_region",config);
        var identity = t.query("session","session_info",new JsonObject());
        h.assertTrue(identity.get("worldId").getAsString().equals(t.manager.memory(id).worldId)
                && identity.get("playerId").getAsString().equals(t.owner.getUUID().toString()), "world session");
        Header header = t.submit(id,t.blocks(1,8,"minecraft:stone_bricks"));
        t.manager.handleAction(t.owner,new C2SAction(id,"bounds",t.area(2,11).toString()));
        h.assertTrue(t.area(1,15).get("bounds").equals(Json.GSON.toJsonTree(t.manager.memory(id).bounds.toArray()))
                && t.manager.memory(id).activeRegionId.equals(header.regionId()),"root changed during commit");
        h.assertTrue(t.send(id,"focus_region",json("{root:true}")).has("error"),"focus during commit");
        t.await(header);
        h.assertTrue(t.query(id,"reconcile",new JsonObject()).get("matched").getAsInt()==8,"wand archive");
        h.assertTrue(t.access(id,1,8).get("pass").getAsBoolean(),"walk after wand submit");
        t.done(id);
        t.manager.handleAction(t.owner,new C2SAction(id,"bounds",t.area(1,15).toString()));
        var region = t.manager.memory(id).activeRegion();
        h.assertTrue(header.regionId().equals(region.id),"same root reset the region tree");
        h.assertTrue(region.blocksPlaced==8 && t.manager.memory(id).rootRegion().subtreeBlocks==8
                && t.manager.memory(id).versions.size()==1,"direct / subtree counts");
        t.restart();
        h.assertTrue(Json.bool(t.status(header),"durable",false),"persisted receipt");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=300)
    public static void unheldDeleteRetryAndRevert(GameTestHelper h) throws Exception {
        var t = new Play(h);
        String id = t.agent("first",1,15);
        t.await(t.submit(id,t.blocks(1,8,"minecraft:stone")));
        var stale = t.submit(id,t.blocks(4,4,"minecraft:air"));
        h.assertTrue(t.send(id,"release_claim",new JsonObject()).has("error"),"released inflight");
        var zone = t.query(t.project,"create_forbidden",t.area(4,4));
        t.tick();
        var key = new JsonObject();
        key.addProperty("commitId",stale.commitId());
        var rejection = t.send(id,"get_build_status",key);
        h.assertTrue(stale.deltaHash().equals(Json.str(rejection,"deltaHash",""))
                && "REJECTED".equals(Json.str(rejection,"phase",""))
                && h.getLevel().getBlockState(t.p(4,3)).is(Blocks.STONE),"dynamic forbidden did not stop deletion "+zone);
        var change = new JsonObject();
        change.addProperty("id",t.manager.memory(t.project).safeForbiddenZones().getFirst().id);
        t.query(t.project,"delete_forbidden",change);
        t.await(t.submit(id,t.blocks(4,4,"minecraft:air")));
        h.assertTrue(h.getLevel().getBlockState(t.p(4,3)).isAir()
                && t.query(id,"reconcile",new JsonObject()).get("expectedAir").getAsInt()==1,"confirmed clear");
        var preview = t.query(id,"revert",json("{version:1}"));
        var confirm = json("{version:1,confirm:true}");
        confirm.add("previewHash",preview.get("previewHash"));
        h.setBlock(new BlockPos(4,3,4),Blocks.GOLD_BLOCK);
        h.assertTrue(t.send(id,"revert",confirm).has("error"),"late player edit");
        h.setBlock(new BlockPos(4,3,4),Blocks.AIR);
        var result = t.query(id,"revert",confirm);
        for (int i=0;i<10;i++) t.tick();
        h.assertTrue(result.has("commitId") && t.manager.memory(id).version==3
                && h.getLevel().getBlockState(t.p(4,3)).is(Blocks.STONE),"revert increments once "+result);
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=300)
    public static void twoAgentsAndProject(GameTestHelper h) throws Exception {
        var t = new Play(h);
        String a = t.agent("left",1,7), b = t.agent("right",8,15);
        h.assertTrue(t.send(a,"claim_bounds",t.area(6,9)).has("error"),"overlap allowed");
        var index = new JsonObject();
        index.add("region",t.area(1,15).get("bounds"));
        index.addProperty("version",0);
        index.addProperty("permissionVersion",t.manager.memory(a).permissionVersion());
        var empty = t.query(a,"preview_index",index);
        h.assertTrue(empty.get("count").getAsInt()==0, "未建造项目包含旧索引");
        var first = t.submit(a,t.blocks(1,7,"minecraft:stone"));
        var second = t.submit(b,t.blocks(8,15,"minecraft:stone"));
        t.await(first);
        t.await(second);
        JsonArray regions = new JsonArray();
        regions.add(t.done(a));
        regions.add(t.done(b));
        var plan = new JsonObject();
        plan.addProperty("projectId",t.project);
        plan.add("regions",regions);
        var face = new JsonObject();
        face.addProperty("fromRegion",t.manager.memory(a).activeRegionId);
        face.addProperty("toRegion",t.manager.memory(b).activeRegionId);
        face.add("from",xyz(t.p(7,4)));
        face.add("to",xyz(t.p(8,4)));
        JsonArray links = new JsonArray();
        links.add(face);
        plan.add("interfaces",links);
        var record = t.query(a,"set_project_plan",plan);
        var otherPlan = plan.deepCopy();
        otherPlan.addProperty("independent",true);
        h.assertTrue("PLAN_CHANGED".equals(Json.str(t.send(b,"set_project_plan",otherPlan),"code","")),
                "unconditional plan overwrite");
        h.assertTrue(record.get("planId").equals(t.query(b,"list_regions",new JsonObject()).get("planId")),
                "shared plan id");
        otherPlan.add("expectedPlanId",record.get("planId"));
        var replacement = t.query(b,"set_project_plan",otherPlan);
        plan.add("expectedPlanId",replacement.get("planId"));
        record = t.query(a,"set_project_plan",plan);
        t.query(a,"release_claim",new JsonObject());
        t.query(b,"release_claim",new JsonObject());
        var args = new JsonObject();
        args.add("planId",record.get("planId"));
        var report = t.query(a,"review_build",args);
        h.assertTrue(report.get("activeClaims").getAsInt()==0 && Json.bool(report,"pass",false)
                && report.get("interfacesChecked").getAsInt()==1,"historical plan "+report);
        h.assertTrue(t.access(b,1,15).get("pass").getAsBoolean(),"crossing");
        h.setBlock(new BlockPos(7,3,4),Blocks.AIR);
        h.assertTrue(!t.query(a,"review_build",args).get("pass").getAsBoolean(),"missing bridge");
        index.addProperty("version",1);
        index.add("projectSnapshot",empty.get("projectSnapshot"));
        h.assertTrue(t.send(a,"preview_index",index).has("error"),"未发现预览期间项目变化");
        index.remove("projectSnapshot");
        var coordinates = t.query(a,"preview_index",index);
        h.assertTrue(coordinates.get("count").getAsInt()==15 && coordinates.get("projectTasks").getAsInt()==2,
                "缺少释放后的项目索引 "+coordinates);
        // 整片屋顶挡住下方的桥。补采要使用真实现场，被拆掉的桥面不能用归档旧值填回。
        for (int x=1;x<=15;x++) for (int z=2;z<=6;z++) h.setBlock(new BlockPos(x,9,z),Blocks.STONE);
        var scan = new baocup.builder.client.TerrainCapture(h.getLevel(),t.manager.memory(a).bounds,1000);
        scan.project(coordinates);
        h.assertTrue(!scan.advance(0),"采样超时未让出");
        while (!scan.advance(System.nanoTime()+1_000_000)) {}
        var evidence = new JsonObject();
        scan.describe(evidence);
        h.assertTrue(evidence.get("projectChecked").getAsInt()==15 && evidence.get("projectExtraBlocks").getAsInt()==14
                && !evidence.get("degraded").getAsBoolean(),"按已建坐标读回现场 "+evidence);
        index.addProperty("limit",1);
        var partial = t.query(a,"preview_index",index);
        h.assertTrue(partial.get("truncated").getAsBoolean() && partial.get("count").getAsInt()==1,"跨区截断未标记");
        var route = new JsonObject();
        route.addProperty("agentId",t.agents.get(a));
        route.add("start",xyz(t.p(1,4)));
        route.add("targets",Json.GSON.toJsonTree(List.of(xyz(t.p(6,4)))));
        t.manager.applyClientQuery(t.owner,new C2SQuery(a,"moving","check_access",route.toString()));
        t.manager.memory(b).version++;
        t.tick();
        var moving = t.replies.get("moving");
        h.assertTrue("INCOMPLETE".equals(Json.str(moving,"result","")) && !Json.bool(moving,"pass",true),
                "另一个代理的版本在验收途中变化 "+moving);
        h.succeed();
    }

    @GameTest(template="empty", timeoutTicks=300, skyAccess=true)
    public static void roomEntryAndBed(GameTestHelper h) throws Exception {
        var t = new Play(h);
        var origin = h.absolutePos(new BlockPos(1,2,1));
        var far = h.absolutePos(new BlockPos(12,13,12));
        var extent = Bounds.of(origin,far);
        var args = new JsonObject();
        args.add("bounds",Json.GSON.toJsonTree(extent.toArray()));
        t.manager.handleAction(t.owner,new C2SAction(t.project,"bounds",args.toString()));
        t.query(t.project,"create_region",args);
        for (int x=1; x<=12; x++) for (int z=1; z<=12; z++) h.setBlock(new BlockPos(x,2,z),Blocks.DIRT);
        var model = new VoxelWorld(extent);
        int x = origin.getX(), y = origin.getY()+1, z = origin.getZ();
        var room = json("{h:4,doorSide:south,doorWidth:1}");
        room.addProperty("floorY",y);
        room.add("footprint",Json.GSON.toJsonTree(new int[]{x+2,z+2,x+8,z+8}));
        var report = baocup.builder.agent.component.Components.build("room",room,model,extent,
                baocup.builder.agent.component.ComponentContext.live(h.getLevel(),extent),5000,null);
        h.assertTrue(!report.has("error"),"room generation "+report);
        var writes = new VoxelWorld.WriteResult();
        model.write(writes,x+5,y,z+9,"stone_brick_stairs","facing=north",false);
        model.write(writes,x+3,y+1,z+4,"red_bed","facing=south,part=foot",false);
        model.write(writes,x+3,y+1,z+5,"red_bed","facing=south,part=head",false);
        h.assertTrue(writes.rejections.isEmpty(),"furniture write");
        var rows = model.placements().stream().map(p->new Entry(p.x,p.y,p.z,p.fullState())).toList();
        var header = t.submit(t.project,rows);
        t.await(header);
        JsonObject request = new JsonObject();
        request.add("start",xyz(new BlockPos(x+5,y,z+10)));
        var targets = new JsonArray();
        targets.add(xyz(new BlockPos(x+5,y+1,z+5)));
        var bed = json("{kind:bed}");
        bed.add("pos",xyz(new BlockPos(x+3,y+1,z+4)));
        targets.add(bed);
        request.add("targets",targets);
        var access = t.query(t.project,"check_access",request);
        h.assertTrue(Json.bool(access,"pass",false),"skill room entrance and bed "+access);
        var checked = t.query(t.project,"reconcile",new JsonObject());
        h.assertTrue(checked.get("matched").getAsInt()==rows.size(),"room state "+checked);
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=300)
    public static void restoreNaturalLeaves(GameTestHelper h) throws Exception {
        var t = new Play(h);
        var pos = t.p(3,3);
        var leaves = Blocks.OAK_LEAVES.defaultBlockState()
                .setValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT,false)
                .setValue(net.minecraft.world.level.block.LeavesBlock.DISTANCE,2);
        h.setBlock(new BlockPos(3,3,4),leaves);
        t.await(t.submit(t.project,t.blocks(3,3,"minecraft:stone")));
        var preview = t.query(t.project,"revert",json("{version:0}"));
        var confirm = json("{version:0,confirm:true}");
        confirm.add("previewHash",preview.get("previewHash"));
        t.query(t.project,"revert",confirm);
        for (int i=0;i<10;i++) t.tick();
        h.assertTrue(t.manager.memory(t.project).version == 2 && h.getLevel().getBlockState(pos).equals(leaves),
                "自然树叶前镜像被改写");
        t.await(t.submit(t.project,t.blocks(4,4,"minecraft:oak_leaves")));
        h.assertTrue(h.getLevel().getBlockState(t.p(4,3)).getValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT),
                "装饰树叶未保留默认持久策略");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=300)
    public static void changingReview(GameTestHelper h) throws Exception {
        var t = new Play(h);
        String id = t.project;
        var area = t.area(1,5);
        area.addProperty("name","edge");
        t.query(id,"create_region",area);
        t.await(t.submit(id,t.blocks(1,4,"minecraft:stone")));
        var plan = new JsonObject();
        plan.addProperty("projectId",id);
        var list = new JsonArray();
        list.add(t.done(id));
        plan.add("regions",list);
        var published = t.query(id,"set_project_plan",plan);
        var delayed = new ArrayDeque<Runnable>();
        t.manager.start(h.getLevel().getServer(),t.dir,delayed::addLast);
        var request = new JsonObject();
        request.addProperty("projectId",id);
        request.add("planId",published.get("planId"));
        t.manager.applyClientQuery(t.owner,new C2SQuery(id,"review","review_build",request.toString()));
        t.tick();
        h.assertTrue(!t.replies.containsKey("review") && !delayed.isEmpty(),"提前发布审查");
        var region = t.manager.memory(id).activeRegion();
        var update = json("{status:IN_PROGRESS,progress:60}");
        update.addProperty("id",region.id);
        t.query(id,"update_region",update);
        while (!delayed.isEmpty()) delayed.removeFirst().run();
        t.tick();
        h.assertTrue("INCOMPLETE".equals(Json.str(t.replies.get("review"),"result","")),
                "审查期间变更了区域进度");
        t.manager.applyClientQuery(t.owner,new C2SQuery(id,"diff","reconcile","{}"));
        t.tick();
        h.assertTrue(!t.replies.containsKey("diff") && !delayed.isEmpty(),"提前发布对账");
        t.manager.memory(id).version++;
        while (!delayed.isEmpty()) delayed.removeFirst().run();
        t.tick();
        h.assertTrue("INCOMPLETE".equals(Json.str(t.replies.get("diff"),"result","")),
                "对账期间版本变化必须中止");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=300)
    public static void delayedRevert(GameTestHelper h) throws Exception {
        var t = new Play(h);
        String id = t.project;
        t.await(t.submit(id,t.blocks(2,3,"minecraft:stone")));
        var preview = t.query(id,"revert",json("{version:0}"));
        var request = json("{version:0,confirm:true}");
        request.add("previewHash",preview.get("previewHash"));
        var delayed = new ArrayDeque<Runnable>();
        t.manager.start(h.getLevel().getServer(),t.dir,delayed::addLast);
        t.manager.applyClientQuery(t.owner,new C2SQuery(id,"rollback","revert",request.toString()));
        while (!delayed.isEmpty()) delayed.removeFirst().run();
        t.tick();
        h.assertTrue(!delayed.isEmpty() && !t.replies.containsKey("rollback"), "回滚编码未让出 tick");
        // 现场读取已经完成，但确认分片还在后台准备。此时的玩家改动仍须保护。
        h.setBlock(new BlockPos(3,3,4),Blocks.GOLD_BLOCK);
        for (int step = 0;step < 20;step++) {
            while (!delayed.isEmpty()) delayed.removeFirst().run();
            t.tick();
        }
        JsonObject result = t.replies.get("rollback");
        h.assertTrue(result!=null && result.has("commitId"), "缺少回滚事务回执 "+result);
        var arg = new JsonObject();
        arg.add("commitId",result.get("commitId"));
        var status = t.send(id,"get_build_status",arg);
        h.assertTrue("REJECTED".equals(Json.str(status,"phase","")) && "WORLD_CONFLICT".equals(Json.str(status,"code",""))
                && h.getLevel().getBlockState(t.p(3,3)).is(Blocks.GOLD_BLOCK)
                && h.getLevel().getBlockState(t.p(2,3)).is(Blocks.STONE)
                && t.manager.memory(id).version==1,"回滚误覆盖玩家方块 "+status);
        h.succeed();
    }
}
