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
            new Tool(READ_STATE, """
                    读取当前建筑的权威状态（JSON 化体素）。所有坐标都是绝对世界整数坐标。
                    在任何写入前后都可以调用它来核对坐标、避免混乱；修改已有建筑时应当先调用一次。
                    detail=full 返回完整体素列表（超过上限会返回分层摘要并提示用 region 缩小范围）；
                    detail=summary 只返回包围盒、材质统计与总格数；detail=region 返回指定 box 内的体素。
                    返回值里的 selection 是选区、occupiedBounds 是当前真实占用范围，请以它为准，不要凭记忆推测。
                    """, """
                    {"type":"object","properties":{
                      "detail":{"type":"string","enum":["full","summary","region"],"description":"默认 summary"},
                      "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                        "description":"detail=region 时的 [x1,y1,z1,x2,y2,z2] 绝对坐标"},
                      "maxBlocks":{"type":"integer","description":"full/region 最多返回多少格，默认 20000"}
                    },"required":[]}
                    """),
            new Tool(LIST_MATERIALS, """
                    查询可用方块。返回 id、中文名、外观描述与物理特性（重力 / 需支撑）。
                    这不是开局固定的清单：建造过程中任何一轮都可以重新调用，用新的 query 查别的材料，
                    或用 limit / offset 翻页看更多。query 会走整个方块外观索引的关键词检索，返回 id、
                    中文名、外观描述与物理特性（重力 / 需支撑）；不填 query 时只给一批通用基线作起步建议。
                    写入工具接受任何合法的 minecraft: 方块 id，不局限于这里查过的条目。
                    标有「受重力影响 / 需支撑」的方块必须放在有实心支撑的位置。
                    """, """
                    {"type":"object","properties":{
                      "query":{"type":"string","description":"关键词，如 木/石/玻璃/门/楼梯/灯/铜/陶瓦；留空给基线候选"},
                      "limit":{"type":"integer","description":"本页返回条数，默认 40，最大 100"},
                      "offset":{"type":"integer","description":"从第几条开始返回，用于翻页，默认 0"}
                    },"required":[]}
                    """),
            new Tool(PLACE_BLOCKS, """
                    直接放置单个方块或一批方块（最细粒度的建模方式）。
                    blocks 是 [x,y,z,"minecraft:..."] 的四元数组，坐标为绝对世界整数坐标。
                    越界、非整数、y 超范围、非法方块 id 会被拒绝并在结果里逐条回报，不会静默改动。
                    单次写入上限 agentMaxBlocksPerCall（默认 60000 格），超出回报为 rejected，请分批；
                    本地体素总量达 maxLocalVoxelsPerAgent（默认 300000）后拒绝继续写入，先 submit_build 再 clear_local。
                    多 Agent（≥2 个注册 Agent）并行时禁止直接在根区建模：必须先 create_region 划出互不重叠的子区
                    并 focus_region 聚焦，否则会被拒绝（force=true 可临时绕过，不推荐）；建造完成后由主 Agent review_build 验收。
                    结果会返回本次真正写入的格子数、被拒条目、实际写入坐标范围与当前总格数，请据此核对。
                    """, """
                    {"type":"object","properties":{
                      "blocks":{"type":"array","items":{"type":"array","minItems":4,"maxItems":5,
                        "description":"[x,y,z,block] 或 [x,y,z,block,state]"}},
                      "mode":{"type":"string","enum":["set","add"],"description":"set 覆盖，add 只填空气；默认 set"}
                    },"required":["blocks"]}
                    """),
            new Tool(DRAW_SHAPE, """
                    按形状 / 数学表达式一次生成一片体素，是大规模建模的主要工具。
                    必须给 region（绝对坐标包围盒 [x1,y1,z1,x2,y2,z2]）、block，
                    并提供 where 或有效快捷 shape。若确实要填满整个 region，请显式传 where="1"。
                    形状完全自由：既可以直接写 where 数学谓词，也可以选内置快捷形状，两者可组合。
                    """ + EXPRESSION_SYNTAX + "\n" + SHORTCUT_SHAPES + """
                    mode=set 覆盖、add 只填空气、erase 清空、replace 只替换指定旧方块；
                    shell=true 时只保留外表面（挖空内部）。region 会被裁剪到选区并回报实际范围。
                    单次候选枚举上限 agentMaxCellsPerCall（默认 200000 格）、写入上限 agentMaxBlocksPerCall（默认 60000 格），
                    超限会 truncated / rejected，请把大区域拆成多次调用。
                    多 Agent（≥2 个注册 Agent）并行时禁止直接在根区建模：必须先 create_region 划出互不重叠的子区
                    并 focus_region 聚焦，否则会被拒绝（force=true 可临时绕过，不推荐）；建造完成后由主 Agent review_build 验收。
                    结果同样返回实际写入坐标范围、格数、被拒原因与当前总格数。
                    """, """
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
            new Tool(REMOVE_BLOCKS, """
                    删除方块，用于修正出错的小区域，**不要用它清空整栋建筑重来**。
                    可以给出 blocks 坐标列表，或给出 region + where / shape 只删满足条件的格子。
                    也可以按方块类型删除：block="minecraft:oak_log"（或 blockIds 数组），
                    单独使用时删除本地世界里所有该类型方块，配合 region/where 时只删交集。
                    只给 region 而不给 where / shape / block 会被拒绝（防止误删整片）；
                    确实要清空整个 region 时显式传 all=true。
                    scope=session（默认）只删本地体素，删除会以 minecraft:air 在下次 submit_build 传播到世界；
                    scope=world 直接清除真实世界方块（含自然地形）：把目标格写成空气墓碑并自动 submit_build，
                    回执 removedWorldBlocks；scope=world + all=true 还需 confirm=true 防误删整片。
                    单次删除上限 agentMaxBlocksPerCall（默认 60000 格），超出回报为 rejected，请分批。
                    删除前建议先 read_state(detail=region) 确认范围；结果回报实际删除数与剩余总格数。
                    """, """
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
            new Tool(CAPTURE, """
                    从独立虚拟相机拍照并直接看图，用于自检 3D 造型、比例、遮挡、室内布局与细节。
                    相机的位置和朝向完全由你决定：cameras 里每台相机给一组**绝对世界坐标** x,y,z，
                    可以放在建筑外面、屋顶上方、贴着某个立面，也可以放进建筑内部（大厅中央、
                    房间内、楼梯间、门窗旁边）查看室内。一次可以指定多台相机，逐张回传。
                    朝向二选一：给 lookAt=[tx,ty,tz] 让相机看向某个绝对坐标点（最直观），
                    或直接给 yaw/pitch；yaw=0 朝 +Z、90 朝 -X，pitch 正值朝下，单位都是度。
                    fov 是水平视场角（20~110，默认 70）；室内小空间建议 85~100 广角。
                    想找室内的空气位置，先用 read_state 的 detail=region：它只列出实心方块，
                    没列出的格子就是空气，把相机放在那里最清楚。坐标可以是小数以微调机位。
                    不填 cameras 时才用 view 的预设环绕 / 俯视 / 人眼机位；view=none 表示只用 cameras。
                    回执会给出每台相机的实际绝对坐标、yaw/pitch/fov，以及是否落在实心方块内。

                    照片是软件离屏渲染。mode=session（默认）只包含本次建造生成的方块，天空渐变与绿色棋盘格草地是占位背景，
                    真实地形 / 植被 / 相邻建筑 / 实体 / 光照都没有渲染，严禁据此判断周边环境。
                    mode=world 会先采样建筑周边真实地形（margin 外扩格数、terrainBudget 采样上限）再合并渲染，
                    回执 terrainRendered=true / terrainBlocks / unloadedColumns，可据此判断建筑与周边环境的关系；
                    unloadedColumns>0 说明有区块未加载，先 load_world 再拍。植被以方块近似、实体 / 光照仍未渲染。
                    MCP 只回文本、不回传图片字节：照片一律落盘，回执给 captureDir 与 photoPaths
                    （可直接读取的绝对路径）与 localReport 统计。环境能读本地文件时请自行打开 PNG 核对，
                    否则用 read_state 核对建筑状态，不要反复等待照片。
                    建议大形体搭完拍一次、室内搭完放相机进去拍一次、修正后再整体拍一次。
                    """, """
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
