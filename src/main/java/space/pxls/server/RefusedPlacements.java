package space.pxls.server;

import space.pxls.App;
import space.pxls.user.User;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PLVTuber: place packets refused because the canvas is closed (paused, not started, ended).
 * They never reach the pixels table, so without this staff cannot tell whether people (or
 * scripts) keep trying while the canvas is paused.
 *
 * Every refusal is counted per account; a line goes to the "Pixels" log (journal) at most
 * every {@link #LOG_EVERY_MS} per account, so a flooding script cannot fill the journal.
 * The last {@link #GAPS} gaps between attempts are kept to tell a hand (irregular) from a
 * script (steady). Counters start over when a new pause begins.
 */
public final class RefusedPlacements {
    private static final long LOG_EVERY_MS = 500;
    private static final int GAPS = 50;

    private static final class Entry {
        final int uid;
        final String name;
        long count;
        long first;
        long last;
        long lastLogged;
        final long[] gaps = new long[GAPS];
        int gapCount;
        int gapNext;

        Entry(int uid, String name, long now) {
            this.uid = uid;
            this.name = name;
            this.first = now;
        }
    }

    private static final Map<Integer, Entry> entries = new ConcurrentHashMap<>();
    private static volatile long since = System.currentTimeMillis();

    private RefusedPlacements() {}

    public static void record(User user, int x, int y, int color, String state) {
        long now = System.currentTimeMillis();
        Entry e = entries.computeIfAbsent(user.getId(), id -> new Entry(id, user.getName(), now));
        boolean log;
        synchronized (e) {
            if (e.count > 0) {
                e.gaps[e.gapNext] = now - e.last;
                e.gapNext = (e.gapNext + 1) % GAPS;
                e.gapCount = Math.min(e.gapCount + 1, GAPS);
            }
            e.count++;
            e.last = now;
            log = now - e.lastLogged >= LOG_EVERY_MS;
            if (log) e.lastLogged = now;
        }
        if (log) App.logRefusedPixel(user.getName(), x, y, color, "refused " + state);
    }

    /** A new pause starts: forget the attempts made before it. */
    public static void reset() {
        entries.clear();
        since = System.currentTimeMillis();
    }

    public record View(String name, long count, long first, long last, Long medianGapMs, Double gapVariation) {}

    public static Map<String, Object> snapshot(int limit) {
        List<View> views = new ArrayList<>();
        long total = 0;
        for (Entry e : entries.values()) {
            synchronized (e) {
                total += e.count;
                Long median = null;
                Double variation = null;
                if (e.gapCount >= 5) {
                    long[] g = java.util.Arrays.copyOf(e.gaps, e.gapCount);
                    java.util.Arrays.sort(g);
                    median = g[g.length / 2];
                    double mean = java.util.Arrays.stream(g).average().orElse(0);
                    double var = java.util.Arrays.stream(g).mapToDouble(v -> (v - mean) * (v - mean)).sum() / g.length;
                    // coefficient of variation: about 0 = steady like a script, hands are well above 0.3
                    variation = mean > 0 ? Math.round(Math.sqrt(var) / mean * 100) / 100.0 : null;
                }
                views.add(new View(e.name, e.count, e.first, e.last, median, variation));
            }
        }
        views.sort(Comparator.comparingLong(View::count).reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("since", since);
        out.put("accounts", views.size());
        out.put("total", total);
        out.put("players", views.size() > limit ? views.subList(0, limit) : views);
        return out;
    }
}
