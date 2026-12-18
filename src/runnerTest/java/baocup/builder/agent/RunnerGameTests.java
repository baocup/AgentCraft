package baocup.builder.agent;

import baocup.builder.BuilderMod;
import baocup.builder.client.RunnerClient;
import baocup.builder.util.Json;
import baocup.builder.util.Bounds;
import baocup.builder.net.ModPackets.C2SAction;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Python → 回环 HTTP → MCP → 无图形适配器 → 服务端。只在显式指定 -PbuilderRunner 时编译。 */
@GameTestHolder(BuilderMod.MODID)
@PrefixGameTestTemplate(false)
public final class RunnerGameTests {
    private static final class Fixture {
        final SessionGameTests.Play t;
        final RunnerClient client = new RunnerClient();
        final ToolResults.Reports reports = new ToolResults.Reports();
        final String task = "agent-" + UUID.randomUUID();
        final String agent = "agent-" + UUID.randomUUID();
        final Queue<Runnable> requests = new ConcurrentLinkedQueue<>();
        final String scenario;
        String claim;
        boolean fault, rejected;

        Fixture(GameTestHelper helper, Executor io, String scenario) throws Exception {
            this.scenario = scenario;
            t = new SessionGameTests.Play(helper);
            if (scenario.equals("courtyard")) {
                var args = new JsonObject();
                var box = Bounds.of(helper.absolutePos(new BlockPos(1,2,1)),helper.absolutePos(new BlockPos(15,15,15)));
                args.add("bounds",Json.GSON.toJsonTree(box.toArray()));
                t.manager.handleAction(t.owner, new C2SAction(t.project,"bounds",args.toString()));
                for (int x=1; x<=15; x++) for (int z=1; z<=15; z++) helper.setBlock(new BlockPos(x,2,z), Blocks.DIRT);
            }
            t.manager.start(helper.getLevel().getServer(),t.dir,io);
            t.owner.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            t.agents.put(task,agent);
            helper.setBlock(new BlockPos(3,2,3), Blocks.DIRT);
            if (scenario.equals("bridge")) {
                for (int x : new int[]{1,6,7,12}) for (int z=3;z<=5;z++) {
                    helper.setBlock(new BlockPos(x,2,z), Blocks.DIRT);
                }
            }
        }

        JsonObject call(String tool, JsonObject args) {
            var invalid = ToolCatalog.validate(tool,args);
            if (invalid!=null) return invalid;
            var future = new CompletableFuture<JsonObject>();
            requests.add(() -> {
                try {
                    var result = dispatch(tool,args);
                    if ("summary".equals(Json.str(args,"detail",""))) {
                        result = reports.project(tool,agent,result);
                    }
                    future.complete(result);
                }
                catch (Throwable error) { future.completeExceptionally(error); }
            });
            return future.orTimeout(30,TimeUnit.SECONDS).join();
        }

        JsonObject dispatch(String tool, JsonObject args) {
            if (tool.equals("get_capabilities")) return ToolCatalog.capabilities();
            if (tool.equals("agent_register")) {
                var result = t.query(task,"register_agent",new JsonObject());
                result.addProperty("agentId",agent);
                return result;
            }
            if (!agent.equals(Json.str(args,"agentId",""))) throw new AssertionError("缺少代理身份 "+tool);
            if (tool.equals("claim_bounds")) {
                var result = t.send(task,tool,args);
                claim = Json.str(result,"claimId","");
                return result;
            }
            if (tool.equals("get_build_status")) {
                var status = t.send(task,tool,args);
                client.acknowledge(status);
                if (fault && !rejected && "REJECTED".equals(Json.str(status,"phase",""))) {
                    if (!"WORLD_CONFLICT".equals(Json.str(status,"code",""))) throw new AssertionError(status);
                    t.helper.setBlock(new BlockPos(3,3,3), Blocks.STONE);
                    rejected = true;
                }
                return status;
            }
            if (tool.equals("resume")) {
                var loaded = t.query(task,tool,args);
                if (Json.bool(loaded,"hasMore",true)) throw new AssertionError("fixture should fit one page");
                args.add("blocks",loaded.get("blocks"));
            }
            if (tool.equals("capture")) {
                var memory = t.manager.memory(task);
                var request = new JsonObject();
                request.addProperty("version", memory.version);
                request.addProperty("permissionVersion",memory.permissionVersion());
                request.add("region",Json.GSON.toJsonTree(memory.bounds.toArray()));
                args.add("index",t.query(task,"preview_index",request));
            }
            if (Set.of("get_context","place_blocks","resume","export_draft","validate_build","submit_build","capture").contains(tool)
                    || (tool.equals("check_access") && "draft".equals(Json.str(args,"mode","")))) {
                var memory = t.manager.memory(task);
                var out = client.call(memory,tool,args,claim,t.helper.getLevel(),t.dir.resolve("captures"),
                        packet -> t.manager.applyClientCommit(t.owner,packet));
                if (scenario.equals("runner") && tool.equals("submit_build") && memory.version==1 && !fault) {
                    if (out.get("submitted").getAsInt()!=1) throw new AssertionError("不是纯删除");
                    t.helper.setBlock(new BlockPos(3,3,3), Blocks.GOLD_BLOCK);
                    fault = true;
                }
                return out;
            }
            return t.send(task, tool.equals("agent_heartbeat") ? "renew_claim" : tool, args);
        }
    }

