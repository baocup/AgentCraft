package baocup.builder.agent;

import baocup.builder.agent.CommitProtocol.Entry;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;
import java.util.function.Function;

/** 对账与回滚预演不执行写入。每个差异都对应当前版本、实际状态和操作范围。 */
public final class ArchiveChecks {
    private ArchiveChecks() {}

    public static JsonObject reconcile(List<Placement> archive, Bounds box, JsonObject args, String scope,
                                       Function<Placement, String> read) {
        ReconcileJob job = new ReconcileJob(archive,box,args,scope,read);
        job.advance(Long.MAX_VALUE);
        return job.report();
    }

    public static final class ReconcileJob {
        private final Iterator<Placement> iterator;
        private final Bounds box;
        private final Function<Placement,String> read;
        private final int max, limit, offset;
        private final boolean strict, natural, repair;
        private final String binding;
        private final JsonArray samples = new JsonArray();
        private final Map<BlockStates.Difference,Integer> counts = new EnumMap<>(BlockStates.Difference.class);
        private int count, checked, unloaded, clears, unknown, legacy;

        public ReconcileJob(List<Placement> archive, Bounds box, JsonObject args, String scope,
                            Function<Placement, String> read) {
            this.iterator = archive.iterator();
            this.box = box;
            this.read = read;
            max = Math.max(1, Math.min(2_000_000, Json.integer(args,"maxBlocks",100_000)));
            limit = Math.max(0, Math.min(2000, Json.integer(args,"sampleLimit",3)));
            strict = Json.bool(args,"strict",false);
            natural = Json.bool(args,"allowNatural",false);
            repair = Json.bool(args,"repair",false);
            offset = Json.integer(args,"offset",0);
            binding = CommitProtocol.fingerprint(scope+"|"+strict+"|"+natural+"|"+box.display());
            if (offset < 0 || (offset > 0 || args.has("cursor"))
                    && !cursor(binding,offset).equals(Json.str(args,"cursor",""))) {
                throw new IllegalArgumentException("对账游标不属于本任务、范围或版本");
            }
        }

        public boolean advance(long deadline) {
            while (iterator.hasNext()) {
                if (System.nanoTime() >= deadline) return false;
                Placement p = iterator.next();
                if (!box.contains(p.x, p.y, p.z)) continue;
                if (p.air()) clears++;
                if (p.version == 0) legacy++;
                if (++count <= offset || checked + unloaded >= max) continue;
                String actual = read.apply(p);
                String reason;
                if (actual == null) {
                    unloaded++;
                    reason = "UNLOADED";
                } else {
                    checked++;
                    var diff = BlockStates.compare(p, actual, strict, natural);
                    counts.merge(diff, 1, Integer::sum);
                    if (diff == BlockStates.Difference.MATCH) continue;
                    if (diff == BlockStates.Difference.UNKNOWN) unknown++;
                    reason = diff.name();
                }
                if (samples.size() < limit) samples.add(sample(p, actual, reason));
            }
            return true;
        }

        public JsonObject report() {
            if (iterator.hasNext()) throw new IllegalStateException("尚未完成对账");
            if (offset > count) throw new IllegalArgumentException("对账偏移超出范围");
            int next = offset + checked + unloaded;
            int matched = counts.getOrDefault(BlockStates.Difference.MATCH, 0);
            int changes = counts.getOrDefault(BlockStates.Difference.NATURAL, 0);
            int conflicts = checked - matched - changes - unknown;
            JsonObject out = new JsonObject();
            out.addProperty("archiveBlocks", count);
            out.addProperty("expectedAir", clears);
            out.addProperty("legacyBlocks", legacy);
            out.addProperty("checked", checked);
            out.addProperty("matched", matched);
            out.addProperty("unloaded", unloaded);
            out.addProperty("missing", counts.getOrDefault(BlockStates.Difference.MISSING, 0));
            out.addProperty("wrongMaterial", counts.getOrDefault(BlockStates.Difference.MATERIAL, 0));
            out.addProperty("wrongProperties", counts.getOrDefault(BlockStates.Difference.PROPERTY, 0));
            out.addProperty("clearanceConflicts", counts.getOrDefault(BlockStates.Difference.CLEARANCE, 0));
            out.addProperty("naturalChanges", changes);
            out.addProperty("unknownProperties", unknown);
            out.addProperty("conflicts", conflicts);
            out.addProperty("offset", offset);
            out.addProperty("truncated", next < count);
            if (next < count) {
                out.addProperty("nextOffset", next);
                out.addProperty("nextCursor", cursor(binding, next));
            }
            out.addProperty("result", conflicts > 0 ? "FAIL"
                    : offset != 0 || next < count || count == 0 || unloaded + unknown + legacy > 0 ? "INCOMPLETE" : "PASS");
            out.add("samples", samples);
            out.addProperty("repairQueued", 0);
            if (repair) {
                out.addProperty("previewOnly", true);
                out.addProperty("next", "review_conflicts_before_staging");
            }
            return out;
        }
    }

