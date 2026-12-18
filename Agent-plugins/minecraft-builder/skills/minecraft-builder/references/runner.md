# 本地执行器与审图

在 AgentCraft 仓库根目录运行。独立安装的技能只含说明和示例，使用仓库内的 `tools/builder`。先复制和修改 `tools/examples/crossing.json`，替换世界坐标、区域、材料、接口和必达点。不要把示例坐标带入游戏。

```shell
python -m pip install -r tools/requirements.txt
python -m tools.builder plan tools/examples/crossing.json
python -m tools.builder run my-project.json --apply --pause-for-review --out build/builder/my-project
python -m tools.builder run my-project.json --apply --approve <审图指纹> --out build/builder/my-project
python -m tools.builder verify my-project.json --out build/builder/my-project
```

plan 离线运行，使用清单内的地面样本。run 需要授权的游戏选区和本地 MCP，只有 --apply 才能施工。verify 读取已有项目工作目录并核对身份。原始回执与计划含坐标，保持在本机，不把完整数组放进会话或计量文件。按需传环境变量 MINECRAFT_MCP_URL、MINECRAFT_MCP_TOKEN，勿把凭据写入计划。

暂停时保存原始回执、原差量、拼图和审批指纹。核实后用 --approve 传回指纹，下一分区仍会暂停。断线后沿用原清单和 --out，先查原事务，明确拒收且已复核才用 --retry。暂存被打断用 --resume-staging，执行器逐页比对现有差量后仅补缺失坐标。默认释放认领后再复核世界，需临时保留认领可用 --keep-claim，进程退出后不会继续续租。

先审远景、入口、庭院、山脊四机位拼图，留原图查细节。固定位置、朝向、投影和视场角，检查实际命中地形像素、缺样区块、降级、机位移动或被丢弃情况。世界模式在客户端已加载范围取样，使用方块轮廓与近似颜色。缺样处不补棋盘地面。必要时用单独的局部机位核实梯顶、门洞、互动家具。图像与可达性检查各有覆盖限制，最终审美由人复核。

`python -m tools.builder montage a.png b.png --out overview.png` 会生成编号缩略图。`replay` 比较离线成功样本，`meter` 汇总按运行编号关联的调用。没有宿主记录时模型用量保持未知，工具文本缩短比例仅代表对应样本。
