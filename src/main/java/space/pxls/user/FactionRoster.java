package space.pxls.user;

import org.jdbi.v3.core.Jdbi;
import space.pxls.App;

import java.util.List;
import java.util.Optional;

/**
 * PLVTuber: who is in a faction and how (owner, officer, member), since when, and who asked to
 * join. Joining needs acceptance by the owner or an officer, so membership can be trusted by
 * protected works (a member may rework the faction's own protected work; strangers pay a
 * penalty). Upstream Pxls let anyone join in one click.
 *
 * Tables (made on start):
 *   faction_membership + role ('member' | 'officer'), joined_at (members from before this
 *     change count as joined long ago, so nobody loses standing at rollout)
 *   faction_join_request (fid, uid, created_at, status pending|declined|accepted|cancelled,
 *     decided_at, decided_by)
 */
public final class FactionRoster {
    public static final String MEMBER = "member";
    public static final String OFFICER = "officer";
    public static final String OWNER = "owner";

    /** A pending request is dropped after this long. */
    public static final long REQUEST_TTL_SECONDS = 7 * 24 * 3600;
    /** After a decline the player can ask the same faction again after this long. */
    public static final long DECLINE_WAIT_SECONDS = 24 * 3600;

    public record Member(int uid, String name, String role, long joinedAt, int pixelsAllTime) {}

    /** createdAt: epoch ms (for a decline, the time of the decision). */
    public record Request(int fid, int uid, String name, long createdAt, String status, int pixelsAllTime) {}

    private FactionRoster() {}

    private static Jdbi jdbi() {
        return App.getDatabase().jdbi();
    }

    public static void init() {
        jdbi().useHandle(handle -> handle.createUpdate(
            "ALTER TABLE faction_membership ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'member';" +
            "ALTER TABLE faction_membership ADD COLUMN IF NOT EXISTS joined_at TIMESTAMPTZ NOT NULL DEFAULT '2000-01-01';" +
            "ALTER TABLE faction_membership ALTER COLUMN joined_at SET DEFAULT NOW();" +
            "CREATE TABLE IF NOT EXISTS faction_join_request (" +
            "  fid INT NOT NULL REFERENCES faction(id) ON DELETE CASCADE," +
            "  uid INT NOT NULL REFERENCES users(id) ON DELETE CASCADE," +
            "  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
            "  status TEXT NOT NULL DEFAULT 'pending'," +
            "  decided_at TIMESTAMPTZ," +
            "  decided_by INT," +
            "  PRIMARY KEY (fid, uid));" +
            "CREATE INDEX IF NOT EXISTS _faction_join_request_uid ON faction_join_request (uid);")
            .execute());
    }

    /** owner / officer / member, or empty when the user is not in the faction. */
    public static Optional<String> roleOf(int fid, int uid) {
        Faction f = FactionManager.getInstance().getByID(fid).orElse(null);
        if (f == null) return Optional.empty();
        if (f.getOwner() == uid) return Optional.of(OWNER);
        return jdbi().withHandle(h -> h.select("SELECT role FROM faction_membership WHERE fid = :fid AND uid = :uid")
            .bind("fid", fid).bind("uid", uid).mapTo(String.class).findOne());
    }

    /**
     * PLVTuber: one faction per player. The faction the player is in other than exceptFid (null:
     * any), so a join request, an acceptance or a new faction can be refused with its name.
     */
    public static Optional<space.pxls.data.DBFaction> otherFaction(int uid, Integer exceptFid) {
        return App.getDatabase().getFactionsForUID(uid).stream()
            .filter(f -> exceptFid == null || f.id != exceptFid)
            .findFirst();
    }

    /** "Należysz już do frakcji [TAG] Nazwa…" for the player themselves. */
    public static String alreadyInMessage(space.pxls.data.DBFaction f) {
        return String.format("Należysz już do frakcji [%s] %s. Jedna osoba może być tylko w jednej frakcji, więc najpierw ją opuść.", f.tag, f.name);
    }

    /** When a request is accepted, the player's other waiting requests end. */
    public static void cancelOtherRequests(int uid, int acceptedFid) {
        jdbi().useHandle(h -> h.createUpdate(
                "UPDATE faction_join_request SET status = 'cancelled', decided_at = NOW() WHERE uid = :uid AND fid <> :fid AND status = 'pending'")
            .bind("uid", uid).bind("fid", acceptedFid).execute());
    }

    /** Players in more than one faction (from before the one-faction rule), for staff. */
    public record MultiMember(int uid, String username, List<Integer> factions) {}

    public static List<MultiMember> multiMembers() {
        return jdbi().withHandle(h -> h.select(
                "SELECT m.uid, u.username, array_agg(m.fid ORDER BY m.fid) FROM faction_membership m JOIN users u ON u.id = m.uid" +
                " GROUP BY m.uid, u.username HAVING COUNT(*) > 1 ORDER BY u.username")
            .map((rs, ctx) -> new MultiMember(rs.getInt(1), rs.getString(2), java.util.Arrays.asList((Integer[]) rs.getArray(3).getArray())))
            .list());
    }

    public static boolean canManage(int fid, int uid) {
        return roleOf(fid, uid).map(r -> r.equals(OWNER) || r.equals(OFFICER)).orElse(false);
    }

