package space.pxls.protection;

import com.typesafe.config.Config;
import space.pxls.App;
import space.pxls.server.packets.socket.ServerProtection;
import space.pxls.user.Faction;
import space.pxls.user.FactionManager;
import space.pxls.user.FactionRoster;
import space.pxls.user.User;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * PLVTuber: protected works. A faction may protect worksBase finished works plus one more for
 * every membersPerExtraWork established members (2026-12-11, was one per faction, so splitting a
 * guild into many small factions pays less); the server keeps a map of which work covers every
 * cell and the colour the work has there.
 *
 * A work protects only the cells that have shown its colour since it was protected (2026-12-11,
 * the user: claiming at 80% made the last 20% go 4× faster and reserved empty space). Those are
 * "joined" (one bit per cell, ProtectionStore.joined); a cell joins when the right colour is
 * placed there, or when the minute check finds it right (staff fills, rollbacks).
 *
 * What a placement costs:
 *   - a cell not joined yet: normal rules (painting it in the work's colour joins it)
 *   - a joined cell, the work's own colour (a repair), anyone: base × repairMultiplier (0.5)
 *   - a joined cell, another colour, an established member:   normal rules (reworking own art)
 *   - a joined cell, another colour, anyone else (damage):    base × damageMultiplier (10)
 * A member counts after memberAge (24 h) in the faction, so a fresh member cannot be planted.
 * Damage from stacked pixels is allowed; its penalty lands on the next cooldown, and the stack
 * does not refill during a penalty (see PacketHandler / User).
 *
 * Every minute the condition (share of cells in the right colour) of each work is measured.
 * Under lapseBelow (50%) for lapseAfter (24 h), the work lapses: no longer enforced, the
 * faction may re-activate it after repairing. A faction with more active works than its
 * allowance for overLimitAfter (24 h; members left) loses its newest extra works the same way.
 */
public final class ProtectionManager {
    public enum Kind { NONE, FINISH, REPAIR, OWN, DAMAGE }

    public record Classification(Kind kind, Work work) {
        static final Classification NONE = new Classification(Kind.NONE, null);
    }

    /** A work as the engine sees it. Condition fields are refreshed every minute. */
    public static final class Work {
        public final ProtectionStore.Row row;
        public final int cells;
        /** cells protected so far, one bit per cell of the box (set_bit order); guarded by this */
        final byte[] joined;
        volatile int correct;
        volatile Instant lowSince;

        Work(ProtectionStore.Row row) {
            this.row = row;
            int n = 0;
            for (byte b : row.reference()) if ((b & 0xFF) != ReferenceBuilder.NONE) n++;
            this.cells = n;
            this.lowSince = row.lowSince();
            int bytes = (row.width() * row.height() + 7) / 8;
            this.joined = row.joined() != null && row.joined().length == bytes ? row.joined().clone() : null;
        }

        /** Cell index in the box, or -1 outside it. */
        int index(int x, int y) {
            int cx = x - row.x(), cy = y - row.y();
            if (cx < 0 || cy < 0 || cx >= row.width() || cy >= row.height()) return -1;
            return cy * row.width() + cx;
        }

        public synchronized boolean isJoined(int i) {
            return joined == null || (i >= 0 && (joined[i >> 3] & (1 << (i & 7))) != 0);
        }

        /** @return whether the bit changed */
        synchronized boolean setJoined(int i, boolean on) {
            if (joined == null || i < 0) return false;
            int mask = 1 << (i & 7);
            boolean was = (joined[i >> 3] & mask) != 0;
            if (was == on) return false;
            if (on) joined[i >> 3] |= (byte) mask;
            else joined[i >> 3] &= (byte) ~mask;
            return true;
        }

        public synchronized byte[] joinedCopy() {
            return joined == null ? null : joined.clone();
        }

        /** How many cells of the work are protected so far. */
        public synchronized int joinedCount() {
            if (joined == null) return cells;
            int n = 0;
            for (int i = 0; i < row.width() * row.height(); i++) {
                if ((row.reference()[i] & 0xFF) != ReferenceBuilder.NONE && (joined[i >> 3] & (1 << (i & 7))) != 0) n++;
            }
            return n;
        }

        public int correct() {
            return correct;
        }

        public double condition() {
            return cells == 0 ? 0 : correct / (double) cells;
        }

        public int refAt(int x, int y) {
            int cx = x - row.x(), cy = y - row.y();
            if (cx < 0 || cy < 0 || cx >= row.width() || cy >= row.height()) return ReferenceBuilder.NONE;
            return row.reference()[cy * row.width() + cx] & 0xFF;
        }

        public boolean active() {
            return ProtectionStore.ACTIVE.equals(row.status());
        }
    }

    private static final ProtectionManager INSTANCE = new ProtectionManager();

    public static ProtectionManager get() {
        return INSTANCE;
    }

    private volatile Map<Integer, Work> works = Map.of();
    /** work id covering each cell (active works only), 0 = none. */
    private volatile int[] grid = new int[0];
    private final Map<Integer, CachedMembers> members = new ConcurrentHashMap<>();
    private final Map<Integer, GriefWindow> grief = new ConcurrentHashMap<>();

    private record CachedMembers(Map<Integer, Long> joinedAt, long loadedAt) {}

    private ProtectionManager() {}

    // ---- settings ----

    private static Config conf() {
        return App.getConfig();
    }

    private static double dbl(String path, double def) {
        return conf().hasPath(path) ? conf().getDouble(path) : def;
    }

    private static int num(String path, int def) {
        return conf().hasPath(path) ? conf().getInt(path) : def;
    }

    private static long secs(String path, long def) {
        return conf().hasPath(path) ? conf().getDuration(path, TimeUnit.SECONDS) : def;
    }

    public static boolean enabled() {
        return !conf().hasPath("protection.enabled") || conf().getBoolean("protection.enabled");
    }

    public static double damageMultiplier() { return dbl("protection.damageMultiplier", 10); }
    public static double repairMultiplier() { return dbl("protection.repairMultiplier", 0.5); }
    public static int maxWidth() { return num("protection.maxWidth", 200); }
    public static int maxHeight() { return num("protection.maxHeight", 200); }
    public static double minFinished() { return dbl("protection.minFinished", 0.8); }
    public static double minByMembers() { return dbl("protection.minByMembers", 0.6); }
    public static long memberAgeSeconds() { return secs("protection.memberAge", 24 * 3600); }
    public static long changeWaitSeconds() { return secs("protection.changeWait", 24 * 3600); }
    public static int worksBase() { return Math.max(1, num("protection.worksBase", 1)); }
    public static int membersPerExtraWork() { return Math.max(1, num("protection.membersPerExtraWork", 10)); }
    public static long overLimitAfterSeconds() { return secs("protection.overLimitAfter", 24 * 3600); }
    public static double lapseBelow() { return dbl("protection.lapseBelow", 0.5); }
    public static long lapseAfterSeconds() { return secs("protection.lapseAfter", 24 * 3600); }
    static int griefWindow() { return num("protection.grief.window", 30); }
    static int griefDamage() { return num("protection.grief.damage", 25); }
    static long griefReportEverySeconds() { return secs("protection.grief.reportEvery", 24 * 3600); }

    // ---- lifecycle ----

    public void start() {
        ProtectionStore.init();
        overSince.putAll(ProtectionStore.overLimitAll());
        reload();
        new Timer("protection-condition", true).schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    tickCondition();
                } catch (Exception e) {
                    App.getLogger().error("Protection condition check failed", e);
                }
            }
        }, 5_000, 60_000);
    }

    /** Reads the works from the database and rebuilds the cell map. */
    public synchronized void reload() {
        Map<Integer, Work> next = new LinkedHashMap<>();
        for (ProtectionStore.Row row : ProtectionStore.current()) {
            Work old = works.get(row.id());
            // the in-memory map is the newest (the database gets each bit a moment later)
            if (old != null && old.joined != null) {
                row = withJoined(row, old.joinedCopy());
            } else if (row.joined() == null) {
                byte[] filled = backfillJoined(row);
                ProtectionStore.setJoined(row.id(), filled);
                row = withJoined(row, filled);
            }
            Work w = new Work(row);
            if (old != null) w.correct = old.correct;
            next.put(row.id(), w);
        }
        int cw = App.getWidth(), ch = App.getHeight();
        int[] g = new int[cw * ch];
        for (Work w : next.values()) {
            if (!w.active()) continue;
            ProtectionStore.Row r = w.row;
            for (int cy = 0; cy < r.height(); cy++) {
                for (int cx = 0; cx < r.width(); cx++) {
                    int x = r.x() + cx, y = r.y() + cy;
                    if (x < 0 || y < 0 || x >= cw || y >= ch) continue;
                    if ((r.reference()[cy * r.width() + cx] & 0xFF) == ReferenceBuilder.NONE) continue;
                    g[y * cw + x] = r.id();
                }
            }
        }
        works = next;
        grid = g;
        for (Work w : next.values()) measure(w);
    }

    private static ProtectionStore.Row withJoined(ProtectionStore.Row r, byte[] joined) {
        return new ProtectionStore.Row(r.id(), r.fid(), r.name(), r.x(), r.y(), r.width(), r.height(), r.reference(),
            r.source(), r.templateCode(), r.createdBy(), r.createdAt(), r.status(), r.lowSince(), r.endedAt(), r.endedBy(),
            r.staffNote(), r.lapseReason(), joined);
    }

    /** The cells of a reference that show its colour on the canvas now. */
    static byte[] joinedNow(int x, int y, int w, int h, byte[] cells) {
        byte[] out = new byte[(w * h + 7) / 8];
        for (int cy = 0; cy < h; cy++) {
            for (int cx = 0; cx < w; cx++) {
                int i = cy * w + cx;
                int ref = cells[i] & 0xFF;
                if (ref == ReferenceBuilder.NONE) continue;
                int ax = x + cx, ay = y + cy;
                if (ax < 0 || ay < 0 || ax >= App.getWidth() || ay >= App.getHeight()) continue;
                if ((App.getPixel(ax, ay) & 0xFF) == ref) out[i >> 3] |= (byte) (1 << (i & 7));
            }
        }
        return out;
    }

    /**
     * A work from before the joined map (shipped 2026-12-11): a cell counts as painted if it
     * shows the work's colour now or ever did (pixel history), so damage done before the switch
     * is still a cheap repair and only never-painted cells are left out.
     */
    private static byte[] backfillJoined(ProtectionStore.Row r) {
        byte[] out = joinedNow(r.x(), r.y(), r.width(), r.height(), r.reference());
        for (int[] p : ProtectionStore.coloursEver(r.x(), r.y(), r.width(), r.height())) {
            int cx = p[0] - r.x(), cy = p[1] - r.y();
            int i = cy * r.width() + cx;
            if ((r.reference()[i] & 0xFF) == p[2]) out[i >> 3] |= (byte) (1 << (i & 7));
        }
        return out;
    }

    /** Something outside changed the works (a faction was deleted): reload and tell clients. */
    public void refresh() {
        changed();
    }

    private void changed() {
        reload();
        if (App.getServer() != null) App.getServer().broadcast(new ServerProtection(summaries()));
    }

    // ---- placing ----

    public Classification classify(User user, int x, int y, int color) {
        if (!enabled()) return Classification.NONE;
        int[] g = grid;
        int idx = y * App.getWidth() + x;
        if (idx < 0 || idx >= g.length || g[idx] == 0) return Classification.NONE;
        Work w = works.get(g[idx]);
        if (w == null || !w.active()) return Classification.NONE;
        int ref = w.refAt(x, y);
        if (ref == ReferenceBuilder.NONE) return Classification.NONE;
        // a cell the work has not painted yet is ordinary canvas; the right colour joins it
        if (!w.isJoined(w.index(x, y))) return color == ref ? new Classification(Kind.FINISH, w) : Classification.NONE;
        if (color == ref) return new Classification(Kind.REPAIR, w);
        if (isEstablishedMember(w.row.fid(), user.getId())) return new Classification(Kind.OWN, w);
        return new Classification(Kind.DAMAGE, w);
    }

    /** Owner, or a member for at least memberAge. */
    public boolean isEstablishedMember(int fid, int uid) {
        Faction f = FactionManager.getInstance().getByID(fid).orElse(null);
        if (f == null) return false;
        if (f.getOwner() == uid) return true;
        Long joined = membersOf(fid).get(uid);
        return joined != null && System.currentTimeMillis() - joined >= memberAgeSeconds() * 1000;
    }

    private Map<Integer, Long> membersOf(int fid) {
        CachedMembers c = members.get(fid);
        if (c == null || System.currentTimeMillis() - c.loadedAt() > 60_000) {
            c = new CachedMembers(FactionRoster.joinTimes(fid), System.currentTimeMillis());
            members.put(fid, c);
        }
        return c.joinedAt();
    }

    /** Membership of a faction changed (join, leave, kick, ban, delete). */
    public void invalidateMembers(int fid) {
        members.remove(fid);
    }

    /** After a placement went through: log damage and watch for accounts that only damage. */
    public void afterPlace(User user, int x, int y, int color, Classification c) {
        if (c.kind() == Kind.DAMAGE) {
            ProtectionStore.addDamage(c.work().row.id(), user.getId(), x, y, color);
        }
        if (c.kind() == Kind.FINISH) {
            Work w = c.work();
            int i = w.index(x, y);
            if (w.setJoined(i, true)) {
                ProtectionStore.setJoinedBit(w.row.id(), i, true);
                lastFinish.put(user.getId(), new long[]{w.row.id(), x, y});
            }
        }
        GriefWindow gw = grief.computeIfAbsent(user.getId(), id -> new GriefWindow());
        String report = gw.add(c.kind() == Kind.DAMAGE, c.work());
        if (report != null) {
            try {
                Integer rid = App.getDatabase().insertServerReport(user.getId(), report);
                App.getLogger().info("Protection: griefing report {} about {}", rid, user.getName());
            } catch (Exception e) {
                App.getLogger().error("Could not file griefing report", e);
            }
        }
    }

    /** Each account's last cell joined by its own placement, so an undo can take it back. */
    private final Map<Integer, long[]> lastFinish = new ConcurrentHashMap<>();

    public void afterUndo(User user, int x, int y) {
        ProtectionStore.undoDamage(user.getId(), x, y);
    }

    /** Called after every undo, once the cell shows its previous colour again. */
    public void afterUndoFinish(User user, int x, int y) {
        long[] f = lastFinish.remove(user.getId());
        if (f == null || f[1] != x || f[2] != y) return;
        // placing and undoing must not leave a cell protected that was never really painted
        Work w = works.get((int) f[0]);
        if (w == null) return;
        int i = w.index(x, y);
        if ((App.getPixel(x, y) & 0xFF) != w.refAt(x, y) && w.setJoined(i, false)) {
            ProtectionStore.setJoinedBit(w.row.id(), i, false);
        }
    }

    /** The last placements of one account; a report when most of them damaged protected works. */
    private static final class GriefWindow {
        private final boolean[] ring = new boolean[200];
        private final Set<Integer> worksHit = new HashSet<>();
        private int size;
        private int next;
        private long lastReport;

        synchronized String add(boolean damage, Work work) {
            int window = Math.min(griefWindow(), ring.length);
            ring[next] = damage;
            next = (next + 1) % window;
            size = Math.min(size + 1, window);
            if (damage && work != null) worksHit.add(work.row.id());
            if (!damage || size < window) return null;
            int count = 0;
            for (int i = 0; i < size; i++) if (ring[i]) count++;
            long now = System.currentTimeMillis();
            if (count < griefDamage() || now - lastReport < griefReportEverySeconds() * 1000) return null;
            lastReport = now;
            List<String> names = new ArrayList<>();
            for (int id : worksHit) {
                Work w = INSTANCE.works.get(id);
                if (w == null) continue;
                String tag = FactionManager.getInstance().getByID(w.row.fid()).map(Faction::getTag).orElse("?");
                names.add("\"" + w.row.name() + "\" [" + tag + "]");
            }
            worksHit.clear();
            return String.format("Niszczenie chronionych prac: %d z ostatnich %d pikseli tego konta to szkody na chronionych pracach (%s).",
                count, size, String.join(", ", names));
        }
    }

    // ---- condition and lapsing ----

    private void measure(Work w) {
        ProtectionStore.Row r = w.row;
        int ok = 0;
        boolean newlyJoined = false;
        for (int cy = 0; cy < r.height(); cy++) {
            for (int cx = 0; cx < r.width(); cx++) {
                int ref = r.reference()[cy * r.width() + cx] & 0xFF;
                if (ref == ReferenceBuilder.NONE) continue;
                int x = r.x() + cx, y = r.y() + cy;
                if (x < 0 || y < 0 || x >= App.getWidth() || y >= App.getHeight()) continue;
                if ((App.getPixel(x, y) & 0xFF) == ref) {
                    ok++;
                    // right by any route (staff fill, rollback, a placement this missed): joined
                    if (w.setJoined(cy * r.width() + cx, true)) newlyJoined = true;
                }
            }
        }
        w.correct = ok;
        if (newlyJoined && w.joined != null) ProtectionStore.setJoined(r.id(), w.joinedCopy());
    }

    void tickCondition() {
        boolean statusChanged = false;
        Instant now = Instant.now();
        // While the canvas is closed (paused, not started) nobody can repair, so the lapse clock
        // stands still: a low work starts its lapseAfter window again when placing reopens.
        boolean open = App.getEventWindow() == null || App.getEventWindow().isOpen();
        for (Work w : works.values()) {
            measure(w);
            if (!w.active()) continue;
            boolean low = w.condition() < lapseBelow();
            if (!open) {
                if (low) {
                    w.lowSince = now;
                    ProtectionStore.setLowSince(w.row.id(), now);
                }
                continue;
            }
            if (low && w.lowSince == null) {
                w.lowSince = now;
                ProtectionStore.setLowSince(w.row.id(), now);
            } else if (!low && w.lowSince != null) {
                w.lowSince = null;
                ProtectionStore.setLowSince(w.row.id(), null);
            } else if (low && now.getEpochSecond() - w.lowSince.getEpochSecond() >= lapseAfterSeconds()) {
                ProtectionStore.setStatus(w.row.id(), ProtectionStore.LAPSED, w.lowSince, ProtectionStore.LAPSE_CONDITION);
                App.getLogger().info("Protection: work {} ({}) lapsed at {}%", w.row.id(), w.row.name(), Math.round(w.condition() * 100));
                statusChanged = true;
            }
        }
        if (tickAllowance(now, open)) statusChanged = true;
        if (statusChanged) changed();
    }

    /** Factions over their allowance since (in memory; the database copy survives restarts). */
    private final Map<Integer, Instant> overSince = new ConcurrentHashMap<>();

    /**
     * A faction whose members left keeps its works for overLimitAfter; then its newest active
     * works beyond the allowance lapse (reason over_limit). Like the condition clock, the window
     * starts again while the canvas is closed. Returns whether a work lapsed.
     */
    private boolean tickAllowance(Instant now, boolean open) {
        Map<Integer, List<Work>> active = new LinkedHashMap<>();
        for (Work w : works.values()) if (w.active()) active.computeIfAbsent(w.row.fid(), k -> new ArrayList<>()).add(w);
        boolean lapsed = false;
        for (Map.Entry<Integer, List<Work>> e : active.entrySet()) {
            int fid = e.getKey();
            List<Work> list = e.getValue();
            int allowance = allowance(fid);
            if (list.size() <= allowance) {
                if (overSince.remove(fid) != null) ProtectionStore.setOverLimitSince(fid, null);
                continue;
            }
            Instant since = overSince.get(fid);
            if (since == null) App.getLogger().info("Protection: faction {} has {} active works, allowance {}", fid, list.size(), allowance);
            if (since == null || !open) {
                since = now;
                ProtectionStore.setOverLimitSince(fid, since);
            }
            overSince.put(fid, since);
            if (now.getEpochSecond() - since.getEpochSecond() < overLimitAfterSeconds()) continue;
            list.sort((a, b) -> Integer.compare(b.row.id(), a.row.id()));
            for (Work w : list.subList(0, list.size() - allowance)) {
                ProtectionStore.setStatus(w.row.id(), ProtectionStore.LAPSED, null, ProtectionStore.LAPSE_OVER_LIMIT);
                App.getLogger().info("Protection: work {} ({}) lapsed, faction {} over its allowance of {}", w.row.id(), w.row.name(), fid, allowance);
                lapsed = true;
            }
            overSince.remove(fid);
            ProtectionStore.setOverLimitSince(fid, null);
        }
        // factions with no active works left are not over
        for (Integer fid : new ArrayList<>(overSince.keySet())) {
            if (!active.containsKey(fid)) {
                overSince.remove(fid);
                ProtectionStore.setOverLimitSince(fid, null);
            }
        }
        return lapsed;
    }

    // ---- allowance ----

    /** How many works the faction may protect: worksBase + one per membersPerExtraWork established members. */
    public int allowance(int fid) {
        return allowanceFor(establishedMembers(fid));
    }

    public static int allowanceFor(int established) {
        return worksBase() + Math.max(0, established) / membersPerExtraWork();
    }

    public int establishedMembers(int fid) {
        return ProtectionStore.establishedMembers(fid, memberAgeSeconds());
    }

    /** The faction's current works (active and lapsed), oldest first. */
    public List<Work> worksOf(int fid) {
        List<Work> out = new ArrayList<>();
        for (Work w : works.values()) if (w.row.fid() == fid) out.add(w);
        out.sort((a, b) -> Integer.compare(a.row.id(), b.row.id()));
        return out;
    }

    /**
     * Whether the faction may add a work (replacing null) or replace one of its works. Adding
     * needs a free place: fewer current works (active or lapsed) than the allowance.
     */
    public void checkSlot(Faction f, Integer replacing) throws Refused {
        List<Work> current = worksOf(f.getId());
        if (replacing != null) {
            if (current.stream().noneMatch(w -> w.row.id() == replacing)) {
                throw new Refused("Ta frakcja nie ma takiej chronionej pracy do zamiany.");
            }
            return;
        }
        int established = establishedMembers(f.getId());
        int allowance = allowanceFor(established);
        if (current.size() >= allowance) {
            throw new Refused(String.format("Frakcja [%s] ma już tyle chronionych prac, ile pozwala jej liczba członków (prace: %d z %d, członkowie: %d). " +
                    "Wybierz pracę do zamiany albo zakończ ochronę jednej z nich.", f.getTag(), current.size(), allowance, established));
        }
    }

    // ---- choosing / removing ----

    public static final class Refused extends Exception {
        public Refused(String message) {
            super(message);
        }
    }

    /** What a check found, so the faction sees why a work was refused or accepted. */
    public record Check(int cells, int matching, int byMembers, double finished, double theirs) {}

    /**
     * Checks a reference against the rules. With force (staff), size/finished/theirs/overlap are
     * reported but not enforced.
     */
    public Check check(int fid, ReferenceBuilder.Reference ref, boolean force, Integer replacing) throws Refused {
        if (ref.width() == 0 || ref.count() == 0) throw new Refused("Na tym obszarze nie ma żadnych pikseli pracy.");
        if (!force && (ref.width() > maxWidth() || ref.height() > maxHeight())) {
            throw new Refused(String.format("Praca ma %d×%d pikseli, a można chronić najwyżej %d×%d.", ref.width(), ref.height(), maxWidth(), maxHeight()));
        }
        Set<Integer> memberIds = new HashSet<>(FactionRoster.joinTimes(fid).keySet());
        FactionManager.getInstance().getByID(fid).ifPresent(f -> memberIds.add(f.getOwner()));
        int[] authors = ProtectionStore.currentAuthors(ref.x(), ref.y(), ref.width(), ref.height());
        int cells = 0, matching = 0, byMembers = 0;
        for (int cy = 0; cy < ref.height(); cy++) {
            for (int cx = 0; cx < ref.width(); cx++) {
                int want = ref.cells()[cy * ref.width() + cx] & 0xFF;
                if (want == ReferenceBuilder.NONE) continue;
                cells++;
                if ((App.getPixel(ref.x() + cx, ref.y() + cy) & 0xFF) == want) {
                    matching++;
                    if (memberIds.contains(authors[cy * ref.width() + cx])) byMembers++;
                }
            }
        }
        double finished = cells == 0 ? 0 : matching / (double) cells;
        double theirs = matching == 0 ? 0 : byMembers / (double) matching;
        Check result = new Check(cells, matching, byMembers, finished, theirs);
        if (force) return result;
        if (finished < minFinished()) {
            throw new Refused(String.format("Praca nie jest jeszcze gotowa: na płótnie zgadza się %d%% pikseli, potrzeba co najmniej %d%%.",
                Math.round(finished * 100), Math.round(minFinished() * 100)));
        }
        Work overlap = overlapping(ref, replacing);
        if (overlap != null) {
            String tag = FactionManager.getInstance().getByID(overlap.row.fid()).map(Faction::getTag).orElse("?");
            throw new Refused(String.format("Praca nachodzi na chronioną pracę \"%s\" frakcji [%s]. " +
                "Zaznacz \"Wytnij części leżące na innych chronionych pracach\", żeby chronić resztę.", overlap.row.name(), tag));
        }
        return result;
    }

    /**
     * Who may protect a template (2026-12-11, replaces the 60%-by-members rule): the work belongs
     * to the faction of the template's author, whoever helped paint it. A re-upload of someone
     * else's art is caught by age: a team makes its template before painting, so an older active
     * template by a member of another faction covering the same pixels names the real owner.
     */
    public void checkTemplateOwner(Faction f, space.pxls.data.Database.PublicTemplate t, ReferenceBuilder.Reference ref) throws Refused {
        if (f.getOwner() != t.uid && FactionRoster.roleOf(f.getId(), t.uid).isEmpty()) {
            throw new Refused(String.format("Chronić można tylko szablon, którego autorem jest członek frakcji. %s, autor tego szablonu, nie należy do frakcji [%s].", t.author, f.getTag()));
        }
        // A template made from the canvas (2026-12-11) was made after the painting, so its age
        // says nothing about who designed the art: here the faction's members must have painted
        // most of what matches.
        if (t.fromCanvas) {
            double share = membersShare(f.getId(), ref);
            if (share < minByMembers()) {
                throw new Refused(String.format("Ten szablon powstał z zaznaczenia na płótnie, więc frakcja może go chronić, jeśli jej członkowie postawili co najmniej %d%% jego pikseli. " +
                    "Członkowie [%s] postawili %d%%.", Math.round(minByMembers() * 100), f.getTag(), (int) Math.floor(share * 100)));
            }
        }
        Refused older = olderCopy(f.getId(), t, ref);
        if (older != null) throw older;
    }

    /**
     * Of the reference's cells that show the right colour now, the share whose current pixel was
     * placed by a member (or the owner) of the faction.
     */
    double membersShare(int fid, ReferenceBuilder.Reference ref) {
        Set<Integer> memberIds = new HashSet<>(FactionRoster.joinTimes(fid).keySet());
        FactionManager.getInstance().getByID(fid).ifPresent(f -> memberIds.add(f.getOwner()));
        int[] authors = ProtectionStore.currentAuthors(ref.x(), ref.y(), ref.width(), ref.height());
        int matching = 0, byMembers = 0;
        for (int cy = 0; cy < ref.height(); cy++) {
            for (int cx = 0; cx < ref.width(); cx++) {
                int want = ref.cells()[cy * ref.width() + cx] & 0xFF;
                if (want == ReferenceBuilder.NONE) continue;
                if ((App.getPixel(ref.x() + cx, ref.y() + cy) & 0xFF) != want) continue;
                matching++;
                if (memberIds.contains(authors[cy * ref.width() + cx])) byMembers++;
            }
        }
        return matching == 0 ? 0 : byMembers / (double) matching;
    }

    /** Share of this reference's cells an older template has in the same colour, to count as a copy. */
    static final double COPY_SHARE = 0.5;

    private Refused olderCopy(int fid, space.pxls.data.Database.PublicTemplate t, ReferenceBuilder.Reference ref) {
        int count = ref.count();
        if (count == 0) return null;
        for (space.pxls.data.Database.PublicTemplate o : App.getDatabase().listPublicTemplates("active", 5000)) {
            if (o.id == t.id || o.createdAt >= t.createdAt || o.uid == t.uid) continue;
            // cheap box test before decoding the image
            int ow = o.width >= 0 ? o.width : o.imageWidth;
            int oh = o.imageWidth == 0 ? 0 : (int) Math.round(ow * (o.imageHeight / (double) o.imageWidth));
            if (o.x >= ref.x() + ref.width() || o.y >= ref.y() + ref.height() || o.x + ow <= ref.x() || o.y + oh <= ref.y()) continue;
            List<space.pxls.data.DBFaction> theirs = App.getDatabase().getFactionsForUID(o.uid);
            if (theirs.isEmpty() || theirs.stream().anyMatch(df -> df.id == fid)) continue;
            ReferenceBuilder.Reference r;
            try {
                r = ReferenceBuilder.fromTemplate(o);
            } catch (ReferenceBuilder.Invalid e) {
                continue;
            }
            int same = 0;
            for (int cy = 0; cy < ref.height(); cy++) {
                int oy = ref.y() + cy - r.y();
                if (oy < 0 || oy >= r.height()) continue;
                for (int cx = 0; cx < ref.width(); cx++) {
                    int want = ref.cells()[cy * ref.width() + cx] & 0xFF;
                    if (want == ReferenceBuilder.NONE) continue;
                    int ox = ref.x() + cx - r.x();
                    if (ox < 0 || ox >= r.width()) continue;
                    if ((r.cells()[oy * r.width() + ox] & 0xFF) == want) same++;
                }
            }
            if (same >= count * COPY_SHARE) {
                space.pxls.data.DBFaction df = theirs.get(0);
                // an older snapshot names the owner only if that faction painted it, else anyone
                // could block a work by snapshotting it first
                if (o.fromCanvas && theirs.stream().noneMatch(f -> membersShare(f.id, r) >= minByMembers())) continue;
                return new Refused(String.format("Ta praca ma już starszy szablon frakcji [%s] (autor: %s), więc chronić ją może tylko ta frakcja.", df.tag, o.author));
            }
        }
        return null;
    }

    /**
     * An active work (any faction's, the faction's own other works too) sharing at least one cell
     * with the reference; ignoring is the work being replaced or re-activated.
     */
    public Work overlapping(ReferenceBuilder.Reference ref, Integer ignoring) {
        int[] g = grid;
        int cw = App.getWidth();
        for (int cy = 0; cy < ref.height(); cy++) {
            for (int cx = 0; cx < ref.width(); cx++) {
                if ((ref.cells()[cy * ref.width() + cx] & 0xFF) == ReferenceBuilder.NONE) continue;
                int id = g[(ref.y() + cy) * cw + (ref.x() + cx)];
                if (id == 0) continue;
                Work w = works.get(id);
                if (w != null && (ignoring == null || w.row.id() != ignoring)) return w;
            }
        }
        return null;
    }

    /** A reference with the cells that lie on other active works taken out, and how many were. */
    public record Cut(ReferenceBuilder.Reference ref, int removed) {}

    /**
     * "Fill the space" option (2026-12-11): the template's pixels that lie on another active
     * protected work (ignoring = the work being replaced or re-activated) become "not part", so
     * the rest can be protected around it. The box stays the template's box.
     */
    public Cut cutOverlap(ReferenceBuilder.Reference ref, Integer ignoring) throws Refused {
        int[] g = grid;
        int cw = App.getWidth();
        byte[] cells = ref.cells().clone();
        int removed = 0;
        for (int cy = 0; cy < ref.height(); cy++) {
            for (int cx = 0; cx < ref.width(); cx++) {
                int i = cy * ref.width() + cx;
                if ((cells[i] & 0xFF) == ReferenceBuilder.NONE) continue;
                int x = ref.x() + cx, y = ref.y() + cy;
                if (x < 0 || y < 0 || x >= cw || y >= App.getHeight()) continue;
                int id = g[y * cw + x];
                if (id == 0 || (ignoring != null && id == ignoring)) continue;
                Work w = works.get(id);
                if (w == null || !w.active()) continue;
                cells[i] = (byte) ReferenceBuilder.NONE;
                removed++;
            }
        }
        ReferenceBuilder.Reference out = new ReferenceBuilder.Reference(ref.x(), ref.y(), ref.width(), ref.height(), cells);
        if (removed > 0 && out.count() == 0) throw new Refused("Cała praca leży na innych chronionych pracach, po wycięciu nic nie zostaje.");
        return new Cut(out, removed);
    }

    /** Seconds until the faction may change its work again (0 = now). */
    public long waitSeconds(int fid) {
        Instant next = ProtectionStore.nextChangeAt(fid);
        return next == null ? 0 : Math.max(0, next.getEpochSecond() - Instant.now().getEpochSecond());
    }

    /**
     * Protects a work for the faction: in a free place (replacing null) or instead of one of its
     * works. Replacing by the faction starts the change wait; adding does not, and is allowed
     * while a wait runs (the user, 2026-12-11: the wait is for changing, not for adding).
     */
    public int protect(int fid, Integer replacing, String name, ReferenceBuilder.Reference ref, String source, String templateCode,
                       int by, boolean staff, String note) {
        byte[] joined = joinedNow(ref.x(), ref.y(), ref.width(), ref.height(), ref.cells());
        int id = ProtectionStore.add(fid, replacing, name, ref.x(), ref.y(), ref.width(), ref.height(), ref.cells(), joined, source, templateCode, by, note);
        if (!staff && replacing != null) ProtectionStore.setNextChangeAt(fid, Instant.now().plusSeconds(changeWaitSeconds()));
        changed();
        return id;
    }

    public void unprotect(int workId, int by, boolean staff) {
        ProtectionStore.byId(workId).ifPresent(r -> {
            ProtectionStore.remove(workId, by);
            if (!staff) ProtectionStore.setNextChangeAt(r.fid(), Instant.now().plusSeconds(changeWaitSeconds()));
        });
        changed();
    }

    /**
     * A lapsed work back to active (no change wait; same checks, against its own reference).
     * Needs room among the faction's active works.
     */
    public void reactivate(Work w, boolean force) throws Refused {
        ReferenceBuilder.Reference ref = new ReferenceBuilder.Reference(w.row.x(), w.row.y(), w.row.width(), w.row.height(), w.row.reference());
        if (!force) {
            long active = worksOf(w.row.fid()).stream().filter(o -> o.active() && o.row.id() != w.row.id()).count();
            int established = establishedMembers(w.row.fid());
            int allowance = allowanceFor(established);
            if (active >= allowance) {
                throw new Refused(String.format("Frakcja ma już tyle aktywnych chronionych prac, ile pozwala jej liczba członków (aktywne: %d z %d, członkowie: %d). " +
                    "Zakończ ochronę innej pracy albo przyjmij więcej członków.", active, allowance, established));
            }
        }
        check(w.row.fid(), ref, force, w.row.id());
        ProtectionStore.setStatus(w.row.id(), ProtectionStore.ACTIVE, null, null);
        changed();
    }

    public void liftWait(int fid) {
        ProtectionStore.setNextChangeAt(fid, null);
    }

    // ---- reading ----

    public Collection<Work> works() {
        return works.values();
    }

    public Work work(int id) {
        return works.get(id);
    }

    /** Work covering x,y (active only), or null. */
    public Work at(int x, int y) {
        int[] g = grid;
        int idx = y * App.getWidth() + x;
        if (idx < 0 || idx >= g.length || g[idx] == 0) return null;
        return works.get(g[idx]);
    }

    /** What every client gets: the works, their factions and condition, without the reference. */
    public List<Summary> summaries() {
        List<Summary> out = new ArrayList<>();
        for (Work w : works.values()) out.add(summary(w));
        return out;
    }

    public Summary summary(Work w) {
        Faction f = FactionManager.getInstance().getByID(w.row.fid()).orElse(null);
        return new Summary(w.row.id(), w.row.fid(), f == null ? "?" : f.getTag(), f == null ? "?" : f.getName(),
            f == null ? 0 : f.getColor(), w.row.name(), w.row.x(), w.row.y(), w.row.width(), w.row.height(),
            w.cells, w.correct, w.joinedCount(), w.row.status(), w.row.lapseReason(), w.row.createdAt() == null ? 0 : w.row.createdAt().toEpochMilli());
    }

    /** joined: cells protected so far (painted in the work's colour at least once). */
    public record Summary(int id, int fid, String tag, String factionName, int color, String name, int x, int y,
                          int width, int height, int cells, int correct, int joined, String status, String lapseReason, long since) {}

    /** Reference as base64, for outlines, the "wrong colour" warning and the repair overlay. */
    public static String referenceBase64(Work w) {
        return java.util.Base64.getEncoder().encodeToString(w.row.reference());
    }
}
