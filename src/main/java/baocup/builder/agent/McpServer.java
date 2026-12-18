package baocup.builder.agent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import baocup.builder.BuilderMod;
import baocup.builder.util.Json;

/**
 * 极简 MCP（Model Context Protocol）服务端：JSON-RPC 2.0 over HTTP。
 *
 * 外部 Agent（Codex / Claude Code / Cursor / WorkBuddy / DeepSeekHarness …）用
 * streamable HTTP 方式连 {@code http://127.0.0.1:<port>/mcp}，
 * 通过 {@code tools/call} 直接驱动游戏内建造，不需要轮询任何文件。
 */
public final class McpServer {
    /** 与 2025-06-18 版 MCP 规范对齐；客户端传更老的版本也会被接受。 */
    public static final String PROTOCOL_VERSION = "2025-06-18";
    private static final String SERVER_NAME = "minecraft-builder";
    private static final String SERVER_VERSION = "2.0.0";

    private final String token;
    private final Supplier<JsonArray> toolsSupplier;
    private final BiFunction<String, JsonObject, JsonObject> toolCaller;

    private HttpServer http;
    private ExecutorService pool;
    /** MCP 规范要求 initialize 回包带 Mcp-Session-Id；宽松模式不强制客户端回传。 */
    private final String sessionId = java.util.UUID.randomUUID().toString().replace("-", "");

    public McpServer(String token, Supplier<JsonArray> toolsSupplier,
                     BiFunction<String, JsonObject, JsonObject> toolCaller) {
        this.token = token == null ? "" : token.trim();
        this.toolsSupplier = toolsSupplier;
        this.toolCaller = toolCaller;
    }

