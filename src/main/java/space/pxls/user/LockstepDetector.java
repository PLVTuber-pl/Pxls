package space.pxls.user;

import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.server.packets.socket.ServerReceivedReport;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;

/**
 * PLVTuber: an extra check for accounts that share an IP (the "Wspólne IP" reports): does
 * their timing look like one person switching between two tabs, or two people?
 *
 * Every 10 minutes, each pair from ip_pair_days that placed pixels in the last 24 hours is
 * walked in time order. A "switch" is the next pixel coming from the other account within
 * 15 s. A switch is a hand-off when that pixel lands within 3 px of the previous one, and fast
 * when it comes less than 1 s later.
 *
 * Hand-offs alone prove nothing: people drawing one picture together hand off all the time
 * (checked on 3 Dec 2026, separate people reached 300+). What gives one person away is that
 * switching tabs takes time: two people sometimes click in the same second, one person never
 * does. In the 72 h before 3 Dec 2026, the 7 known multi-account pairs had 0 to 0.8% fast
 * switches, every pair of separate people 3.4% or more (two people on one connection: 9.3%).
 *
 * With at least 60 switches the verdict is written into the pair's open IP report:
 *  - one person: at least half hand-offs and at most 1% fast. If the pair has no open
 *    report, a new one is filed so staff do not miss it.
 *  - two people: 3% fast or more.
 * Anything in between waits for more pixels. Each verdict is added once per pair per day.
 * Only pairs on a shared IP are checked, and staff are never included. It only reports: a
 * moderator decides.
 */
public final class LockstepDetector {
    static final long WINDOW_SECONDS = 24 * 3600;
    static final long PERIOD_MS = 10 * 60 * 1000;
    static final int MIN_PIXELS = 20;
    static final long SWITCH_MS = 15_000;
    static final long FAST_MS = 1_000;
    static final int NEAR_PX = 3;
    static final int MIN_SWITCHES = 60;
    private static final ZoneId POLISH_TIME = ZoneId.of("Europe/Warsaw");

    /** One pixel: when (epoch ms), where. */
    public static final class Px {
        final long t;
        final int x;
        final int y;

        public Px(long t, int x, int y) {
            this.t = t;
            this.x = x;
            this.y = y;
        }
    }

    /** What the pair's pixels look like when walked in time order. */
    public static final class PairStats {
        public final int switches;
        public final int handoffs;
        public final int fast;

        PairStats(int switches, int handoffs, int fast) {
            this.switches = switches;
            this.handoffs = handoffs;
            this.fast = fast;
        }

        public boolean looksLikeOnePerson() {
            return switches >= MIN_SWITCHES
                    && handoffs * 2 >= switches
                    && fast * 100 <= switches;
        }

        public boolean looksLikeTwoPeople() {
            return switches >= MIN_SWITCHES && fast * 100 >= 3 * switches;
        }

        public double fastPercent() {
            return switches == 0 ? 0 : 100.0 * fast / switches;
        }
    }

    private LockstepDetector() {
    }

    /** Both lists must be sorted by time. */
    public static PairStats measure(List<Px> a, List<Px> b) {
        int i = 0, j = 0;
        int switches = 0, handoffs = 0, fast = 0;
        Px prev = null;
        int prevSide = -1;
        while (i < a.size() || j < b.size()) {
            int side;
            Px cur;
            if (j >= b.size() || (i < a.size() && a.get(i).t <= b.get(j).t)) {
                side = 0;
                cur = a.get(i++);
            } else {
                side = 1;
                cur = b.get(j++);
            }
            if (prev != null && side != prevSide) {
                long gap = cur.t - prev.t;
                if (gap <= SWITCH_MS) {
                    switches++;
                    if (gap < FAST_MS) fast++;
                    if (Math.abs(cur.x - prev.x) <= NEAR_PX && Math.abs(cur.y - prev.y) <= NEAR_PX) handoffs++;
                }
            }
            prev = cur;
            prevSide = side;
        }
        return new PairStats(switches, handoffs, fast);
    }

    private static Timer timer;

