package baocup.builder.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import baocup.builder.BuilderMod;
import baocup.builder.memory.BuildMemory;
import baocup.builder.util.Bounds;

/**
 * 离屏拍照：把若干台独立虚拟相机渲染成高清 PNG 落盘，并生成一份本地统计报告。
 *
 * 只负责渲染与写盘，不做任何模型分析；MCP 回执给绝对路径，由外部 Agent 自行打开核对。
 */
public final class VisualInspection {
    /** 逐像素光线投射较重，用小线程池并发渲染不同机位，报告顺序仍按机位顺序输出。 */
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())), runnable -> {
                Thread thread = new Thread(runnable, "builder-photo-raytrace");
                thread.setDaemon(true);
                return thread;
            });

    private VisualInspection() {
    }

    public static final class Batch {
        public final List<BuildMemory.CaptureLine> lines = new ArrayList<>();
        public String localReport = "";
        public final Map<String, VisualRenderer.Frame> views = new LinkedHashMap<>();
    }

    public static Batch capture(String taskId, int version, Bounds bounds,
                                List<Placement> placements, List<CameraPose> poses,
                                Path outputDir, int width, int height) {
        return capture(taskId, version, bounds, placements, poses, outputDir, width, height,
                "v" + version);
    }

    /** filePrefix 区分同一版本内不同阶段的中途检查照片，避免同名覆盖。 */
    public static Batch capture(String taskId, int version, Bounds bounds,
                                List<Placement> placements, List<CameraPose> poses,
                                Path outputDir, int width, int height, String filePrefix) {
        return capture(taskId, version, bounds, placements, poses, outputDir, width, height,
                filePrefix, false, 0, 0);
    }

    /**
     * mode=world：terrainRendered=true 表示真实地形已合并进渲染，回执/报告必须如实说明；
     * terrainBlocks / unloadedColumns 用于说明渲染覆盖范围与缺失区块。
     */
    public static Batch capture(String taskId, int version, Bounds bounds,
                                List<Placement> placements, List<CameraPose> poses,
                                Path outputDir, int width, int height, String filePrefix,
                                boolean terrainRendered, int terrainBlocks, int unloadedColumns) {
        Batch batch = new Batch();
        Map<Long, Placement> voxels = new LinkedHashMap<>();
        for (Placement placement : placements) {
            placement.normalize();
            if (!placement.air()) {
                voxels.put(placement.key(), placement);
            }
        }
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            BuilderMod.LOGGER.warn("[建造] 无法创建照片目录 {}：{}", outputDir, e.getMessage());
            return batch;
        }

        List<VisualRenderer.Frame> frames = renderAll(poses, voxels, bounds, width, height);
        StringBuilder report = new StringBuilder();
        report.append("视觉检查 v").append(version).append("：").append(poses.size())
                .append(" 台独立虚拟相机，").append(width).append("×").append(height)
                .append(" 高清离屏渲染（含方块边缘细节，非玩家截图）\n");
        if (terrainRendered) {
            report.append("采样范围：建筑方块 + 真实地形（").append(terrainBlocks)
                    .append(" 格地表），实际命中以每个机位的地形像素数为准。")
                    .append("植被以方块近似、实体 / 光照未渲染。\n");
            if (unloadedColumns > 0) {
                report.append("注意：有 ").append(unloadedColumns)
                        .append(" 列因区块未加载缺失地形，该处留空，请在客户端加载后复查。\n");
            }
        } else {
            report.append("渲染边界：画面仅包含本次建造生成的建筑方块；天空渐变与绿色棋盘格草地为占位背景，"
                    + "真实地形 / 植被 / 相邻建筑 / 实体 / 光照均未渲染，不得据此判断周边环境。\n");
        }
        for (int i = 0; i < poses.size(); i++) {
            CameraPose pose = poses.get(i);
            VisualRenderer.Frame frame = i < frames.size() ? frames.get(i) : null;
            if (frame == null) {
                BuilderMod.LOGGER.warn("[建造] 相机 {} 渲染失败", pose.id);
                report.append("· ").append(pose.name).append(" 渲染失败\n");
                continue;
            }
            try {
                String safe = pose.id.replaceAll("[^a-zA-Z0-9_-]", "_");
                Path file = outputDir.resolve(filePrefix + "-" + safe + ".png");
                Files.write(file, frame.png);

                BuildMemory.CaptureLine line = new BuildMemory.CaptureLine();
                line.id = pose.id;
                line.name = pose.name;
                line.path = file.toString();
                line.width = frame.width;
                line.height = frame.height;
                line.blockPixels = frame.blockPixels;
                line.skyPixels = frame.skyPixels;
                line.pose = pose.describe();
                line.ts = System.currentTimeMillis();
                line.materials = topMaterials(frame.materials);
                batch.lines.add(line);
                batch.views.put(pose.id, frame);

                int total = Math.max(1, frame.blockPixels + frame.skyPixels);
                report.append("· ").append(pose.name).append(" [").append(pose.id).append("] ")
                        .append(pose.describe()).append("\n  画面覆盖 ")
                        .append(frame.blockPixels * 100 / total).append("%，地形像素 ").append(frame.terrainPixels)
                        .append("，画面命中材质 ")
                        .append(line.materials).append("，文件 ").append(file.getFileName()).append('\n');
            } catch (Exception e) {
                BuilderMod.LOGGER.warn("[建造] 相机 {} 照片写盘失败：{}", pose.id, e.toString());
                report.append("· ").append(pose.name).append(" 写盘失败：").append(e.getMessage()).append('\n');
            }
        }
        batch.localReport = report.toString();
        return batch;
    }

    /** 并发渲染各机位；返回列表与 poses 一一对应，失败的机位为 null。 */
    public static List<VisualRenderer.Frame> renderAll(List<CameraPose> poses,
                                                        Map<Long, Placement> voxels,
                                                        Bounds bounds, int width, int height) {
        if (poses.isEmpty()) {
            return Collections.emptyList();
        }
        var scene = new VisualRenderer.Scene(voxels, bounds);
        List<Callable<VisualRenderer.Frame>> tasks = new ArrayList<>(poses.size());
        for (CameraPose pose : poses) {
            tasks.add(() -> {
                try {
                    return VisualRenderer.render(pose, scene, bounds, width, height);
                } catch (Exception e) {
                    BuilderMod.LOGGER.warn("[建造] 相机 {} 渲染异常：{}", pose.id, e.toString());
                    return null;
                }
            });
        }
        try {
            List<Future<VisualRenderer.Frame>> futures = WORKERS.invokeAll(tasks);
            List<VisualRenderer.Frame> frames = new ArrayList<>(futures.size());
            for (int i = 0; i < futures.size(); i++) {
                try {
                    frames.add(futures.get(i).get());
                } catch (ExecutionException e) {
                    BuilderMod.LOGGER.warn("[建造] 相机 {} 渲染任务异常：{}",
                            poses.get(i).id, e.toString());
                    frames.add(null);
                }
            }
            return frames;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ArrayList<>(Collections.nCopies(poses.size(), null));
        }
    }

    private static String topMaterials(Map<String, Integer> counts) {
        StringBuilder sb = new StringBuilder();
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Integer> entry : entries) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(entry.getKey().replace("minecraft:", "")).append('×').append(entry.getValue());
        }
        return sb.toString();
    }
}