    public void start(String host, int port) throws IOException {
        http = HttpServer.create(new InetSocketAddress(host, port), 32);
        pool = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "builder-mcp");
            thread.setDaemon(true);
            return thread;
        });
        http.setExecutor(pool);
        http.createContext("/mcp", this::handle);
        http.start();
        BuilderMod.LOGGER.info("[建造] MCP 已监听 http://{}:{}/mcp（Tool calling 直连，不读文件）",
                host, port());
    }

    public int port() { return http == null ? -1 : http.getAddress().getPort(); }

    public void stop() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"error\":\"MCP 端点只接受 POST\"}");
                return;
            }
            if (!authorized(exchange)) {
                respond(exchange, 401, "{\"error\":\"MCP token 不匹配\"}");
                return;
            }
            JsonElement request;
            try (InputStream in = exchange.getRequestBody()) {
                byte[] raw = in.readNBytes(32*1024*1024+1);
                if (raw.length>32*1024*1024) {
                    respond(exchange,413,rpcError(-32600,"请求超过 32 MiB，请分批调用").toString());
                    return;
                }
                if (raw.length==0) throw new IllegalArgumentException("空请求");
                request = Json.GSON.fromJson(new String(raw, StandardCharsets.UTF_8), JsonElement.class);
            } catch (Exception e) {
                respond(exchange, 400, rpcError(-32700, "请求不是合法 JSON").toString());
                return;
            }
            boolean initialize = containsInitialize(request);
            JsonElement response = dispatch(request);
            if (response == null) {
                // 通知（notifications/initialized 等）按规范返回 202 且无 body
                if (initialize) {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
                }
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            if (initialize) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
            }
            respond(exchange, 200, Json.GSON.toJson(response));
        } finally {
            exchange.close();
        }
    }

    private boolean authorized(HttpExchange exchange) {
        if (token.isBlank()) {
            return true;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null) {
            return false;
        }
        String value = header.trim();
        if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            value = value.substring(7).trim();
        }
        return token.equals(value);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static boolean containsInitialize(JsonElement request) {
        if (request == null || request.isJsonNull()) {
            return false;
        }
        if (request.isJsonArray()) {
            for (JsonElement element : request.getAsJsonArray()) {
                if (isInitialize(element)) {
                    return true;
                }
            }
            return false;
        }
        return isInitialize(request);
    }

    private static boolean isInitialize(JsonElement element) {
        return element != null && element.isJsonObject()
                && "initialize".equals(Json.str(element.getAsJsonObject(), "method", ""));
    }

    /** 支持单条与批量 JSON-RPC；通知不产生响应。 */
    public JsonElement dispatch(JsonElement request) {
        if (request == null || request.isJsonNull()) {
            return rpcError(-32600, "无效 JSON-RPC 请求");
        }
        if (request.isJsonArray()) {
            if (request.getAsJsonArray().isEmpty()) return rpcError(-32600, "空批次");
            JsonArray responses = new JsonArray();
            for (JsonElement item : request.getAsJsonArray()) {
                JsonObject one = dispatchOne(item);
                if (one != null) {
                    responses.add(one);
                }
            }
            return responses.isEmpty() ? null : responses;
        }
        return dispatchOne(request);
    }

    private static JsonObject rpcError(int code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", com.google.gson.JsonNull.INSTANCE);
        response.add("error", error(code, message));
        return response;
    }

    private JsonObject dispatchOne(JsonElement element) {
        if (element == null || !element.isJsonObject()) return rpcError(-32600, "无效请求");
        JsonObject request = element.getAsJsonObject();
        if (!"2.0".equals(Json.str(request, "jsonrpc", "")) || Json.str(request, "method", "").isBlank()
                || !request.get("method").isJsonPrimitive() || !request.getAsJsonPrimitive("method").isString()) {
            return rpcError(-32600, "无效请求");
        }
        JsonElement id = request.get("id");
        if (id != null && !id.isJsonNull() && (!id.isJsonPrimitive() || id.getAsJsonPrimitive().isBoolean()))
            return rpcError(-32600,"无效请求编号");
        if (id == null || id.isJsonNull()) {
            return null;
        }
        String method = Json.str(request, "method", "");
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id);
        if ("tools/call".equals(method)) {
            JsonObject params = Json.child(request, "params");
            if (params == null || Json.str(params, "name", "").isBlank()
                    || !params.get("name").isJsonPrimitive() || !params.getAsJsonPrimitive("name").isString()
                    || params.has("arguments") && !params.get("arguments").isJsonObject()) {
                response.add("error", error(-32602, "工具参数无效"));
                return response;
            }
        }
        try {
            JsonObject result = switch (method) {
                case "initialize" -> initializeResult();
                case "ping" -> new JsonObject();
                case "tools/list" -> toolsList(Json.child(request, "params"));
                case "tools/call" -> toolCall(request.getAsJsonObject("params"));
                default -> null;
            };
            if (result == null) {
                response.add("error", error(-32601, "未实现的方法：" + method));
            } else {
                response.add("result", result);
            }
        } catch (Exception e) {
            BuilderMod.LOGGER.warn("[建造] MCP 处理 {} 失败：{}", method, e.toString());
            response.add("error", error(-32603, "服务端异常：" + e));
        }
        return response;
    }

    private JsonObject initializeResult() {
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", PROTOCOL_VERSION);
        JsonObject capabilities = new JsonObject();
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", false);
        capabilities.add("tools", tools);
        result.add("capabilities", capabilities);
        JsonObject info = new JsonObject();
        info.addProperty("name", SERVER_NAME);
        info.addProperty("version", SERVER_VERSION);
        result.add("serverInfo", info);
        result.addProperty("instructions", "先取 get_capabilities 和 get_context。手杖模式省略 agentId，"
                + "注册模式先 agent_register 再 claim_bounds，后续带 agentId。绝对坐标，本地修改需 submit_build，"
                + "按 commitId 等待并对账。detail=summary 精简回执，get_tool_help 查看单工具参数。");
        return result;
    }

    private JsonObject toolsList(JsonObject params) {
        JsonArray tools = toolsSupplier == null ? new JsonArray() : toolsSupplier.get();
        if (tools == null) {
            tools = new JsonArray();
        }
        JsonObject result = new JsonObject();
        if ("summary".equals(Json.str(params, "detail", ""))) {
            JsonArray brief = new JsonArray();
            for (JsonElement element : tools) {
                JsonObject one = element.getAsJsonObject().deepCopy();
                one.add("inputSchema", com.google.gson.JsonParser.parseString("{type:'object'}"));
                brief.add(one);
            }
            tools = brief;
        }
        result.add("tools", tools);
        return result;
    }

    private JsonObject toolCall(JsonObject params) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        boolean failed = false;
        try {
            if (params == null) {
                throw new IllegalArgumentException("缺少 params");
            }
            String name = Json.str(params, "name", "");
            JsonObject arguments = params.getAsJsonObject("arguments");
            if (arguments == null) {
                arguments = new JsonObject();
            }
            long start = System.nanoTime();
            JsonObject payload = toolCaller == null ? null
                    : toolCaller.apply(name, arguments);
            if (payload == null) {
                payload = new JsonObject();
                payload.addProperty("error", "未知工具：" + name);
            }
            payload = payload.deepCopy();
            failed = ToolResults.failed(name, payload);
            payload.remove("isError");
            JsonElement queue = payload.remove("_queueMicros");
            String run = Json.str(Json.child(params,"_meta"),"agentcraft/run","");
            if (run.matches("[a-f0-9]{32}")) {
                JsonObject metrics = new JsonObject();
                metrics.addProperty("run", run);
                metrics.addProperty("callMicros",(System.nanoTime()-start)/1000L);
                if (queue!=null) metrics.add("queueMicros",queue);
                for (String key : new String[]{"sampledColumns","loadedColumns","reads","scanned","checked",
                        "tickMicros","peakTickMicros","totalTickMicros","commitTicks","written","rejected"}) {
                    var value = payload.get(key);
                    if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                        metrics.add(key,value);
                    }
                }
                if (failed) metrics.addProperty("failure",Json.str(payload,"code","UNKNOWN"));
                JsonObject metadata = new JsonObject();
                metadata.add("agentcraft/metrics",metrics);
                result.add("_meta",metadata);
            }
            if (Json.bool(Json.child(params, "_meta"), "structuredContent", false)) result.add("structuredContent", payload);
            JsonObject text = new JsonObject();
            text.addProperty("type", "text");
            text.addProperty("text", Json.GSON.toJson(payload));
            content.add(text);
        } catch (Exception e) {
            failed = true;
            JsonObject text = new JsonObject();
            text.addProperty("type", "text");
            JsonObject payload = new JsonObject();
            payload.addProperty("error", e.getMessage() == null ? e.toString() : e.getMessage());
            text.addProperty("text", Json.GSON.toJson(payload));
            content.add(text);
        }
        result.add("content", content);
        result.addProperty("isError", failed);
        return result;
    }

    private static JsonObject error(int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        return error;
    }
}
