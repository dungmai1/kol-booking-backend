package kolbooking.datn.ai.service;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** A per-instance cost guard, not a substitute for distributed ingress quotas. */
final class AiChatQuota {
    static final int LIMIT = 12;
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private final ConcurrentHashMap<Long, Window> windows = new ConcurrentHashMap<>();
    private final LongSupplier time;
    private record Window(long start, int used) {}

    AiChatQuota() { this(System::nanoTime); }
    AiChatQuota(LongSupplier time) { this.time = time; }

    boolean tryConsume(long owner) {
        boolean[] admitted = {false};
        windows.compute(owner, (id, previous) -> {
            long now = time.getAsLong();
            if (previous == null || now - previous.start >= WINDOW) {
                admitted[0] = true;
                return new Window(now, 1);
            }
            if (previous.used >= LIMIT) return previous;
            admitted[0] = true;
            return new Window(previous.start, previous.used + 1);
        });
        return admitted[0];
    }

    void purge() {
        long now = time.getAsLong();
        windows.entrySet().removeIf(entry -> now - entry.getValue().start >= WINDOW);
    }
}
