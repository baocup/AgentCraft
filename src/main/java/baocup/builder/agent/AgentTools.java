package baocup.builder.agent;

import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 本地建造工具清单（MCP tools/list 的 inputSchema 形式）。
 *
 * 借鉴 3D-GPT / LL3M「几何即代码」与 MineBench「voxel.exec 工具模式」：
 * 外部 Agent 不填固定形状表，而是用数学谓词表达式、几何快捷原语或直接体素列表描述形状；
 * 本地只负责把这些编译成「哪些方块放在哪里」。
 */
public final class AgentTools {
    public static final String READ_STATE = "read_state";
    public static final String LIST_MATERIALS = "list_materials";
    public static final String PLACE_BLOCKS = "place_blocks";
    public static final String DRAW_SHAPE = "draw_shape";
    public static final String REMOVE_BLOCKS = "remove_blocks";
    public static final String CAPTURE = "capture";

    public record Tool(String name, String description, String parameterSchema) {
        /** MCP 工具描述：name / description / inputSchema，保留完整 JSON Schema 约束。 */
        public JsonObject toJson() {
            JsonObject tool = new JsonObject();
            tool.addProperty("name", name);
            tool.addProperty("description", description);
            tool.add("inputSchema", Json.GSON.fromJson(parameterSchema, JsonObject.class));
            return tool;
        }
    }

    /** 表达式里可用的变量与函数，写进 draw_shape 描述，模型不必猜。 */
    public static final String EXPRESSION_SYNTAX = """
            表达式 where 是任意返回布尔值的数学谓词，逐个体素求值，结果为真的格子会被填充。
            变量：x y z（绝对世界整数坐标）、cx cy cz（region 中心）、rx ry rz（region 半尺寸）、
                  x0 y0 z0 x1 y1 z1（region 边界）、t（0~1 的归一化高度）、i（本格子序号）、n（region 总体素数）、pi e。
            运算符：+ - * / % ^、== != > < >= <=、&& || !、括号、逗号。
                  ^ 是幂运算（x^2 为平方，不是异或），优先级高于乘除；! 是逻辑取反；布尔值不参与算术。
            函数：abs min max floor ceil round sqrt pow sin cos tan atan2 hypot clamp step smoothstep
                  mod sign lerp fract dist dist2 length mix grid hash3 rand noise3。
                  grid(v,n) 返回 v 到最近 n 倍数的距离（柱网 / 窗格 / 行道树）；
                  hash3(x,y,z) 与 rand 是确定性伪随机 [0,1)；noise3 是平滑 value noise [0,1)。
            vars 是 let 绑定：给 {"H":"-52+grid(x,9)*3"} 后，where 里可直接写 y<=H，改公式只改一处。
            clone 阵列与 mirror 镜像能把同一套几何复制到多个位置，详见参数 schema。
            例如椭球：(x-cx)^2/rx^2+(y-cy)^2/ry^2+(z-cz)^2/rz^2<=1
            圆柱：(x-cx)^2+(z-cz)^2<=rx^2 && y>=y0 && y<=y1
            斜屋顶：y<=y1-(abs(x-cx)/rx)*(y1-y0)*0.6
            用 && || ! 可以做任意并集 / 差集 / 交集；where 表达式不受快捷形状名单限制。""";

    /** 内置快捷形状只是帮模型少写式子；任意自定义几何仍可用 where 表达。 */
    public static final String SHORTCUT_SHAPES = """
            可选快捷形状 shape（配 params；给了 where 时 where 优先）：
            box / prism / rect / plane / hollow_box / frame / rounded_box / cross /
            sphere / ellipsoid / oval / circle / disc / ellipse / cylinder / column /
            tube / hollow_cylinder / ring / annulus / cone / truncated_cone / pyramid / triangle /
            octahedron / torus / arc / spiral / helix / wave / sin_wave / paraboloid /
            hyperboloid / superellipse / dome / vault / arch / gable_roof / hip_roof /
            staircase / stairs / diagonal / line / checker / lattice / star / noise / shell / revolve。
            params 按形状读取；支持 radius, innerRadius, thickness, turns, frequency, amplitude, power。
            未知 shape 会明确报错。任意新造型请省略 shape，直接用 where 数学谓词表达。""";

