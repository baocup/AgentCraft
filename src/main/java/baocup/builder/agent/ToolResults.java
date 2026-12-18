package baocup.builder.agent;

import baocup.builder.util.Json;
import com.google.gson.*;
import java.util.*;

/** 业务错误与传输错误分离。默认完整兼容，调用者可选择有限样本的摘要。 */
public final class ToolResults {
    private ToolResults() {}
    private static final Set<String> WRITES = Set.of("place_blocks", "draw_shape", "build_component",
            "replay_intents", "remove_blocks", "submit_build");
    private static final Set<String> OMIT = Set.of("layers", "heightmap", "cover", "sections", "ascii", "legend",
            "surfaceMaterials", "localReport", "report", "materials", "note", "terrainHint", "orientation",
            "coordinateSystem", "submitHint", "advice", "rejectionHint", "gridData", "columnData", "groundSamples",
            "groundY", "surface", "topY", "supportY", "standY", "columns", "unknownReason", "profile",
            "protected","segmentList","waterDepth","fluidY");
    private static final Set<String> SAMPLE = Set.of("rejections", "rejectionSamples", "errors", "warnings",
            "samples", "violationSamples", "floatingSamples", "seams", "regions", "issues", "routes", "conflicts",
            "relocatedCameras", "droppedCameras", "segments", "photos", "missingChunks", "materialDetails",
            "materialsByLayer", "plans", "failedRoutes", "missingBatches", "agents", "claims", "zones","versions",
            "attachmentSamples", "cameraChanges", "photoPaths", "cameras");
    private static final Set<String> STATUS_DETAIL = Set.of("taskId","worldId","projectId","permissionVersion",
            "regionId","deltaHash","stage","tickMicros","totalTickMicros","peakTickMicros","commitTicks",
            "pendingCapacity","verified");
    private static final Set<String> SURVEY_DETAIL = Set.of("taskId","worldId","projectId","permissionVersion",
            "biomeY","tickMicros","cellSize","tolerance","stepOverrideReason","terrainFingerprint");

    public static boolean failed(String name, JsonObject out) {
        boolean partial = Json.integer(out, "rejected", 0) > 0 || Json.integer(out, "failed", 0) > 0
                || Json.bool(out, "partial", false) || Json.bool(out, "partialSuccess", false)
                || WRITES.contains(name) && Json.bool(out, "truncated", false);
        boolean page = name.equals("reconcile") && (out.has("nextCursor") || Json.integer(out,"offset",0)>0)
                && Json.integer(out,"legacyBlocks",0)==0 && Json.integer(out,"unknownProperties",0)==0
                && Json.integer(out,"unloaded",0)==0 && Json.integer(out,"conflicts",0)==0;
        String result = Json.str(out,"result","");
        boolean failed = partial || out.has("error") || Json.bool(out, "isError", false)
                || !Json.bool(out, "ok", true) || !Json.bool(out, "valid", true) || !Json.bool(out, "allowed", true)
                || !Json.bool(out, "pass", true) || "FAIL".equals(result) || "INCOMPLETE".equals(result) && !page
                || Set.of("REJECTED", "PARTIAL", "UNKNOWN").contains(Json.str(out, "phase", ""));
        if (failed) {
            out.addProperty("ok", false);
            if (!out.has("code")) {
                String phase = Json.str(out,"phase","");
                out.addProperty("code", partial && Json.bool(out,"applied",true) ? "PARTIAL"
                        : out.has("valid") ? "VALIDATION_FAILED" : Set.of("FAIL","INCOMPLETE").contains(result) ? result
                        : Set.of("REJECTED","PARTIAL","UNKNOWN").contains(phase) ? phase
                        : Json.integer(out,"unloadedColumns",0)>0 ? "UNLOADED" : "INVALID_ARGUMENT");
            }
            if (!out.has("retryable")) out.addProperty("retryable", "BUSY".equals(Json.str(out, "code", "")));
            if (!out.has("next")) out.addProperty("next","PARTIAL".equals(Json.str(out,"code",""))
                    ? "inspect_accepted_changes" : "inspect_report");
        }
        return failed;
    }

