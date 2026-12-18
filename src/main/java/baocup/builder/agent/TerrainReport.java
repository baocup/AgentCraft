package baocup.builder.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import baocup.builder.agent.TerrainSurvey.Scan;
import baocup.builder.util.Json;

/** 把地形采样结果组装成规划可用的回执：统计、ASCII 地形图、数值高度图、剖面、可建台地与建议。 */
final class TerrainReport {
    private TerrainReport() {
    }

    static void write(JsonObject out, Scan s, boolean compact, int tol) {
        out.add("elevation", elevation(s));
        out.add("slope", slope(s));
        out.add("surfaceMaterials", materials(s));
        out.add("water", coverage(s, TerrainSurvey.WATER, s.water, s.wB, s.maxDepth));
        out.add("lava", coverage(s, TerrainSurvey.LAVA, s.lava, s.lB, 0));
        JsonObject veg = new JsonObject();
        veg.addProperty("treeColumns", s.trees);
        veg.addProperty("plantColumns", s.vegs);
        veg.addProperty("treeShare", share(s.trees, s.loadedCols));
        if (s.tB != null) {
            veg.add("treeBounds", Json.GSON.toJsonTree(s.tB));
        }
        out.add("vegetation", veg);
        JsonObject built = new JsonObject();
        built.addProperty("columns", s.built);
        built.addProperty("share", share(s.built, s.loadedCols));
        if (s.bB != null) {
            built.add("bounds", Json.GSON.toJsonTree(s.bB));
        }
        out.add("structures", built);
        out.addProperty("columnsAboveRegion", s.above);
        if (!compact) {
            out.add("ascii", ascii(s));
            out.add("legend", TerrainClass.legend(TerrainSurvey.BANDS));
            out.add("sections", sections(s));
            out.add("heightmap", intGrid(s));
            out.add("cover", charGrid(s));
        }
        JsonObject plat = platform(s, tol);
        if (plat != null) {
            out.add("platform", plat);
        }
        if (compact) return;
        out.add("advice", advice(s, plat));
        out.addProperty("orientation", "ascii/heightmap/cover 行=Z 由北到南(z1→z2)，列=X 由西到东(x1→x2)；"
                + "格子真实坐标 = origin + 索引*step，每格代表 step×step 区域");
        out.addProperty("note", "仅覆盖地表采样。未发现熔岩不能排除地下风险，落基前用 ground_columns 核查支撑。");
        if (s.truncated) out.addProperty("hint", "使用相同参数和 nextOffset 继续扫描");
    }

    private static JsonObject elevation(Scan s) {
        JsonObject o = new JsonObject();
        if (s.n == 0) {
            return o;
        }
        List<Integer> h = new ArrayList<>(s.heights);
        Collections.sort(h);
        o.addProperty("min", s.min);
        o.addProperty("max", s.max);
        o.addProperty("relief", s.max - s.min);
        o.addProperty("mean", TerrainSurvey.round(s.sum / (double) s.n));
        o.addProperty("median", h.get(h.size() / 2));
        o.addProperty("columns", s.n);
        return o;
    }