    public static final List<Tool> ALL = List.of(
            new Tool(READ_STATE, "查看本地草稿、材料和范围，可按 region 取坐标。", """
                    {"type":"object","properties":{
                      "detail":{"type":"string","enum":["full","summary","region"],"description":"默认 summary"},
                      "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                        "description":"detail=region 时的 [x1,y1,z1,x2,y2,z2] 绝对坐标"},
                      "maxBlocks":{"type":"integer","description":"full/region 最多返回多少格，默认 20000"}
                    },"required":[]}
                    """),
            new Tool(LIST_MATERIALS, "按关键词或分页查询材料与物理属性。", """
                    {"type":"object","properties":{
                      "query":{"type":"string","description":"关键词，如 木/石/玻璃/门/楼梯/灯/铜/陶瓦；留空给基线候选"},
                      "limit":{"type":"integer","description":"本页返回条数，默认 40，最大 100"},
                      "offset":{"type":"integer","description":"从第几条开始返回，用于翻页，默认 0"}
                    },"required":[]}
                    """),
            new Tool(PLACE_BLOCKS, "按绝对坐标四元组或五元组暂存本地方块。检查 rejected 后再提交。", """
                    {"type":"object","properties":{
                      "blocks":{"type":"array","items":{"type":"array","minItems":4,"maxItems":5,
                        "description":"[x,y,z,block] 或 [x,y,z,block,state]"}},
                      "mode":{"type":"string","enum":["set","add"],"description":"set 覆盖，add 只填空气；默认 set"}
                    },"required":["blocks"]}
                    """),
            new Tool(DRAW_SHAPE, "在 region 内使用 where 数学谓词或快捷 shape 建模。语法见 get_tool_help。", """
                    {"type":"object","properties":{
                      "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                        "description":"[x1,y1,z1,x2,y2,z2] 绝对世界整数坐标包围盒"},
                      "block":{"type":"string","description":"方块 id，如 minecraft:stone_bricks"},
                      "where":{"type":"string","description":"任意数学谓词表达式；给了它就用它决定哪些格子被填充"},
                      "shape":{"type":"string","enum":["box","prism","rect","plane","hollow_box","frame","rounded_box","cross","sphere","ellipsoid","oval","circle","disc","ellipse","cylinder","column","tube","hollow_cylinder","ring","annulus","cone","truncated_cone","pyramid","triangle","octahedron","torus","arc","spiral","helix","wave","sin_wave","paraboloid","hyperboloid","superellipse","dome","vault","arch","gable_roof","hip_roof","staircase","stairs","diagonal","line","checker","lattice","star","noise","shell","revolve"],"description":"可选快捷形状；未知名称会报错，自定义造型请用 where"},
                      "params":{"type":"object","description":"快捷形状参数；支持 radius、innerRadius、thickness、turns、frequency、amplitude、power，具体由所选 shape 决定"},
                      "mode":{"type":"string","enum":["set","add","erase","replace"],"description":"默认 set"},
                      "replaceBlock":{"type":"string","description":"mode=replace 时只替换这个方块 id"},
                      "shell":{"type":"boolean","description":"只保留外表面，默认 false"},
                      "vars":{"type":"object",
                        "description":"let 绑定：变量名 -> 数字或表达式，如 {\\\"H\\\":\\\"-52+grid(x,9)*3\\\"}；在 where 里直接引用 H，避免同一公式在墙/屋顶/窗里抄三遍"},
                      "clone":{"type":"object","properties":{
                        "offset":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3,"description":"每份的 [dx,dy,dz]"},
                        "count":{"type":"integer","minimum":1,"maximum":64,"description":"总份数，含原形"}
                      },"required":["offset"],"description":"按偏移阵列；变换后仍受单次体素预算约束"},
                      "mirror":{"type":"object","properties":{
                        "axis":{"type":"string","enum":["x","y","z"]},
                        "at":{"type":"number","description":"镜像平面坐标；省略时使用 region 中心"}
                      },"required":["axis"],"description":"沿指定轴镜像一份；副本必须位于当前建造区内，可与 clone 叠加"},
                      "state":{"type":"string","description":"可选 BlockState 属性串"}
                    },"required":["region","block"]}
                    """),
            new Tool(REMOVE_BLOCKS, "删除本地体素，scope=world 时读取实际方块并提交清除。", """
                    {"type":"object","properties":{
                      "scope":{"type":"string","enum":["session","world"],
                        "description":"session=只删本地（默认）；world=清除真实世界方块并自动提交"},
                      "blocks":{"type":"array","items":{"type":"array","minItems":3,"maxItems":3},
                        "description":"[x,y,z] 绝对坐标列表"},
                      "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6},
                      "where":{"type":"string","description":"谓词，只删满足条件的格子"},
                      "shape":{"type":"string","description":"有效快捷形状名，配合 params 使用；未知名称会报错"},
                      "params":{"type":"object","description":"快捷形状参数"},
                      "block":{"type":"string","description":"只删这个方块 id；单独用可清掉该类型的所有格子"},
                      "blockIds":{"type":"array","items":{"type":"string"},
                        "description":"一次删多种方块 id"},
                      "all":{"type":"boolean","description":"确要清空整个 region 时显式设为 true，默认 false"},
                      "confirm":{"type":"boolean","description":"scope=world + all=true 时必须再传 true 才执行"}
                    },"required":[]}
                    """),
            new Tool(CAPTURE, "按指定机位渲染预览。mode=world 叠加地形，返回图片路径和覆盖信息。", """
                    {"type":"object","properties":{
                      "mode":{"type":"string","enum":["session","world"],
                        "description":"session=只渲染本次建造方块（占位背景）；world=合并真实地形渲染，默认 session"},
                      "margin":{"type":"integer","description":"mode=world 时建筑周边外扩采样格数，默认 12，上限 64"},
                      "terrainBudget":{"type":"integer","description":"mode=world 时地形采样格数上限，默认 150000"},
                      "cameras":{"type":"array","description":"自定义机位数组，可一次拍多台；坐标是绝对世界坐标，允许小数",
                        "items":{"type":"object","properties":{
                          "name":{"type":"string","description":"机位名，会写在照片元数据与回执里"},
                          "x":{"type":"number","description":"绝对世界坐标 X"},
                          "y":{"type":"number","description":"绝对世界坐标 Y"},
                          "z":{"type":"number","description":"绝对世界坐标 Z"},
                          "lookAt":{"type":"array","items":{"type":"number"},"minItems":3,"maxItems":3,
                            "description":"[tx,ty,tz] 绝对坐标目标点；给了它就自动算 yaw/pitch"},
                          "yaw":{"type":"number","description":"度，0 朝 +Z、90 朝 -X"},
                          "pitch":{"type":"number","description":"度，正值朝下"},
                          "fov":{"type":"number","description":"水平视场角 20~110，默认 70；室内建议 85~100"},
                          "reason":{"type":"string","description":"这台相机想核对什么"}
                        },"required":["x","y","z"]}},
                      "view":{"type":"string","enum":["around","top","eye","all","none","plan"],
                        "description":"不填 cameras 时的预设机位；plan = 正投影俯视（街区位置不会透视发散），top 也默认正交"},
                      "orthographic":{"type":"boolean",
                        "description":"正交投影；默认透视。俯视 200×200 这类大范围时建议 true"},
                      "orthoWidth":{"type":"number",
                        "description":"正交时整幅画面覆盖的世界格数（垂直方向），留空按建筑大小自动推断"},
                      "groundGrid":{"type":"boolean",
                        "description":"占位地面是否画明显格线，默认 true；俯视时用它判断地面有没有铺满"},
                      "maxCameras":{"type":"integer","description":"最多拍几台，默认 8"},
                      "reason":{"type":"string","description":"这次拍照的整体目的"}
                    },"required":[]}
                    """));

    /**
     * MCP tools/list 用的工具数组。保留完整 JSON Schema 约束（enum / minItems / maximum 等），
     * 参数合法性另由 ToolExecutor 逐条校验并回报，不靠删约束来迁就某个模型端点。
     */
    public static JsonArray definitions() {
        JsonArray array = new JsonArray();
        for (Tool tool : ALL) {
            array.add(tool.toJson());
        }
        return array;
    }

    private AgentTools() {
    }
}