    @GameTest(template="empty",timeoutTicks=25000,skyAccess=true)
    public static void runnerToServer(GameTestHelper helper) throws Exception {
        execute(helper,"runner");
    }

    @GameTest(template="empty",timeoutTicks=25000,skyAccess=true)
    public static void incrementalBridge(GameTestHelper helper) throws Exception {
        execute(helper,"bridge");
    }

    @GameTest(template="empty",timeoutTicks=25000,skyAccess=true)
    public static void furnishedCourtyard(GameTestHelper helper) throws Exception {
        execute(helper,"courtyard");
    }

    private static void execute(GameTestHelper helper,String scenario) throws Exception {
        var worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        var fixture = new Fixture(helper,worker,scenario);
        String token = UUID.randomUUID().toString();
        var mcp = new McpServer(token,ToolCatalog::list,fixture::call);
        mcp.start("127.0.0.1",0);
        var p = scenario.equals("courtyard") ? helper.absolutePos(new BlockPos(1,2,1)) : fixture.t.p(1,2);
        Path root = Path.of("../..").toAbsolutePath().normalize();
        Path folder = fixture.t.dir.toAbsolutePath().normalize().resolve(scenario);
        Path log = fixture.t.dir.resolve("runner.log");
        var command = new ProcessBuilder("python","-X","utf8","-m","tools.tests.runner_fixture",
                folder.toString(),"http://127.0.0.1:"+mcp.port()+"/mcp",
                Integer.toString(p.getX()),Integer.toString(p.getY()),Integer.toString(p.getZ()),
                scenario)
                .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        command.environment().put("MINECRAFT_MCP_TOKEN",token);
        command.environment().put("PYTHONPATH",root.resolve("build/builder-python").toString());
        Process child;
        try { child = command.start(); }
        catch (Exception ex) { mcp.stop(); worker.close(); throw ex; }
        helper.onEachTick(() -> {
            try {
                fixture.t.tick();
                Runnable next;
                while ((next=fixture.requests.poll())!=null) next.run();
                // GameTestServer 在无负载时会以数千 tick/s 空转，给外部 HTTP 客户端留出调度时间。
                if (child.isAlive() && helper.getTick()<24000) {
                    java.util.concurrent.locks.LockSupport.parkNanos(4_000_000);
                    return;
                }
                if (child.isAlive()) child.destroyForcibly();
                String output = Files.readString(log);
                helper.assertTrue(!child.isAlive() && child.exitValue()==0 && Files.exists(folder.resolve("verified.json")),
                        "runner failed "+folder+" "+output);
                var memory = fixture.t.manager.memory(fixture.task);
                if (scenario.equals("bridge")) {
                    helper.assertTrue(memory.version==3 && memory.receipts.size()==3 && memory.blocksPlacedTotal==78
                            && helper.getLevel().getBlockState(fixture.t.p(5,3)).is(Blocks.BRICKS),
                            "west bridge only should be replaced");
                } else if (scenario.equals("courtyard")) {
                    helper.assertTrue(memory.version==1 && memory.receipts.size()==1 && memory.blocksPlacedTotal==751
                                    && helper.getLevel().getBlockState(p.offset(1,2,11)).is(Blocks.CHEST)
                                    && helper.getLevel().getBlockState(p.offset(9,9,7)).is(Blocks.LADDER)
                                    && helper.getLevel().getBlockState(p.offset(7,2,2)).isAir(),
                            "court gate, chest or shaft missing");
                } else {
                    helper.assertTrue(fixture.rejected && memory.version==3 && memory.receipts.size()==4
                            && helper.getLevel().getBlockState(fixture.t.p(3,3).north()).isAir(),
                            "transaction count, deletion or conflict recovery");
                }
                helper.succeed();
            } catch (java.io.IOException e) {
                helper.fail(e.getMessage());
            } finally {
                if (!child.isAlive() || helper.getTick()>=24000) {
                    mcp.stop();
                    worker.close();
                }
            }
        });
    }
}
