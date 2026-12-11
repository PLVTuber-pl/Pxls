package space.pxls.user;

import org.jdbi.v3.core.Jdbi;
import space.pxls.App;

import java.util.List;
import java.util.Optional;

/**
 * PLVTuber: a faction's template list. Members add shared templates (#tpl links) so the whole
 * faction finds them in the Templates panel; the faction's protected work is chosen from this
 * list. The template itself stays its author's (moving or deleting it works as before); a
 * deleted or taken-down template drops out of the list.
 *
 *   faction_template (fid, template_id, added_by, added_at)
 */
public final class FactionTemplates {
    /** At most this many templates per faction. */
    public static final int MAX_PER_FACTION = 20;

    public record Entry(int fid, int templateId, String code, int addedBy, String addedByName, long addedAt) {}

    private FactionTemplates() {}

    private static Jdbi jdbi() {
        return App.getDatabase().jdbi();
    }

    public static void init() {
        jdbi().useHandle(h -> h.createUpdate(
            "CREATE TABLE IF NOT EXISTS faction_template (" +
            "  fid INT NOT NULL REFERENCES faction(id) ON DELETE CASCADE," +
            "  template_id INT NOT NULL REFERENCES public_templates(id) ON DELETE CASCADE," +
            "  added_by INT NOT NULL," +
            "  added_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
            "  PRIMARY KEY (fid, template_id));")
            .execute());
    }

    /** The faction's templates that still open (active), newest first. */
    public static List<Entry> of(int fid) {
        return jdbi().withHandle(h -> h.select(
                "SELECT ft.fid, ft.template_id, t.code, ft.added_by, COALESCE(u.username, '?'), ft.added_at" +
                " FROM faction_template ft JOIN public_templates t ON t.id = ft.template_id" +
                " LEFT JOIN users u ON u.id = ft.added_by" +
                " WHERE ft.fid = :fid AND t.status = 'active' ORDER BY ft.added_at DESC")
            .bind("fid", fid)
            .map((rs, ctx) -> new Entry(rs.getInt(1), rs.getInt(2), rs.getString(3).trim(), rs.getInt(4), rs.getString(5), rs.getTimestamp(6).getTime()))
            .list());
    }

    public static Optional<Entry> find(int fid, int templateId) {
        return of(fid).stream().filter(e -> e.templateId() == templateId).findFirst();
    }

    public static int count(int fid) {
        return of(fid).size();
    }

    public static void add(int fid, int templateId, int by) {
        jdbi().useHandle(h -> h.createUpdate("INSERT INTO faction_template (fid, template_id, added_by) VALUES (:fid, :tid, :by) ON CONFLICT DO NOTHING")
            .bind("fid", fid).bind("tid", templateId).bind("by", by).execute());
    }

    public static void remove(int fid, int templateId) {
        jdbi().useHandle(h -> h.createUpdate("DELETE FROM faction_template WHERE fid = :fid AND template_id = :tid")
            .bind("fid", fid).bind("tid", templateId).execute());
    }
}
