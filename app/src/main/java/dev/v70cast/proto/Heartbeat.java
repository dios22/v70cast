// Derived from CarWithin (https://github.com/xmz28/CarWithin), AGPL-3.0.
package dev.v70cast.proto;

import java.util.LinkedHashMap;
import java.util.Map;

/** The dash must echo our probes; video is only sent while it does. */
public final class Heartbeat {
    public enum State { WAITING, READY, LOST }
    public static final long TIMEOUT_MS = 4_000;
    private final Map<Integer, Long> pending = new LinkedHashMap<>();
    private long confirmed = -1;

    public void sent(int counter, long now) {
        pending.values().removeIf(at -> now - at >= TIMEOUT_MS);
        pending.put(counter, now);
    }

    /** Round trip in ms, or -1 when the reply does not match a recent probe. */
    public long received(int counter, long now) {
        if (counter < 0 || state(now) == State.LOST) return -1;
        Long at = pending.remove(counter);
        if (at == null || at <= confirmed || now - at >= TIMEOUT_MS) return -1;
        confirmed = at;
        return now - at;
    }

    public State state(long now) {
        if (confirmed < 0) return State.WAITING;
        return now - confirmed < TIMEOUT_MS ? State.READY : State.LOST;
    }
}
