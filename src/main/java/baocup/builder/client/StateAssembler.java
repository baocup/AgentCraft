package baocup.builder.client;

import java.util.HashMap;
import java.util.Map;

/** 游戏连接按顺序交付，首片重置同任务未完成的快照。缺片时不发布半份状态。 */
final class StateAssembler {
    private record Pending(StringBuilder text, int next) {}
    private final Map<String,Pending> pending = new HashMap<>();

    synchronized String accept(String task, String text, int index, boolean last) {
        Pending previous = pending.remove(task);
        if (index == 0) {
            if (last) return text;
            previous = new Pending(new StringBuilder(), 0);
        }
        if (previous == null || index != previous.next()) throw new IllegalArgumentException("任务快照缺片");
        StringBuilder body = previous.text().append(text);
        if (last) return body.toString();
        pending.put(task, new Pending(body, index + 1));
        return null;
    }

    synchronized void clear() { pending.clear(); }
}
