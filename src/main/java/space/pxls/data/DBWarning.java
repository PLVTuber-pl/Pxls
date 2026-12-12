package space.pxls.data;

import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;

import java.sql.ResultSet;
import java.sql.SQLException;

/** PLVTuber: one warning staff gave a player, as staff see it (see WarningsHandler). */
public class DBWarning {
    public final int id;
    public final int uid;
    public final String username;
    /** Rule id from BanRules, and its label when the warning was given. */
    public final String rule;
    public final String ruleLabel;
    public final String message;
    public final String issuedBy;
    public final long issuedAt;
    /** When the player confirmed they read it; 0 = not yet. */
    public final long seenAt;
    /** When staff took it back; 0 = it stands. */
    public final long withdrawnAt;
    public final String withdrawnBy;

    public DBWarning(int id, int uid, String username, String rule, String ruleLabel, String message, String issuedBy,
                     long issuedAt, long seenAt, long withdrawnAt, String withdrawnBy) {
        this.id = id;
        this.uid = uid;
        this.username = username;
        this.rule = rule;
        this.ruleLabel = ruleLabel;
        this.message = message;
        this.issuedBy = issuedBy;
        this.issuedAt = issuedAt;
        this.seenAt = seenAt;
        this.withdrawnAt = withdrawnAt;
        this.withdrawnBy = withdrawnBy;
    }

    /** What the player may see: never who gave the warning. */
    public PlayerView toPlayerView() {
        return new PlayerView(id, ruleLabel, message, issuedAt, seenAt);
    }

    public record PlayerView(int id, String ruleLabel, String message, long issuedAt, long seenAt) {}

    public static class Mapper implements RowMapper<DBWarning> {
        @Override
        public DBWarning map(ResultSet rs, StatementContext ctx) throws SQLException {
            // getLong gives 0 for NULL, which is what seenAt and withdrawnAt mean by 0
            return new DBWarning(rs.getInt("id"), rs.getInt("uid"), rs.getString("username"), rs.getString("rule"),
                rs.getString("rule_label"), rs.getString("message"), rs.getString("issued_by_name"),
                rs.getLong("issued_at"), rs.getLong("seen_at"), rs.getLong("withdrawn_at"), rs.getString("withdrawn_by_name"));
        }
    }
}