    private static String cursor(String binding, int offset) {
        return CommitProtocol.fingerprint(binding + "|" + offset);
    }

    private static JsonObject sample(Placement p, String actual, String reason) {
        JsonObject item = new JsonObject();
        item.addProperty("x", p.x);
        item.addProperty("y", p.y);
        item.addProperty("z", p.z);
        item.addProperty("expected", p.fullState());
        item.addProperty("actual", actual);
        item.addProperty("reason", reason);
        return item;
    }

    public record Revert(List<Entry> delta, List<Entry> before, JsonObject report,
                         String deltaHash, String beforeHash) {}

    public static Revert revert(List<Placement> current, List<Placement> target, Bounds box, String scope,
                                Function<Placement, String> read) {
        RevertJob job = new RevertJob(current,target,box,scope,read);
        job.advance(Long.MAX_VALUE);
        return job.report();
    }

    public static final class RevertJob {
        private final Map<Long,Placement> desired = new LinkedHashMap<>();
        private final List<Entry> delta = new ArrayList<>(), before = new ArrayList<>();
        private final JsonArray samples = new JsonArray();
        private final Bounds box;
        private final String scope;
        private final Function<Placement,String> read;
        private final Iterator<Placement> iterator;
        private int restored, added, changed, conflicts;
        private boolean done;

        public RevertJob(List<Placement> current, List<Placement> target, Bounds box, String scope,
                         Function<Placement, String> read) {
            this.box = box;
            this.scope = scope;
            this.read = read;
            iterator = current.iterator();
            for (Placement p : target) if (box.contains(p.x,p.y,p.z)) desired.put(p.key(),p);
        }

        public boolean advance(long deadline) {
            if (done) return true;
            while (iterator.hasNext()) {
                if (System.nanoTime() >= deadline) return false;
                Placement p = iterator.next();
                if (!box.contains(p.x, p.y, p.z)) continue;
                Placement old = desired.remove(p.key());
                String wanted = old == null ? p.before : old.fullState();
                if (p.fullState().equals(wanted)) continue;
                String actual = read.apply(p);
                if (wanted == null || old != null && old.version == 0 || !p.fullState().equals(actual)) {
                    conflicts++;
                    if (samples.size() < 3) samples.add(sample(p, actual,
                            wanted == null ? "NO_BEFORE_IMAGE" : actual == null ? "UNLOADED" : "CONFLICT"));
                    continue;
                }
                if (old == null) restored++;
                else if (p.air() && !old.air()) added++;
                else changed++;
                delta.add(new Entry(p.x, p.y, p.z, wanted));
                before.add(new Entry(p.x, p.y, p.z, actual));
            }
            // 目标独有坐标缺少当前镜像，无法证明可安全覆盖。
            conflicts += desired.size();
            for (Placement p : desired.values()) {
                if (samples.size() >= 3) break;
                samples.add(sample(p,read.apply(p),"NO_CURRENT_IMAGE"));
            }
            done = true;
            return true;
        }

        public Revert report() {
            if (!done) throw new IllegalStateException("尚未完成回滚预演");
            var order = Comparator.comparingInt(Entry::y).thenComparingInt(Entry::x).thenComparingInt(Entry::z);
            before.sort(order);
            delta.sort(order);
            JsonObject report = new JsonObject();
            report.addProperty("preview", true);
            report.addProperty("added", added);
            report.addProperty("changed", changed);
            report.addProperty("restored", restored);
            report.addProperty("conflicts", conflicts);
            report.addProperty("total", delta.size());
            report.add("samples", samples);
            String deltaHash = "", beforeHash = "";
            if (conflicts == 0 && !delta.isEmpty()) {
                beforeHash = CommitProtocol.hash(before);
                deltaHash = CommitProtocol.hash(delta);
                report.addProperty("previewHash", CommitProtocol.fingerprint(scope + "|" + beforeHash + "|" + deltaHash));
            }
            return new Revert(List.copyOf(delta), List.copyOf(before), report, deltaHash, beforeHash);
        }
    }
}