    private static JsonObject slope(Scan s) {
        int flat = 0, gentle = 0, steep = 0, cliff = 0, pairs = 0, maxDiff = 0;
        for (int i = 0; i < s.nx; i++) {
            for (int j = 0; j < s.nz; j++) {
                if (s.gy[i][j] == TerrainSurvey.NONE) {
                    continue;
                }
                for (int d = 0; d < 2; d++) {
                    int ni = i + (d == 0 ? 1 : 0), nj = j + (d == 1 ? 1 : 0);
                    if (ni >= s.nx || nj >= s.nz || s.gy[ni][nj] == TerrainSurvey.NONE) {
                        continue;
                    }
                    int diff = Math.abs(s.gy[i][j] - s.gy[ni][nj]);
                    pairs++;
                    maxDiff = Math.max(maxDiff, diff);
                    double g = diff / (double) s.step;
                    if (diff == 0) {
                        flat++;
                    } else if (g <= 0.5) {
                        gentle++;
                    } else if (g <= 1.5) {
                        steep++;
                    } else {
                        cliff++;
                    }
                }
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("adjacentPairs", pairs);
        o.addProperty("maxLocalRelief", maxDiff);
        o.addProperty("maxGradient", TerrainSurvey.round(maxDiff / (double) s.step));
        if (pairs > 0) {
            o.addProperty("flat", share(flat, pairs));
            o.addProperty("gentle", share(gentle, pairs));
            o.addProperty("steep", share(steep, pairs));
            o.addProperty("cliff", share(cliff, pairs));
        }
        o.addProperty("meaning", "flat=相邻采样列同高；gentle≤0.5 格/格；steep≤1.5；cliff>1.5（按真实坡度折算）");
        return o;
    }

    private static JsonArray materials(Scan s) {
        JsonArray arr = new JsonArray();
        s.mats.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(8)
                .forEach(e -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", e.getKey());
                    o.addProperty("columns", e.getValue());
                    o.addProperty("share", share(e.getValue(), s.n));
                    arr.add(o);
                });
        return arr;
    }

    private static JsonObject coverage(Scan s, int bit, int cols, int[] bounds, int maxDepth) {
        JsonObject o = new JsonObject();
        o.addProperty("columns", cols);
        o.addProperty("share", share(cols, s.loadedCols));
        if (bounds != null) {
            o.add("bounds", Json.GSON.toJsonTree(bounds));
        }
        if (maxDepth > 0) {
            o.addProperty("maxDepth", maxDepth);
        }
        long sum = 0;
        int c = 0;
        for (int i = 0; i < s.nx; i++) {
            for (int j = 0; j < s.nz; j++) {
                if ((s.flag[i][j] & bit) != 0 && s.fy[i][j] != TerrainSurvey.NONE) {
                    sum += s.fy[i][j];
                    c++;
                }
            }
        }
        if (c > 0) {
            o.addProperty("meanSurfaceY", TerrainSurvey.round(sum / (double) c));
        }
        return o;
    }

    private static JsonArray ascii(Scan s) {
        JsonArray rows = new JsonArray();
        int span = Math.max(1, s.max - s.min);
        for (int j = 0; j < s.nz; j++) {
            StringBuilder sb = new StringBuilder(s.nx);
            for (int i = 0; i < s.nx; i++) {
                int f = s.flag[i][j];
                if ((f & TerrainSurvey.LOADED) == 0) {
                    sb.append('?');
                } else if ((f & TerrainSurvey.WATER) != 0) {
                    sb.append('~');
                } else if ((f & TerrainSurvey.LAVA) != 0) {
                    sb.append('!');
                } else if ((f & TerrainSurvey.TREE) != 0) {
                    sb.append('T');
                } else if ((f & TerrainSurvey.BUILT) != 0) {
                    sb.append('#');
                } else if (s.gy[i][j] == TerrainSurvey.NONE) {
                    sb.append(' ');
                } else {
                    int band = (int) ((long) (s.gy[i][j] - s.min) * (TerrainSurvey.BANDS.length - 1) / span);
                    sb.append(TerrainSurvey.BANDS[TerrainSurvey.clamp(band, 0, TerrainSurvey.BANDS.length - 1)]);
                }
            }
            rows.add(sb.toString());
        }
        return rows;
    }

    private static JsonArray intGrid(Scan s) {
        JsonArray rows = new JsonArray();
        for (int j = 0; j < s.nz; j++) {
            JsonArray row = new JsonArray();
            for (int i = 0; i < s.nx; i++) {
                if (s.gy[i][j] == TerrainSurvey.NONE) {
                    row.add(JsonNull.INSTANCE);
                } else {
                    row.add(s.gy[i][j]);
                }
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 覆盖类型网格：行 = Z，列 = X。
     *
     * <p>cover 的存储是 [nx][nz]（第一维是 X），因此必须按 i 遍历取 cover[i][j]。
     * 旧实现直接 new String(cover[j]) 把 Z 索引当成 X 索引：nz > nx 时抛
     * ArrayIndexOutOfBounds（实测 "Index 33 out of bounds for length 33"），
     * 而 cover 在 sections / platform 之前写入，异常会连带吞掉后面所有字段，
     * 于是大区域只剩 heightmap + ascii。
     */
    private static JsonArray charGrid(Scan s) {
        JsonArray rows = new JsonArray();
        for (int j = 0; j < s.nz; j++) {
            StringBuilder row = new StringBuilder(s.nx);
            for (int i = 0; i < s.nx; i++) {
                row.append(s.cover[i][j]);
            }
            rows.add(row.toString());
        }
        return rows;
    }

    private static JsonArray sections(Scan s) {
        JsonArray arr = new JsonArray();
        arr.add(section(s, true, s.nz / 2));
        arr.add(section(s, false, s.nx / 2));
        return arr;
    }

    private static JsonObject section(Scan s, boolean alongX, int fixed) {
        JsonObject o = new JsonObject();
        JsonArray profile = new JsonArray();
        int len = alongX ? s.nx : s.nz;
        for (int k = 0; k < len; k++) {
            int i = alongX ? k : fixed;
            int j = alongX ? fixed : k;
            JsonArray p = new JsonArray();
            p.add(alongX ? s.x(i) : s.z(j));
            if (s.gy[i][j] == TerrainSurvey.NONE) {
                p.add(JsonNull.INSTANCE);
            } else {
                p.add(s.gy[i][j]);
            }
            profile.add(p);
        }
        o.addProperty("axis", alongX ? "x" : "z");
        if (alongX) {
            o.addProperty("atZ", s.z(fixed));
        } else {
            o.addProperty("atX", s.x(fixed));
        }
        o.add("profile", profile);
        return o;
    }

    private static double share(int part, int total) {
        return total == 0 ? 0 : TerrainSurvey.round(part / (double) total);
    }

    private static void addCandidate(List<Integer> list, int y) {
        if (!list.contains(y)) {
            list.add(y);
        }
    }

    /** 最大近似平整矩形：候选基准面 + 二值网格最大全 1 矩形，附挖填土方估算。 */
    private static JsonObject platform(Scan s, int tol) {
        if (s.heights.isEmpty()) {
            return null;
        }
        List<Integer> sorted = new ArrayList<>(s.heights);
        Collections.sort(sorted);
        Map<Integer, Integer> freq = new LinkedHashMap<>();
        for (int h : s.heights) {
            freq.merge(h, 1, Integer::sum);
        }
        List<Integer> candidates = new ArrayList<>();
        addCandidate(candidates, sorted.get(sorted.size() / 2));
        freq.entrySet().stream().sorted(Map.Entry.<Integer, Integer>comparingByValue().reversed()).limit(3)
                .forEach(e -> addCandidate(candidates, e.getKey()));
        addCandidate(candidates, sorted.get(0));
        addCandidate(candidates, sorted.get(sorted.size() - 1));
        JsonObject best = null;
        JsonArray alts = new JsonArray();
        long cellBlocks = (long) s.step * s.step;
        for (int y : candidates) {
            int[] hist = new int[s.nx];
            int bestArea = 0, bi = 0, bj = 0, bw = 0, bh = 0;
            for (int j = 0; j < s.nz; j++) {
                for (int i = 0; i < s.nx; i++) {
                    hist[i] = (s.flag[i][j] & (TerrainSurvey.BUILT | TerrainSurvey.LAVA | TerrainSurvey.WATER
                            | TerrainSurvey.ABOVE | TerrainSurvey.UNSAFE)) == 0 && s.gy[i][j] != TerrainSurvey.NONE && Math.abs(s.gy[i][j] - y) <= tol
                            ? hist[i] + 1 : 0;
                }
                int[] stack = new int[s.nx + 1];
                int top = -1;
                for (int i = 0; i <= s.nx; i++) {
                    int h = i == s.nx ? 0 : hist[i];
                    while (top >= 0 && hist[stack[top]] >= h) {
                        int height = hist[stack[top--]];
                        int left = top >= 0 ? stack[top] + 1 : 0;
                        int area = height * (i - left);
                        if (area > bestArea) {
                            bestArea = area;
                            bi = left;
                            bj = j - height + 1;
                            bw = i - left;
                            bh = height;
                        }
                    }
                    stack[++top] = i;
                }
            }
            if (bestArea <= 0) {
                continue;
            }
            long cut = 0, fill = 0;
            for (int i = bi; i < bi + bw; i++) {
                for (int j = bj; j < bj + bh; j++) {
                    int d = y - s.gy[i][j];
                    if (d > 0) {
                        fill += d;
                    } else {
                        cut -= d;
                    }
                }
            }
            JsonObject o = new JsonObject();
            o.addProperty("y", y);
            o.addProperty("tolerance", tol);
            o.add("bounds", Json.GSON.toJsonTree(new int[]{
                    s.x(bi), s.z(bj),
                    (int) Math.min(s.box.x2, s.box.x1 + (long) (bi + bw - 1) * s.step + s.step - 1),
                    (int) Math.min(s.box.z2, s.box.z1 + (long) (bj + bh - 1) * s.step + s.step - 1)}));
            o.addProperty("sampledCells", bestArea);
            o.addProperty("approxAreaBlocks", bestArea * cellBlocks);
            o.addProperty("approxCutBlocks", cut * cellBlocks);
            o.addProperty("approxFillBlocks", fill * cellBlocks);
            o.addProperty("earthworkBlocks", (cut + fill) * cellBlocks);
            if (best == null || bestArea > best.get("sampledCells").getAsInt()) {
                best = o;
            }
            alts.add(o);
        }
        if (best == null) {
            return null;
        }
        JsonObject out = new JsonObject();
        out.add("recommended", best);
        out.add("candidates", alts);
        out.addProperty("meaning", "bounds=[x1,z1,x2,z2] 水平范围，y 是建议基准面；approxCutBlocks=需挖方、"
                + "approxFillBlocks=需填方，按采样格估算，精确量以逐格 read_world 为准");
        return out;
    }

    private static JsonArray advice(Scan s, JsonObject plat) {
        JsonArray arr = new JsonArray();
        if (s.n == 0) {
            arr.add("选区内没读到自然地表：可能是空中或地下选区，先用 read_world 看清原始方块再规划");
            return arr;
        }
        int relief = s.max - s.min;
        if (relief <= 2 * s.step) {
            arr.add("地形基本平整（起伏 " + relief + " 格）：可按统一基准面落地，少量挖填即可");
        } else {
            arr.add("地形起伏 " + relief + " 格、最大相邻落差 " + s.max + "-" + s.min
                    + "：建议顺等高线分层落地或做台阶式地基，不要整片拉平到同一 Y；"
                    + "先看 ascii 与 sections 判断坡向，再决定建筑朝向与入口高度");
        }
        if (s.water > 0) {
            arr.add("水域占 " + share(s.water, s.loadedCols) + "（最深 " + s.maxDepth
                    + " 格）：基础应避开水面，或明确做填方/桩基；可用 create_forbidden_zone 标出不宜建造的水域");
        }
        if (s.lava > 0) {
            arr.add("检测到岩浆 " + s.lava + " 列：优先避让或先封闭，避免提交后熔毁建筑");
        }
        if (s.trees > 0 || s.built > 0) {
            arr.add("树木 " + s.trees + " 列、既有建筑/人工方块 " + s.built
                    + " 列：规划时决定保留还是清除，保留的部分用禁建区保护，不要让 place_blocks 直接覆盖");
        }
        if (s.above > 0) {
            arr.add("有 " + s.above + " 列的真实地表高于选区顶部：根区 y2 偏低，"
                    + "用 request_bounds 抬高顶部或先挖方，否则建筑会被地形埋住");
        }
        if (plat != null) {
            JsonObject r = plat.getAsJsonObject("recommended");
            arr.add("最大近似平整台地：基准面 Y=" + r.get("y").getAsInt() + "，约 "
                    + r.get("approxAreaBlocks").getAsLong() + " 格，整平需挖 "
                    + r.get("approxCutBlocks").getAsLong() + " 格 / 填 "
                    + r.get("approxFillBlocks").getAsLong()
                    + " 格；若土方过大，改用顺应地形的分层/悬挑/嵌岩方案更省工也更自然");
        }
        if (s.step > 1) {
            arr.add("本次按 step=" + s.step + " 采样（每格 " + s.step + "×" + s.step
                    + "）：细节尺寸以 read_world 逐格复核，尤其是地基边界与悬崖边缘");
        }
        return arr;
    }
}