    public static List<Member> members(int fid) {
        Faction f = FactionManager.getInstance().getByID(fid).orElse(null);
        int owner = f == null ? -1 : f.getOwner();
        return jdbi().withHandle(h -> h.select(
                "SELECT m.uid, u.username, m.role, m.joined_at, u.pixel_count_alltime FROM faction_membership m" +
                " JOIN users u ON u.id = m.uid WHERE m.fid = :fid ORDER BY u.pixel_count_alltime DESC, u.username")
            .bind("fid", fid)
            .map((rs, ctx) -> new Member(rs.getInt(1), rs.getString(2),
                rs.getInt(1) == owner ? OWNER : rs.getString(3),
                rs.getTimestamp(4).getTime(), rs.getInt(5)))
            .list());
    }

    /** uid -> joined_at (epoch ms) for every member, the owner included. */
    public static java.util.Map<Integer, Long> joinTimes(int fid) {
        java.util.Map<Integer, Long> out = new java.util.HashMap<>();
        jdbi().useHandle(h -> h.select("SELECT uid, joined_at FROM faction_membership WHERE fid = :fid")
            .bind("fid", fid)
            .map((rs, ctx) -> java.util.Map.entry(rs.getInt(1), rs.getTimestamp(2).getTime()))
            .forEach(e -> out.put(e.getKey(), e.getValue())));
        return out;
    }

    public static void setRole(int fid, int uid, String role) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE faction_membership SET role = :role WHERE fid = :fid AND uid = :uid")
            .bind("role", role).bind("fid", fid).bind("uid", uid).execute());
    }

    // ---- join requests ----

    public static List<Request> pending(int fid) {
        expireOld();
        return jdbi().withHandle(h -> h.select(
                "SELECT r.fid, r.uid, u.username, r.created_at, r.status, u.pixel_count_alltime FROM faction_join_request r" +
                " JOIN users u ON u.id = r.uid WHERE r.fid = :fid AND r.status = 'pending' ORDER BY r.created_at")
            .bind("fid", fid)
            .map((rs, ctx) -> new Request(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getTimestamp(4).getTime(), rs.getString(5), rs.getInt(6)))
            .list());
    }

    /** The player's own pending requests (any faction). */
    public static List<Request> ofUser(int uid) {
        expireOld();
        return jdbi().withHandle(h -> h.select(
                "SELECT r.fid, r.uid, u.username, r.created_at, r.status, u.pixel_count_alltime FROM faction_join_request r" +
                " JOIN users u ON u.id = r.uid WHERE r.uid = :uid AND r.status = 'pending' ORDER BY r.created_at")
            .bind("uid", uid)
            .map((rs, ctx) -> new Request(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getTimestamp(4).getTime(), rs.getString(5), rs.getInt(6)))
            .list());
    }

    public static Optional<Request> find(int fid, int uid) {
        return jdbi().withHandle(h -> h.select(
                "SELECT r.fid, r.uid, u.username, r.created_at, r.status, u.pixel_count_alltime, r.decided_at FROM faction_join_request r" +
                " JOIN users u ON u.id = r.uid WHERE r.fid = :fid AND r.uid = :uid")
            .bind("fid", fid).bind("uid", uid)
            .map((rs, ctx) -> new Request(rs.getInt(1), rs.getInt(2), rs.getString(3),
                // for a decline, created_at is replaced by the decision time (used for the wait)
                (rs.getTimestamp(7) != null && "declined".equals(rs.getString(5)) ? rs.getTimestamp(7) : rs.getTimestamp(4)).getTime(),
                rs.getString(5), rs.getInt(6)))
            .findOne());
    }

    /** Seconds the player still has to wait before asking this faction again (0 = may ask). */
    public static long secondsUntilMayAsk(int fid, int uid) {
        return find(fid, uid)
            .filter(r -> r.status().equals("declined"))
            .map(r -> Math.max(0, DECLINE_WAIT_SECONDS - (System.currentTimeMillis() - r.createdAt()) / 1000))
            .orElse(0L);
    }

    public static void request(int fid, int uid) {
        jdbi().useHandle(h -> h.createUpdate(
                "INSERT INTO faction_join_request (fid, uid) VALUES (:fid, :uid)" +
                " ON CONFLICT (fid, uid) DO UPDATE SET created_at = NOW(), status = 'pending', decided_at = NULL, decided_by = NULL")
            .bind("fid", fid).bind("uid", uid).execute());
    }

    public static void decide(int fid, int uid, String status, Integer by) {
        jdbi().useHandle(h -> h.createUpdate(
                "UPDATE faction_join_request SET status = :status, decided_at = NOW(), decided_by = :by WHERE fid = :fid AND uid = :uid")
            .bind("status", status).bind("by", by).bind("fid", fid).bind("uid", uid).execute());
    }

    private static void expireOld() {
        jdbi().useHandle(h -> h.createUpdate(
                "UPDATE faction_join_request SET status = 'expired', decided_at = NOW()" +
                " WHERE status = 'pending' AND created_at < NOW() - :ttl * INTERVAL '1 second'")
            .bind("ttl", REQUEST_TTL_SECONDS).execute());
    }
}