    public static JsonObject summary(String name, JsonObject value) {
        JsonObject out = new JsonObject();
        boolean problem = value.has("error") || !Json.bool(value,"ok",true) || Json.bool(value,"isError",false);
        for (var e : value.entrySet()) {
            String key = e.getKey();
            JsonElement item = e.getValue();
            if (OMIT.contains(key) && !item.isJsonPrimitive()) continue;
            if (name.equals("ground_columns") && item.isJsonArray() && Set.of("water","lava","depth","loaded").contains(key)) continue;
            if (Set.of("localReport", "note", "terrainHint", "orientation", "coordinateSystem", "submitHint",
                    "advice", "rejectionHint").contains(key)) continue;
            if (key.equals("hint") && !value.has("error") && !Json.bool(value, "truncated", false)) continue;
            if (key.equals("next") && Json.bool(value, "valid", false)) continue;
            if (key.equals("requestId") && !problem && !"UNKNOWN".equals(Json.str(value,"code",""))) continue;
            if (key.equals("query") || key.equals("development") || key.equals("facings") || key.equals("axes")) continue;
            if (name.equals("get_build_status") && !problem) {
                if (STATUS_DETAIL.contains(key)) continue;
                if (Set.of("received","accepted").contains(key) && !value.has("missingBatches")) continue;
                if (Set.of("journalPending","recoveredFromJournal","throttled").contains(key)
                        && !Json.bool(value,key,false)) continue;
            }
            if (name.equals("validate_build") && !problem && Set.of("taskId","regionId").contains(key)) continue;
            if (name.equals("survey_terrain") && !problem && SURVEY_DETAIL.contains(key)) continue;
            if (item.isJsonArray() && (SAMPLE.contains(key) || key.equals("blocks") || key.equals("water"))) {
                JsonArray limited = new JsonArray();
                var entries = item.getAsJsonArray().asList();
                if (Set.of("routes","seams","regions","cameras").contains(key)) {
                    entries = entries.stream().sorted(Comparator.comparingInt(ToolResults::issueFirst)).limit(3).toList();
                }
                for (JsonElement entry : entries) {
                    if (limited.size() == 3) break;
                    if (key.equals("routes") && entry.isJsonObject()) {
                        JsonObject route = entry.getAsJsonObject().deepCopy();
                        route.remove("outbound"); route.remove("return");
                        limited.add(route);
                    } else limited.add(entry);
                }
                if (limited.size() < item.getAsJsonArray().size()) out.addProperty(key + "Count", item.getAsJsonArray().size());
                out.add(key, limited);
            } else if (key.equals("platform") && item.isJsonObject() && item.getAsJsonObject().has("recommended")) {
                out.add(key, item.getAsJsonObject().get("recommended"));
            } else if (key.equals("slope") && item.isJsonObject()) {
                JsonObject slope = item.getAsJsonObject().deepCopy();
                slope.remove("meaning");
                out.add(key, slope);
            } else out.add(key, item);
        }
        return out;
    }

    private static int issueFirst(JsonElement value) {
        if (!value.isJsonObject()) return 1;
        JsonObject item = value.getAsJsonObject();
        if (item.has("error") || item.has("issue") || !Json.bool(item,"finished",true)
                || Json.bool(item,"degraded",false) || !Json.bool(item,"rendered",true)
                || !Json.bool(item,"complete",true) || !Json.bool(item,"pass",true)) return 0;
        return switch(Json.str(item,"result",Json.str(item,"verdict",""))) {
            case "FAIL" -> 0;
            case "INCOMPLETE","GAP","BLOCKED","HEIGHT" -> 1;
            default -> 2;
        };
    }

    public static final class Reports {
        private record Report(String owner, long expires, String text) {}
        private final LinkedHashMap<String, Report> records = new LinkedHashMap<>();
        private long chars;

        public JsonObject project(String name, String owner, JsonObject payload) {
            boolean failed = ToolResults.failed(name, payload);
            JsonObject shortForm = summary(name, payload);
            if (!shortForm.equals(payload) && (failed || !name.equals("get_build_status"))) {
                String ref = save(owner, payload);
                if (ref == null) shortForm.addProperty("detailUnavailable","REPORT_TOO_LARGE");
                else shortForm.addProperty("detailRef",ref);
            }
            return shortForm;
        }

        public synchronized void clear() {
            chars = 0;
            records.clear();
        }

        public synchronized String save(String owner, JsonObject full) {
            String text = Json.GSON.toJson(full);
            if (text.length()>16_000_000) return null;
            String ref = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            var it = records.values().iterator();
            while (it.hasNext()) {
                var record = it.next();
                if (record.expires > now && chars + text.length() <= 16_000_000 && records.size() < 128) break;
                chars -= record.text.length();
                it.remove();
            }
            records.put(ref, new Report(owner, now + 300_000, text));
            chars += text.length();
            return ref;
        }

        public synchronized JsonObject page(String owner, JsonObject args) {
            String ref = Json.str(args, "detailRef", "");
            Report report = records.get(ref);
            JsonObject out = new JsonObject();
            if (report == null || !owner.equals(report.owner) || report.expires <= System.currentTimeMillis()) {
                out.addProperty("error", "报告已过期或任务、版本、访问者已改变，请重新获取");
                out.addProperty("code", "EXPIRED");
                return out;
            }
            int pos = Math.min(report.text.length(), Math.max(0, Json.integer(args, "offset", 0)));
            int end = Math.min(report.text.length(), pos + Math.min(16384, Math.max(1, Json.integer(args, "limit", 4096))));
            if (end < report.text.length() && end > pos && Character.isHighSurrogate(report.text.charAt(end-1))) end++;
            out.addProperty("text", report.text.substring(pos, end));
            out.addProperty("nextOffset", end);
            out.addProperty("hasMore", end < report.text.length());
            return out;
        }
    }
}