    public static synchronized void start() {
        if (timer != null) return;
        timer = new Timer("lockstep", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    scan();
                } catch (Exception e) {
                    App.getLogger().error("Lockstep scan failed");
                    e.printStackTrace();
                }
            }
        }, PERIOD_MS, PERIOD_MS);
    }

    private static boolean leaveOut(User u) {
        return u == null || u.hasPermission("user.admin") || u.isBanned() || u.isShadowBanned();
    }

    static void scan() {
        Map<Integer, List<Px>> byUser = App.getDatabase().getRecentPlayerPixels(WINDOW_SECONDS);
        LocalDate today = LocalDate.now(POLISH_TIME);
        for (int[] pair : App.getDatabase().getIpPairs()) {
            List<Px> pa = byUser.get(pair[0]), pb = byUser.get(pair[1]);
            if (pa == null || pb == null || pa.size() < MIN_PIXELS || pb.size() < MIN_PIXELS) continue;
            PairStats s = measure(pa, pb);
            String verdict = s.looksLikeOnePerson() ? "one" : s.looksLikeTwoPeople() ? "two" : null;
            if (verdict == null) continue;
            User one = App.getUserManager().getByID(pair[0]);
            User other = App.getUserManager().getByID(pair[1]);
            if (one == null || other == null || one.hasPermission("user.admin") || other.hasPermission("user.admin")) continue;
            if (one.isBanned() || other.isBanned() || one.isShadowBanned() || other.isShadowBanned()) continue;
            if (!App.getDatabase().recordLockstepPairDay(pair[0], pair[1], today, verdict)) continue;
            note(one, other, s, verdict.equals("one"));
        }
    }

    private static void note(User one, User other, PairStats s, boolean onePerson) {
        User older = !one.getSignupTime().after(other.getSignupTime()) ? one : other;
        User newer = older == one ? other : one;
        String numbers = String.format("%d przejść między kontami w ciągu 15 s (ostatnie 24 h), %d z nich piksel obok poprzedniego, %d (%.1f%%) szybciej niż w 1 s.",
                s.switches, s.handoffs, s.fast, s.fastPercent());
        String note = onePerson
                ? String.format("Czas stawiania (%s i %s): na zmianę, prawdopodobnie jedna osoba. %s Dwie osoby mają zwykle 3%% lub więcej przejść poniżej 1 s.", newer.getName(), older.getName(), numbers)
                : String.format("Czas stawiania (%s i %s): klikają niezależnie, prawdopodobnie dwie osoby. %s", newer.getName(), older.getName(), numbers);
        Integer rid = App.getDatabase().appendToOpenIpMatchReport(one.getId(), other.getId(), note);
        if (rid == null && onePerson) {
            List<String> codes = App.getDatabase().getSharedIpCodes(older.getId(), newer.getId());
            int days = App.getDatabase().getIpPairDays(newer.getId()).getOrDefault(older.getId(), 1);
            String message = String.format("Wspólne IP (kod %s) z kontami: %s (ID %d, %d. dzień). %s",
                    String.join(", ", codes), older.getName(), older.getId(), days, note);
            rid = App.getDatabase().insertIpMatchReport(newer.getId(), message, days, List.of(older.getId()));
        }
        if (rid != null && onePerson)
            App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CANVAS));
    }

    // --- self-test: java -cp pxls.jar space.pxls.user.LockstepDetector ---------------------

    public static void main(String[] args) {
        int failed = 0;
        java.util.Random r = new java.util.Random(7);

        // One person, two tabs: each account every ~14 s, the other ~7 s later, next to it.
        List<Px> a = new ArrayList<>(), b = new ArrayList<>();
        long t = 0;
        for (int k = 0; k < 120; k++) {
            int x = 100 + k % 20, y = 100 + k / 20;
            a.add(new Px(t, x, y));
            b.add(new Px(t + 6000 + r.nextInt(2500), x + 1, y));
            t += 14000 + r.nextInt(800);
        }
        PairStats one = measure(a, b);
        failed += check("one person, two tabs", one.looksLikeOnePerson(), true, one);
        failed += check("one person, not two", one.looksLikeTwoPeople(), false, one);

        // Two people filling one picture: independent clocks, so some clicks land together.
        List<Px> c = new ArrayList<>(), d = new ArrayList<>();
        long tc = 0, td = 300;
        for (int k = 0; k < 120; k++) {
            int x = 100 + k % 20, y = 100 + k / 20;
            c.add(new Px(tc, x, y));
            d.add(new Px(td, x + 1, y));
            tc += 13500 + r.nextInt(2000);
            td += 13800 + r.nextInt(2000);
        }
        PairStats two = measure(c, d);
        failed += check("two people, one picture", two.looksLikeOnePerson(), false, two);
        failed += check("two people, seen as two", two.looksLikeTwoPeople(), true, two);

        // Two people on one connection, drawing their own pictures in turns.
        List<Px> e = new ArrayList<>(), f = new ArrayList<>();
        for (int k = 0; k < 120; k++) {
            e.add(new Px(k * 14000L, 10 + k % 10, 10));
            f.add(new Px(k * 14000L + 7000, 400 + k % 10, 400));
        }
        PairStats apart = measure(e, f);
        failed += check("alternating but far apart", apart.looksLikeOnePerson(), false, apart);

        // Too little to judge.
        PairStats few = measure(a.subList(0, 20), b.subList(0, 20));
        failed += check("too few pixels", few.looksLikeOnePerson(), false, few);

        System.out.println(failed == 0 ? "Lockstep self-test passed" : failed + " lockstep self-test case(s) failed");
        if (failed > 0) System.exit(1);
    }

    private static int check(String name, boolean got, boolean want, PairStats s) {
        System.out.printf("%s %s: switches %d, hand-offs %d, fast %d%n", got == want ? "ok  " : "FAIL", name, s.switches, s.handoffs, s.fast);
        return got == want ? 0 : 1;
    }
}
