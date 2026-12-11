package space.pxls.protection;

import org.jdbi.v3.core.Jdbi;
import space.pxls.App;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * PLVTuber: tables of protected works.
 *
 *   protected_work         one row per work; status active | lapsed | removed. How many
 *                          non-removed works a faction may have depends on its size
 *                          (ProtectionManager.allowance), checked in code.
 *   protected_work_damage  wrong-colour pixels placed on a protected work by non-members.
 *   faction_protection     per faction: when it may next change its protected works, and since
 *                          when it has had more active works than its allowance.
 */
public final class ProtectionStore {
    public static final String ACTIVE = "active";
    public static final String LAPSED = "lapsed";
    public static final String REMOVED = "removed";

    public record Row(int id, int fid, String name, int x, int y, int width, int height, byte[] reference,
                      String source, String templateCode, Integer createdBy, Instant createdAt, String status,
                      Instant lowSince, Instant endedAt, Integer endedBy, String staffNote, String lapseReason,
                      byte[] joined) {}

    /** Why a work lapsed: its condition stayed low, or the faction shrank below its allowance. */
    public static final String LAPSE_CONDITION = "condition";
    public static final String LAPSE_OVER_LIMIT = "over_limit";

    public record Damage(int workId, int uid, String username, int x, int y, int color, Instant time) {}

    private ProtectionStore() {}

    private static Jdbi jdbi() {
        return App.getDatabase().jdbi();
    }

    public static void init() {
        jdbi().useHandle(h -> h.createUpdate(
            "CREATE TABLE IF NOT EXISTS protected_work (" +
            "  id SERIAL PRIMARY KEY," +
            "  fid INT NOT NULL REFERENCES faction(id) ON DELETE CASCADE," +
            "  name TEXT NOT NULL," +
            "  x INT NOT NULL, y INT NOT NULL, width INT NOT NULL, height INT NOT NULL," +
            "  reference BYTEA NOT NULL," +
            "  source TEXT NOT NULL," +
            "  template_code TEXT," +
            "  created_by INT," +
            "  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
            "  status TEXT NOT NULL DEFAULT 'active'," +
            "  low_since TIMESTAMPTZ," +
            "  ended_at TIMESTAMPTZ," +
            "  ended_by INT," +
            "  staff_note TEXT);" +
            // 2026-12-11: bigger factions may protect more works (one per faction before)
            "DROP INDEX IF EXISTS _protected_work_one_per_faction;" +
            "CREATE INDEX IF NOT EXISTS _protected_work_fid ON protected_work (fid) WHERE status <> 'removed';" +
            "CREATE TABLE IF NOT EXISTS protected_work_damage (" +
            "  id BIGSERIAL PRIMARY KEY," +
            "  work_id INT NOT NULL REFERENCES protected_work(id) ON DELETE CASCADE," +
            "  uid INT NOT NULL," +
            "  x INT NOT NULL, y INT NOT NULL, color INT NOT NULL," +
            "  time TIMESTAMPTZ NOT NULL DEFAULT NOW());" +
            "CREATE INDEX IF NOT EXISTS _protected_work_damage_work_time ON protected_work_damage (work_id, time);" +
            "CREATE TABLE IF NOT EXISTS faction_protection (" +
            "  fid INT PRIMARY KEY REFERENCES faction(id) ON DELETE CASCADE," +
            "  next_change_at TIMESTAMPTZ);" +
            "ALTER TABLE faction_protection ADD COLUMN IF NOT EXISTS over_limit_since TIMESTAMPTZ;" +
            "ALTER TABLE protected_work ADD COLUMN IF NOT EXISTS lapse_reason TEXT;" +
            // 2026-12-11: a work protects only the cells that have shown its colour (one bit per
            // cell of its box, set_bit order); null = not filled in yet (works from before)
            "ALTER TABLE protected_work ADD COLUMN IF NOT EXISTS joined BYTEA;")
            .execute());
    }

    private static Instant ts(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Integer intOrNull(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getInt("id"), rs.getInt("fid"), rs.getString("name"), rs.getInt("x"), rs.getInt("y"),
            rs.getInt("width"), rs.getInt("height"), rs.getBytes("reference"), rs.getString("source"),
            rs.getString("template_code"), intOrNull(rs, "created_by"), ts(rs, "created_at"), rs.getString("status"),
            ts(rs, "low_since"), ts(rs, "ended_at"), intOrNull(rs, "ended_by"), rs.getString("staff_note"),
            rs.getString("lapse_reason"), rs.getBytes("joined"));
    }

