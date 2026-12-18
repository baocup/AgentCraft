package baocup.builder.net;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import baocup.builder.BuilderMod;

/** AgentCraft 同版本客户端与服务端的载荷定义。 */
public final class ModPackets {
    /**
     * Minecraft 1.21.1 的 ClientboundCustomPayloadPacket 硬上限是 1048576 字节，
     * 留一点余量给 packet id 与其它字段。这里只是协议物理极限，不是内容限制。
     */
    public static final int MAX_JSON = 1000000;

    private ModPackets() {
    }

    public record C2SAction(String taskId, String action, String data) implements CustomPacketPayload {
        public static final Type<C2SAction> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(BuilderMod.MODID, "action"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SAction> STREAM_CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeUtf(value.taskId, 128);
                    buf.writeUtf(value.action, 64);
                    buf.writeUtf(value.data == null ? "" : value.data, MAX_JSON);
                },
                buf -> new C2SAction(buf.readUtf(128), buf.readUtf(64), buf.readUtf(MAX_JSON)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** 协议 v2。头和分片独立校验，拒收时即使正文损坏也可以回传关联标识。 */
    public record C2SCommit(String taskId, String commitId, String header, String batch)
            implements CustomPacketPayload {
        public static final Type<C2SCommit> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(BuilderMod.MODID, "commit"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SCommit> STREAM_CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeUtf(value.taskId, 100);
                    buf.writeUtf(value.commitId, 36);
                    buf.writeUtf(value.header, 4096);
                    buf.writeUtf(value.batch, 27000);
                },
                buf -> new C2SCommit(buf.readUtf(100), buf.readUtf(36),
                        buf.readUtf(4096), buf.readUtf(27000)));

        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    /** 客户端向服务端查询真实世界 / 提交状态 / 归档版本。 */
    public record C2SQuery(String taskId, String requestId, String query, String payload)
            implements CustomPacketPayload {
        public static final Type<C2SQuery> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(BuilderMod.MODID, "query"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SQuery> STREAM_CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeUtf(value.taskId, 128);
                    buf.writeUtf(value.requestId, 64);
                    buf.writeUtf(value.query, 64);
                    buf.writeUtf(value.payload == null ? "{}" : value.payload, MAX_JSON);
                },
                buf -> new C2SQuery(buf.readUtf(128), buf.readUtf(64), buf.readUtf(64),
                        buf.readUtf(MAX_JSON)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /**
     * 服务端查询结果，requestId 用于和发起的查询配对。
     *
     * <p>大结果（如 ground_columns 逐列地形）的 JSON 会超过 {@link #MAX_JSON} 字符上限，
     * 直接 writeUtf 会抛 EncoderException 并把玩家踢下线。因此服务端把超大 JSON 切成多块，
     * 每块单独成包：{@code seq} 从 0 递增，{@code last} 标记最后一块；客户端按 requestId
     * 顺序拼接还原后再解析。单包结果 seq=0、last=true，与旧行为等价。
     */
    public record S2CQueryResult(String requestId, String json, int seq, boolean last)
            implements CustomPacketPayload {
        public static final Type<S2CQueryResult> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(BuilderMod.MODID, "query_result"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CQueryResult> STREAM_CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeUtf(value.requestId, 64);
                    buf.writeUtf(value.json == null ? "" : value.json, MAX_JSON);
                    buf.writeVarInt(value.seq);
                    buf.writeBoolean(value.last);
                },
                buf -> new S2CQueryResult(buf.readUtf(64), buf.readUtf(MAX_JSON),
                        buf.readVarInt(), buf.readBoolean()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record S2CState(String taskId, boolean open, String json, int seq, boolean last)
            implements CustomPacketPayload {
        public S2CState(String taskId, boolean open, String json) {
            this(taskId, open, json, 0, true);
        }
        public static final Type<S2CState> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(BuilderMod.MODID, "state"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CState> STREAM_CODEC = StreamCodec.of(
                (buf, value) -> {
                    buf.writeUtf(value.taskId, 128);
                    buf.writeBoolean(value.open);
                    buf.writeUtf(value.json == null ? "{}" : value.json, MAX_JSON);
                    buf.writeVarInt(value.seq);
                    buf.writeBoolean(value.last);
                },
                buf -> new S2CState(buf.readUtf(128), buf.readBoolean(), buf.readUtf(MAX_JSON),
                        buf.readVarInt(), buf.readBoolean()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
