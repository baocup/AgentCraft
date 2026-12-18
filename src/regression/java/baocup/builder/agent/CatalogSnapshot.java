package baocup.builder.agent;

import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/** 快照与发布说明均从运行时注册表产生。构建仅核对，显式运行 generateBuilderCatalog 才改文件。 */
public final class CatalogSnapshot {
    private static int checked;

    public static void main(String[] args) throws Exception {
        boolean write = "generateBuilderCatalog".equals(args[0]);
        Path folder = Path.of(args[2]);
        JsonObject manifest = ToolCatalog.capabilities();
        manifest.addProperty("modVersion",args[1]);
        JsonArray tools = ToolCatalog.list();
        manifest.add("tools",tools);
        StringBuilder md = new StringBuilder("# Minecraft Builder 工具清单\n\n");
        md.append("适用版本 `").append(args[1]).append("`，网络协议 `").append(CommitProtocol.VERSION)
                .append("`，MCP `").append(McpServer.PROTOCOL_VERSION).append("`，共 ").append(tools.size())
                .append(" 个工具。完整参数和约束见 [JSON 清单](minecraft-builder-tools.json)，")
                .append("运行环境的实际限额与归档状态以 `get_capabilities` 为准。\n\n")
                .append("工具集 SHA-256 为 `").append(manifest.get("toolFingerprint").getAsString()).append("`。")
                .append("通过 `get_tool_help(name)` 按需查询单个定义。")
                .append("如需精简发现，可在 `tools/list` 的 params 中传 `detail=summary`。\n\n")
                .append("| 工具 | 只读 | 必填参数 | 用途 |\n|---|---|---|---|\n");
        for (JsonElement e : tools) {
            JsonObject tool = e.getAsJsonObject();
            String name = tool.get("name").getAsString();
            JsonObject schema = tool.getAsJsonObject("inputSchema");
            if (!tool.equals(ToolCatalog.help(name).get("tool"))) throw new AssertionError(name+" help");
            verify(schema,name);
            String required = schema.has("required") ? schema.getAsJsonArray("required").asList().stream()
                    .map(a->"`"+a.getAsString()+"`").collect(Collectors.joining(", ")) : "";
            md.append("| `").append(name).append("` | ")
                    .append(tool.getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean()?"是":"否")
                    .append(" | ").append(required.isEmpty()?"—":required).append(" | ")
                    .append(tool.get("description").getAsString().replace("|","\\|").replace("\n"," ")).append(" |\n");
        }
        md.append("\n本页由 `gradlew generateBuilderCatalog` 生成，运行 `gradlew check` 校验一致性。\n");
        sync(folder.resolve("minecraft-builder-tools.json"),Json.PRETTY.toJson(manifest)+"\n",write);
        sync(folder.resolve("minecraft-builder-tools.md"),md.toString(),write);
        Path examples = folder.getParent().resolve("Agent-plugins/minecraft-builder/skills/minecraft-builder/examples");
        try (var files = Files.list(examples)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                for (var item : Json.GSON.fromJson(Files.readString(file),JsonArray.class)) {
                    var call = item.getAsJsonObject();
                    if (!"tools/call".equals(Json.str(call,"method",""))) continue;
                    var params = call.getAsJsonObject("params");
                    var issue = ToolCatalog.validate(Json.str(params,"name",""),params.getAsJsonObject("arguments"));
                    if (issue!=null) throw new AssertionError(file+" id "+call.get("id")+" "+issue);
                }
            }
        }
        System.out.println("Verified "+tools.size()+" tools and "+checked+" schema rules.");
    }

    private static void verify(JsonObject schema,String key) {
        checked++;
        if (schema.has("default")) test(schema,schema.get("default"),key,true);
        if (schema.has("enum")) {
            for (var expected : schema.getAsJsonArray("enum")) test(schema,expected,key,true);
            test(schema,Json.GSON.toJsonTree("__invalid__"),key,false);
        }
        for (String limit : List.of("minimum","maximum")) if (schema.has(limit)) {
            double n = schema.get(limit).getAsDouble();
            test(schema,schema.get(limit),key,true);
            test(schema,Json.GSON.toJsonTree(n+(limit.equals("minimum")?-1:1)),key,false);
        }
        if (schema.has("properties")) {
            var props = schema.getAsJsonObject("properties");
            if (schema.has("required")) for (var field : schema.getAsJsonArray("required")) {
                if (!props.has(field.getAsString())) throw new AssertionError(key+" missing "+field);
            }
            for (var prop : props.entrySet()) verify(prop.getValue().getAsJsonObject(),key+"."+prop.getKey());
        }
        if (schema.has("items")) verify(schema.getAsJsonObject("items"),key+"[]");
        for (String list : List.of("oneOf","prefixItems")) if (schema.has(list)) {
            for (var field : schema.getAsJsonArray(list)) verify(field.getAsJsonObject(),key+"[]");
        }
    }

    private static void test(JsonObject schema, JsonElement value, String key, boolean valid) {
        String error = ToolCatalog.problem(schema,value,key);
        if ((error==null)!=valid) throw new AssertionError("Schema boundary "+key+" for "+value);
    }

    private static void sync(Path path,String contents,boolean write) throws Exception {
        if (write) Files.writeString(path,contents, StandardCharsets.UTF_8);
        else if (!Files.exists(path) || !Files.readString(path).replace("\r\n","\n").equals(contents))
            throw new AssertionError("工具契约已改变，请运行 gradlew generateBuilderCatalog 并复核 "+path);
    }
}