    /** Active and lapsed works (the ones that still belong to a faction). */
    public static List<Row> current() {
        return jdbi().withHandle(h -> h.select("SELECT * FROM protected_work WHERE status <> 'removed' ORDER BY id")
            .map((rs, ctx) -> row(rs)).list());
    }

    public static Optional<Row> byId(int id) {
        return jdbi().withHandle(h -> h.select("SELECT * FROM protected_work WHERE id = :id")
            .bind("id", id).map((rs, ctx) -> row(rs)).findOne());
    }

    /**
     * Adds a work for the faction; with replacing set, that work of the same faction ends in the
     * same transaction.
     */
    public static int add(int fid, Integer replacing, String name, int x, int y, int w, int h, byte[] ref, byte[] joined,
                          String source, String templateCode, int by, String staffNote) {
        return jdbi().inTransaction(handle -> {
            if (replacing != null) {
                handle.createUpdate("UPDATE protected_work SET status = 'removed', ended_at = NOW(), ended_by = :by" +
                        " WHERE id = :id AND fid = :fid AND status <> 'removed'")
                    .bind("id", replacing).bind("fid", fid).bind("by", by).execute();
            }
            return handle.createUpdate("INSERT INTO protected_work (fid, name, x, y, width, height, reference, joined, source, template_code, created_by, staff_note)" +
                    " VALUES (:fid, :name, :x, :y, :w, :h, :ref, :joined, :source, :code, :by, :note)")
                .bind("joined", joined)
                .bind("fid", fid).bind("name", name).bind("x", x).bind("y", y).bind("w", w).bind("h", h)
                .bind("ref", ref).bind("source", source).bind("code", templateCode).bind("by", by).bind("note", staffNote)
                .executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
        });
    }

