package baocup.builder.agent;

import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.TreeSet;

/**
 * 仅传递应补采的坐标，永远不以旧归档中的材质代替真实世界。
 * 将区域内坐标线性化、排序、去重，编码为无符号变长差分。多数同列位置仅占一个字节。
 */
public final class PreviewIndex {
    private final Bounds box;
    private final int capacity;
    private final TreeSet<Long> positions = new TreeSet<>();
    private boolean truncated;

    PreviewIndex(Bounds box, int capacity) {
        checkBox(box);
        this.box = box.copy();
        this.capacity = Math.clamp(capacity,1,300_000);
    }

    private static void checkBox(Bounds box) {
        if (box.sizeXLong() > 1_000_000L / box.sizeZLong() || box.sizeYLong() > 4096)
            throw new IllegalArgumentException("预览范围过大，请分区取景");
    }

    void include(List<Placement> archive) {
        for (Placement p : archive) {
            if (truncated) return;
            if (!box.contains(p.x,p.y,p.z)) continue;
            long column = (long)(p.z-box.z1)*box.sizeX() + (p.x-box.x1);
            long offset = column*box.sizeY() + p.y-box.y1;
            if (positions.size()==capacity && !positions.contains(offset)) truncated = true;
            else positions.add(offset);
        }
    }

    JsonObject encode() {
        var bytes = new ByteArrayOutputStream(positions.size());
        long previous = -1;
        for (long index : positions) {
            long n = index-previous;
            while (n > 127) {
                bytes.write((int)(n & 127) | 128);
                n >>>= 7;
            }
            bytes.write((int)n);
            previous = index;
        }
        var out = new JsonObject();
        out.addProperty("index",Base64.getEncoder().encodeToString(bytes.toByteArray()));
        out.addProperty("count",positions.size());
        out.addProperty("truncated",truncated);
        return out;
    }

    public static long[] decode(Bounds box, JsonObject result, int capacity) {
        checkBox(box);
        int count = Json.integer(result,"count",-1);
        String packed = Json.str(result,"index","");
        if (count<0 || count>Math.min(capacity,300_000) || packed.length()>2_000_000 || !result.has("index"))
            throw new IllegalArgumentException("预览索引长度无效");
        byte[] data = Base64.getDecoder().decode(packed);
        long[] offsets = new long[count];
        long current = -1;
        int head = 0;
        for (int i=0; i<count; i++) {
            long diff = 0;
            int shift = 0, part;
            do {
                if (head>=data.length || shift>28) throw new IllegalArgumentException("预览索引不完整");
                part = Byte.toUnsignedInt(data[head++]);
                diff |= (long)(part & 127) << shift;
                shift += 7;
            } while (part>=128);
            current += diff;
            if (diff==0 || current>=box.volume()) throw new IllegalArgumentException("预览索引超出范围");
            offsets[i] = current;
        }
        if (head!=data.length) throw new IllegalArgumentException("预览索引有多余数据");
        return offsets;
    }
}
