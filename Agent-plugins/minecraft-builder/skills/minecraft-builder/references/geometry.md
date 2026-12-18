# 勘测与几何

## 按风险取数

| 需求 | 请求与判断 |
|---|---|
| 找台地 | `survey_terrain(detail=summary)` 看高差、坡度、台地、流体和实际覆盖。指定 `step` 后核对 `actualStep`，固定精度用 `fixedStep=true` 并按 `nextOffset` 续页 |
| 放基础 | `ground_columns(footprint=[x1,z1,x2,z2],step=1,detail=full)` 逐列保存 `topY`、`supportY`、`standY`、`water`、`lava`、`protected` 与 `unknownReason`。以 `originX/originZ` 和步长定位矩阵，行沿 Z，列沿 X |
| 挖方与回填 | `read_world(region=[x1,y1,z1,x2,y2,z2],includeState=true,includeAir=true)` 查施工体积及周围一格。持续读取 `nextCursor`，确认未加载数为零。未见地表熔岩不能排除地下熔岩 |
| 避让 | 保护玩家结构、方块实体和未知归属的方块。未知柱脚不可补默认高度。先缩小范围或等区块加载，必要时在授权范围内用 `load_world`。服务端加载不保证客户端同步可见 |

## 选择工具

用 `get_tool_help(name="build_component")` 看完整契约与三种梯形示例。塔的 `center` 用 [x,z]，拱用 [x,y,z]，房间、台地、楼板与屋顶用 `footprint`。墙用 `path` 点列，门洞中心要在同高的直墙段。地板的 `foundation` 控制是否填基础，`palette.foundation` 选择基础材质。材料先查 `list_materials`。

楼梯起止点是踏面方块坐标。降序直跑示例为 `{"type":"stair","from":[2,10,2],"to":[6,6,2],"width":1}`。折返两跑留出平台和横向间距，方环螺旋每圈 `8×radius` 步，重复盘旋时关闭 `solidUnder`。完成后把脚底站位作为通行检查的端点。

自由几何用 `draw_shape(region,block,shape)`，复杂造型用 `where` 数学谓词，公式和变量见单工具帮助。精细放置用 `blocks=[[x,y,z,"stone_brick_stairs","facing=north,half=bottom"]]`。同一格后写覆盖先写，门与床需同时提供两半及一致朝向。空气只用于计划内的清除或净空，无法连接两组结构。使用 `remove_blocks(scope=world)` 会提交实际清除，先核对目标，不要与其他未提交差量混用。