    public static void setJoined(int id, byte[] joined) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET joined = :joined WHERE id = :id")
            .bind("id", id).bind("joined", joined).execute());
    }

    /** One cell of a work joins (bit 1) or leaves (bit 0, an undone placement). */
    public static void setJoinedBit(int id, int bit, boolean on) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET joined = set_bit(joined, :bit, :on) WHERE id = :id AND joined IS NOT NULL")
            .bind("id", id).bind("bit", bit).bind("on", on ? 1 : 0).execute());
    }

    /**
     * Colours ever placed on cells of a box, as (x, y, color) rows. Used once for works from
     * before the joined map: a cell that ever showed the work's colour counts as painted.
     */
    public static List<int[]> coloursEver(int x, int y, int w, int h) {
        return jdbi().withHandle(h2 -> h2.select("SELECT x, y, color FROM pixels WHERE x BETWEEN :x1 AND :x2 AND y BETWEEN :y1 AND :y2 GROUP BY x, y, color")
            .bind("x1", x).bind("x2", x + w - 1).bind("y1", y).bind("y2", y + h - 1)
            .map((rs, ctx) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}).list());
    }

    public static void remove(int id, int by) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET status = 'removed', ended_at = NOW(), ended_by = :by WHERE id = :id")
            .bind("id", id).bind("by", by).execute());
    }

    /** reason: LAPSE_* when lapsing, null when the work goes back to active. */
    public static void setStatus(int id, String status, Instant lowSince, String reason) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET status = :status, low_since = :low, lapse_reason = :reason WHERE id = :id")
            .bind("id", id).bind("status", status).bind("low", lowSince == null ? null : Timestamp.from(lowSince))
            .bind("reason", reason).execute());
    }

    public static void setLowSince(int id, Instant lowSince) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET low_since = :low WHERE id = :id")
            .bind("id", id).bind("low", lowSince == null ? null : Timestamp.from(lowSince)).execute());
    }

    public static void setNote(int id, String note) {
        jdbi().useHandle(h -> h.createUpdate("UPDATE protected_work SET staff_note = :note WHERE id = :id")
            .bind("id", id).bind("note", note).execute());
    }

    // ---- change wait ----

    public static Instant nextChangeAt(int fid) {
        return jdbi().withHandle(h -> h.select("SELECT next_change_at FROM faction_protection WHERE fid = :fid")
            .bind("fid", fid).mapTo(Timestamp.class).findOne().map(Timestamp::toInstant).orElse(null));
    }

    public static void setNextChangeAt(int fid, Instant at) {
        jdbi().useHandle(h -> h.createUpdate("INSERT INTO faction_protection (fid, next_change_at) VALUES (:fid, :at)" +
                " ON CONFLICT (fid) DO UPDATE SET next_change_at = EXCLUDED.next_change_at")
            .bind("fid", fid).bind("at", at == null ? null : Timestamp.from(at)).execute());
    }

    /** Factions over their allowance, with since when (read once at start). */
    public static java.util.Map<Integer, Instant> overLimitAll() {
        java.util.Map<Integer, Instant> out = new java.util.HashMap<>();
        jdbi().useHandle(h -> h.select("SELECT fid, over_limit_since FROM faction_protection WHERE over_limit_since IS NOT NULL")
            .map((rs, ctx) -> java.util.Map.entry(rs.getInt(1), rs.getTimestamp(2).toInstant()))
            .forEach(e -> out.put(e.getKey(), e.getValue())));
        return out;
    }

    public static void setOverLimitSince(int fid, Instant at) {
        jdbi().useHandle(h -> h.createUpdate("INSERT INTO faction_protection (fid, over_limit_since) VALUES (:fid, :at)" +
                " ON CONFLICT (fid) DO UPDATE SET over_limit_since = EXCLUDED.over_limit_since")
            .bind("fid", fid).bind("at", at == null ? null : Timestamp.from(at)).execute());
    }

    // ---- faction size ----

    /**
     * Members who count toward the faction's allowance: the owner and everyone who joined at
     * least memberAgeSeconds ago, without banned (also permanently, ban_expiry = epoch 0)
     * or shadowbanned accounts.
     */
    public static int establishedMembers(int fid, long memberAgeSeconds) {
        return jdbi().withHandle(h -> h.select("SELECT COUNT(DISTINCT u.id) FROM users u WHERE" +
                " (u.id = (SELECT owner FROM faction WHERE id = :fid)" +
                "  OR u.id IN (SELECT uid FROM faction_membership WHERE fid = :fid AND joined_at <= NOW() - :age * INTERVAL '1 second'))" +
                " AND NOT u.is_shadow_banned AND (u.ban_expiry IS NULL OR (u.ban_expiry < NOW() AND u.ban_expiry <> TO_TIMESTAMP(0)))")
            .bind("fid", fid).bind("age", memberAgeSeconds).mapTo(Integer.class).one());
    }

    // ---- damage ----

    public static void addDamage(int workId, int uid, int x, int y, int color) {
        jdbi().useHandle(h -> h.createUpdate("INSERT INTO protected_work_damage (work_id, uid, x, y, color) VALUES (:w, :u, :x, :y, :c)")
            .bind("w", workId).bind("u", uid).bind("x", x).bind("y", y).bind("c", color).execute());
    }

    /** Removes the newest damage row of this player at x,y (their placement was undone). */
    public static void undoDamage(int uid, int x, int y) {
        jdbi().useHandle(h -> h.createUpdate("DELETE FROM protected_work_damage WHERE id = (SELECT id FROM protected_work_damage" +
                " WHERE uid = :u AND x = :x AND y = :y AND time > NOW() - INTERVAL '1 minute' ORDER BY id DESC LIMIT 1)")
            .bind("u", uid).bind("x", x).bind("y", y).execute());
    }

    public static List<Damage> damage(int workId, int seconds, int limit) {
        return jdbi().withHandle(h -> h.select("SELECT d.work_id, d.uid, COALESCE(u.username, '?'), d.x, d.y, d.color, d.time" +
                " FROM protected_work_damage d LEFT JOIN users u ON u.id = d.uid" +
                " WHERE d.work_id = :w AND d.time > NOW() - :s * INTERVAL '1 second' ORDER BY d.id DESC LIMIT :limit")
            .bind("w", workId).bind("s", seconds).bind("limit", limit)
            .map((rs, ctx) -> new Damage(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getTimestamp(7).toInstant()))
            .list());
    }

    /** uid of the most recent (still on canvas) pixel at every cell of a box; -1 = none. */
    public static int[] currentAuthors(int x, int y, int w, int h) {
        int[] out = new int[w * h];
        java.util.Arrays.fill(out, -1);
        jdbi().useHandle(handle -> handle.select("SELECT x, y, COALESCE(who, 0) FROM pixels WHERE most_recent" +
                " AND x BETWEEN :x1 AND :x2 AND y BETWEEN :y1 AND :y2")
            .bind("x1", x).bind("x2", x + w - 1).bind("y1", y).bind("y2", y + h - 1)
            .map((rs, ctx) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)})
            .forEach(r -> out[(r[1] - y) * w + (r[0] - x)] = r[2]));
        return out;
    }
}
