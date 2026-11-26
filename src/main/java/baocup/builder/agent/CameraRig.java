package baocup.builder.agent;

import java.util.ArrayList;
import java.util.List;

import baocup.builder.util.Bounds;

/**
 * 建筑周围的默认相机阵列：环绕视角 + 俯视 + 人眼高度。
 * 外部 Agent 也可以经 capture 的 cameras 参数完全自定义机位，这里只提供缺省视角。
 */
public final class CameraRig {
    private static final String[] DIRECTIONS = {
            "东南", "南", "西南", "西", "西北", "北", "东北", "东"
    };

    private CameraRig() {
    }

    public static List<CameraPose> around(Bounds bounds, int count) {
        List<CameraPose> poses = new ArrayList<>();
        double cx = (bounds.minX() + bounds.maxX()) / 2.0;
        double cy = (bounds.minY() + bounds.maxY()) / 2.0;
        double cz = (bounds.minZ() + bounds.maxZ()) / 2.0;
        double radius = Math.max(bounds.sizeX(), bounds.sizeZ()) * 1.35 + 6.0;
        double height = bounds.sizeY() * 0.9 + 4.0;
        int n = Math.max(4, Math.min(16, count));
        for (int i = 0; i < n; i++) {
            double angle = 2.0 * Math.PI * i / n;
            double x = cx + radius * Math.cos(angle);
            double z = cz + radius * Math.sin(angle);
            String name = DIRECTIONS[i % DIRECTIONS.length] + "环绕视角 " + (i + 1);
            poses.add(CameraPose.lookingAt("v" + (i + 1), name, x, cy + height, z,
                    cx, cy, cz, "环绕建筑外立面"));
        }
        // 俯视：从正上方看整体平面布局
        poses.add(new CameraPose("top", "正上方俯视", cx,
                bounds.maxY() + Math.max(bounds.sizeX(), bounds.sizeZ()) * 0.85 + 6.0, cz,
                0.0F, 89.0F, "俯视平面布局与屋顶"));
        // 人眼高度：检查门窗、入口、可通行性
        poses.add(CameraPose.lookingAt("eye", "入口人眼高度", cx, bounds.minY() + 2.0,
                cz - radius, cx, bounds.minY() + 2.0, cz, "检查入口与门窗"));
        return poses;
    }

    /**
     * 中途检查用的代表性机位：优先环绕对角两台 + 俯视 + 人眼高度，数量不够再补其它环绕角度。
     * 比完整环绕阵列省照片，同时保证整体、平面布局与入口细节都看得到。
     */
    public static List<CameraPose> representative(Bounds bounds, int count) {
        List<CameraPose> all = around(bounds, 4);
        List<CameraPose> selected = new ArrayList<>();
        selected.add(all.get(0));                    // 环绕主视角
        selected.add(all.get(all.size() - 2));       // 俯视平面布局
        selected.add(all.get(all.size() - 1));       // 入口人眼高度
        selected.add(all.get(2));                    // 对侧环绕
        int wanted = Math.max(1, Math.min(count, all.size()));
        if (wanted <= selected.size()) {
            return new ArrayList<>(selected.subList(0, wanted));
        }
        for (CameraPose pose : all) {
            if (selected.size() >= wanted) {
                break;
            }
            if (!selected.contains(pose)) {
                selected.add(pose);
            }
        }
        return selected;
    }

}
