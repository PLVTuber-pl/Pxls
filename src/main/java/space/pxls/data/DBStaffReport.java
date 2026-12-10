package space.pxls.data;

import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PLVTuber: one row of the mod panel's report list. Canvas reports, chat reports and server
 * reports (IP matches, filed by Pxls itself with reporter 0) come from two tables and share
 * this shape; columns that do not apply to a kind are null.
 */
public class DBStaffReport {
    /** canvas, chat or system. */
    public final String kind;
    public final int id;
    public final Integer time;
    public final int reporterId;
    public final int reportedId;
    public final Integer x;
    public final Integer y;
    public final Integer pixelId;
    public final Integer pixelColor;
    public final Long pixelTime;
    public final Boolean pixelCurrent;
    public final String message;
    public final String chatMessage;
    public final Long chatMessageId;
    public final int claimedBy;
    public final boolean closed;
    public final Integer closedBy;
    public final Integer closedAt;
    public final String resolution;
    /** Automatic reports: the most days a listed pair of accounts has shared an IP. */
    public final Integer ipDays;
    /** What the reporter was told (see ReportsHandler.OUTCOMES), null if nothing. */
    public final String outcome;
    /** Note written for the reporter, null for the default text of the outcome. */
    public final String reply;

    public DBStaffReport(String kind, int id, Integer time, int reporterId, int reportedId, Integer x, Integer y,
                         Integer pixelId, Integer pixelColor, Long pixelTime, Boolean pixelCurrent, String message,
                         String chatMessage, Long chatMessageId, int claimedBy, boolean closed, Integer closedBy,
                         Integer closedAt, String resolution, Integer ipDays, String outcome, String reply) {
        this.kind = kind;
        this.id = id;
        this.time = time;
        this.reporterId = reporterId;
        this.reportedId = reportedId;
        this.x = x;
        this.y = y;
        this.pixelId = pixelId;
        this.pixelColor = pixelColor;
        this.pixelTime = pixelTime;
        this.pixelCurrent = pixelCurrent;
        this.message = message;
        this.chatMessage = chatMessage;
        this.chatMessageId = chatMessageId;
        this.claimedBy = claimedBy;
        this.closed = closed;
        this.closedBy = closedBy;
        this.closedAt = closedAt;
        this.resolution = resolution;
        this.ipDays = ipDays;
        this.outcome = outcome;
        this.reply = reply;
    }

    public static class Mapper implements RowMapper<DBStaffReport> {
        private static Integer intOrNull(ResultSet rs, String column) throws SQLException {
            int value = rs.getInt(column);
            return rs.wasNull() ? null : value;
        }

        private static Long longOrNull(ResultSet rs, String column) throws SQLException {
            long value = rs.getLong(column);
            return rs.wasNull() ? null : value;
        }

        private static Boolean boolOrNull(ResultSet rs, String column) throws SQLException {
            boolean value = rs.getBoolean(column);
            return rs.wasNull() ? null : value;
        }

        @Override
        public DBStaffReport map(ResultSet rs, StatementContext ctx) throws SQLException {
            return new DBStaffReport(
                rs.getString("kind"),
                rs.getInt("id"),
                intOrNull(rs, "time"),
                rs.getInt("reporter_id"),
                rs.getInt("reported_id"),
                intOrNull(rs, "x"),
                intOrNull(rs, "y"),
                intOrNull(rs, "pixel_id"),
                intOrNull(rs, "pixel_color"),
                longOrNull(rs, "pixel_time"),
                boolOrNull(rs, "pixel_current"),
                rs.getString("message"),
                rs.getString("chat_message"),
                longOrNull(rs, "chat_message_id"),
                rs.getInt("claimed_by"),
                rs.getBoolean("closed"),
                intOrNull(rs, "closed_by"),
                intOrNull(rs, "closed_at"),
                rs.getString("resolution"),
                intOrNull(rs, "ip_days"),
                rs.getString("outcome"),
                rs.getString("reply")
            );
        }
    }
}
