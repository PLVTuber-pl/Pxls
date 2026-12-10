package space.pxls.data;

import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PLVTuber: one row of a canvas area's history (staff "who drew here" view). Unlike the
 * single-pixel lookup this keeps every placement, including ones that were painted over,
 * undone or rolled back, so staff can see what used to be there.
 */
public class DBAreaPixel {
    public final long id;
    public final int x;
    public final int y;
    public final int color;
    public final long time;
    /** Author id; 0 when the row has no author (server or default canvas). */
    public final int who;
    public final String username;
    /** Still the pixel on the canvas. */
    public final boolean current;
    /** Placed by a staff tool (e.g. a mod's fill), not a normal placement. */
    public final boolean modAction;
    /** Written by a ban/region rollback. */
    public final boolean rollbackAction;
    /** Written by an undo. */
    public final boolean undoAction;
    /** This placement was later undone by its author. */
    public final boolean undone;

    public DBAreaPixel(long id, int x, int y, int color, long time, int who, String username,
                       boolean current, boolean modAction, boolean rollbackAction, boolean undoAction, boolean undone) {
        this.id = id;
        this.x = x;
        this.y = y;
        this.color = color;
        this.time = time;
        this.who = who;
        this.username = username;
        this.current = current;
        this.modAction = modAction;
        this.rollbackAction = rollbackAction;
        this.undoAction = undoAction;
        this.undone = undone;
    }

    public static class Mapper implements RowMapper<DBAreaPixel> {
        @Override
        public DBAreaPixel map(ResultSet r, StatementContext ctx) throws SQLException {
            return new DBAreaPixel(
                r.getLong("id"),
                r.getInt("x"),
                r.getInt("y"),
                r.getInt("color"),
                r.getTimestamp("time").getTime(),
                r.getInt("who"),
                r.getString("username"),
                r.getBoolean("most_recent"),
                r.getBoolean("mod_action"),
                r.getBoolean("rollback_action"),
                r.getBoolean("undo_action"),
                r.getBoolean("undone")
            );
        }
    }
}
