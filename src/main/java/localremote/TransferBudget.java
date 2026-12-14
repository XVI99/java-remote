package localremote;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One endpoint budget, shared by its upload and every active incoming file.
 * The receiver returns a per-flow share in ordinary signed acknowledgements.
 * No disk, network or blocking waits are performed under this lock.
 */
final class TransferBudget {
    static final int NORMAL = 1536 * 1024;
    static final int CONGESTED = 192 * 1024;
    private static final int MIN_RATE = CONGESTED / FileTransfers.CAPACITY;
    private static final long HOST_LEASE = TimeUnit.SECONDS.toNanos(5);
    private static final long FLOW_LEASE = TimeUnit.SECONDS.toNanos(2);
    private static final long HINT_INTERVAL = TimeUnit.SECONDS.toNanos(2);
    private static final long HOLD = TimeUnit.SECONDS.toNanos(4);
    private static final long RECOVERY = TimeUnit.SECONDS.toNanos(8);
    private static final long UNSET = Long.MIN_VALUE;

    private final Map<String,Long> active = new HashMap<>();
    private String viewer = "";
    private long hostSeen = UNSET, viewerPressure = UNSET, hostPressure = UNSET, lastHint = UNSET;
    private boolean impaired;

    // The local UI supplies a level, not a sequence of isolated samples.
    // Returning true requests one short-lived hint to the current host.
    synchronized boolean viewer(String address, boolean congested, long now) {
        if (!address.equals(viewer)) {
            viewer = address;
            viewerPressure = lastHint = UNSET;
            impaired = false;
        }
        if (viewer.isEmpty()) return false;
        if (impaired || congested) viewerPressure = now;
        impaired = congested;
        if (!impaired || (lastHint != UNSET && now - lastHint < HINT_INTERVAL)) return false;
        lastHint = now;
        return true;
    }

    synchronized void hostActive(long now) {
        if (!hosting(now)) hostPressure = UNSET;
        hostSeen = now;
    }

    // A peer cannot activate stream mode. Only the local capture probe can.
    synchronized void hostPressure(long now) {
        if (hosting(now)) hostPressure = now;
    }

    private boolean hosting(long now) {
        return hostSeen != UNSET && now - hostSeen < HOST_LEASE;
    }

    private static int level(long pressure, long now) {
        if (pressure == UNSET) return NORMAL;
        long elapsed = now - pressure - HOLD;
        if (elapsed <= 0) return CONGESTED;
        if (elapsed >= RECOVERY) return NORMAL;
        return CONGESTED + (int) ((NORMAL - CONGESTED) * elapsed / RECOVERY);
    }

    synchronized int ceiling(long now) {
        int local = viewer.isEmpty() ? 0 : impaired ? CONGESTED : level(viewerPressure, now);
        return hosting(now) ? minimum(local, level(hostPressure, now)) : local;
    }

    // Reserve only flows that are actually exchanging requests. A stalled peer
    // cannot keep a share indefinitely. Paused and finished jobs leave at once.
    synchronized int share(String id, long now) {
        active.put(id, now);
        active.values().removeIf(last -> now - last >= FLOW_LEASE);
        int cap = ceiling(now);
        return cap == 0 ? 0 : cap / active.size();
    }

    synchronized void release(String id) {
        active.remove(id);
    }

    static int minimum(int local, int remote) {
        return local == 0 ? remote : remote == 0 ? local : Math.min(local, remote);
    }

    static int remote(long value) {
        // Bound a malformed limit so an unreasonably small reply cannot stall
        // the one local sender, including its subsequent unrelated jobs.
        return value == 0 ? 0 : (int) Math.max(MIN_RATE, Math.min(NORMAL, value));
    }

    static int chunk(int rate) {
        return rate == 0 ? AccountPeerProtocol.FILE_CHUNK : Math.max(512, rate / 32);
    }

    static long spacing(int rate, int bytes) {
        if (rate == 0) return 0;
        // Account for both signed HTTP envelopes, including metadata-only
        // requests in folders containing many small or empty entries.
        long cost = Math.min(bytes + 1024L, rate / 2L);
        return cost * 1_000_000_000L / rate;
    }
}
