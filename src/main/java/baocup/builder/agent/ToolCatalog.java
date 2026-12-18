package baocup.builder.agent;

import baocup.builder.util.Json;
import com.google.gson.*;
import java.util.*;

/** MCP 工具契约。完整定义、轻量发现、单工具帮助、快照和运行时校验共用这里的参数。 */
public final class ToolCatalog {
    private ToolCatalog() {}
    private static final JsonArray ALL = definitions();
    private static final String HASH = CommitProtocol.fingerprint(Json.GSON.toJson(ALL));
    private static final Map<String, JsonObject> index = new LinkedHashMap<>();
    static {
        for (var item : ALL) {
            JsonObject tool = item.getAsJsonObject();
            if (index.put(tool.get("name").getAsString(), tool) != null) throw new IllegalStateException("重复工具");
        }
    }

    public static JsonArray list() { return ALL.deepCopy(); }

    public static JsonObject capabilities() {
        JsonObject o = new JsonObject();
        o.addProperty("protocol", CommitProtocol.VERSION);
        o.addProperty("mcpVersion", McpServer.PROTOCOL_VERSION);
        o.addProperty("toolCount", ALL.size());
        o.addProperty("toolFingerprint", HASH);
        o.add("detail", Json.toArray(List.of("summary", "full", "compact")));
        o.addProperty("transactions", true);
        o.addProperty("clientCommitId", true);
        o.addProperty("planCompareAndSet", true);
        o.addProperty("worldSaved", "UNKNOWN");
        o.addProperty("modVersion", baocup.builder.BuilderMod.version());
        o.addProperty("projectSnapshot",true);
        o.addProperty("previewIndex",true);
        o.addProperty("maxRouteTargets",128);
        o.addProperty("maxPathPoints",Walkability.MAX_PATH_POINTS);
        return o;
    }

    public static JsonObject help(String tool) {
        JsonObject out = new JsonObject();
        if (!index.containsKey(tool)) {
            out.addProperty("error", "未知工具 " + tool);
            out.addProperty("code", "UNSUPPORTED");
            return out;
        }
        out.add("tool", index.get(tool).deepCopy());
        if (tool.equals("draw_shape")) out.addProperty("syntax", AgentTools.EXPRESSION_SYNTAX);
        if (tool.equals("build_component")) {
            out.add("examples", JsonParser.parseString("""
                [{"type":"stair","from":[0,10,0],"to":[4,6,0],"width":1},
                 {"type":"stair","kind":"switchback","from":[0,1,0],"to":[0,6,2],"width":2},
                 {"type":"stair","kind":"spiral","from":[2,1,1],"to":[2,9,1],"cx":1,"cz":1,"radius":1,"stepsPerTurn":8}]
                """));
        }
        return out;
    }

    public static JsonObject validate(String name, JsonObject args) {
        JsonObject def = index.get(name);
        if (def == null) return invalid("未知工具 " + name);
        String problem = problem(def.getAsJsonObject("inputSchema"),args,name);
        if (problem != null) return invalid("参数不符合契约 " + problem);
        if (name.equals("build_component")) {
            String type = Json.str(args,"type","");
            List<String> fields = switch(type) {
                case "wall" -> List.of("path");
                case "stair" -> List.of("from","to");
                case "tower", "arch" -> List.of("center");
                default -> List.of("footprint");
            };
            for (String field : fields) if (!args.has(field)) return invalid(type+" 缺少参数 "+field);
            if (type.equals("arch") && !baocup.builder.agent.component.Components.normalize(args)
                    .getAsJsonObject("center").has("y")) return invalid("拱门需要 [x,y,z] 三维中心");
        }
        if (name.equals("read_state") && "region".equals(Json.str(args,"detail","")) && !args.has("region"))
            return invalid("detail=region 需要 region");
        return null;
    }

