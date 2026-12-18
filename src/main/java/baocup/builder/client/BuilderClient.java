package baocup.builder.client;

import baocup.builder.BuilderMod;
import baocup.builder.net.ModPackets;
import baocup.builder.util.Json;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** 客户端入口：注入 S2C 回调、注册左键选点监听，并在本地启动外部 Agent 的 MCP 接口。 */
@Mod(value = BuilderMod.MODID, dist = Dist.CLIENT)
public class BuilderClient {
    /** 配置要等注册完成后才可读，所以推迟到第一次客户端 tick 再启动本地宿主。 */
    private static boolean hostStarted;
    private static final StateAssembler snapshots = new StateAssembler();

    public BuilderClient(ModContainer container) {
        BuilderMod.clientStateHandler = BuilderClient::onState;
        BuilderMod.clientQueryHandler = ClientBuildHost.INSTANCE::onQueryResult;
        NeoForge.EVENT_BUS.register(new SelectionInput());
        NeoForge.EVENT_BUS.register(new RegionPreviewRenderer());
        NeoForge.EVENT_BUS.addListener(BuilderClient::onClientTick);
        NeoForge.EVENT_BUS.addListener(BuilderClient::onLogout);
    }

    private static void onLogout(net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut event) {
        snapshots.clear();
        if (hostStarted) ClientBuildHost.INSTANCE.disconnect();
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        if (!hostStarted) {
            hostStarted = true;
            ClientBuildHost.INSTANCE.init();
        }
        ClientBuildHost.INSTANCE.tick();
    }

    private static void onState(ModPackets.S2CState payload) {
        Minecraft mc = Minecraft.getInstance();
        final ClientState snapshot;
        try {
            String body = snapshots.accept(payload.taskId(), payload.json(), payload.seq(), payload.last());
            if (body == null) return;
            snapshot = Json.GSON.fromJson(body, ClientState.class);
            if (snapshot == null || !payload.taskId().equals(snapshot.taskId) || snapshot.worldId.isBlank()) {
                throw new IllegalArgumentException("状态未绑定正确的世界或任务");
            }
        } catch (RuntimeException ex) {
            BuilderMod.LOGGER.warn("[建造] 状态快照无效，保留上一份完整快照", ex);
            return;
        }
        mc.execute(() -> {
            RegionPreviewRenderer.onState(snapshot);
            ClientBuildHost.INSTANCE.onState(snapshot);
            if (payload.open()) {
                mc.setScreen(new BuilderScreen(snapshot));
            } else if (mc.screen instanceof BuilderScreen screen && screen.taskId.equals(snapshot.taskId)) {
                screen.applyState(snapshot);
            }
        });
    }
}
