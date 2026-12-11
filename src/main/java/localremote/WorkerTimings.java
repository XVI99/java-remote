package localremote;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Bounded, per-worker counters. No event values, pixels, or absolute clocks cross HTTP. */
final class WorkerTimings {
    static final int TICK = 5; // Worker to parent: two durations (us), then changed flag (0/1).
    static final int MAX_US = 60_000_000;
    private static final int CAPACITY = 120;
    private static final long WINDOW_NS = TimeUnit.SECONDS.toNanos(5);
    private final Loop[] loops = new Loop[CAPACITY];
    private final Ack[] acks = new Ack[CAPACITY];
    private int nextLoop, nextAck;

    private record Loop(long at, int capture, int png, boolean changed) { }
    private record Ack(long at, int duration) { }

    /** Called with the worker's output lock held. Replaces the success heartbeat, including idle frames. */
    static void sendTick(DataOutputStream out, long captureNs, long pngNs, boolean changed)
            throws IOException {
        out.writeByte(TICK);
        out.writeInt(micros(captureNs));
        out.writeInt(micros(pngNs));
        out.writeByte(changed ? 1 : 0);
        out.flush();
    }

    synchronized void loop(long at, int capture, int png, int changed) throws IOException {
        if (capture < 0 || capture > MAX_US || png < 0 || png > MAX_US
                || (changed != 0 && changed != 1)) throw new IOException("worker timing bounds");
        loops[nextLoop] = new Loop(at, capture, png, changed == 1);
        nextLoop = (nextLoop + 1) % CAPACITY;
    }

    synchronized void ack(long at, long queuedAt) {
        acks[nextAck] = new Ack(at, micros(at - queuedAt));
        nextAck = (nextAck + 1) % CAPACITY;
    }

    synchronized Map<String, Object> snapshot(long now) {
        int[] capture = new int[CAPACITY], png = new int[CAPACITY], input = new int[CAPACITY];
        int n = 0, updated = 0, inputCount = 0;
        long first = 0, last = 0;
        for (int i = 0; i < CAPACITY; ++i) {
            Loop sample = loops[(nextLoop + i) % CAPACITY];
            if (sample != null && recent(now, sample.at)) {
                if (n == 0) first = sample.at;
                else if (sample.changed) ++updated; // Count events in (first, last].
                last = sample.at;
                capture[n] = sample.capture;
                png[n++] = sample.png;
            }
            Ack ack = acks[i];
            if (ack != null && recent(now, ack.at)) input[inputCount++] = ack.duration;
        }
        long span = last - first;
        return Map.of("windowMs", 5000, "captureUs", stats(capture, n), "pngUs", stats(png, n),
                "inputAckUs", stats(input, inputCount), "captureMilliHz", milliHz(n - 1, span),
                "updateMilliHz", milliHz(updated, span));
    }

    private static boolean recent(long now, long at) {
        long age = now - at;
        return age >= 0 && age <= WINDOW_NS;
    }

    private static int micros(long ns) {
        return (int) Math.max(0L, Math.min(MAX_US, TimeUnit.NANOSECONDS.toMicros(ns)));
    }

    private static long milliHz(int count, long span) {
        if (count < 0 || span < TimeUnit.MILLISECONDS.toNanos(250)) return -1;
        return Math.round(count * 1.0e12 / span);
    }

    private static Map<String, Integer> stats(int[] values, int n) {
        if (n == 0) return Map.of("samples", 0);
        Arrays.sort(values, 0, n);
        return Map.of("samples", n, "p50", values[(n + 1) / 2 - 1],
                "p95", values[(95 * n + 99) / 100 - 1]);
    }
}
