package space.pxls.data;

import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PLVTuber: the answer to a player's report, as the reporter sees it. Carries only what the
 * reporter already knew (where or what they reported, their own message) plus the outcome
 * and the reply staff wrote for them; never the staff note, who handled it or what happened
 * to the reported account.
 */
public class DBReportFeedback {
    /** canvas or chat. */
    public final String kind;
    public final int id;
    public final Integer time;
    public final Integer x;
    public final Integer y;
    public final Long chatMessageId;
    public final String chatMessage;
    /** The reporter's own reason. */
    public final String message;
    public final String outcome;
    public final String reply;
    public final Integer closedAt;
    public final boolean seen;

    public DBReportFeedback(String kind, int id, Integer time, Integer x, Integer y, Long chatMessageId, String chatMessage,
                            String message, String outcome, String reply, Integer closedAt, boolean seen) {
        this.kind = kind;
        this.id = id;
        this.time = time;
        this.x = x;
        this.y = y;
        this.chatMessageId = chatMessageId;
        this.chatMessage = chatMessage;
        this.message = message;
        this.outcome = outcome;
        this.reply = reply;
        this.closedAt = closedAt;
        this.seen = seen;
    }

    public static class Mapper implements RowMapper<DBReportFeedback> {
        @Override
        public DBReportFeedback map(ResultSet rs, StatementContext ctx) throws SQLException {
            int time = rs.getInt("time");
            Integer t = rs.wasNull() ? null : time;
            int x = rs.getInt("x");
            Integer px = rs.wasNull() ? null : x;
            int y = rs.getInt("y");
            Integer py = rs.wasNull() ? null : y;
            long cm = rs.getLong("chat_message_id");
            Long cmid = rs.wasNull() ? null : cm;
            int closed = rs.getInt("closed_at");
            Integer closedAt = rs.wasNull() ? null : closed;
            return new DBReportFeedback(rs.getString("kind"), rs.getInt("id"), t, px, py, cmid,
                rs.getString("chat_message"), rs.getString("message"), rs.getString("outcome"),
                rs.getString("reply"), closedAt, rs.getBoolean("reply_seen"));
        }
    }
}
