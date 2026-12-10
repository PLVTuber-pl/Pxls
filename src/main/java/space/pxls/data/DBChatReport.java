package space.pxls.data;

import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;
import space.pxls.App;
import space.pxls.server.packets.http.ProfileReport;
import space.pxls.user.User;

import java.sql.ResultSet;
import java.sql.SQLException;

public class DBChatReport {
    public final Integer id;
    public final Integer time;
    public final Integer cmid;
    public final String report_message;
    public final Integer target;
    public final Integer initiator;
    public final Integer claimed_by;
    public final Boolean closed;

    public DBChatReport(Integer id, Integer time, Integer cmid, String report_message, Integer target, Integer initiator, Integer claimed_by, Boolean closed) {
        this.id = id;
        this.time = time;
        this.cmid = cmid;
        this.report_message = report_message;
        this.target = target;
        this.initiator = initiator;
        this.claimed_by = claimed_by;
        this.closed = closed;
    }

    /** PLVTuber: the answer to the reporter (see ReportsHandler.OUTCOMES). */
    public String outcome;
    public String reply;
    public Integer closedAt;

    public String getReportedName() {
        if (App.getSnipMode()) return "-snip-";
        User u = App.getUserManager().getByID(target);
        return u == null ? "" : u.getName();
    }

    public String getClaimedByName() {
        if (claimed_by == null) return "";

        User u = App.getUserManager().getByID(claimed_by);
        return u == null ? "" : u.getName();
    }

    public static class Mapper implements RowMapper<DBChatReport> {
        @Override
        public DBChatReport map(ResultSet rs, StatementContext ctx) throws SQLException {
            var report = new DBChatReport(
                rs.getInt("id"),
                rs.getInt("time"),
                rs.getInt("cmid"),
                rs.getString("report_message"),
                rs.getInt("target"),
                rs.getInt("initiator"),
                rs.getInt("claimed_by"),
                rs.getBoolean("closed")
            );
            report.outcome = rs.getString("outcome");
            report.reply = rs.getString("reply");
            int closedAt = rs.getInt("closed_at");
            report.closedAt = rs.wasNull() ? null : closedAt;
            return report;
        }
    }

    public ProfileReport toProfileReport() {
        return new ProfileReport(
            id,
            null,
            null,
            cmid,
            getReportedName(),
            time,
            report_message,
            closed,
            outcome,
            reply,
            closedAt
        );
    }
}