    /** 校验本清单使用的 Schema 子集，保留未声明的旧扩展字段。 */
    static String problem(JsonObject rule, JsonElement value, String path) {
        if (value==null || value.isJsonNull()) return path;
        if (rule.has("oneOf")) {
            int matches = 0;
            for (var one : rule.getAsJsonArray("oneOf")) {
                if (problem(one.getAsJsonObject(),value,path)==null) matches++;
            }
            if (matches!=1) return path;
        }
        if (rule.has("enum") && !rule.getAsJsonArray("enum").contains(value)) return path;
        String type = Json.str(rule,"type","");
        var primitive = value.isJsonPrimitive() ? value.getAsJsonPrimitive() : null;
        switch (type) {
            case "object" -> {
                if (!value.isJsonObject()) return path;
                JsonObject obj = value.getAsJsonObject();
                if (rule.has("required")) for (var field : rule.getAsJsonArray("required")) {
                    if (!obj.has(field.getAsString())) return path+"."+field.getAsString();
                }
                for (var field : obj.entrySet()) {
                    var sub = Json.child(Json.child(rule,"properties"),field.getKey());
                    if (sub==null) continue;
                    String error = problem(sub,field.getValue(),path+"."+field.getKey());
                    if (error!=null) return error;
                }
            }
            case "array" -> {
                if (!value.isJsonArray()) return path;
                var a = value.getAsJsonArray();
                if (a.size()<Json.integer(rule,"minItems",0) || a.size()>Json.integer(rule,"maxItems",Integer.MAX_VALUE))
                    return path;
                var prefix = rule.getAsJsonArray("prefixItems");
                JsonObject common = Json.child(rule,"items");
                if (prefix==null && common==null) return null;
                for (int i=0;i<a.size();i++) {
                    var child = prefix!=null && i<prefix.size() ? prefix.get(i).getAsJsonObject() : common;
                    if (child==null) continue;
                    var error = problem(child,a.get(i),path+"["+i+"]");
                    if (error!=null) return error;
                }
            }
            case "integer","number" -> {
                if (primitive==null || !primitive.isNumber()) return path;
                double number = primitive.getAsDouble();
                if (!Double.isFinite(number) || number<Json.dbl(rule,"minimum",-Double.MAX_VALUE)
                        || number>Json.dbl(rule,"maximum",Double.MAX_VALUE)) return path;
                if (type.equals("integer")) {
                    try {
                        if (Json.str(rule,"format","").equals("int64")) primitive.getAsBigDecimal().longValueExact();
                        else primitive.getAsBigDecimal().intValueExact();
                    } catch (ArithmeticException | NumberFormatException e) { return path; }
                }
            }
            case "string" -> {
                if (primitive==null || !primitive.isString()) return path;
                String text = primitive.getAsString();
                if (text.length()<Json.integer(rule,"minLength",0) || text.length()>Json.integer(rule,"maxLength",Integer.MAX_VALUE)
                        || rule.has("pattern") && !text.matches(rule.get("pattern").getAsString())) return path;
            }
            case "boolean" -> {
                if (primitive==null || !primitive.isBoolean()) return path;
            }
            default -> {}
        }
        return null;
    }

    private static JsonObject invalid(String error) {
        JsonObject out = new JsonObject();
        out.addProperty("error", error);
        out.addProperty("code", "INVALID_ARGUMENT");
        return out;
    }

    private static void range(JsonObject props, String key, int min, int max, int fallback) {
        JsonObject rule = new JsonObject();
        rule.addProperty("type", "integer");
        rule.addProperty("minimum", min);
        rule.addProperty("maximum", max);
        rule.addProperty("default", fallback);
        props.add(key, rule);
    }

    private static void add(JsonObject properties, String json) {
        JsonParser.parseString("{" + json + "}").getAsJsonObject().entrySet()
                .forEach(e -> properties.add(e.getKey(), e.getValue()));
    }

