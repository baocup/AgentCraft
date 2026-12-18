package baocup.builder.client;

import baocup.builder.util.Json;
import com.google.gson.JsonObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** 主线程只负责派发。尚未开始的超时调用原子取消，已开始的调用保留结果供按标识查询。 */
final class RequestQueue {
    private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final Map<String, Ticket> pending = new ConcurrentHashMap<>();

    static final class Ticket {
        final String id = UUID.randomUUID().toString();
        final CompletableFuture<JsonObject> future = new CompletableFuture<>();
        final String owner;
        final long deadline;
        final long enqueued = System.nanoTime();
        volatile long queueMicros;
        private final AtomicBoolean claimed = new AtomicBoolean();

        Ticket(String owner, long deadline) { this.owner = owner; this.deadline = deadline; }

        void start(Consumer<CompletableFuture<JsonObject>> action) {
            if (System.nanoTime() >= deadline) { timeout(); return; }
            if (!claimed.compareAndSet(false, true)) return;
            queueMicros = (System.nanoTime() - enqueued) / 1000L;
            try { action.accept(future); }
            catch (RuntimeException ex) { future.complete(failure("INTERNAL", ex.toString())); }
        }

        JsonObject timeout() {
            if (claimed.compareAndSet(false, true)) {
                future.complete(failure("CANCELLED", "排队超时，未执行"));
            }
            return result();
        }

        JsonObject result() {
            if (future.isDone()) {
                try { return future.join(); }
                catch (CompletionException | CancellationException ex) {
                    return failure("UNKNOWN", "请求已执行但未取得可靠响应，请核对事务或草稿");
                }
            }
            JsonObject out = failure("UNKNOWN", "已开始执行，请用 get_request_result 查询，勿重复发送");
            out.addProperty("next", "get_request_result");
            return out;
        }

        private JsonObject failure(String code, String error) {
            JsonObject out = new JsonObject();
            out.addProperty("requestId", id);
            out.addProperty("code", code);
            out.addProperty("error", error);
            return out;
        }
    }

    void add(Runnable work) { queue.add(work); }
    void clear() {
        for (Ticket ticket : pending.values()) ticket.timeout();
        pending.clear();
        queue.clear();
    }

    Ticket submit(String owner, long timeout, Consumer<CompletableFuture<JsonObject>> work) {
        Ticket ticket = new Ticket(owner, System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout));
        pending.put(ticket.id, ticket);
        add(() -> ticket.start(work));
        return ticket;
    }

    void forget(Ticket ticket) { pending.remove(ticket.id); }

    JsonObject lookup(JsonObject args) {
        Ticket t = pending.get(Json.str(args, "requestId", ""));
        if (t != null && t.owner.equals(Json.str(args, "agentId", ""))) return t.result();
        JsonObject out = new JsonObject();
        out.addProperty("error", "请求不存在、已过期或身份不符");
        out.addProperty("code", "EXPIRED");
        return out;
    }

    int drain(int budget, Consumer<Exception> onError) {
        int count = 0;
        while (count < budget) {
            Runnable work = queue.poll();
            if (work == null) break;
            count++;
            try { work.run(); }
            catch (Exception ex) { onError.accept(ex); }
        }
        if (!pending.isEmpty()) {
            long now = System.nanoTime();
            pending.values().removeIf(t -> t.future.isDone() && now - t.deadline > TimeUnit.MINUTES.toNanos(5));
        }
        return count;
    }
}