    private static void parameters(String name, JsonObject props) {
        for (String key : List.of("bounds","region","expectedBounds")) if (props.has(key)) {
            JsonObject array = props.getAsJsonObject(key);
            array.addProperty("minItems",6);
            array.addProperty("maxItems",6);
        }
        if (props.has("leaseSeconds")) add(props,"leaseSeconds:{type:'integer',minimum:30,maximum:86400,description:'默认取服务器配置'}");
        switch (name) {
            case "read_state" -> {
                add(props,"detail:{type:'string',enum:['summary','compact','full','region'],default:'summary'},maxBlocks:{type:'integer',minimum:1,maximum:200000,description:'默认取 agentMaxReadBlocks'}");
            }
            case "list_materials" -> {
                range(props,"limit",1,100,40);
                range(props,"offset",0,Integer.MAX_VALUE-100,0);
            }
            case "validate_build" -> add(props,"maxComponents:{type:'integer',minimum:1,description:'省略时不限制'}");
            case "get_report","export_draft" -> {
                range(props,"limit",1,name.equals("get_report")?16384:8192,4096);
                range(props,"offset",0,Integer.MAX_VALUE,0);
            }
            case "capture" -> {
                range(props,"margin",0,64,12);
                range(props,"terrainBudget",10000,300000,150000);
                add(props,"maxCameras:{type:'integer',minimum:1,maximum:16,description:'受 visionMaxImages 限制'},"
                        + "includeDraft:{type:'boolean',default:true,description:'world 模式设为 false 时仅显示当前世界，便于核实落地结果'},"
                        + "groundGrid:{type:'boolean',description:'仅 session 可用，world 始终禁用'}");
                JsonObject camera = props.getAsJsonObject("cameras").getAsJsonObject("items").getAsJsonObject("properties");
                add(camera,"fov:{type:'number',minimum:20,maximum:110,default:70,description:'垂直视场角'},orthographic:{type:'boolean'},orthoWidth:{type:'number',minimum:0}");
            }
            case "survey_terrain" -> {
                range(props, "maxGrid", 8, TerrainSurvey.MAX_GRID_LIMIT, TerrainSurvey.DEFAULT_MAX_GRID);
                range(props, "scanBudget", 4096, TerrainSurvey.MAX_BUDGET, TerrainSurvey.DEFAULT_BUDGET);
                range(props, "tolerance", 0, 16, 1);
                range(props, "step", 0, Integer.MAX_VALUE, 0);
                add(props, "fixedStep:{type:'boolean',default:false},offset:{type:'integer',minimum:0,default:0}");
            }
            case "ground_columns" -> {
                range(props, "maxColumns", 1, 262144, 65536);
                range(props, "scanBudget", 4096, TerrainSurvey.MAX_BUDGET, TerrainSurvey.MAX_BUDGET);
                add(props, "offset:{type:'integer',minimum:0,default:0}");
                range(props, "step", 1, Integer.MAX_VALUE, 1);
                add(props, "footprint:{type:'array',items:{type:'integer'},minItems:4,maxItems:4},bounds:{type:'array',items:{type:'integer'},minItems:6,maxItems:6}");
            }
            case "read_world" -> {
                range(props, "scanBudget", 256, 131072, 32768);
                range(props, "limit", 1, 8192, 4096);
                add(props, "includeState:{type:'boolean',default:false},includeAir:{type:'boolean',default:false},cursor:{type:'array',minItems:3,maxItems:3,items:{type:'integer'}}");
            }
            case "get_build_status" -> add(props, "commitId:{type:'string'}");
            case "resume" -> {
                props.remove("offset");
                range(props, "limit", 1, 8192, 4096);
                range(props, "maxBlocks", 1, 4000000, 400000);
                add(props, "mode:{type:'string',enum:['archive','world','auto'],default:'archive'},version:{type:'integer',minimum:0}");
            }
            case "revert" -> add(props, "regionId:{type:'string'},confirm:{type:'boolean',default:false},previewHash:{type:'string'}");
            case "reconcile" -> {
                props.remove("root");
                range(props, "maxBlocks", 1, 2000000, 100000);
                range(props, "sampleLimit", 0, 2000, 3);
                add(props, """
                       version:{type:'integer',minimum:1},repair:{type:'boolean',default:false,description:'仅预演，绝不自动覆盖'},
                       offset:{type:'integer',minimum:0},cursor:{type:'string'},strict:{type:'boolean'},allowNatural:{type:'boolean'}
                       """);
            }
            case "build_component" -> {
                add(props, """
                    kind:{type:'string',enum:['straight','switchback','spiral','round','square','gable','hip','flat','cone','dome']},
                    solidUnder:{type:'boolean'},stepsPerTurn:{type:'integer',minimum:8,maximum:512,description:'螺旋梯每圈为 8×radius'},
                    cx:{type:'integer'},cz:{type:'integer'},steps:{type:'integer'},clockwise:{type:'boolean'},reverse:{type:'boolean'},
                    floors:{type:'integer'},floorEvery:{type:'integer'},hollow:{type:'boolean'},baseY:{type:'integer'},
                    top:{type:'string',enum:['crenel','cone','roof']},y:{type:'integer'},pier:{type:'integer'},pierHeight:{type:'integer'},
                    axis:{type:'string',enum:['x','z']},depth:{type:'integer'},seed:{type:'integer',format:'int64'},
                    thickness:{type:'integer',minimum:1,maximum:4096,default:1},material:{type:'string'},
                    foundation:{type:'boolean',default:true},skirt:{type:'integer',minimum:0,maximum:4096,default:2},
                    clearAbove:{type:'integer',minimum:0,maximum:4096,default:12},rejectOnSteep:{type:'boolean',default:true},
                    earthworkBudget:{type:'integer',minimum:0,default:200000},maxRelief:{type:'integer',minimum:1,default:6},
                    pitch:{type:'number',minimum:0.25,maximum:3,default:1},width:{type:'integer',minimum:1,maximum:32},
                    gates:{type:'array',items:{type:'array',minItems:2,maxItems:2,items:{type:'integer'}}},
                    path:{type:'array',minItems:2,items:{type:'array',minItems:2,maxItems:2,items:{type:'integer'}}}
                    """);
                props.getAsJsonObject("center").addProperty("maxItems",3);
                for (String key : List.of("from","to","center")) {
                    JsonArray alternatives = new JsonArray();
                    alternatives.add(props.get(key));
                    JsonObject object = JsonParser.parseString("{type:'object',properties:{x:{type:'integer'},y:{type:'integer'},z:{type:'integer'}}}").getAsJsonObject();
                    object.add("required",Json.toArray(key.equals("center")?List.of("x","z"):List.of("x","y","z")));
                    alternatives.add(object);
                    JsonObject point = new JsonObject();
                    point.add("oneOf",alternatives);
                    props.add(key,point);
                }
                for (String key : List.of("step","height","levels","crenel")) props.remove(key);
                for (String key : List.of("h","thick","span","rise","depth","pier","pierHeight","radius",
                        "gateWidth","gateHeight","maxStep","windowHeight","doorWidth","overhang","floorEvery","floors")) {
                    var rule = props.getAsJsonObject(key);
                    rule.addProperty("minimum",switch(key) {
                        case "overhang","floors" -> 0;
                        case "h","gateHeight","floorEvery" -> 2;
                        default -> 1;
                    });
                    rule.addProperty("maximum",key.equals("radius")?512:4096);
                }
            }
            case "replay_intents" -> {
                props.remove("force");
                add(props,"expectedVersion:{type:'integer',minimum:0},expectedRevision:{type:'integer',minimum:0,format:'int64'}");
            }
            case "review_build" -> {
                props.remove("gap");
                props.remove("maxSamples");
                range(props, "scanBudget", 1, 2000000, 400000);
                add(props, "projectId:{type:'string'},planId:{type:'string'}");
            }
            case "submit_build" -> add(props, """
                force:{type:'boolean',description:'兼容参数，不绕过权限、在途事务或容量限制'},
                summary:{type:'string',maxLength:512},expectedRevision:{type:'integer',format:'int64',minimum:0},expectedVersion:{type:'integer',minimum:0},
                commitId:{type:'string',pattern:'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$',description:'可预分配 UUID，回包丢失后仍可按编号查询'},
                expectedDeltaHash:{type:'string',pattern:'^[a-f0-9]{64}$',description:'按 y,x,z 排序的草稿差量 SHA-256'},
                expectedWorldHash:{type:'string',pattern:'^[a-f0-9]{64}$',description:'按 y,x,z 排序的前镜像 SHA-256'}
                """);
            case "claim_bounds" -> add(props, "preserveFocus:{type:'boolean',default:false}");
            case "update_region" -> range(props, "progress", 0, 100, 0);
            case "submit_admission" -> add(props, "requestedBlocks:{type:'integer',minimum:1}");
            case "place_blocks" -> {
                var blocks = props.getAsJsonObject("blocks");
                blocks.addProperty("minItems",1);
                blocks.addProperty("maxItems",500000);
                blocks.getAsJsonObject("items").add("prefixItems",JsonParser.parseString(
                        "[{type:'integer'},{type:'integer'},{type:'integer'},{type:'string',minLength:1},{type:'string'}]"));
            }
            case "remove_blocks" -> props.getAsJsonObject("blocks").getAsJsonObject("items")
                    .add("items",JsonParser.parseString("{type:'integer'}"));
            default -> {}
        }
        add(props,"compact:{type:'boolean',description:'兼容旧调用，detail 优先'}");
        if (!name.equals("read_state")) {
            add(props, "detail:{type:'string',enum:['summary','full','compact'],default:'full'}");
        }
    }

    private static JsonArray definitions() {
        JsonArray array = new JsonArray();
        // 本地建模工具（read_state / list_materials / place_blocks / draw_shape / remove_blocks / capture）
        // 已是 MCP 原生形式，直接并入；agentId 由下方统一注入。
        array.addAll(AgentTools.definitions());
        array.add(tool("agent_register", "注册并绑定服务器确认的玩家项目，后续携带 agentId 并先 claim_bounds。并发上限见 get_capabilities。",
                """
                        {"type":"object","properties":{
                          "name":{"type":"string","description":"Agent 名字，便于日志与 list_agents 区分"},
                          "taskId":{"type":"string","description":"可选：独占复用已有任务；留空则新建专属任务"}
                        }}"""));
        array.add(tool("agent_heartbeat",
                "Agent 心跳：刷新活跃时间，并在已认领时顺带续租（等价 renew_claim）。"
                        + "按 leaseSeconds 提前续租。无在途事务时过期释放，排队者可晋升。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "leaseSeconds":{"type":"integer","description":"续租秒数，默认取配置 claimLeaseSeconds"}
                        },"required":["agentId"]}"""));
        array.add(tool("agent_leave",
                "注销 Agent：释放它的全部认领并晋升排队者，清掉本地会话。"
                        + "已提交到世界的方块保留，接手的 Agent 用 resume 载入继续建。"
                        + "还有未提交改动时会被拒绝，确要放弃传 force=true。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "force":{"type":"boolean","description":"true=放弃未提交改动强行注销"}
                        },"required":["agentId"]}"""));
        array.add(tool("list_agents",
                "列出全部在线 Agent：agentId / 名字 / taskId / claimId / 空闲秒数 / 本地格数 / 是否有未提交改动。"
                        + "用于多 Agent 协作时查看谁在建哪块、谁还占着空间。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("claim_bounds", "认领根区内的施工范围并聚焦一级子区。仅 ACTIVE 可写，记得续租。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                                    "description":"绝对坐标 [x1,y1,z1,x2,y2,z2]"},
                          "wait":{"type":"boolean","description":"true=空间被占时排队而不是直接失败"},
                          "leaseSeconds":{"type":"integer","description":"租约秒数，默认取配置 claimLeaseSeconds"}
                        },"required":["agentId","bounds"]}"""));
        array.add(tool("renew_claim",
                "续租认领（心跳）。返回 state / queuePosition / leaseSecondsLeft；"
                        + "排队中的认领同样要续租，否则会被判死释放。认领已被回收时报错，需重新 claim_bounds。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "claimId":{"type":"string","description":"可选，默认本任务的认领"},
                          "leaseSeconds":{"type":"integer"}
                        },"required":["agentId"]}"""));
        array.add(tool("release_claim",
                "释放认领，把空间让给排队者（立即晋升）。已提交的方块留在世界里；"
                        + "建完一个区域务必释放，否则别的 Agent 只能一直排队。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "claimId":{"type":"string","description":"可选，默认本任务的认领"},
                          "reason":{"type":"string"}
                        },"required":["agentId"]}"""));
        array.add(tool("list_claims",
                "列出全部认领与排队情况：claimId / agentId / taskId / bounds / state(ACTIVE|WAITING) / "
                        + "queuePosition / 租约剩余秒数。用于判断空间是否空闲、前面排了几个人。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string","description":"可选，仅用于路由到某个任务"}
                        }}"""));
        array.add(tool("get_context", "读取当前身份、世界、项目、选区、版本和草稿状态。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string","description":"可选：指定要读取的 Agent 任务"}
                        }}"""));
        array.add(tool("list_regions",
                "列出根建造区与所有递归细分区（名称、描述、parentId、状态、进度、边界），并返回 activeRegionId。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("create_region",
                "在父区域内创建细分区；bounds 必须完整位于父区域。默认聚焦新区域，后续建模只载入它。"
                        + "嵌套最多 2 层：根区→一级子区（L1）→二级子区（L2），二级子区不能再创建子区（会被拒绝）。"
                        + "claim_bounds 已自动建好一级子区，通常只需在其下再划二级子区。"
                        + "focus=true 会切换聚焦并卸载旧区本地会话：有未提交增量时会被拒绝，"
                        + "先提交并按 commitId 确认终态再建下一区；只想登记区域不切聚焦就传 focus=false。",
                """
                        {"type":"object","properties":{
                          "parentId":{"type":"string"},"name":{"type":"string"},
                          "description":{"type":"string"},"focus":{"type":"boolean"},
                          "force":{"type":"boolean","description":"true=先保存当前草稿再切换，切回可恢复。在途事务仍不能切换"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6}
                        },"required":["name","bounds"]}"""));
        array.add(tool("update_region",
                "更新区域名称、描述、PLANNED/IN_PROGRESS/DONE 状态、0..100 进度；也可调整非根区域 bounds。"
                        + "根区（root）玩家专属：agent 不能修改根区的任何字段，只能改一级/二级子区。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string"},"name":{"type":"string"},"description":{"type":"string"},
                          "status":{"type":"string","enum":["PLANNED","IN_PROGRESS","DONE"]},
                          "progress":{"type":"integer"},"bounds":{"type":"array","items":{"type":"integer"}}
                        }}"""));
        array.add(tool("focus_region",
                "聚焦一个区域并建立独立局部体素会话；不会加载整个根工程。可直接从 A 区切到 B 区，不必先退出。"
                        + "退出聚焦回根建造区：传 id=\"root\" 或 root=true。"
                        + "切换会卸载旧区的本地会话：有未提交增量时会被拒绝，正确顺序是"
                        + "submit_build 落盘 → get_build_status 等到 done → update_region 标 DONE/100 → 再切下一区；"
                        + "需保留未提交草稿并切换可传 force=true。回执带 previousRegionId 与 commitBusy 提示。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string","description":"目标区域 id；root 表示退出聚焦回根建造区"},
                          "root":{"type":"boolean","description":"true 等价于 id=root"},
                          "force":{"type":"boolean","description":"true=先保存当前草稿再切换，切回可恢复。在途事务仍不能切换"}
                        }}"""));
        array.add(tool("delete_region",
                "删除一个非根区域及其全部后代；不会删除已经放入世界的方块。"
                        + "若删的是当前聚焦区或其祖先，聚焦会回退到父级并卸载本地会话："
                        + "有未提交增量时会被拒绝，先 submit_build 或 clear_local(force=true) 明确放弃。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string"},
                          "force":{"type":"boolean","description":"兼容参数，不绕过草稿保护"}
                        },"required":["id"]}"""));
        array.add(tool("list_forbidden_zones",
                "列出所有独立禁建区；禁建区可以超出根建造区。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("create_forbidden",
                "创建独立禁建区。建模时过滤，服务端实际放置时再次强制拦截。",
                """
                        {"type":"object","properties":{
                          "name":{"type":"string"},"description":{"type":"string"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6}
                        },"required":["bounds"]}"""));
        array.add(tool("delete_forbidden",
                "按 id 删除禁建区。",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}"));
        array.add(tool("validate_build",
                "提交前确定性校验局部体素：区域/禁建区、预期包围盒、X/Z 镜像对称、连通分量与孤立方块；"
                        + "建筑学校验额外查悬空（floatingBlocks + floatingSamples 给出可修坐标）；"
                        + "度量层返回 development（土地开发率 developmentRate/regionDevelopmentRate + 构件完整度 "
                        + "componentCounts/hasWall/hasRoof/hasFloor），取代裸覆盖率。"
                        + "发现错位、悬空或方向问题时先按可修坐标修正，不要直接提交。",
                """
                        {"type":"object","properties":{
                          "expectedBounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6},
                          "symmetry":{"type":"string","enum":["NONE","X","Z","BOTH"]},
                          "maxComponents":{"type":"integer","description":"允许的 6 邻接连通分量数，默认不限制"}
                        }}"""));
        array.add(tool("request_bounds",
                "带 agentId 时等价于 claim_bounds：在玩家总根区下认领一块空间并自动建一级子区聚焦（根区玩家专属、agent 不能改）。"
                        + "不带 agentId 是玩家单人手杖链路：设定手杖根建造范围（绝对世界坐标），写回物品并刷新选区，"
                        + "成功返回 approved=true 与生效 bounds；status=pending 说明还没同步完，稍后用 get_context 复查。"
                        + "agent 要施工请用 claim_bounds 认领总根区内的一级子区，不要试图改根区。",
                """
                        {"type":"object","properties":{
                          "bounds":{"type":"array","items":{"type":"integer"},
                            "description":"[x1,y1,z1,x2,y2,z2] 六个绝对坐标"},
                          "reason":{"type":"string","description":"为什么需要这个范围，仅写进日志"}
                        },"required":["bounds"]}"""));
        array.add(tool("survey_terrain", "按范围勘测地表、坡度和风险。显式 step 优先，预算调粗见 actualStep。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "region":{"type":"array","items":{"type":"integer"},
                            "description":"可选绝对坐标子范围 [x1,y1,z1,x2,y2,z2]，必须位于根区内"},
                          "step":{"type":"integer","description":"采样步长，默认按 maxGrid 自动；1=逐列"},
                          "maxGrid":{"type":"integer","description":"自动步长的网格约束"},
                          "tolerance":{"type":"integer","description":"台地平整容差（格），默认 1"},
                          "detail":{"type":"string","enum":["full","compact"],
                            "description":"compact 省略数值网格，只留 ASCII 与统计，省 token"},
                          "scanBudget":{"type":"integer","description":"本页实际方块读取预算"}
                        }}"""));
        array.add(tool("read_world", "分页读取真实世界。hasMore 时续传 nextCursor，可选完整状态和空气。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},
                            "description":"可选绝对坐标子范围 [x1,y1,z1,x2,y2,z2]"},
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "cursor":{"type":"array","items":{"type":"integer"},"description":"上一响应的 nextCursor [x,y,z]"},
                          "limit":{"type":"integer","description":"最多返回多少非空气方块，默认 4096，上限 8192"},
                          "scanBudget":{"type":"integer","description":"单次最多扫描格数，默认 32768，上限 131072"}
                        }}"""));
        array.add(tool("get_build_status", "按 commitId 取本次状态。done、版本、归档和待写量必须同时符合预期。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("resume", "自动分页验证当前区域后整体装入。默认 archive，world 全高度扫描，auto 只在无归档时扫描。旧版本只读。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string","description":"要恢复的区域 id，默认当前聚焦区"},
                          "offset":{"type":"integer","description":"分页起点，默认 0"},
                          "limit":{"type":"integer","description":"单页方块数，默认 4096，上限 8192"}
                        }}"""));
        array.add(tool("list_versions",
                "列出该任务所有可回滚的归档版本与当前版本，回滚前先用它确认版本号。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("revert", "预演当前区域的双向差量，核查无冲突后带 confirm 与 previewHash 执行。",
                """
                        {"type":"object","properties":{
                          "version":{"type":"integer","description":"目标版本号，留空为上一版"}
                        }}"""));
        array.add(tool("submit_build", "冻结当前差量并分片发送，按返回的 commitId 查询终态。未确认前保留基线。",
                """
                        {"type":"object","properties":{
                          "summary":{"type":"string","description":"本轮建造说明"},
                          "force":{"type":"boolean","description":"兼容参数，不能绕过准入与权限检查"}
                        }}"""));
        array.add(tool("submit_admission", "预检实际差量，超过容量须拆批，BUSY 按 retryAfterMs 等待。",
                """
                        {"type":"object","properties":{
                          "requestedBlocks":{"type":"integer","description":"打算提交多少格，用于估算等待时间，默认按本地未提交量"}
                        }}"""));
        array.add(tool("review_build", "核查已登记的项目清单、版本、区域完成状态与双向接口。仅 PASS 完整通过。",
                """
                        {"type":"object","properties":{
                          "gap":{"type":"integer","description":"邻区间距阈值（格），≤gap 视为相邻做接缝分析，默认 1，上限 8"},
                          "maxSamples":{"type":"integer","description":"每条接缝最多采样多少列，默认 600"},
                          "scanBudget":{"type":"integer","description":"归档方块扫描总预算，默认 400000"}
                        }}"""));
        array.add(tool("build_component", "按绝对坐标生成构件。楼梯用 from/to，墙用 path，拱用 center=[x,y,z]，塔用 center=[x,z]。示例见 get_tool_help。",
                """
                        {"type":"object","properties":{
                          "type":{"type":"string","enum":["wall","roof","stair","terrace","tower","arch","room","floor"]},
                          "block":{"type":"string","description":"主材方块 id"},
                          "palette":{"type":"object","description":"分配色；支持 wall/roof/roofTrim/floor/trim/foundation/glass/door/stair/fence/light -> 方块 id",
                            "properties":{"wall":{"type":"string"},"roof":{"type":"string"},"roofTrim":{"type":"string"},
                              "floor":{"type":"string"},"trim":{"type":"string"},"foundation":{"type":"string"},
                              "glass":{"type":"string"},"door":{"type":"string"},"stair":{"type":"string"},
                              "fence":{"type":"string"},"light":{"type":"string"}}},
                          "footprint":{"type":"array","items":{"type":"integer"},"minItems":4,"maxItems":4,
                            "description":"[x1,z1,x2,z2] 占地范围"},
                          "center":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
                          "radius":{"type":"integer"},
                          "path":{"type":"array","items":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
                            "description":"[[x,z],...] 路径点（墙/屋顶脊线）"},
                          "from":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3},
                          "to":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3},
                          "h":{"type":"integer"},"thick":{"type":"integer"},"height":{"type":"integer"},
                          "floorY":{"type":"integer","description":"room 地板绝对 Y；省略时贴合地形最高列"},
                          "ceiling":{"type":"boolean","description":"room 是否封闭天花，默认 true"},
                          "windows":{"type":"boolean","description":"room 是否按间隔生成对称窗户，默认 true"},
                          "windowEvery":{"type":"integer","minimum":1,"description":"窗户间隔，默认 3"},
                          "windowHeight":{"type":"integer","minimum":1,"description":"窗户高度，默认 1"},
                          "doorSide":{"type":"string","enum":["north","south","east","west"],"description":"门所在外墙，默认 south"},
                          "doorWidth":{"type":"integer","minimum":1,"description":"门洞宽度；默认 2，会生成完整双扇门"},
                          "doorHeight":{"type":"integer","minimum":2,"maximum":2,"description":"原版门固定为 2 格高"},
                          "style":{"type":"string","enum":["gable","hip","flat","cone","dome"],"description":"屋顶样式，默认 gable"},
                          "pitch":{"type":"number"},"overhang":{"type":"integer","minimum":0},"wallTop":{"type":"integer"},
                          "gableClosed":{"type":"boolean","description":"style=gable 时是否补齐两端山墙，默认 true"},
                          "closed":{"type":"boolean"},"parapet":{"type":"boolean"},"walkway":{"type":"boolean"},
                          "base":{"type":"string","enum":["terrain","level"]},"level":{"type":"integer"},
                          "maxStep":{"type":"integer"},"gates":{"type":"array"},
                          "gateWidth":{"type":"integer"},"gateHeight":{"type":"integer"},
                          "width":{"type":"integer"},"levels":{"type":"integer"},"span":{"type":"integer"},
                          "rise":{"type":"integer"},"crenel":{"type":"boolean"},"step":{"type":"integer"}
                        },"required":["type"]}"""));
        array.add(tool("replay_intents", "用原地形快照整体重放，跨版本须核对并传 expectedVersion。",
                """
                        {"type":"object","properties":{
                          "force":{"type":"boolean","description":"true=明知有未提交改动仍清空"}
                        }}"""));
        array.add(tool("ground_columns", "单列精扫地表和基础支撑，不使用未知高度。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6},
                          "root":{"type":"boolean"},"regionId":{"type":"string"},
                          "step":{"type":"integer","description":"采样步长，默认 1=逐列"},
                          "maxColumns":{"type":"integer","description":"最多返回多少列"}
                        }}"""));
        array.add(tool("load_world", "显式加载服务端区块，受体积与区块数限制。客户端预览仍受视距影响。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                            "description":"[x1,y1,z1,x2,y2,z2] 要加载的范围"},
                          "root":{"type":"boolean"},"regionId":{"type":"string"}
                        }}"""));
        array.add(tool("reconcile", "按区域版本对账方块、属性和显式空气。offset 和 cursor 一同续页。修复仅预演。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "maxBlocks":{"type":"integer","description":"最多对账多少格"}
                        }}"""));
        array.add(tool("clear_local", "只清空当前本地草稿。存在未提交差量须 force=true，未确认事务不能清空。",
                "{type:'object',properties:{force:{type:'boolean',default:false}}}"));
        array.add(tool("get_capabilities", "获取 Mod 协议、工具指纹、当前限额和归档状态。", "{type:'object'}"));
        array.add(tool("get_tool_help", "查看一个工具的完整参数与示例。",
                "{type:'object',properties:{name:{type:'string'}},required:['name']}"));
        array.add(tool("get_request_result", "查询排队超时后已开始执行的请求。",
                "{type:'object',properties:{requestId:{type:'string'}},required:['requestId']}"));
        array.add(tool("get_report", "按 detailRef 分页读取同一任务的完整回执。",
                "{type:'object',properties:{detailRef:{type:'string'},offset:{type:'integer',minimum:0},limit:{type:'integer',minimum:1,maximum:16384}},required:['detailRef']}"));
        array.add(tool("export_draft", "分页导出本地差量，含删除和被冻结的改动。",
                "{type:'object',properties:{offset:{type:'integer',minimum:0},limit:{type:'integer',minimum:1,maximum:8192}}}"));
        array.add(tool("resend_missing", "核对服务端 RECEIVING 清单后仅补传缺失片。",
                "{type:'object',properties:{commitId:{type:'string'}},required:['commitId']}"));
        array.add(tool("resolve_commit", "处置事务。cancel 仅取消写入前的事务，retry 复核后续写，close_partial 保留现场并终止续写。",
                "{type:'object',properties:{commitId:{type:'string'},action:{type:'string',enum:['cancel','retry','close_partial']}},required:['commitId','action']}"));
        array.add(tool("set_project_plan", "保存预期区域和必接站位。version 是区域最后确认版本，0 绑定验收时已确认版本。",
                """
                {type:'object',properties:{projectId:{type:'string'},independent:{type:'boolean'},
                 expectedPlanId:{type:'string',description:'list_regions 返回的现有 planId，首次留空。清单已变化时拒绝替换'},
                 regions:{type:'array',minItems:1,items:{type:'object',properties:{taskId:{type:'string'},regionId:{type:'string'},
                    version:{type:'integer',minimum:0}},required:['regionId']}},
                 interfaces:{type:'array',items:{type:'object',properties:{
                    fromRegion:{type:'string'},toRegion:{type:'string'},from:{type:'array',minItems:3,maxItems:3,items:{type:'integer'}},
                    to:{type:'array',minItems:3,maxItems:3,items:{type:'integer'}},maxStep:{type:'integer',minimum:0,maximum:1}},
                    required:['fromRegion','toRegion','from','to']}}},required:['projectId','regions']}
                """));
        array.add(tool("check_access", "按双脚站位检查往返路径或床、箱子、工作台、熔炉交互。默认世界碰撞，可选草稿叠加。",
                """
                {type:'object',properties:{mode:{type:'string',enum:['draft','world'],default:'world'},
                  version:{type:'integer'},start:{type:'array',minItems:3,maxItems:3,items:{type:'integer'}},targets:{type:'array',minItems:1,maxItems:128,
                    items:{oneOf:[{type:'array',minItems:3,maxItems:3,items:{type:'integer'}},{type:'object',properties:{
                    name:{type:'string'},pos:{type:'array',minItems:3,maxItems:3,items:{type:'integer'}},
                    kind:{type:'string',enum:['stand','bed','chest','crafting_table','furnace','exempt']}},required:['pos']}]}},
                  jump:{type:'boolean',default:false},doors:{type:'boolean',default:true},water:{type:'boolean',default:false},
                  ladders:{type:'boolean',default:true},width:{type:'number',minimum:0.2,maximum:1,default:0.6},
                  height:{type:'number',minimum:1,maximum:2.5,default:1.8},includePaths:{type:'boolean'},
                  maxNodes:{type:'integer',minimum:1,maximum:200000,default:50000}},required:['start','targets']}
                """));
        for (JsonElement element : array) {
            JsonObject tool = element.getAsJsonObject();
            String name = tool.get("name").getAsString();
            JsonObject schema = tool.getAsJsonObject("inputSchema");
            JsonObject props = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
            if (!props.has("agentId") && !Set.of("agent_register","list_agents","get_tool_help").contains(name)) {
                add(props, "agentId:{type:'string',description:'注册模式必填，省略使用手杖'}");
            }
            parameters(name, props);
            schema.add("properties", props);
            JsonObject annotations = new JsonObject();
            annotations.addProperty("readOnlyHint", Set.of("get_capabilities", "get_tool_help", "list_agents",
                    "get_context", "read_world", "read_state", "list_materials", "validate_build", "review_build",
                    "reconcile", "list_versions", "get_build_status", "ground_columns", "survey_terrain", "list_regions",
                    "list_claims", "list_forbidden_zones", "check_access", "export_draft", "get_request_result",
                    "get_report", "submit_admission").contains(name));
            tool.add("annotations", annotations);
        }
        return array;
    }
    private static JsonObject tool(String name, String description, String schema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);
        JsonObject parsed = Json.GSON.fromJson(schema, JsonObject.class);
        tool.add("inputSchema", parsed == null ? new JsonObject() : parsed);
        return tool;
    }

}
