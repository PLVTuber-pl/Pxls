package space.pxls.data;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.StatementContext;

import space.pxls.App;
import space.pxls.auth.Provider;
import space.pxls.auth.SessionData;
import space.pxls.server.packets.chat.ChatMessage;
import space.pxls.server.packets.chat.ServerChatLookup;
import space.pxls.user.Chatban;
import space.pxls.user.Faction;
import space.pxls.user.Role;
import space.pxls.user.User;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import java.util.AbstractMap.SimpleEntry;

import static java.lang.Math.toIntExact;

import java.lang.reflect.Type;

public class Database {
    private final Jdbi jdbi;
    private static final String SQL_USER_BY_NAME = "SELECT id, stacked, username, sub, signup_time, cooldown_expiry, ban_expiry, is_shadow_banned, login_with_ip, signup_ip, last_ip, last_ip_alert, perma_chat_banned, chat_ban_expiry, chat_ban_reason, ban_reason, user_agent, pixel_count, pixel_count_alltime, is_rename_requested, chat_name_color, displayed_faction, faction_restricted FROM users WHERE username = :username";

    public Database() {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            e.printStackTrace();
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(App.getConfig().getString("database.url"));
        config.setUsername(App.getConfig().getString("database.user"));
        config.setPassword(App.getConfig().getString("database.pass"));
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        config.addDataSourceProperty("allowMultiQueries", "true");
        //config.setConnectionInitSql("SET NAMES UTF-8"); //needed for emoji's in chat

        jdbi = Jdbi.create(new HikariDataSource(config));

        jdbi.useHandle(handle -> {
            // pixels
            handle.createUpdate("CREATE TABLE IF NOT EXISTS pixels (" +
                    "id BIGSERIAL NOT NULL PRIMARY KEY," +
                    "x INT NOT NULL," +
                    "y INT NOT NULL," +
                    "color SMALLINT NOT NULL," +
                    "who INT," +
                    "secondary_id BIGINT," + //is previous pixel's id normally, is the id that was changed from for rollback action, is NULL if there's no previous or it was undo of rollback
                    "time TIMESTAMP NOT NULL DEFAULT NOW()," +
                    "mod_action BOOL NOT NULL DEFAULT false," +
                    "rollback_action BOOL NOT NULL DEFAULT false," +
                    "undone BOOL NOT NULL DEFAULT false," +
                    "undo_action BOOL NOT NULL DEFAULT false," +
                    "most_recent BOOL NOT NULL DEFAULT true);" +
                    "CREATE INDEX IF NOT EXISTS pos ON pixels (x,y);" +
                    "CREATE INDEX IF NOT EXISTS most_recent ON pixels (most_recent)")
                .execute();
            // users
            handle.createUpdate("CREATE TABLE IF NOT EXISTS users (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "sub VARCHAR(255) UNIQUE NOT NULL," +
                    "username VARCHAR(32) UNIQUE NOT NULL," +
                    "signup_time TIMESTAMP NOT NULL DEFAULT NOW()," +
                    "cooldown_expiry TIMESTAMP," +
                    "ban_expiry TIMESTAMP," +
                    "is_shadow_banned BOOL NOT NULL DEFAULT false," +
                    "signup_ip INET," +
                    "last_ip INET," +
                    "last_ip_alert BOOL NOT NULL DEFAULT false," +
                    "login_with_ip BOOL NOT NULL DEFAULT false," +
                    "perma_chat_banned BOOL DEFAULT false," +
                    "chat_ban_expiry TIMESTAMP DEFAULT NOW()," +
                    "chat_ban_reason TEXT," +
                    "ban_reason VARCHAR(512) NOT NULL DEFAULT ''," +
                    "pixel_count INT NOT NULL DEFAULT 0," +
                    "pixel_count_alltime INT NOT NULL DEFAULT 0," +
                    "user_agent VARCHAR(512) NOT NULL DEFAULT ''," +
                    "stacked INT DEFAULT 0," +
                    "is_rename_requested BOOL NOT NULL DEFAULT false," +
                    "chat_name_color INT NOT NULL," +
                    "displayed_faction INT," +
                    "faction_restricted BOOLEAN NOT NULL DEFAULT false)")
                    .execute();
            // connected user accounts
            handle.createUpdate("CREATE TABLE IF NOT EXISTS user_links (" +
                    "uid INT NOT NULL REFERENCES users(id)," +
                    "user_name VARCHAR(64)," +
                    "user_id VARCHAR(64)," +
                    "identity_provider VARCHAR(64) NOT NULL," + 
                    "visible BOOLEAN NOT NULL DEFAULT FALSE);" + 
                    "CREATE UNIQUE INDEX IF NOT EXISTS _user_links_user_uid_service_triplet ON user_links (uid, user_id, identity_provider)")
                    .execute();
            // roles
            handle.createUpdate("CREATE TABLE IF NOT EXISTS roles (" +
                    "id INTEGER REFERENCES users," +
                    "role VARCHAR(512)," +
                    "PRIMARY KEY (id, role))")
                    .execute();
            // user keys
            handle.createUpdate("CREATE TABLE IF NOT EXISTS user_keys (" +
                    "uid INT NOT NULL REFERENCES users(id)," +
                    "key CHAR(512) NOT NULL," +
                    "canvas_code VARCHAR(64) NOT NULL);" +
                    "CREATE UNIQUE INDEX IF NOT EXISTS _user_keys_uid_canvas_code_pair ON user_keys(uid, canvas_code);")
                    .execute();
            // sessions
            handle.createUpdate("CREATE TABLE IF NOT EXISTS sessions (" +
                    "token CHAR(32) NOT NULL PRIMARY KEY," +
                    "uid INT NOT NULL REFERENCES users(id)," +
                    "refresh VARCHAR(64)," +
                    "expiry TIMESTAMP NOT NULL);")
                    .execute();
            // lookups
            handle.createUpdate("CREATE TABLE IF NOT EXISTS lookups (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "who INT," +
                    "time TIMESTAMP DEFAULT CURRENT_TIMESTAMP," +
                    "ip INET," +
                    "pixel INT REFERENCES pixels(id))")
                    .execute();
            // admin_log
            handle.createUpdate("CREATE TABLE IF NOT EXISTS admin_log (" +
                    "id BIGSERIAL PRIMARY KEY," +
                    "channel VARCHAR(255)," +
                    "level INT," +
                    "message TEXT," +
                    "time INT," +
                    "userid INT)")
                    .execute();
            // reports
            handle.createUpdate("CREATE TABLE IF NOT EXISTS reports (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "who INT," +
                    "x INT," +
                    "y INT," +
                    "message TEXT," +
                    "pixel_id INT," +
                    "reported INT," +
                    "claimed_by INT NOT NULL DEFAULT 0," +
                    "closed BOOL NOT NULL DEFAULT false," +
                    "time INT DEFAULT NULL)")
                    .execute();
            // stats
            handle.createUpdate("CREATE TABLE IF NOT EXISTS stats (" +
                    "id SERIAL NOT NULL PRIMARY KEY, " +
                    "channel VARCHAR(20) NOT NULL DEFAULT '0', " +
                    "value INT NOT NULL, " +
                    "timestamp INT NOT NULL)")
                    .execute();
            // admin_notes
            handle.createUpdate("CREATE TABLE IF NOT EXISTS admin_notes (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "user_id INT NOT NULL," +
                    "target_id INT NOT NULL," +
                    "reply_to INT DEFAULT NULL," +
                    "message TEXT NOT NULL," +
                    "timestamp INT NOT NULL)")
                    .execute();
            // banlogs
            handle.createUpdate("CREATE TABLE IF NOT EXISTS banlogs (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "\"when\" INT NOT NULL," +
                    "banner INT NOT NULL," +
                    "banned INT NOT NULL," +
                    "ban_expiry INT DEFAULT 0," +
                    "action VARCHAR(256) NOT NULL," +
                    "ban_reason VARCHAR(512) NOT NULL)")
                    .execute();
            // chat_messages
            handle.createUpdate("CREATE TABLE IF NOT EXISTS chat_messages (" +
                    "id BIGSERIAL PRIMARY KEY," +
                    "author INT," +
                    "sent BIGINT NOT NULL," +
                    "content VARCHAR(2048) NOT NULL," +
                    "filtered VARCHAR(2048) NOT NULL DEFAULT ''," +
                    "replying_to_id BIGINT NOT NULL DEFAULT 0," +
                    "reply_should_mention BOOL NOT NULL DEFAULT true," +
                    "purged BOOL NOT NULL DEFAULT false," +
                    "purged_by INT," +
                    "purge_reason TEXT," +
                    "shadow_banned BOOL NOT NULL DEFAULT false)")
                    .execute();
            // chat_reports
            handle.createUpdate("CREATE TABLE IF NOT EXISTS chat_reports (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "time INT DEFAULT NULL," +
                    "cmid BIGINT NOT NULL," +
                    "report_message TEXT NOT NULL," +
                    "target INT NOT NULL," +
                    "initiator INT NOT NULL," +
                    "claimed_by INT NOT NULL default 0," +
                    "closed BOOL NOT NULL default false)")
                    .execute();
            // ip_log
            handle.createUpdate("CREATE TABLE IF NOT EXISTS ip_log (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "\"user\" INT NOT NULL," +
                    "ip INET NOT NULL," +
                    "last_used TIMESTAMP NOT NULL DEFAULT NOW());" +
                    "CREATE UNIQUE INDEX IF NOT EXISTS \"ip_log_user_ip_pair\" ON \"ip_log\" (\"user\", \"ip\")")
                    .execute();
            // notifications
            handle.createUpdate("CREATE TABLE IF NOT EXISTS notifications (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "time INT NOT NULL," +
                    "expiry INT DEFAULT NULL," +
                    "title TEXT NOT NULL," +
                    "content TEXT NOT NULL," +
                    "who INT NOT NULL)")
                    .execute();
            // chatbans
            handle.createUpdate("CREATE TABLE IF NOT EXISTS chatbans (" +
                    "id SERIAL NOT NULL PRIMARY KEY," +
                    "target INT NOT NULL," +
                    "initiator INT NOT NULL," +
                    "\"when\" INT NOT NULL," +
                    "type VARCHAR(256) NOT NULL," +
                    "expiry INT," +
                    "reason TEXT NOT NULL," +
                    "purged BOOL NOT NULL);")
                    .execute();
            // factions
            handle.createUpdate("CREATE TABLE IF NOT EXISTS faction (" +
                "  id SERIAL NOT NULL PRIMARY KEY," +
                "  name TEXT NOT NULL," +
                "  tag TEXT NOT NULL," +
                "  color INT NOT NULL DEFAULT 0," +
                "  owner INT NOT NULL REFERENCES users(id)," +
                "  created TIMESTAMP NOT NULL DEFAULT NOW()," +
                "  \"canvasCode\" VARCHAR(256) NOT NULL DEFAULT 0" +
                ");" +
                "CREATE INDEX IF NOT EXISTS _faction_name ON faction (\"name\");" +
                "CREATE INDEX IF NOT EXISTS _faction_tag ON faction (tag);" +
                "CREATE INDEX IF NOT EXISTS _owner ON faction (owner);")
                .execute();
            handle.createUpdate("CREATE TABLE IF NOT EXISTS faction_membership (" +
                "  fid INT NOT NULL REFERENCES faction(id)," +
                "  uid INT NOT NULL REFERENCES users(id)" +
                ");" +
                "CREATE INDEX IF NOT EXISTS _faction_membership_fid ON faction_membership(fid);" +
                "CREATE INDEX IF NOT EXISTS _faction_membership_uuid ON faction_membership(uid);" +
                "CREATE UNIQUE INDEX IF NOT EXISTS _faction_membership_uid_fid_pair ON faction_membership(uid, fid);")
                .execute();
            handle.createUpdate("CREATE TABLE IF NOT EXISTS faction_ban (" +
                "  fid INT NOT NULL REFERENCES faction(id)," +
                "  uid INT NOT NULL REFERENCES users(id)" +
                ");" +
                "CREATE INDEX IF NOT EXISTS _faction_ban_fid ON faction_ban(fid);" +
                "CREATE INDEX IF NOT EXISTS _faction_ban_uuid ON faction_ban(uid);" +
                "CREATE UNIQUE INDEX IF NOT EXISTS _faction_ban_uid_fid_pair ON faction_ban(uid, fid);")
                .execute();
            // PLVTuber: report handling in the mod panel records who closed a report, when,
            // and a short note on what was done.
            handle.createUpdate(
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS closed_by INT;" +
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS closed_at INT;" +
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS resolution TEXT;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS closed_by INT;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS closed_at INT;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS resolution TEXT;" +
                "CREATE INDEX IF NOT EXISTS _reports_closed ON reports (closed, time);" +
                "CREATE INDEX IF NOT EXISTS _chat_reports_closed ON chat_reports (closed, time);" +
                "CREATE INDEX IF NOT EXISTS _ip_log_ip ON ip_log (ip);" +
                // days on which two player accounts used the same IP (a < b), so a repeated
                // match can be told apart from a one-off
                "CREATE TABLE IF NOT EXISTS ip_pair_days (a INT NOT NULL, b INT NOT NULL, day DATE NOT NULL, PRIMARY KEY (a, b, day));" +
                "CREATE INDEX IF NOT EXISTS _ip_pair_days_b ON ip_pair_days (b);" +
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS ip_days INT;" +
                // timing verdicts added to same-IP reports (space.pxls.user.LockstepDetector),
                // so each verdict is added once per pair per day
                "CREATE TABLE IF NOT EXISTS lockstep_pair_days (a INT NOT NULL, b INT NOT NULL, day DATE NOT NULL, verdict TEXT NOT NULL, PRIMARY KEY (a, b, day, verdict));")
                .execute();
            // PLVTuber: what the reporter is told when staff close a report. outcome is one of
            // ReportsHandler.OUTCOMES (null for server reports and reports closed before this
            // existed), reply an optional note written for the reporter, and reply_seen whether
            // the reporter has dismissed the notice (true by default, so old reports stay quiet).
            handle.createUpdate(
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS outcome TEXT;" +
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS reply TEXT;" +
                "ALTER TABLE reports ADD COLUMN IF NOT EXISTS reply_seen BOOL NOT NULL DEFAULT true;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS outcome TEXT;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS reply TEXT;" +
                "ALTER TABLE chat_reports ADD COLUMN IF NOT EXISTS reply_seen BOOL NOT NULL DEFAULT true;" +
                "CREATE INDEX IF NOT EXISTS _reports_reply_unseen ON reports (who) WHERE NOT reply_seen;" +
                "CREATE INDEX IF NOT EXISTS _chat_reports_reply_unseen ON chat_reports (initiator) WHERE NOT reply_seen;")
                .execute();
            // PLVTuber: warnings staff gave players (WarningsHandler). seen_at = the player
            // confirmed it; withdrawn_at = staff took it back, so it no longer counts.
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS warnings (" +
                " id SERIAL PRIMARY KEY, uid INT NOT NULL, rule TEXT NOT NULL, rule_label TEXT NOT NULL," +
                " message TEXT NOT NULL, issued_by INT NOT NULL, issued_at BIGINT NOT NULL," +
                " seen_at BIGINT, withdrawn_at BIGINT, withdrawn_by INT);" +
                "CREATE INDEX IF NOT EXISTS _warnings_uid ON warnings (uid, id);")
                .execute();
            // PLVTuber: every chat message the word filter stopped (space.pxls.filter). Slur hits
            // within the strike window decide how long the automatic chat ban is.
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS chat_filter_hits (" +
                " id SERIAL PRIMARY KEY, uid INT NOT NULL, cmid INT, time INT NOT NULL," +
                " term TEXT NOT NULL, category TEXT NOT NULL, action TEXT NOT NULL);" +
                "CREATE INDEX IF NOT EXISTS _chat_filter_hits_uid ON chat_filter_hits (uid, time);")
                .execute();
            // PLVTuber: staff see IPs only as short codes. The code mixes in a random secret kept
            // here, made once on first start, so it cannot be turned back into an IP by hashing
            // every address.
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS plvtuber_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);" +
                "INSERT INTO plvtuber_settings (key, value) VALUES ('ip_hash_secret'," +
                " REPLACE(gen_random_uuid()::TEXT, '-', '') || REPLACE(gen_random_uuid()::TEXT, '-', ''))" +
                " ON CONFLICT (key) DO NOTHING;")
                .execute();
            // PLVTuber: what counts as "one IP" for codes, same-IP links and IP bans. IPv4: the
            // address. IPv6: its /64 block, which belongs to one connection (a home line or one
            // phone) while the address inside it changes every day or so (privacy addresses).
            // IPv4-mapped IPv6 addresses stay single addresses. The code hashes this group, so
            // IPv4 codes are unchanged and every address of one IPv6 block shares one code.
            // Plain JDBC: jdbi would read the colons in the IPv6 literal as named parameters.
            try (java.sql.Statement st = handle.getConnection().createStatement()) {
                st.execute(
                    "CREATE OR REPLACE FUNCTION plvtuber_ip_group(ip INET) RETURNS TEXT LANGUAGE SQL IMMUTABLE AS $f$" +
                    " SELECT CASE WHEN family(ip) = 6 AND NOT (ip << '::ffff:0:0/96'::INET)" +
                    " THEN HOST(NETWORK(SET_MASKLEN(ip, 64))) || '/64' ELSE HOST(ip) END $f$;" +
                    "CREATE OR REPLACE FUNCTION plvtuber_ip_code(ip INET) RETURNS TEXT LANGUAGE SQL STABLE AS $f$" +
                    " SELECT LEFT(MD5((SELECT value FROM plvtuber_settings WHERE key = 'ip_hash_secret') || plvtuber_ip_group(ip)), 8) $f$;");
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("Could not create the IP group functions", e);
            }
            // Automatic IP-match reports used to store the raw IP ("AuthIP: 1.2.3.4"). Rewrite any
            // left to the same short code staff see; new reports are written that way already.
            handle.createUpdate(
                "UPDATE reports r SET message = REPLACE(r.message, 'AuthIP: ' || m.ip, 'IP: ' || LEFT(MD5(s.value || m.ip), 8))" +
                " FROM (SELECT id, SUBSTRING(message FROM 'AuthIP: ([0-9A-Fa-f:.]+)') AS ip FROM reports" +
                "       WHERE who = 0 AND message LIKE '%AuthIP: %') m, plvtuber_settings s" +
                " WHERE r.id = m.id AND m.ip IS NOT NULL AND s.key = 'ip_hash_secret'")
                .execute();
            // Days already reported by the old one-off check count as days together, so those
            // pairs are not reported as new and their next shared day counts as a repeat.
            handle.createUpdate(
                "INSERT INTO ip_pair_days (a, b, day)" +
                " SELECT LEAST(r.reported, CAST(m[1] AS INT)), GREATEST(r.reported, CAST(m[1] AS INT))," +
                "        CAST((TO_TIMESTAMP(r.time) AT TIME ZONE 'Europe/Warsaw') AS DATE)" +
                " FROM reports r, REGEXP_MATCHES(r.message, '\\(ID: (\\d+)\\)', 'g') AS m" +
                " WHERE r.who = 0 AND r.reported IS NOT NULL AND r.time IS NOT NULL AND r.reported <> CAST(m[1] AS INT)" +
                " ON CONFLICT DO NOTHING")
                .execute();
            // PLVTuber: which pairs of accounts each same-IP report is about (a < b, the
            // reported account and each account it lists). A pair that already has an open
            // report gets a note there instead of a new report, and a pair whose report was
            // closed stays quiet (see UserAuthedTask). Reports from before this table are filled
            // in from their message, which names every other account as "(ID n," or "(ID: n)".
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS ip_report_pairs (report INT NOT NULL, a INT NOT NULL, b INT NOT NULL, PRIMARY KEY (report, a, b));" +
                "CREATE INDEX IF NOT EXISTS _ip_report_pairs_ab ON ip_report_pairs (a, b);" +
                "INSERT INTO ip_report_pairs (report, a, b)" +
                " SELECT r.id, LEAST(r.reported, CAST(m[1] AS INT)), GREATEST(r.reported, CAST(m[1] AS INT))" +
                " FROM reports r, REGEXP_MATCHES(r.message, '[(]ID:{0,1} ([0-9]+)[,)]', 'g') AS m" +
                " WHERE r.who = 0 AND r.reported IS NOT NULL AND r.reported <> CAST(m[1] AS INT)" +
                " ON CONFLICT DO NOTHING")
                .execute();
            // PLVTuber: personal API tokens for staff (mod actions from a terminal). Only a
            // SHA-256 of the token is kept; the token itself is shown once when it is made.
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS api_tokens (" +
                "id SERIAL PRIMARY KEY," +
                "uid INT NOT NULL REFERENCES users(id) ON DELETE CASCADE," +
                "name TEXT NOT NULL," +
                "token_hash CHAR(64) NOT NULL UNIQUE," +
                "created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
                "expires_at TIMESTAMPTZ," +
                "last_used_at TIMESTAMPTZ," +
                "last_used_ip TEXT," +
                "revoked_at TIMESTAMPTZ);" +
                "CREATE INDEX IF NOT EXISTS _api_tokens_uid ON api_tokens (uid);")
                .execute();
            // PLVTuber: how far back the current ban undid the player's pixels (seconds, 0 = not),
            // so the ban notice can say so.
            handle.createUpdate("ALTER TABLE users ADD COLUMN IF NOT EXISTS ban_rollback INT NOT NULL DEFAULT 0;")
                .execute();
            // PLVTuber: IP bans. Staff ban an IP by the same short code they see in the panel, so
            // no real IP is ever typed or stored; a connection matches when its IP hashes to the
            // code. ip_ban_hits lists the accounts each ban caught (one report per account).
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS ip_bans (" +
                "id SERIAL PRIMARY KEY," +
                "code CHAR(8) NOT NULL," +
                "reason TEXT NOT NULL," +
                "created_by INT NOT NULL," +
                "created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
                "expires_at TIMESTAMPTZ," +
                "lifted_by INT," +
                "lifted_at TIMESTAMPTZ);" +
                "CREATE INDEX IF NOT EXISTS _ip_bans_code ON ip_bans (code);" +
                "CREATE TABLE IF NOT EXISTS ip_ban_hits (" +
                "ban_id INT NOT NULL REFERENCES ip_bans(id) ON DELETE CASCADE," +
                "uid INT NOT NULL," +
                "at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
                "PRIMARY KEY (ban_id, uid));")
                .execute();
            // PLVTuber: shared templates. A player shares the template on their canvas as a short
            // link (#tpl=ID); the image is kept here, so a file from their computer can be shared
            // too. There is no public list and no review: staff take a link down (hidden) when
            // they see it abused. Links carry the random code, never the id, so they cannot be
            // found by counting.
            handle.createUpdate(
                "CREATE TABLE IF NOT EXISTS public_templates (" +
                "id SERIAL PRIMARY KEY," +
                "code CHAR(10) NOT NULL UNIQUE," +
                "uid INT NOT NULL REFERENCES users(id) ON DELETE CASCADE," +
                "title TEXT NOT NULL," +
                "image BYTEA NOT NULL," +
                "image_w INT NOT NULL," +
                "image_h INT NOT NULL," +
                "x INT NOT NULL," +
                "y INT NOT NULL," +
                "width INT NOT NULL DEFAULT -1," +
                "convert_mode TEXT NOT NULL DEFAULT 'unconverted'," +
                "status TEXT NOT NULL DEFAULT 'active'," +
                "reason TEXT," +
                "reviewed_by INT," +
                "reviewed_at TIMESTAMPTZ," +
                "created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
                "updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()," +
                "CONSTRAINT public_templates_status CHECK (status IN ('active', 'hidden')));" +
                "CREATE INDEX IF NOT EXISTS _public_templates_status ON public_templates (status);" +
                "CREATE INDEX IF NOT EXISTS _public_templates_uid ON public_templates (uid);")
                .execute();
            // PLVTuber: the sharer's template style (built-in style name or a custom style's
            // address), so a link shows the template the way they see it.
            handle.createUpdate("ALTER TABLE public_templates ADD COLUMN IF NOT EXISTS style TEXT;")
                .execute();
            // PLVTuber: made by the server from the canvas ("Utwórz szablon z zaznaczenia"), not
            // uploaded. Such a template proves nothing about who designed the art, so protecting
            // it needs the faction's members to have painted most of it (ProtectionManager).
            handle.createUpdate("ALTER TABLE public_templates ADD COLUMN IF NOT EXISTS from_canvas BOOLEAN NOT NULL DEFAULT FALSE;")
                .execute();
        });
    }

    /**
     * Places a pixel.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @param color The pixel's color.
     * @param who Who placed the pixel.
     * @param mod_action Whether or not the pixel is a mod action.
     */
    public Integer placePixel(int x, int y, int color, User who, boolean mod_action) {
        return jdbi.withHandle(handle -> {
            Optional<Integer> second_id = handle.select("SELECT id FROM pixels AS pp WHERE pp.x = :x AND pp.y = :y AND pp.most_recent ORDER BY id DESC LIMIT 1")
                    .bind("x", x)
                    .bind("y", y)
                    .mapTo(Integer.class)
                    .findFirst();
            int whoID = who != null ? who.getId() : 0;
            handle.createUpdate("UPDATE pixels SET most_recent = false WHERE x = :x AND y = :y")
                    .bind("x", x)
                    .bind("y", y)
                    .execute();
            int rowID = handle.createUpdate("INSERT INTO pixels (x, y, color, who, secondary_id, mod_action) VALUES (:x, :y, :color, :who, :second_id, :mod)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("color", color)
                    .bind("who", whoID)
                    .bind("second_id", second_id)
                    .bind("mod", mod_action)
                    .execute();
            return rowID;
        });
    }

    /**
     * Updates the user cooldown expiry.
     * @param id The user's ID.
     * @param seconds The amount of seconds until the cooldown expires.
     */
    public void updateUserTime(int id, long seconds) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET cooldown_expiry = NOW() + :seconds * '1 SECOND'::INTERVAL WHERE id = :id")
                .bind("seconds", seconds)
                .bind("id", id)
                .execute());
    }

    /**
     * Gets all pixel and user information at the coordinates.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @return The pixel and user information.
     */
    public Optional<DBPixelPlacementFull> getFullPixelAt(int x, int y) {
        Optional<DBPixelPlacementFull> pp;
        try {
            pp = jdbi.withHandle(handle -> handle.select("SELECT " +
                    "id, " +
                    "x, " +
                    "y, " +
                    "color, " +
                    "time, " +
                    "mod_action, " +
                    "who, " + 
                    "secondary_id, " +
                    "undo_action " +
                    "FROM pixels " +
                    "WHERE x = :x AND y = :y AND most_recent " +
                    "ORDER BY time DESC LIMIT 1")
                .bind("x", x)
                .bind("y", y)
                .map(new DBPixelPlacementFull.Mapper())
                .findFirst());
        } catch (NullPointerException e) {
            return Optional.empty();
        }
        return pp;
    }

    /**
     * Gets basic pixel and user information from the coordinates.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @return The pixel and user information.
     */
    public Optional<DBPixelPlacement> getPixelAt(int x, int y) {
        Optional<DBPixelPlacement> pp;
        try {
            pp = jdbi.withHandle(handle -> handle.select("SELECT " +
                    "id, " +
                    "x, " +
                    "y, " +
                    "color, " +
                    "time, " +
                    "mod_action, " +
                    "who " + 
                    "FROM pixels " +
                    "WHERE x = :x AND y = :y AND most_recent " +
                    "ORDER BY time DESC LIMIT 1")
                .bind("x", x)
                .bind("y", y)
                .map(new DBPixelPlacement.Mapper())
                .findFirst());
        } catch (NullPointerException e) {
            return Optional.empty();
        }
        return pp;
    }

    /**
     * Gets a pixel by its ID
     * @param id The ID.
     * @return The pixel.
     */
    public DBPixelPlacementFull getPixelByID(int id) { 
        return jdbi.withHandle(handle -> getPixelByID(handle, id));
    }

    /**
     * Gets a pixel by its ID, using the specified handle
     * @param handle The handle.
     * @param id The ID.
     * @return The pixel.
     */
    private DBPixelPlacementFull getPixelByID(Handle handle, int id) {
        return handle.select("SELECT " +
                "id, " +
                "x, " +
                "y, " +
                "color, " +
                "time, " +
                "mod_action, " +
                "who, " + 
                "secondary_id, " +
                "undo_action " +
                "FROM pixels " +
                "WHERE id = :id")
            .bind("id", id)
            .map(new DBPixelPlacementFull.Mapper())
            .findFirst()
            .orElse(null);
    }

    // returns ids of all pixels that should be rolled back and the DBPixelPlacement for all pixels to rollback to
    // DBRollbackPixel is (DBPixelPlacement and fromID) so it has all the info needed to rollback

    /**
     * Gets pixels to be rolled back to.
     * @param who The user.
     * @param fromSeconds Seconds past now.
     * @return A list of rollback pixels.
     */
    public List<DBRollbackPixel> getRollbackPixels(User who, int fromSeconds) {
        return jdbi.withHandle(handle -> handle.select("SELECT id, secondary_id FROM pixels WHERE most_recent AND who = :who AND (time + :seconds * '1 SECOND'::INTERVAL > NOW())")
                .bind("who", who.getId())
                .bind("seconds", fromSeconds)
                .mapToMap()
                .map(entry -> {
                    DBPixelPlacementFull toPixel;
                    try {
                        int prevId = toIntExact((long) entry.get("secondary_id"));
                        toPixel = getPixelByID(handle, prevId);
                        User user = toPixel.getUser();
                        while (user.isBanned() || user.getId() == who.getId() || toPixel.undoAction) {
                            if (toPixel.secondaryId != 0) {
                                toPixel = getPixelByID(handle, toPixel.secondaryId);
                            } else {
                                toPixel = null;
                                break;
                            }
                        }
                    } catch (NullPointerException e) {
                        toPixel = null;
                    }
                    return new DBRollbackPixel(toPixel, toIntExact((long) entry.get("id")));
                })
                .list());
    }

    /**
     * PLVTuber: every placement inside a rectangle, newest first (staff area history), including
     * pixels that were painted over, undone or rolled back. {@code fromSeconds} of 0 means the
     * whole history. Returns at most {@code limit + 1} rows so the caller can tell the list was cut.
     * Uses the (x, y) index, so a small box stays cheap however long the canvas has run.
     */
    /** PLVTuber: the shared connection pool, for stores that keep their own tables (protection, faction requests). */
    public Jdbi jdbi() {
        return jdbi;
    }

    /** PLVTuber: a value from plvtuber_settings, or null. */
    public String getSetting(String key) {
        return jdbi.withHandle(handle -> handle.select("SELECT value FROM plvtuber_settings WHERE key = :key")
            .bind("key", key).mapTo(String.class).findOne().orElse(null));
    }

    /** PLVTuber: set (value != null) or remove (value == null) a plvtuber_settings entry. */
    public void setSetting(String key, String value) {
        jdbi.useHandle(handle -> {
            if (value == null) {
                handle.createUpdate("DELETE FROM plvtuber_settings WHERE key = :key").bind("key", key).execute();
            } else {
                handle.createUpdate("INSERT INTO plvtuber_settings (key, value) VALUES (:key, :value)"
                        + " ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value")
                    .bind("key", key).bind("value", value).execute();
            }
        });
    }

    public List<DBAreaPixel> getAreaHistory(int x1, int y1, int x2, int y2, int fromSeconds, int limit) {
        return jdbi.withHandle(handle -> {
            var select = handle.select("SELECT p.id, p.x, p.y, p.color, p.time, COALESCE(p.who, 0) AS who,"
                    + " u.username, p.most_recent, p.mod_action, p.rollback_action, p.undo_action, p.undone"
                    + " FROM pixels p LEFT JOIN users u ON u.id = p.who"
                    + " WHERE p.x BETWEEN :x1 AND :x2 AND p.y BETWEEN :y1 AND :y2"
                    + (fromSeconds > 0 ? " AND p.time + :seconds * '1 SECOND'::INTERVAL > NOW()" : "")
                    + " ORDER BY p.time DESC, p.id DESC LIMIT :limit")
                .bind("x1", Math.min(x1, x2)).bind("x2", Math.max(x1, x2))
                .bind("y1", Math.min(y1, y2)).bind("y2", Math.max(y1, y2))
                .bind("limit", limit + 1);
            if (fromSeconds > 0) select = select.bind("seconds", fromSeconds);
            return select.map(new DBAreaPixel.Mapper()).list();
        });
    }

    /**
     * PLVTuber: pixels to roll back inside a rectangle, with no ban involved (staff region rollback).
     * Picks the current pixels in the box placed within the last {@code fromSeconds}, by
     * {@code authors} when given (anyone otherwise), and walks each one back through its history
     * to the pixel it covered: past pixels by the same authors (or, with no authors, past
     * anything placed inside the window) and past undone pixels. {@code toPixel} is null when
     * nothing is left underneath, which means the default canvas.
     */
    public List<DBRollbackPixel> getRegionRollbackPixels(int x1, int y1, int x2, int y2, int fromSeconds, Set<Integer> authors) {
        boolean byAuthors = authors != null && !authors.isEmpty();
        return jdbi.withHandle(handle -> {
            long cutoff = handle.select("SELECT (NOW() - :seconds * '1 SECOND'::INTERVAL)::timestamp AS t")
                .bind("seconds", fromSeconds)
                .map((r, ctx) -> r.getTimestamp("t").getTime())
                .first();
            String sql = "SELECT id, secondary_id FROM pixels WHERE most_recent"
                + " AND x BETWEEN :x1 AND :x2 AND y BETWEEN :y1 AND :y2"
                + " AND (time + :seconds * '1 SECOND'::INTERVAL > NOW())"
                + (byAuthors ? " AND who IN (<authors>)" : "")
                + " ORDER BY id";
            var select = handle.select(sql)
                .bind("x1", Math.min(x1, x2)).bind("x2", Math.max(x1, x2))
                .bind("y1", Math.min(y1, y2)).bind("y2", Math.max(y1, y2))
                .bind("seconds", fromSeconds);
            if (byAuthors) select = select.bindList("authors", List.copyOf(authors));
            return select.mapToMap()
                .map(entry -> {
                    DBPixelPlacementFull toPixel = null;
                    Object prev = entry.get("secondary_id");
                    if (prev != null) {
                        toPixel = getPixelByID(handle, toIntExact(((Number) prev).longValue()));
                        while (toPixel != null && (toPixel.undoAction
                            || (byAuthors ? authors.contains(toPixel.userId) : toPixel.time > cutoff))) {
                            toPixel = toPixel.secondaryId != 0 ? getPixelByID(handle, toPixel.secondaryId) : null;
                        }
                    }
                    return new DBRollbackPixel(toPixel, toIntExact(((Number) entry.get("id")).longValue()));
                })
                .list();
        });
    }

    /**
     * Gets all undo pixels by the specified user.
     * @param who The user.
     * @return A list of undo pixels.
     */
    public List<DBPixelPlacementFull> getUndoPixels(User who) {
        return jdbi.withHandle(handle -> handle.select("SELECT DISTINCT secondary_id FROM pixels WHERE rollback_action AND who = :who AND secondary_id IS NOT NULL")
                .bind("who", who.getId())
                .mapToMap()
                .map(entry -> {
                    int from = toIntExact((long) entry.get("secondary_id"));
                    return getPixelByID(handle, from);
                })
                .stream()
                // Filter out places where pixels were placed after the initial rollback.
                .filter(fromPixel -> handle.select("SELECT NOT EXISTS(SELECT 1 FROM pixels WHERE x = :x AND y = :y AND most_recent AND id > :id)")
                    .bind("x", fromPixel.x)
                    .bind("y", fromPixel.y)
                    .bind("id", fromPixel.id)
                    .mapTo(Boolean.class)
                    .first())
                .collect(Collectors.toList()));
    }

    /**
     * Undoes a pixel.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @param color The new color.
     * @param who The user who undid the pixel.
     * @param from The previous pixel ID.
     * @return The inserted row ID.
     */
    public Integer putUndoPixel(int x, int y, int color, User who, int from) {
        int whoID = who == null ? 0 : who.getId();
        int rowID = jdbi.withHandle(handle -> {
            int rowID2 = handle.createUpdate("INSERT INTO pixels (x, y, color, who, secondary_id, rollback_action, most_recent) VALUES (:x, :y, :color, :who, NULL, true, false)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("color", color)
                    .bind("who", whoID)
                    .execute();
            handle.createUpdate("UPDATE pixels SET most_recent = true WHERE id = :from")
                    .bind("from", from)
                    .execute();
            return rowID2;
        });
        return rowID;
    }

    /**
     * Rolls back a pixel.
     * @param who The user who "owns" the rollback pixel.
     * @param from The previous pixel ID.
     * @param to The new color.
     * @return The inserted row ID.
     */
    public Integer putRollbackPixel(User who, int from, int to) {
        int rowID = jdbi.withHandle(handle -> {
           int rowID2 = handle.createUpdate("INSERT INTO pixels (x, y, color, who, secondary_id, rollback_action, most_recent) SELECT x, y, color, :who, :from, true, false FROM pixels AS pp WHERE pp.id = :to ORDER BY id DESC LIMIT 1")
                   .bind("who", who.getId())
                   .bind("from", from)
                   .bind("to", to)
                   .execute();
           handle.createUpdate("UPDATE pixels SET most_recent = true WHERE id = :to")
                   .bind("to", to)
                   .execute();
           handle.createUpdate("UPDATE pixels SET most_recent = false WHERE id = :from")
                   .bind("from", from)
                   .execute();
           return rowID2;
        });
        return rowID;
    }

    /**
     * Rolls back a pixel to its default color.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @param who Who "owns" the rollback pixel.
     * @param from The previous pixel ID.
     * @return The inserted row ID.
     */
    public Integer putRollbackPixelNoPrevious(int x, int y, User who, int from) {
        int rowID = jdbi.withHandle(handle -> {
            handle.createUpdate("INSERT INTO PIXELS (x, y, color, who, secondary_id, rollback_action, most_recent) VALUES (:x, :y, :default_color, :who, :from, true, false)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("default_color", App.getDefaultPixel(x, y))
                    .bind("who", who.getId())
                    .bind("from", from)
                    .execute();
            return handle.createUpdate("UPDATE pixels SET most_recent = false WHERE x = :x AND y = :y")
                    .bind("x", x)
                    .bind("y", y)
                    .execute();
        });
        return rowID;
    }

    /**
     * Replaces the pixel at the coordinates with color.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @param color The color to replace with.
     * @return The inserted row ID.
     */
    public Integer putNukePixel(int x, int y, int color) {
        Optional<DBPixelPlacementFull> pp = getFullPixelAt(x, y);
        int rowID = jdbi.withHandle(handle -> {
            handle.createUpdate("UPDATE pixels SET most_recent = false WHERE x = :x AND y = :y")
                    .bind("x", x)
                    .bind("y", y)
                    .execute();
            return handle.createUpdate("INSERT INTO pixels (x, y, color, most_recent) VALUES (:x, :y, :color, :recent)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("color", color)
                    .bind("recent", pp.isEmpty() || pp.get().secondaryId > 0)
                    .execute();
        });
        return rowID;
    }

    /**
     * Replaces the pixel at the coordinates.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @param replace The color to replace.
     * @param color The color to replace with.
     * @return The inserted row ID.
     */
    public Integer putNukePixel(int x, int y, Integer replace, int color) {
        Optional<DBPixelPlacementFull> pp = getFullPixelAt(x, y);
        int rowID = jdbi.withHandle(handle -> {
            handle.createUpdate("UPDATE pixels SET most_recent = false WHERE x = :x AND y = :y AND color = :replace")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("replace", replace)
                    .execute();
            return handle.createUpdate("INSERT INTO pixels (x, y, color, most_recent) VALUES (:x, :y, :color, :recent)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("color", color)
                    .bind("recent", pp.isEmpty() || pp.get().secondaryId > 0)
                    .execute();
        });
        return rowID;
    }

    /**
     * Gets the latest undo pixel from a user.
     * @param who The user.
     * @return The latest undo pixel.
     */
    public DBPixelPlacementFull getUserUndoPixel(User who) {
        return jdbi.withHandle(handle -> handle.select("SELECT " +
                    "id, " +
                    "x, " +
                    "y, " +
                    "color, " +
                    "time, " +
                    "mod_action, " +
                    "who, " + 
                    "secondary_id, " +
                    "undo_action " +
                    "FROM pixels " +
                    "WHERE who = :who " +
                    "AND NOT rollback_action " +
                    "ORDER BY id DESC " +
                    "LIMIT 1")
                .bind("who", who.getId())
                .map(new DBPixelPlacementFull.Mapper())
                .first());
    }

    /**
     * Puts an undo pixel with the specified {@link DBPixelPlacementFull} data.
     * @param backPixel The previous pixel's data.
     * @param who Who undid the pixel.
     * @param from The undone pixel ID.
     */
    public void putUserUndoPixel(DBPixelPlacementFull backPixel, User who, int from) {
        int whoID = who == null ? 0 : who.getId();
        jdbi.useHandle(handle -> {
            handle.createUpdate("INSERT INTO pixels (x, y, color, who, secondary_id, undo_action, most_recent) VALUES (:x, :y, :color, :who, NULL, true, false)")
                    .bind("x", backPixel.x)
                    .bind("y", backPixel.y)
                    .bind("color", backPixel.color)
                    .bind("who", whoID)
                    .execute();
            handle.createUpdate("UPDATE pixels SET most_recent = true, undone = false WHERE id = :back_id")
                    .bind("back_id", backPixel.id)
                    .execute();
            handle.createUpdate("UPDATE pixels SET most_recent = false, undone = true WHERE id = :from")
                    .bind("from", from)
                    .execute();
        });
    }

    /**
     * Puts an undo pixel at the specified coordinates.
     * @param x The pixel's x-coordinates.
     * @param y The pixel's y-coordinates.
     * @param color The pixel's color.
     * @param who Who undid the pixel.
     * @param from The undone pixel ID.
     */
    public void putUserUndoPixel(int x, int y, int color, User who, int from) {
        int whoID = who == null ? 0 : who.getId();
        jdbi.useHandle(handle -> {
            handle.createUpdate("INSERT INTO pixels (x, y, color, who, secondary_id, undo_action, most_recent) VALUES (:x, :y, :color, :who, NULL, true, false)")
                    .bind("x", x)
                    .bind("y", y)
                    .bind("color", color)
                    .bind("who", whoID)
                    .execute();
            handle.createUpdate("UPDATE pixels SET most_recent = true, undone = false WHERE id = :back_id")
                    .bind("back_id", 0)
                    .execute();
            handle.createUpdate("UPDATE pixels SET most_recent = false, undone = true WHERE id = :from")
                    .bind("from", from)
                    .execute();
        });
    }

    /**
     * Gets a user by their login.
     * @param login The user's sub identifier
     * @return The user.
     */
    public Optional<DBUser> getUserByLogin(String login) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM users WHERE sub = :subject")
                .bind("subject", login)
                .map(new DBUser.Mapper())
                .findFirst());
    }

    /**
     * Gets an user that logs in by their signup IP.
     * @param signupIP The user's IP on signup.
     * @return The user.
     */
    public Optional<DBUser> getSnipUserByIP(String signupIP) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM users WHERE login_with_ip = true AND signup_ip = :signup_ip::INET")
                .bind("signup_ip", signupIP)
                .map(new DBUser.Mapper())
                .findFirst());
    }

    /**
     * Gets a user by their username.
     * @param name The user's username.
     * @return The user.
     */
    public Optional<DBUser> getUserByName(String name) {
        return jdbi.withHandle(handle -> handle.select(SQL_USER_BY_NAME)
                .bind("username", name)
                .map(new DBUser.Mapper())
                .findFirst());
    }

    /**
     * Gets a user by their ID.
     * @param who The user's ID.
     * @return The user.
     */
    public Optional<DBUser> getUserByID(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT id, stacked, username, sub, signup_time, cooldown_expiry, ban_expiry, is_shadow_banned, login_with_ip, signup_ip, last_ip, last_ip_alert, perma_chat_banned, chat_ban_expiry, chat_ban_reason, ban_reason, user_agent, pixel_count, pixel_count_alltime, is_rename_requested, chat_name_color, displayed_faction, faction_restricted FROM users WHERE id = :who")
                .bind("who", who)
                .map(new DBUser.Mapper())
                .findFirst());
    }

    /**
     * Creates a new user entry (or gets the existing user for the login value).
     * @param name The username.
     * @param login The login method.
     * @param ip The IP address.
     * @return The user.
     */
    public DBUser createUser(String name, String login, String ip) {
        return jdbi.inTransaction(handle -> {
            handle.createUpdate(
                    "INSERT INTO users (username, sub, login_with_ip, signup_ip, last_ip, chat_name_color) " +
                    "VALUES (:username, :subject, :login_with_ip, :ip::INET, :ip::INET, :chat_name_color) " +
                    "ON CONFLICT (sub) DO NOTHING"
                )
                .bind("username", name)
                .bind("subject", login)
                .bind("ip", ip)
                .bind("login_with_ip", App.getConfig().getBoolean("auth.useIp"))
                .bind("chat_name_color", App.getConfig().getInt("chat.defaultColorIndex"))
                .execute();
            DBUser user = handle.select("SELECT * FROM users WHERE sub = :subject")
                .bind("subject", login)
                .map(new DBUser.Mapper())
                .findFirst()
                .get();
            return user;
        });
    }
    
    /**
     * Gets all username beginning with prefix
     * @param prefix The username prefix.
     * @return The usernames.
     */
    public List<String> getUsernamesByPrefix(String prefix) {
        return jdbi.withHandle(handle -> {
            return handle
                .createQuery("SELECT username FROM users WHERE starts_with(username, :prefix)")
                .bind("prefix", prefix)
                .mapToMap()
                .map(entry -> (String) entry.get("username"))
                .stream()
                .collect(Collectors.toList());
        });
    }

    static class UserkeyMapper implements RowMapper<Map.Entry<String, String>> {
        @Override
        public Map.Entry<String, String> map(ResultSet rs, StatementContext ctx) throws SQLException {
            return new SimpleEntry<String, String>(rs.getString("canvas_code"), rs.getString("key"));
        }
    }
        
    /**
     * @param userID The user's ID.
     */
    public Map<String, String> getUserKeys(int userID) {
        return jdbi.withHandle(handle ->
            handle.select("SELECT key, canvas_code FROM user_keys WHERE uid = :uid")
                .bind("uid", userID)
                .map(new UserkeyMapper())
                .list()
        )
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /**
     * @param who The user ID.
     * @return The user's roles.
     */
    public List<Role> getUserRoles(int who) {
        return jdbi.withHandle(handle ->
                handle.createQuery("SELECT role FROM roles WHERE id = :who")
                        .bind("who", who)
                        .map(new Role.Mapper())
                        .withStream(stream -> stream
                            .filter(role -> role != null)
                            .collect(Collectors.toList())
                        )
        );
    }

    /**
     * Updates the {@link User}'s roles.
     * @param userID The user's ID.
     * @param roles The new roles.
     */
    public void setUserRoles(int userID, List<Role> roles) {
        jdbi.useHandle(handle -> handle.createUpdate("DELETE FROM roles WHERE id = :who")
                .bind("who", userID)
                .execute());
        jdbi.useTransaction(handle -> {
            for (Role role : roles) {
                handle.createUpdate("INSERT INTO roles VALUES (:who, :role)")
                        .bind("who", userID)
                        .bind("role", role.getID())
                        .execute();
            }
        });
    }

    /**
     * Updates the {@link User}'s ban length.
     * @param user The user.
     * @param time The new time length from now, in seconds.
     */
    public void updateBan(User user, Integer time) {
        jdbi.useHandle(handle -> {
            String expiryStr = "NOW() + :expiry * '1 SECOND'::INTERVAL";
            if (time == null) {
                expiryStr = "NULL";
            } else if (time == 0) {
                expiryStr = "TO_TIMESTAMP(0)";
            }
            handle.createUpdate("UPDATE users SET ban_expiry = " + expiryStr + " WHERE id = :who")
                    .bind("who", user.getId())
                    .bind("expiry", time)
                    .execute();
        });
    }

    /**
     * Updates the {@link User}'s ban reason.
     * @param user The user.
     * @param reason The new ban reason.
     */
    public void updateBanReason(User user, String reason) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET ban_reason = :ban_reason WHERE id = :who")
                .bind("who", user.getId())
                .bind("ban_reason", reason)
                .execute());
    }

    /**
     * Updates the {@link User}'s shadow-ban status.
     * @param user The user.
     * @param shadowBanned Whether or not the user is shadow-banned.
     */
    public void updateUserShadowBanned(User user, boolean shadowBanned) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET is_shadow_banned = :shadow_banned WHERE id = :who")
                .bind("who", user.getId())
                .bind("shadow_banned", shadowBanned)
                .execute());
    }

    /**
     * Updates the {@link User}'s user agent.
     * @param user The user.
     * @param agent The new user agent.
     */
    public void updateUserAgent(User user, String agent) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET user_agent = :user_agent WHERE id = :who")
                .bind("who", user.getId())
                .bind("user_agent", agent)
                .execute());
    }

    /**
     * Updates the {@link User}'s last IP.
     * @param user The user.
     * @param ip The new last IP.
     */
    public void updateUserIP(User user, String ip) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET last_ip = :ip::INET WHERE id = :who")
                .bind("who", user.getId())
                .bind("ip", ip)
                .execute());
    }

    /**
     * Sets the {@link User}'s stack count.
     * @param user The user.
     * @param stacked The new stack count.
     */
    public void updateUserStacked(User user, int stacked) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET stacked = :stacked WHERE id = :who")
                .bind("who", user.getId())
                .bind("stacked", stacked)
                .execute());
    }
    
    /**
     * Gets whether or not the {@link User} has been requested to change their username.
     * @param who The {@link User}'s ID.
     * @return Whether or not the user has been requested to change their username.
     */
    public boolean isRenameRequested(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT is_rename_requested FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(Boolean.class)
                .first());
    }

    /**
     * Sets whether or not the {@link User} has been requested to change their username.
     * @param who The ID of the user to update.
     * @param isRequested Whether or not the user has been requested to change their username.
     */
    public void setRenameRequested(int who, boolean isRequested) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET is_rename_requested = :is_requested WHERE id = :who")
                .bind("who", who)
                .bind("is_requested", isRequested)
                .execute());
    }

    /**
     * Updates the requested {@link User}'s username.
     * @param who The {@link User}'s ID.
     * @param username The new username.
     */
    public void updateUsername(int who, String username) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET username = :username WHERE id = :who")
                .bind("who", who)
                .bind("username", username)
                .execute());
    }

    /**
     * Gets the linked accounts for the {@link User}.
     * @param who The {@link User}'s ID.
     */
    public List<Provider> getUserLinks(int who) {
        return jdbi.withHandle(handle -> 
            handle.select("SELECT uid, user_name, user_id, identity_provider, visible FROM user_links WHERE uid = :who")
                .bind("who", who)
                .map(new Provider.Mapper())
                .list()
        );
    }

    public record Identifier(String id, String provider) {}
    /**
     * Sets the linked accounts for the {@link User}.
     * @param who The {@link User}'s ID.
     * @param links The account links the user has.
     * @throws Exception
     */
    public void setUserLinks(int who, List<Provider> links) {
        if (links.isEmpty()) {
            jdbi.useHandle(handle -> handle.createUpdate(
                "DELETE FROM user_links WHERE uid = :who"
            ).bind("who", who).execute());
            return;
        }

        jdbi.useTransaction(handle -> {
            List<Identifier> identities = links.stream()
                .map(l -> new Identifier(l.userId, l.identityProvider))
                .toList();
        
            handle.createUpdate(
                    "DELETE FROM user_links " +
                    "WHERE uid = :who " +
                    "AND (user_id, identity_provider) NOT IN (<identities>)"
                )
                .bind("who", who)
                .bindMethodsList("identities", identities, List.of("id", "provider"))
                .execute();

            for (Provider link : links) {
                handle.createUpdate("INSERT INTO user_links(uid, user_name, user_id, identity_provider) " +
                "VALUES(:who, :user_name, :user_id, :identity_provider) " +
                "ON CONFLICT (uid, user_id, identity_provider) DO UPDATE SET user_name = :user_name")
                    .bind("who", who)
                    .bind("user_name", link.userName)
                    .bind("user_id", link.userId)
                    .bind("identity_provider", link.identityProvider)
                    .execute();
            }
        });
    }

    /**
     * Sets the {@link User}'s faction_restricted state, which disallows them from creating or obtaining ownership of factions.
     * <br>This will not remove their currently owned factions, only disallow future actions.
     *
     * @param who The {@link User}'s ID.
     * @param factionBlocked Whether or not the user is currently faction_restricted.
     */
    public void setUserFactionBlocked(int who, boolean factionBlocked) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET faction_restricted = :blocked WHERE id = :who")
            .bind("who", who)
            .bind("blocked", factionBlocked)
            .execute());
    }

    /**
     * Gets the {@link User}'s ban reason.
     * @param who The {@link User}'s ID.
     * @return The {@link User}'s ban reason.
     */
    /** PLVTuber: seconds of pixels the current ban rolled back (0 = none). */
    public int getUserBanRollback(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT ban_rollback FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(Integer.class)
                .findFirst()
                .orElse(0));
    }

    public void setUserBanRollback(int who, int seconds) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET ban_rollback = :seconds WHERE id = :who")
                .bind("who", who)
                .bind("seconds", Math.max(0, seconds))
                .execute());
    }

    public String getUserBanReason(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT ban_reason FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(String.class)
                .first());
    }

    /**
     * Gets the amount of pixels a {@link User} has for the current canvas.
     * @param who The {@link User}'s ID.
     * @return The amount of pixels the user has.
     */
    public int getUserPixelCount(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT pixel_count FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(Integer.class)
                .first());
    }

    /**
     * Gets the amount of all-time pixels a {@link User} has.
     * @param who The {@link User}'s ID.
     * @return The amount of all-time pixels the user has.
     */
    public int getUserPixelCountAllTime(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT pixel_count_alltime FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(Integer.class)
                .first());
    }

    /**
     * Gets whether or not the pixel at the specified pixel has been changed.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @return The pixel's changed status.
     */
    public boolean didPixelChange(int x, int y) {
        return jdbi.withHandle(handle -> handle.select("SELECT EXISTS(SELECT 1 FROM pixels WHERE x = :x AND y = :y AND most_recent)")
                .bind("x", x)
                .bind("y", y)
                .mapTo(Boolean.class)
                .first());
    }

    /**
     * Gets whether or not the pixel cooldown timer should increase for the specified pixel.
     * @param who The {@link User}'s ID.
     * @param x The pixel's x-coordinate.
     * @param y The pixel's y-coordinate.
     * @return Whether the cooldown timer should increase.
     */
    public boolean shouldPixelTimeIncrease(int who, int x, int y) {
        return App.getConfig().getBoolean("selfPixelTimeIncrease") ? didPixelChange(x, y) : jdbi.withHandle(handle -> handle.select("SELECT EXISTS(SELECT 1 FROM pixels WHERE x = :x AND y = :y AND who <> :who AND most_recent)")
                .bind("who", who)
                .bind("x", x)
                .bind("y", y)
                .mapTo(Boolean.class)
                .first());
    }

    /**
     * Gets whether or not the specified {@link User} is flagged to trigger a last IP alert.
     * @param who The {@link User}'s ID.
     * @return Whether or not the {@link User} is flagged.
     */
    public boolean hasLastIPAlertFlag(int who) {
        return jdbi.withHandle(handle -> handle.select("SELECT last_ip_alert FROM users WHERE id = :who")
                .bind("who", who)
                .mapTo(Boolean.class)
                .first());
    }

    /**
     * Sets whether or not the specified {@link User} is flagged to trigger a last IP alert.
     * @param who The {@link User}'s ID.
     * @param isFlagged Whether or not the {@link User} is flagged.
     */
    public void setLastIPAlertFlag(int who, boolean isFlagged) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET last_ip_alert = :flagged WHERE id = :who")
                .bind("flagged", isFlagged)
                .bind("who", who)
                .execute());
    }

    /**
     * Inserts an admin log from the specified {@link User}.
     * @param who The {@link User}'s ID.
     * @param message The log message.
     * @return The inserted row ID.
     */
    public Integer insertAdminLog(int who, String message) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO admin_log (channel, level, message, time, userid) VALUES ('pxlsCanvas', 200, :message, (SELECT EXTRACT(EPOCH FROM NOW())), :who)")
                .bind("who", who)
                .bind("message", message)
                .execute());
    }

    /**
     * Inserts an admin log from the server.
     * @param message The log message.
     * @return The inserted row ID.
     */
    public Integer insertServerAdminLog(String message) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO admin_log (channel, level, message, time, userid) VALUES ('pxlsConsole', 200, :message, (SELECT EXTRACT(EPOCH FROM NOW())), NULL)")
                .bind("message", message)
                .execute());
    }

    /**
     * @param reporter The reporting {@link User}' ID.
     * @param reported The reported {@link User}'s ID.
     * @param pixel The pixel ID.
     * @param x The pixel's X-coordinate.
     * @param y The pixel's Y-coordinate.
     * @param message The report message.
     * @return The inserted row ID.
     */
    public Integer insertReport(int reporter, int reported, int pixel, int x, int y, String message) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO reports (who, reported, pixel_id, x, y, message, time) VALUES (:reporter, :reported, :pixel, :x, :y, :message, (SELECT EXTRACT(EPOCH FROM NOW())))")
                .bind("reporter", reporter)
                .bind("reported", reported)
                .bind("pixel", pixel)
                .bind("x", x)
                .bind("y", y)
                .bind("message", message)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Integer.TYPE)
                .first());
    }

    public List<DBChatReport> getChatReportsFromUser(int uid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM chat_reports WHERE initiator = :uid ORDER BY time DESC")
                .bind("uid", uid)
                .map(new DBChatReport.Mapper())
                .list()
        );
    }

    public List<DBCanvasReport> getCanvasReportsFromUser(int uid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM reports WHERE who = :uid ORDER BY time DESC")
                .bind("uid", uid)
                .map(new DBCanvasReport.Mapper())
                .list()
        );
    }

    /**
     * Inserts a server report.
     * @param reported The banned {@link User}'s ID.
     * @param message The report message.
     */
    public Integer insertServerReport(int reported, String message) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO reports (who, pixel_id, x, y, message, reported, time) VALUES (0, 0, 0, 0, :message, :reported, (SELECT EXTRACT(EPOCH FROM NOW())))")
                .bind("message", message)
                .bind("reported", reported)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Integer.TYPE)
                .first());
    }

    /**
     * @param who The {@link User}'s ID.
     * @param ip The {@link User}'s IP.
     * @return Whether or not the specified {@link User} has other {@link User}s with the same sign-up IP or last IP.
     */
    public boolean haveDuplicateIP(int who, String ip) {
        return jdbi.withHandle(handle -> handle.select("SELECT EXISTS(SELECT 1 FROM users WHERE (last_ip = :ip::INET OR signup_ip = :ip::INET) AND id <> :who )")
                .bind("ip", ip)
                .bind("who", who)
                .mapTo(Boolean.class)
                .first());
    }

    /**
     * Gets the count of {@link User}s who have the same sign-up or last IP as the specified {@link User}.
     * @param who The {@link User}'s ID.
     * @param ip The {@link User}'s IP.
     * @return The count of found {@link User} IDs.
     */
    public int getDuplicateCount(int who, String ip) {
        return jdbi.withHandle(handle -> handle.select("SELECT count(id) FROM users WHERE (last_ip = :ip::INET or signup_ip = :ip::INET) AND id <> :who")
                .bind("ip", ip)
                .bind("who", who)
                .mapTo(Integer.class)
                .first());
    }

    /**
     * Gets a list of {@link User} IDs who have the same sign-up IP or last IP as the specified {@link User}.
     * @param who The {@link User}'s ID.
     * @param ip The {@link User}'s IP.
     * @return A list of the found {@link User} IDs.
     */
    public List<Integer> getDuplicateUsers(int who, String ip) {
        // PLVTuber: same IP group (an IPv6 /64 counts as one IP, see plvtuber_ip_group)
        return jdbi.withHandle(handle -> handle.select("SELECT id FROM users WHERE (plvtuber_ip_group(last_ip) = plvtuber_ip_group(:ip::INET)" +
                " OR plvtuber_ip_group(signup_ip) = plvtuber_ip_group(:ip::INET)) AND id <> :who")
                .bind("ip", ip)
                .bind("who", who)
                .mapTo(Integer.class)
                .list());
    }

    /**
     * @param who The {@link User}'s ID.
     * @param ip The {@link User}'s IP.
     * @param pixel The {@link DBPixelPlacement} given to the user by the lookup.
     * @return The inserted row ID.
     */
    public Integer insertLookup(Integer who, String ip, Integer pixel) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO lookups (who, ip, pixel) VALUES (:who, :ip::INET, :pixel)")
                .bind("who", who)
                .bind("ip", ip)
                .bind("pixel", pixel)
                .execute());
    }

    /**
     * Sets the chat name color for the specified {@link User}.
     * @param who The {@link User}'s ID.
     * @param color The palette color.
     */
    public void setChatNameColor(int who, int color) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET chat_name_color = :color WHERE id = :who")
                .bind("who", who)
                .bind("color", color)
                .execute());
    }

    /**
     * Sets the visible state of a connected profile for the specified {@link User}.
     * @param who The {@link User}'s ID.
     * @param service The connected account type.
     * @param serviceId The ID of the user on the connected account.
     * @param visible The visibility state to set.
     * @return If any rows were affected
     */
    public boolean setLinkVisible(int who, String service, String serviceId, boolean visible) {
        var result = jdbi.withHandle(handle -> handle
                .createUpdate(
                    "UPDATE user_links " +
                    "SET visible = :visible " +
                    "WHERE uid = :who " +
                    "AND identity_provider = :service " +
                    "AND user_id = :serviceId"
                )
                .bind("who", who)
                .bind("service", service)
                .bind("serviceId", serviceId)
                .bind("visible", visible)
                .execute());
        return result > 0;
    }

    /**
     * @param initiatorID The initiator's {@link User} ID.
     * @param bannedID The banned {@link User}'s ID.
     * @param when The ban creation date.
     * @param expiry The ban expiry date.
     * @param action The ban action.
     * @param reason The ban reason.
     * @return The inserted row ID.
     */
    public Integer insertBanLog(Integer initiatorID, int bannedID, long when, Long expiry, String action, String reason) {
        if (expiry == null) expiry = 0L;
        when /= 1000L;
        expiry /= 1000L;
        long finalWhen = when;
        Long finalExpiry = expiry;
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO banlogs (\"when\", banner, banned, ban_expiry, action, ban_reason) VALUES (:when, :banner, :banned, :expiry, :action, :reason)")
                .bind("when", finalWhen)
                .bind("banner", initiatorID)
                .bind("banned", bannedID)
                .bind("expiry", finalExpiry)
                .bind("action", action)
                .bind("reason", reason)
                .execute());
    }

    /* CHAT */

    /**
     * @param authorID The author's {@link User} ID.
     * @param sent The chat message's creation epoch.
     * @param content The chat contents.
     * @param filtered The filtered chat contents.
     * @param shadowBanned Whether or not the user sending the message is shadow-banned.
     * @return The new chat message's ID.
     */
    public Integer createChatMessage(int authorID, long sent, String content, String filtered, int replyingToId, boolean replyShouldMention, boolean shadowBanned) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO chat_messages (author, sent, content, filtered, replying_to_id, reply_should_mention, shadow_banned) VALUES (:author, :sent, :content, :filtered, :replying_to_id, :reply_should_mention, :shadow_banned)")
                .bind("author", authorID)
                .bind("sent", sent)
                .bind("content", content)
                .bind("filtered", filtered)
                .bind("replying_to_id", replyingToId)
                .bind("reply_should_mention", replyShouldMention)
                .bind("shadow_banned", shadowBanned)
                .executeAndReturnGeneratedKeys("id")
                    .mapTo(Integer.TYPE)
                    .first());
    }

    /**
     * @param author The author {@link User}.
     * @param sent The chat message's creation epoch.
     * @param content The chat contents.
     * @param filtered The filtered chat contents.
     * @return The new chat message's ID.
     */
    public Integer createChatMessage(User author, long sent, String content, String filtered, int replyingToId, boolean replyShouldMention) {
        return createChatMessage(author == null ? -1 : author.getId(), sent / 1000L, content, filtered, replyingToId, replyShouldMention, author != null && author.isShadowBanned());
    }

    /**
     * Retrieves the {@link DBChatMessage} associated with the given <pre>id</pre>.
     * @param id The {@link DBChatMessage} id to fetch with.
     * @return The retrieved {@link DBChatMessage}.
     */
    public DBChatMessage getChatMessageByID(int id) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM chat_messages WHERE id = :id LIMIT 1")
                .bind("id", id)
                .map(new DBChatMessage.Mapper())
                .first());
    }

    /**
     * Retrieves all {@link DBChatMessage}s by the specified author, sorted by date sent descending.
     * @param authorID The author's {@link User} ID.
     * @return The retrieved {@link DBChatMessage}s.
     */
    public List<DBChatMessage> getChatMessagesByAuthor(int authorID) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM chat_messages WHERE author = :author ORDER BY sent ASC")
                .bind("author", authorID)
                .map(new DBChatMessage.Mapper())
                .list());
    }

    public List<DBChatMessage> getLastXMessagesFromUID(int authorID, int limit) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM chat_messages WHERE author = :uid ORDER BY sent DESC LIMIT :limit")
            .bind("uid", authorID)
            .bind("limit", limit)
            .map(new DBChatMessage.Mapper())
            .list());
    }

    /**
     * Retrieves the last <pre>x</pre> amount of {@link DBChatMessage}s.
     * @param x The amount of chat messages to retrieve.
     * @param includePurged Whether or not to include purged messages.
     * @return The retrieved {@link DBChatMessage}s. The length is determined by the {@link ResultSet} size.
     */
    public List<DBChatMessage> getLastXMessages(int x, boolean includePurged) {
        return jdbi.withHandle(handle -> handle.select("SELECT * FROM chat_messages cm WHERE CASE WHEN :includePurged THEN true ELSE purged = false END ORDER BY sent DESC LIMIT :limit")
                .bind("includePurged", includePurged)
                .bind("limit", x)
                .map(new DBChatMessage.Mapper())
                .list());
    }

    /**
     * Updates the permanent chat ban status for the specified {@link User} by their ID.
     * @param toUpdateID The {@link User}'s ID.
     * @param isPermaChatBanned Whether or not the {@link User} is permanently chat banned.
     */
    public void updateChatBanPerma(int toUpdateID, boolean isPermaChatBanned) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET perma_chat_banned = :banned WHERE id = :id")
                .bind("banned", isPermaChatBanned)
                .bind("id", toUpdateID)
                .execute());
    }

    /**
     * Updates the permanent chat ban status for the specified {@link User}.
     * @param toUpdate The {@link User}.
     * @param isPermaChatBanned Whether or not the {@link User} is permanently chat banned.
     */
    public void updateChatBanPerma(User toUpdate, boolean isPermaChatBanned) {
        if (toUpdate == null) throw new IllegalArgumentException("Cannot update a non-existent user's chat ban");
        updateChatBanPerma(toUpdate.getId(), isPermaChatBanned);
    }

    /**
     * Updates the chat ban expiry for the specified {@link User} by their ID.
     * @param targetID The {@link User}'s ID.
     * @param expiry The new chat ban expiry epoch.
     */
    public void updateChatBanExpiry(int targetID, long expiry) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET chat_ban_expiry = :expiry WHERE id = :id")
                .bind("expiry", new Timestamp(expiry))
                .bind("id", targetID)
                .execute());
    }

    /**
     * Updates the chat ban expiry for the specified {@link User}.
     * @param target The target {@link User}.
     * @param expiry The new chat ban expiry epoch.
     */
    public void updateChatBanExpiry(User target, long expiry) {
        updateChatBanExpiry(target.getId(), expiry);
    }

    /**
     * Stores a chat message the word filter blocked: kept for staff (reports show it), but
     * already purged, so it never appears in anyone's chat or history.
     * @return The message id.
     */
    public Integer createFilteredChatMessage(int authorID, long sentSeconds, String content, int replyingToId, boolean replyShouldMention, String reason) {
        Integer cmid = createChatMessage(authorID, sentSeconds, content, "", replyingToId, replyShouldMention, true);
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE chat_messages SET purged = true, purged_by = 0, purge_reason = :reason WHERE id = :id")
                .bind("reason", reason)
                .bind("id", cmid)
                .execute());
        return cmid;
    }

    /** Records that the word filter stopped a message (see chat_filter_hits). */
    public void insertChatFilterHit(int uid, Integer cmid, String term, String category, String action) {
        jdbi.useHandle(handle -> handle.createUpdate("INSERT INTO chat_filter_hits (uid, cmid, time, term, category, action) VALUES (:uid, :cmid, (SELECT EXTRACT(EPOCH FROM NOW())), :term, :category, :action)")
                .bind("uid", uid)
                .bind("cmid", cmid)
                .bind("term", term)
                .bind("category", category)
                .bind("action", action)
                .execute());
    }

    /** Slur hits of one player since a time (epoch seconds): the strikes behind an automatic chat ban. */
    public int countChatFilterSlurHits(int uid, long sinceSeconds) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT COUNT(*) FROM chat_filter_hits WHERE uid = :uid AND category = 'slur' AND time >= :since")
                .bind("uid", uid)
                .bind("since", sinceSeconds)
                .mapTo(Integer.class)
                .one());
    }

    /**
     * @param cmid The {@link ChatMessage}'s id.
     * @param targetID The reported {@link User}'s ID.
     * @param initiatorID The initiating {@link User}'s ID.
     * @param reportMessage The body of the report.
     * @return The inserted row ID.
     */
    public Integer insertChatReport(int cmid, int targetID, int initiatorID, String reportMessage) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO chat_reports (cmid, target, initiator, report_message, time) VALUES (:cmid, :target, :initiator, :report_message, (SELECT EXTRACT(EPOCH FROM NOW())))")
                .bind("cmid", cmid)
                .bind("target", targetID)
                .bind("initiator", initiatorID)
                .bind("report_message", reportMessage)
                .executeAndReturnGeneratedKeys("id")
                    .mapTo(Integer.TYPE)
                    .first());
    }

    /**
     * @param cmid The {@link ChatMessage}'s id.
     * @param target The reported {@link User}.
     * @param initiator The initiating {@link User}.
     * @param reportMessage The body of the report.
     * @return The inserted row ID.
     */
    public Integer insertChatReport(int cmid, User target, User initiator, String reportMessage) {
        return insertChatReport(cmid, target.getId(), initiator == null ? 0 : initiator.getId(), reportMessage);
    }

    /**
     * Purges an amount of chat messages sent by the specified {@link User}, for the specified reason.
     * @param target The {@link User} to purge messages from.
     * @param initiator The {@link User} who purged chat messages.
     * @param amount The amount of chat messages to purge.
     * @param reason The reason for the purge.
     * @param broadcast Whether or not to broadcast a purge message.
     */
    public void purgeChat(User target, User initiator, int amount, String reason, boolean broadcast, boolean announce) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE chat_messages SET purged = true, purged_by = :initiator, purge_reason = :reason WHERE author = :who")
                .bind("initiator", initiator == null ? 0 : initiator.getId())
                .bind("who", target.getId())
                .bind("reason", reason)
                .execute());
        String initiatorName = initiator == null ? "CONSOLE" : initiator.getName();
        int initiatorID = initiator == null ? 0 : initiator.getId();
        String logReason = reason != null && reason.length() > 0 ? " with reason: " + reason : "";
        String logMessage = String.format("<%s, %s> purged %s messages from <%s, %s>%s.", initiatorName, initiatorID, amount, target.getName(), target.getId(), logReason);
        if (initiator == null) {
            insertServerAdminLog(logMessage);
        } else {
            insertAdminLog(initiatorID, logMessage);
        }
        if (broadcast) {
            App.getServer().getPacketHandler().sendChatPurge(target, initiator, amount, reason, announce);
        }
    }

    /**
     * Purges an specific chat message, for the specified reason.
     * @param target The {@link User} to purge messages from, for logging purposes.
     * @param initiator The {@link User} who purged chat messages.
     * @param id The id of the chat message to purge.
     * @param reason The reason for the purge.
     * @param broadcast Whether or not to broadcast a purge message.
     */
    public void purgeChatID(User target, User initiator, Integer id, String reason, boolean broadcast, boolean announce) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE chat_messages SET purged = true, purged_by = :initiator, purge_reason = :reason WHERE id = :id")
                .bind("initiator", initiator.getId())
                .bind("id", id)
                .bind("reason", reason)
                .execute());
        String initiatorName = initiator == null ? "CONSOLE" : initiator.getName();
        int initiatorID = initiator == null ? 0 : initiator.getId();
        String logReason = reason != null && reason.length() > 0 ? " with reason: " + reason : "";
        String logMessage = String.format("<%s, %s> purged message with id %d from <%s, %s>%s.", initiatorName, initiatorID, id, target.getName(), target.getId(), logReason);
        if (initiator == null) {
            insertServerAdminLog(logMessage);
        } else {
            insertAdminLog(initiatorID, logMessage);
        }
        if (broadcast) {
            App.getServer().getPacketHandler().sendSpecificPurge(target, initiator, id, reason, announce);
        }
    }

    /**
     * Gets the {@link User}'s chat ban reason.
     * @param id The {@link User}'s ID.
     * @return The chat ban reason.
     */
    public String getChatBanReason(int id) {
        return jdbi.withHandle(handle -> handle.select("SELECT chat_ban_reason FROM users WHERE id = :id")
                .bind("id", id)
                .mapTo(String.class)
                .first());
    }

    /**
     * Updates the {@link User}'s chat ban reason.
     * @param id The {@link User}'s ID.
     * @param reason The new chat ban reason.
     */
    public void updateChatBanReason(int id, String reason) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE users SET chat_ban_reason = :reason WHERE id = :id")
                .bind("reason", reason)
                .bind("id", id)
                .execute());
    }

    /**
     * Returns the requested user's last 100 messages and chatbans.
     *
     * @param username The {@link User}'s name to look up.
     * @param history_limit The maximum number of chat message history to fetch.
     * @return The requested user's last 100 messages and chatbans.
     */
    public ServerChatLookup runChatLookupForUsername(String username, int history_limit) {
        // we want to run all these queries with their own handle so we don't hit the pool x times.
        return jdbi.withHandle(handle -> {
            Optional<DBUser> dbu = handle.createQuery(SQL_USER_BY_NAME)
                    .bind("username", username)
                    .map(new DBUser.Mapper())
                    .findFirst();
            if (!dbu.isPresent()) return null;
            DBUser dbUser = dbu.get();

            List<DBExtendedChatban> chatbans = handle.createQuery("SELECT cb.*,u.username AS target_name,u1.username AS initiator_name FROM chatbans cb INNER JOIN users u ON u.id = cb.target INNER JOIN users u1 ON u1.id = cb.initiator WHERE cb.target = :uid ORDER BY \"when\" DESC;")
                    .bind("uid", dbUser.id)
                    .map(new DBExtendedChatban.Mapper())
                    .list();

            List<DBChatMessage> messages = handle.createQuery("SELECT * FROM chat_messages WHERE author = :uid ORDER BY sent DESC LIMIT :lim")
                    .bind("uid", dbUser.id)
                    .bind("lim", history_limit)
                    .map(new DBChatMessage.Mapper())
                    .list();

            return new ServerChatLookup(dbUser, messages, chatbans);
        });
    }

    /* END CHAT */

    /* NOTIFICATIONS */

    /**
     * Gets a list of notifications, including or excluding expired ones.
     * @param expired Whether to include expired notifications.
     * @return A list of notifications.
     */
    public List<DBNotification> getNotifications(boolean expired) {
        return jdbi.withHandle(handle -> handle.select("SELECT n.id, n.time, n.expiry, n.title, n.content, n.who, u.username AS who_name FROM notifications n LEFT OUTER JOIN users u ON u.id = n.who WHERE CASE WHEN :expired THEN TRUE ELSE (SELECT EXTRACT(EPOCH FROM NOW())) < n.expiry OR n.expiry = 0 END ORDER BY n.time DESC")
                .bind("expired", expired)
                .map(new DBNotification.Mapper())
                .list());
    }

    /**
     * Gets a notifications by its ID.
     * @param id The notification ID.
     * @return A notification.
     */
    public DBNotification getNotification(int id) {
        return jdbi.withHandle(handle -> handle.select("SELECT n.id, n.time, n.expiry, n.title, n.content, n.who, u.username AS who_name FROM notifications n LEFT OUTER JOIN users u ON u.id = n.who WHERE n.id = :id")
                .bind("id", id)
                .map(new DBNotification.Mapper())
                .first());
    }

    /**
     * Updates an existing notification's expiry.
     * @param id The notification ID.
     * @param expiry The new notification expiry.
     */
    public void setNotificationExpiry(int id, long expiry) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE notifications SET expiry = :expiry WHERE id = :id")
                .bind("expiry", expiry)
                .bind("id", id)
                .execute());
    }

    /**
     * @param creatorID The notification creator's {@link User} ID.
     * @param title The notification's title.
     * @param content The notification's content.
     * @param expiry The notification's expiry.
     * @return The created notification's ID.
     */
    public Integer createNotification(int creatorID, String title, String content, Long expiry) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO notifications (time, expiry, title, content, who) VALUES (EXTRACT(epoch FROM CURRENT_TIMESTAMP)::INTEGER, :expiry, :title, :content, :who)")
                .bind("who", creatorID)
                .bind("title", title)
                .bind("content", content)
                .bind("expiry", expiry)
                .executeAndReturnGeneratedKeys("id")
                    .mapTo(Integer.TYPE)
                    .first());
    }

    /* END NOTIFICATIONS */

    /* CHATBAN LOGS */

    /**
     * Initiates a new chat ban.
     * @param targetID The chat ban {@link User} ID.
     * @param initiatorID The chat ban initiator's {@link User} ID.
     * @param when When the chat ban was initiated.
     * @param type The chat ban type.
     * @param expiry The chat ban expiry epoch.
     * @param reason The chat ban reason.
     * @param purge Whether to purge all messages.
     * @return The inserted row ID.
     */
    public Integer initiateChatBan(int targetID, int initiatorID, long when, String type, long expiry, String reason, boolean purge) {
        return jdbi.withHandle(handle -> handle.createUpdate("INSERT INTO chatbans (target, initiator, \"when\", type, expiry, reason, purged) VALUES (:target, :initiator, :when, :type, :expiry, :reason, :purge)")
                .bind("target", targetID)
                .bind("initiator", initiatorID)
                .bind("when", when)
                .bind("type", type)
                .bind("expiry", expiry)
                .bind("reason", reason)
                .bind("purge", purge)
                .execute());
    }

    /**
     * Inserts a new chat ban by {@link Chatban} instance.
     * @param chatBan The {@link Chatban} instance.
     * @return The inserted row ID.
     */
    public Integer initiateChatBan(Chatban chatBan) {
        int targetID = chatBan.target != null ? chatBan.target.getId() : 0;
        int initiatorID = chatBan.initiator != null ? chatBan.initiator.getId() : 0;
        long when = chatBan.instantiatedMS / 1000L;
        String type = chatBan.type.toString();
        long expiry = chatBan.expiryTimeMS / 1000L;
        String reason = chatBan.reason;
        boolean purge = chatBan.purge;
        return initiateChatBan(targetID, initiatorID, when, type, expiry, reason, purge);
    }

    /* END CHATBAN LOGS */

    /**
     * Inserts the IP log pair. If the pair exists, <pre>last_used</pre> will be updated instead.
     * @param id The ID of the {@link User}.
     * @param ip The IP.
     */
    public void insertOrUpdateIPLog(int id, String ip) {
        jdbi.useHandle(handle -> handle.createUpdate("INSERT INTO ip_log (\"user\", \"ip\") VALUES (:id, :ip::INET) ON CONFLICT (\"user\", \"ip\") DO UPDATE SET \"last_used\" = NOW() WHERE \"ip_log\".\"user\" = :id AND \"ip_log\".\"ip\" = :ip::INET")
                .bind("id", id)
                .bind("ip", ip)
                .execute());
    }

    /**
     * Creates a new faction.<br>
     * Note: This is included for db access, but most faction operations should
     *       be done in the {@link space.pxls.user.FactionManager}.
     *
     * @param factionName The name of the faction.
     * @param factionTag The faction's tag.
     * @param owner_uid The owner's ID.
     * @param color The faction's color, or null for default.
     * @return The ID of the newly created faction, or null on insertion error.
     * @see space.pxls.user.FactionManager#create
     */
    public DBFaction createFaction(String factionName, String factionTag, int owner_uid, Integer color) {
        final Integer _color = color == null ? 0 : color;

        return jdbi.withHandle(handle -> {
            DBFaction toRet = handle.createQuery("INSERT INTO faction (\"name\", \"tag\", \"owner\", \"created\", \"color\", \"canvasCode\") VALUES (:name, :tag, :owner, now(), :color, :canvasCode) RETURNING *")
                .bind("name", factionName)
                .bind("tag", factionTag)
                .bind("owner", owner_uid)
                .bind("color", _color)
                .bind("canvasCode", App.getConfig().getString("canvascode"))
                .map(new DBFaction.Mapper())
                .findFirst()
                .orElse(null);
            if (toRet != null) {
                handle.createUpdate("INSERT INTO faction_membership (\"fid\", \"uid\") VALUES (:fid, :uid)")
                    .bind("fid", toRet.id)
                    .bind("uid", owner_uid)
                    .execute();
            }
            return toRet;
        });
    }

    /**
     * Gets the requested faction by ID.<br>
     * Note: This is included for db access, but most faction operations should
     *       be done in the {@link space.pxls.user.FactionManager}.
     *
     * @param fid The faction ID
     * @return The faction
     * @see space.pxls.user.FactionManager#getByID(Integer)
     */
    public DBFaction getFactionByID(int fid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM faction WHERE id = :fid")
                .bind("fid", fid)
                .map(new DBFaction.Mapper())
                .findFirst()
                .orElse(null)
        );
    }

    /**
     * Creates a new faction membership specified by (faction.id, user.id)
     *
     * @param fid The faction ID
     * @param uid The user ID
     */
    public void joinFaction(int fid, int uid) {
        jdbi.useHandle(handle ->
            handle.createUpdate("INSERT INTO faction_membership (\"fid\", \"uid\") VALUES (:fid, :uid) ON CONFLICT DO NOTHING")
                .bind("fid", fid)
                .bind("uid", uid)
                .execute()
        );
    }

    /**
     * Removes the faction membership specified by (faction.id, user.id)
     *
     * @param fid The faction ID
     * @param uid The user ID
     */
    public void leaveFaction(int fid, int uid) {
        jdbi.useHandle(handle -> {
            handle.createUpdate("UPDATE users SET displayed_faction=null WHERE id=:uid AND displayed_faction=:fid")
                .bind("uid", uid)
                .bind("fid", fid)
                .execute();
            handle.createUpdate("DELETE FROM faction_membership WHERE fid = :fid AND uid = :uid")
                .bind("fid", fid)
                .bind("uid", uid)
                .execute();
        });
    }

    /**
     * Gets factions that this user belongs to.
     *
     * @param uid The user's ID
     * @return The factions that this user belongs to.
     */
    public List<DBFaction> getFactionsForUID(int uid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM faction WHERE id IN (SELECT fid FROM faction_membership WHERE uid = :uid)")
                .bind("uid", uid)
                .map(new DBFaction.Mapper())
                .list()
        );
    }

    /**
     * Gets users that belong to the given faction.
     *
     * @param fid The faction's ID
     * @return A list of users that belong to the given faction
     */
    public List<DBUser> getUsersForFID(int fid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM users WHERE id IN (SELECT uid FROM faction_membership WHERE fid = :fid)")
                .bind("fid", fid)
                .map(new DBUser.Mapper())
                .list()
        );
    }

    /**
     * Gets the number of factions this user owns.
     *
     * @param uid The user's ID
     * @return The number of factions
     */
    public Integer getOwnedFactionCountForUID(int uid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT count(id) FROM faction WHERE owner = :uid")
                .bind("uid", uid)
                .mapTo(Integer.TYPE)
                .findFirst()
                .orElse(0)
        );
    }

    public List<DBUser> getBansForFID(int fid) {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM users WHERE id IN (SELECT uid FROM faction_ban WHERE fid = :fid)")
                .bind("fid", fid)
                .map(new DBUser.Mapper())
                .list()
        );
    }

    /**
     * Updates an existing faction in the database with the provided Faction
     * object.<br>
     * Note: This is included for db access, but most faction operations should
     *       be done in the {@link space.pxls.user.FactionManager}.
     *
     * @param faction The faction to update.
     *                Updates where `faction.id` = {@link Faction#getId()} and
     *                uses faction values where appropriate.
     * @see space.pxls.user.FactionManager#update(Faction, boolean)
     */
    public void updateFaction(Faction faction) {
        jdbi.useHandle(handle ->
            handle.createUpdate("UPDATE faction SET name=:name,tag=:tag,owner=:owner,color=:color WHERE id=:id")
                .bind("name", faction.getName())
                .bind("tag", faction.getTag())
                .bind("owner", faction.getOwner())
                .bind("id", faction.getId())
                .bind("color", faction.getColor())
                .execute()
        );
    }

    /**
     * Deletes the faction and removes all faction memberships.<br>
     * Note: This is included for db access, but most faction operations should
     *       be done in the {@link space.pxls.user.FactionManager}.
     *
     * @param fid The ID of the faction.
     *
     * @see space.pxls.user.FactionManager#deleteByID(int)
     */
    public void deleteFactionByFID(int fid) {
        jdbi.useHandle(handle -> { // only consume a single connection for these ops.
            handle.createUpdate("UPDATE users SET displayed_faction=null WHERE displayed_faction=:fid") // can't delete fid if there's a dependent present.
                .bind("fid", fid)
                .execute();
            handle.createUpdate("DELETE FROM faction_membership WHERE fid=:fid")
                .bind("fid", fid)
                .execute();
            handle.createUpdate("DELETE FROM faction_ban WHERE fid=:fid")
                .bind("fid", fid)
                .execute();
            handle.createUpdate("DELETE FROM faction WHERE id=:fid")
                .bind("fid", fid)
                .execute();
        });
    }

    /**
     * Deletes factions that do not have any members.
     *
     * @return A list of deleted orphaned factions.
     */
    public List<DBFaction> pruneOrphanedFactions() {
        return jdbi.withHandle(handle ->
            handle.createQuery("DELETE FROM faction WHERE id NOT IN (SELECT fid FROM faction_membership GROUP BY fid) RETURNING *")
                .map(new DBFaction.Mapper())
                .list()
        );
    }

    /**
     * Gets factions that do not currently have any members.
     *
     * @return A list of orphaned factions.
     */
    public List<DBFaction> getOrphanedFactions() {
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT * FROM faction WHERE id NOT IN (SELECT fid FROM faction_membership GROUP BY fid)")
                .map(new DBFaction.Mapper())
                .list()
        );
    }

    /**
     * Updates the user's displayed faction.
     *
     * @param uid The user's ID
     * @param fid The faction's ID, or null to unset.
     */
    public void setDisplayedFactionForUID(int uid, Integer fid) {
        jdbi.useHandle(handle ->
            handle.createUpdate("UPDATE users SET displayed_faction=:fid WHERE id=:uid")
                .bind("fid", fid)
                .bind("uid", uid)
                .execute()
        );
    }

    /**
     * Removes a faction ban for the given uid.
     *
     * @param uid The user's ID to remove
     * @param fid The faction ID to modify
     */
    public void removeFactionBanForUID(int uid, int fid) {
        jdbi.useHandle(handle -> handle.createUpdate("DELETE FROM faction_ban WHERE uid=:uid AND fid=:fid")
            .bind("uid", uid)
            .bind("fid", fid)
            .execute()
        );
    }

    /**
     * Adds a faction ban for the given uid. Will also remove an active
     *  faction_membership.
     *
     * @param uid The user's ID to add
     * @param fid The faction ID to modify
     */
    public void addFactionBanForUID(int uid, int fid) {
        jdbi.useHandle(handle -> {
            handle.createUpdate("DELETE FROM faction_membership WHERE uid=:uid AND fid=:fid")
                .bind("uid", uid)
                .bind("fid", fid)
                .execute();
            handle.createUpdate("INSERT INTO faction_ban (\"uid\", \"fid\") VALUES (:uid, :fid) ON CONFLICT DO NOTHING")
                .bind("uid", uid)
                .bind("fid", fid)
                .execute();
        });
    }

    /**
     * Sets a new owner for the faction. Does not verify faction_member state.
     *
     * @param fid The ID of the faction to modify
     * @param uid The ID of the user to set as owner
     */
    public void setFactionOwnerForFID(int fid, int uid) {
        jdbi.useHandle(handle ->
            handle.createUpdate("UPDATE faction SET owner = :uid WHERE id = :fid")
                .bind("fid", fid)
                .bind("uid", uid)
                .execute()
        );
    }

    /**
     * Performs a left-anchored case insensitive search with the given input.
     *  Supports basic pagination using the `after` param, which maps to a
     *  faction ID.
     *
     * @param search The search term
     * @param offset The pagination offset.
     * @param searchContext The user to add context from (currently,
     *                      "memberJoined"), or null for none.
     * @return A list of {@link DBFactionSearch}s.
     */
    public List<DBFactionSearch> searchFactions(String search, int offset, User searchContext) {
        // note (socc): there was no performance boost by indexing name and performing lower() searches rather than using ilike, regardless of where the anchor was.
        //              if something changes in future psql versions, we should reconfirm.
        return jdbi.withHandle(handle ->
            handle.createQuery("SELECT f.*,count(fm.fid) AS \"memberCount\",(case when :userCtx is null then false else exists(select fm1.fid from faction_membership fm1 where fm1.fid=f.id and fm1.uid=:userCtx) end) as \"userJoined\" FROM faction f INNER JOIN faction_membership fm ON fm.fid = f.id WHERE f.name ILIKE concat('%', :search, '%') OR f.tag ILIKE concat('%', :search, '%') GROUP BY f.id ORDER BY \"memberCount\" DESC, \"canvasCode\" DESC, \"id\" DESC LIMIT 50 OFFSET :offset")
                .bind("search", search)
                .bind("offset", offset)
                .bind("userCtx", searchContext == null ? null : searchContext.getId())
                .map(new DBFactionSearch.Mapper())
                .list()
        );
    }

    /**
     * Sets the color for this faction. Expects an integer value of a color.
     *
     * @param fid The faction's ID
     * @param color The integer value of a color.
     */
    public void setColorForFID(int fid, int color) {
        jdbi.useHandle(handle ->
            handle.createUpdate("UPDATE factions SET color = :color WHERE id = :fid")
                .bind("fid", fid)
                .bind("color", color)
                .execute()
        );
    }

    /**
     * Modifies the specified user's pixel count by a certain amount.
     * @param who The ID of the {@link User}.
     * @param amount The amount of pixels to increase the count with. Use a negative value to decrease pixels.
     * @param increaseCurrent Whenever to increase the pixel count for the current canvas.
     * @param increaseAllTime Whenever to increase the total pixel count of the user.
     * @return An instance of {@Link DBUserPixelCounts}.
     */
    public DBUserPixelCounts modifyPixelCounts(int who, int amount, boolean increaseCurrent, boolean increaseAllTime) {
        return jdbi.withHandle(handle ->
            handle.createQuery("UPDATE users SET pixel_count = pixel_count + :current_amount, pixel_count_alltime = pixel_count_alltime + :alltime_amount WHERE id = :who RETURNING pixel_count, pixel_count_alltime")
                .bind("who", who)
                .bind("current_amount", increaseCurrent ? amount : 0)
                .bind("alltime_amount", increaseAllTime ? amount : 0)
                .map(new DBUserPixelCounts.Mapper())
                .findFirst()
                .orElse(null)
        );
    }

    /**
     * Gets a session.
     * @param token The session token.
     * @return The database session.
     */
    public Optional<SessionData> getSession(String token) {
        return jdbi.withHandle(handle -> 
            handle.select(
                    "SELECT sub, refresh, expiry FROM sessions " +
                    "JOIN users ON users.id = sessions.uid " + 
                    "WHERE token = :token"
                )
                .bind("token", token)
                .map(new SessionData.Mapper())
                .findFirst()
        );
    }

    /**
     * Gets the set of all session tokens.
     * @param token The session token.
     * @return The set of all session tokens.
     */
    public Set<String> getAllSessions() {
        return jdbi.withHandle(handle -> 
            handle.select("SELECT token FROM sessions")
                .map(r -> r.getColumn(0, String.class))
                .collect(Collectors.toSet())
        );
    }
    
    /**
     * Save the session data, creating a new session if necessary.
     * @param token The session token.
     * @param data The session data.
     */
     public void saveSession(String token, int uid, Optional<String> refresh, Date expiry) {
        jdbi.withHandle(handle -> 
            handle.createUpdate(
                    "INSERT INTO sessions " +
                    "VALUES(:token, :uid, :refresh, :expiry) " +
                    "ON CONFLICT (token) " +
                    "DO UPDATE SET uid = :uid, refresh = :refresh, expiry = :expiry"
                )
                .bind("token", token)
                .bind("uid", uid)
                .bind("refresh", refresh)
                .bind("expiry", expiry)
                .execute()
        );
    }
    
    /**
     * Delete the session with the given ID if it exists
     * @param token The session token.
     */
     public void deleteSession(String token) {
        jdbi.withHandle(handle -> 
            handle.createUpdate("DELETE FROM sessions WHERE token = :token")
                .bind("token", token)
                .execute()
        );
    }

    /**
     * Change the token of a session, keeping the data intanct.
     * @param oldToken The current session token.
     * @param newToken The new session token.
     */
    public void changeSessionToken(String oldToken, String newToken) {
        jdbi.withHandle(handle -> 
            handle.createUpdate("UPDATE sessions SET token = :new WHERE token = :old")
                .bind("old", oldToken)
                .bind("new", newToken)
                .execute()
        );
    }

    // --- PLVTuber: public stats (server.StatsHandler) ---------------------------------

    /** Player placements still in effect (not undone, not moderation or rollback), by colour. */
    public Map<Integer, Long> getStatsPlacedByColor() {
        return jdbi.withHandle(handle -> {
            Map<Integer, Long> out = new HashMap<>();
            handle.createQuery(
                    "SELECT color, COUNT(*) AS n FROM pixels " +
                    "WHERE who IS NOT NULL AND NOT mod_action AND NOT rollback_action " +
                    "AND NOT undo_action AND NOT undone AND color >= 0 GROUP BY color")
                .map((r, ctx) -> Map.entry(r.getInt("color"), r.getLong("n")))
                .forEach(e -> out.put(e.getKey(), e.getValue()));
            return out;
        });
    }

    /** Players who placed at least one pixel that still counts. */
    public long getStatsPlayerCount() {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT COUNT(DISTINCT who) FROM pixels " +
                "WHERE who IS NOT NULL AND NOT mod_action AND NOT rollback_action " +
                "AND NOT undo_action AND NOT undone")
            .mapTo(Long.class).one());
    }

    /**
     * Top players by pixel_count or pixel_count_alltime, without banned or shadowbanned users,
     * with the tag of the faction each one displays (only while still a member).
     */
    public List<Map<String, Object>> getStatsRanking(String column, int limit) {
        if (!column.equals("pixel_count") && !column.equals("pixel_count_alltime")) {
            throw new IllegalArgumentException(column);
        }
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT u.username, u." + column + " AS pixels, f.tag AS faction_tag, f.color AS faction_color " +
                "FROM users u LEFT JOIN faction f ON f.id = u.displayed_faction " +
                "AND EXISTS (SELECT 1 FROM faction_membership m WHERE m.fid = f.id AND m.uid = u.id) " +
                "WHERE u." + column + " > 0 AND NOT u.is_shadow_banned " +
                "AND (u.ban_expiry IS NULL OR u.ban_expiry < NOW()) " +
                "ORDER BY u." + column + " DESC, u.id ASC LIMIT :limit")
            .bind("limit", limit)
            .mapToMap()
            .list());
    }

    /**
     * Factions by the canvas pixels of their members (users.pixel_count), without banned or
     * shadowbanned members. A player in several factions counts for each of them.
     */
    public List<Map<String, Object>> getStatsFactionRanking(int limit) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT f.id, f.name, f.tag, f.color, COUNT(u.id) AS members, COALESCE(SUM(u.pixel_count), 0) AS pixels " +
                "FROM faction f JOIN faction_membership m ON m.fid = f.id JOIN users u ON u.id = m.uid " +
                "WHERE NOT u.is_shadow_banned AND (u.ban_expiry IS NULL OR u.ban_expiry < NOW()) " +
                "GROUP BY f.id ORDER BY pixels DESC, members DESC, f.id ASC LIMIT :limit")
            .bind("limit", limit)
            .mapToMap()
            .list());
    }

    /**
     * Members of one faction for its public page, by canvas pixels (users.pixel_count), without
     * banned or shadowbanned players (as in the stats rankings). "owner" marks the faction owner.
     */
    public List<Map<String, Object>> getFactionMembersPublic(int fid) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT u.username, u.pixel_count AS pixels, (u.id = f.owner) AS owner " +
                "FROM faction f JOIN faction_membership m ON m.fid = f.id JOIN users u ON u.id = m.uid " +
                "WHERE f.id = :fid AND NOT u.is_shadow_banned AND (u.ban_expiry IS NULL OR u.ban_expiry < NOW()) " +
                "ORDER BY u.pixel_count DESC, u.pixel_count_alltime DESC, u.id ASC")
            .bind("fid", fid)
            .mapToMap()
            .list());
    }

    /** Player placements per day, Polish time. */
    public List<Map<String, Object>> getStatsPixelsPerDay() {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT to_char((time AT TIME ZONE current_setting('TimeZone')) AT TIME ZONE 'Europe/Warsaw', 'YYYY-MM-DD') AS day, " +
                "COUNT(*) AS pixels FROM pixels " +
                "WHERE who IS NOT NULL AND NOT mod_action AND NOT rollback_action AND NOT undo_action " +
                "GROUP BY 1 ORDER BY 1")
            .mapToMap()
            .list());
    }

    /** Moves pixel history onto a re-ordered palette (see util.PaletteRemapper). */
    public void remapPixelColors(int[] map) {
        space.pxls.util.PaletteRemapper.applyToDatabase(map, jdbi);
    }

    /**
     * Delete all expired sessions from the database.
     */
    public void clearExpiredSessions() {
        var now = Instant.now();
        // PLVTuber: `expiry` is the access token's expiry (10 minutes with login.plvtuber.pl),
        // not the session's. A session with a refresh token stays usable after it, so deleting
        // on `expiry` alone dropped every player idle for 10 minutes from the database, and the
        // next backend restart (any deploy) logged them out. Keep those until the refresh token
        // itself would have lapsed (30 days unused at login.plvtuber.pl).
        var refreshCutoff = now.minus(Duration.ofDays(30));
        jdbi.withHandle(handle -> 
            handle.createUpdate(
                    "DELETE FROM sessions WHERE expiry < :now " +
                    "AND (refresh IS NULL OR expiry < :refreshCutoff)"
                )
                .bind("now", now)
                .bind("refreshCutoff", refreshCutoff)
                .execute()
        );
    }

    // --- PLVTuber: reports in the mod panel ---------------------------------------------

    /**
     * Records that two accounts used the same IP on a day (Polish date).
     * @return How many different days the pair has been seen together, and whether this
     *         call added a new day.
     */
    public IpPairDays recordIpPairDay(int one, int other, java.time.LocalDate day) {
        int a = Math.min(one, other);
        int b = Math.max(one, other);
        return jdbi.withHandle(handle -> {
            boolean added = handle.createUpdate("INSERT INTO ip_pair_days (a, b, day) VALUES (:a, :b, :day) ON CONFLICT DO NOTHING")
                    .bind("a", a)
                    .bind("b", b)
                    .bind("day", day)
                    .execute() > 0;
            int days = handle.createQuery("SELECT COUNT(*) FROM ip_pair_days WHERE a = :a AND b = :b")
                    .bind("a", a)
                    .bind("b", b)
                    .mapTo(Integer.class)
                    .one();
            return new IpPairDays(days, added);
        });
    }

    public static class IpPairDays {
        public final int days;
        public final boolean newDay;

        IpPairDays(int days, boolean newDay) {
            this.days = days;
            this.newDay = newDay;
        }
    }

    /**
     * Pixels placed by players in the last {@code seconds}, per account, in time order. Mod,
     * rollback and undo actions are left out.
     */
    public Map<Integer, List<space.pxls.user.LockstepDetector.Px>> getRecentPlayerPixels(long seconds) {
        Map<Integer, List<space.pxls.user.LockstepDetector.Px>> result = new HashMap<>();
        jdbi.useHandle(handle -> handle.createQuery(
                "SELECT who, (EXTRACT(EPOCH FROM time) * 1000)::BIGINT AS ms, x, y FROM pixels" +
                " WHERE time > NOW() - make_interval(secs => :secs) AND who IS NOT NULL" +
                " AND NOT mod_action AND NOT rollback_action AND NOT undo_action ORDER BY time")
                .bind("secs", (double) seconds)
                .map((rs, ctx) -> new SimpleEntry<>(rs.getInt("who"),
                        new space.pxls.user.LockstepDetector.Px(rs.getLong("ms"), rs.getInt("x"), rs.getInt("y"))))
                .forEach(e -> result.computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>()).add(e.getValue())));
        return result;
    }

    /** Records a timing verdict for a pair today. @return false if it was already recorded. */
    public boolean recordLockstepPairDay(int one, int other, java.time.LocalDate day, String verdict) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "INSERT INTO lockstep_pair_days (a, b, day, verdict) VALUES (:a, :b, :day, :verdict) ON CONFLICT DO NOTHING")
                .bind("a", Math.min(one, other))
                .bind("b", Math.max(one, other))
                .bind("day", day)
                .bind("verdict", verdict)
                .execute() > 0);
    }

    /** Every pair of accounts ever seen on the same IP, as {a, b} with a < b. */
    public List<int[]> getIpPairs() {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT DISTINCT a, b FROM ip_pair_days")
                .map((rs, ctx) -> new int[]{rs.getInt("a"), rs.getInt("b")})
                .list());
    }

    /**
     * Adds a note to the newest open IP-match report about the two accounts.
     * @return the report's id, or null when there is no such open report
     */
    public Integer appendToOpenIpMatchReport(int one, int other, String note) {
        IpPairReports found = getIpPairReports(one, other);
        if (found.openReport == null) return null;
        appendToIpMatchReport(found.openReport, note, null);
        return found.openReport;
    }

    /**
     * Adds a note to an IP-match report and raises its day count to {@code ipDays} (when
     * given and higher), so the panel shows how often the pair keeps meeting.
     */
    public void appendToIpMatchReport(int report, String note, Integer ipDays) {
        jdbi.useHandle(handle -> handle.createUpdate(
                "UPDATE reports SET message = message || ' ' || :note," +
                " ip_days = GREATEST(ip_days, COALESCE(:days, ip_days)) WHERE id = :id")
                .bind("note", note)
                .bind("days", ipDays)
                .bind("id", report)
                .execute());
    }

    /** The same-IP reports about a pair of accounts: the newest open one and newest closed one. */
    public IpPairReports getIpPairReports(int one, int other) {
        return jdbi.withHandle(handle -> {
            Integer open = null, closed = null;
            for (Map.Entry<Integer, Boolean> e : handle.createQuery(
                    "SELECT r.id, r.closed FROM ip_report_pairs p JOIN reports r ON r.id = p.report" +
                    " WHERE p.a = :a AND p.b = :b ORDER BY r.time DESC")
                    .bind("a", Math.min(one, other))
                    .bind("b", Math.max(one, other))
                    .map((rs, ctx) -> new SimpleEntry<>(rs.getInt("id"), rs.getBoolean("closed")))
                    .list()) {
                if (e.getValue()) { if (closed == null) closed = e.getKey(); }
                else if (open == null) open = e.getKey();
            }
            return new IpPairReports(open, closed);
        });
    }

    public static class IpPairReports {
        /** Newest open report about the pair, or null. */
        public final Integer openReport;
        /** Newest closed report about the pair, or null. */
        public final Integer closedReport;

        IpPairReports(Integer openReport, Integer closedReport) {
            this.openReport = openReport;
            this.closedReport = closedReport;
        }
    }

    /** Short codes of the IPs (an IPv6 /64 as one) both accounts have used. */
    public List<String> getSharedIpCodes(int one, int other) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "WITH a AS (SELECT ip FROM ip_log WHERE \"user\" = :one" +
                "           UNION SELECT signup_ip FROM users WHERE id = :one AND signup_ip IS NOT NULL" +
                "           UNION SELECT last_ip FROM users WHERE id = :one AND last_ip IS NOT NULL)," +
                " b AS (SELECT ip FROM ip_log WHERE \"user\" = :other" +
                "           UNION SELECT signup_ip FROM users WHERE id = :other AND signup_ip IS NOT NULL" +
                "           UNION SELECT last_ip FROM users WHERE id = :other AND last_ip IS NOT NULL)" +
                " SELECT DISTINCT plvtuber_ip_code(a.ip) FROM a JOIN b ON plvtuber_ip_group(a.ip) = plvtuber_ip_group(b.ip)")
                .bind("one", one)
                .bind("other", other)
                .mapTo(String.class)
                .list());
    }

    /** For each account seen on the same IP as {@code who}: on how many days. */
    public Map<Integer, Integer> getIpPairDays(int who) {
        Map<Integer, Integer> result = new HashMap<>();
        jdbi.useHandle(handle -> handle.createQuery(
                "SELECT CASE WHEN a = :who THEN b ELSE a END AS other, COUNT(*) AS days" +
                " FROM ip_pair_days WHERE a = :who OR b = :who GROUP BY 1")
                .bind("who", who)
                .map((rs, ctx) -> new SimpleEntry<>(rs.getInt("other"), rs.getInt("days")))
                .forEach(e -> result.put(e.getKey(), e.getValue())));
        return result;
    }

    /**
     * An automatic IP-match report, with the most days any listed pair has been seen
     * together. {@code others} are the accounts it links to the reported one.
     */
    public Integer insertIpMatchReport(int reported, String message, int ipDays, Collection<Integer> others) {
        return jdbi.inTransaction(handle -> {
            int id = handle.createUpdate("INSERT INTO reports (who, pixel_id, x, y, message, reported, time, ip_days)" +
                    " VALUES (0, 0, 0, 0, :message, :reported, (SELECT EXTRACT(EPOCH FROM NOW())), :days)")
                    .bind("message", message)
                    .bind("reported", reported)
                    .bind("days", ipDays)
                    .executeAndReturnGeneratedKeys("id")
                    .mapTo(Integer.TYPE)
                    .first();
            for (int other : others) {
                handle.createUpdate("INSERT INTO ip_report_pairs (report, a, b) VALUES (:id, :a, :b) ON CONFLICT DO NOTHING")
                        .bind("id", id)
                        .bind("a", Math.min(reported, other))
                        .bind("b", Math.max(reported, other))
                        .execute();
            }
            return id;
        });
    }

    private final java.util.concurrent.ConcurrentHashMap<String, String> ipCodeCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The short code staff see instead of an IP: plvtuber_ip_code in SQL (first 8 hex digits of
     * MD5(secret + IP group), an IPv6 /64 counting as one IP). Computed by Postgres so it always
     * matches the codes in SQL lists, the scripts and IP bans.
     */
    public String ipCode(String ip) {
        if (ip == null) return null;
        String cached = ipCodeCache.get(ip);
        if (cached != null) return cached;
        String code;
        try {
            code = jdbi.withHandle(handle -> handle.createQuery("SELECT plvtuber_ip_code(CAST(:ip AS INET))")
                    .bind("ip", ip)
                    .mapTo(String.class)
                    .one());
        } catch (org.jdbi.v3.core.statement.UnableToExecuteStatementException e) {
            return "????????";
        }
        if (ipCodeCache.size() > 20_000) ipCodeCache.clear();
        ipCodeCache.put(ip, code);
        return code;
    }

    /**
     * Canvas, chat and server (IP match) reports in one list, newest first.
     * @param closed Whether to list closed reports instead of open ones.
     * @param limit The most rows to return.
     */
    public List<DBStaffReport> getStaffReports(boolean closed, int limit) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT * FROM (" +
                "  SELECT CASE WHEN r.who = 0 THEN 'system' ELSE 'canvas' END AS kind, r.id, r.time," +
                "         r.who AS reporter_id, r.reported AS reported_id, r.x, r.y, r.pixel_id," +
                "         CAST(p.color AS INT) AS pixel_color, CAST(EXTRACT(EPOCH FROM p.time) AS BIGINT) AS pixel_time," +
                "         p.most_recent AS pixel_current, r.message, CAST(NULL AS TEXT) AS chat_message," +
                "         CAST(NULL AS BIGINT) AS chat_message_id, r.claimed_by, r.closed, r.closed_by, r.closed_at, r.resolution, r.ip_days," +
                "         r.outcome, r.reply" +
                "  FROM reports r LEFT JOIN pixels p ON r.pixel_id <> 0 AND p.id = r.pixel_id" +
                "  UNION ALL" +
                "  SELECT 'chat', c.id, c.time, c.initiator, c.target, NULL, NULL, NULL, NULL, NULL, NULL," +
                "         c.report_message, m.content, c.cmid, c.claimed_by, c.closed, c.closed_by, c.closed_at, c.resolution, NULL," +
                "         c.outcome, c.reply" +
                "  FROM chat_reports c LEFT JOIN chat_messages m ON m.id = c.cmid" +
                ") all_reports WHERE closed = :closed ORDER BY time DESC NULLS LAST, id DESC LIMIT :limit")
                .bind("closed", closed)
                .bind("limit", limit)
                .map(new DBStaffReport.Mapper())
                .list());
    }

    /** Open canvas, chat and server reports together. */
    public int countOpenReports() {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT (SELECT COUNT(*) FROM reports WHERE NOT closed) + (SELECT COUNT(*) FROM chat_reports WHERE NOT closed)")
                .mapTo(Integer.class)
                .one());
    }

    private static String reportTable(String kind) {
        switch (kind) {
            case "canvas":
            case "system":
                return "reports";
            case "chat":
                return "chat_reports";
            default:
                throw new IllegalArgumentException("Unknown report kind " + kind);
        }
    }

    /**
     * Claims a report for a staff member, or releases it (claimer 0).
     * @return Whether the report exists.
     */
    public boolean setReportClaim(String kind, int id, int claimer) {
        return jdbi.withHandle(handle -> handle.createUpdate("UPDATE " + reportTable(kind) + " SET claimed_by = :claimer WHERE id = :id")
                .bind("claimer", claimer)
                .bind("id", id)
                .execute()) > 0;
    }

    /**
     * Closes a report with a note on what was done. An unclaimed report becomes claimed by
     * whoever closes it. {@code outcome} and {@code reply} are what the reporter is told
     * (null for server reports); with an outcome the reporter gets a notice until they
     * dismiss it.
     * @return Whether the report exists.
     */
    public boolean closeReport(String kind, int id, int closer, String resolution, String outcome, String reply) {
        return jdbi.withHandle(handle -> handle.createUpdate("UPDATE " + reportTable(kind) +
                " SET closed = true, closed_by = :closer, closed_at = EXTRACT(EPOCH FROM NOW())," +
                " resolution = :resolution, outcome = :outcome, reply = :reply, reply_seen = :seen," +
                " claimed_by = CASE WHEN claimed_by = 0 THEN :closer ELSE claimed_by END" +
                " WHERE id = :id")
                .bind("closer", closer)
                .bind("resolution", resolution)
                .bind("outcome", outcome)
                .bind("reply", reply)
                .bind("seen", outcome == null)
                .bind("id", id)
                .execute()) > 0;
    }

    /**
     * Opens a closed report again. The earlier note stays, so the history of what was
     * tried is not lost; the answer to the reporter is withdrawn until it is closed again.
     * @return Whether the report exists.
     */
    public boolean reopenReport(String kind, int id) {
        return jdbi.withHandle(handle -> handle.createUpdate("UPDATE " + reportTable(kind) +
                " SET closed = false, closed_by = NULL, closed_at = NULL, outcome = NULL, reply = NULL, reply_seen = true" +
                " WHERE id = :id")
                .bind("id", id)
                .execute()) > 0;
    }

    /** Who filed a report: 0 for server reports or when the report does not exist. */
    public int getReporter(String kind, int id) {
        String column = "chat".equals(kind) ? "initiator" : "who";
        return jdbi.withHandle(handle -> handle.createQuery("SELECT " + column + " FROM " + reportTable(kind) + " WHERE id = :id")
                .bind("id", id)
                .mapTo(Integer.class)
                .findOne()
                .orElse(0));
    }

    private static final String WARNING_SQL =
        "SELECT w.*, u.username, i.username AS issued_by_name, b.username AS withdrawn_by_name FROM warnings w" +
        " JOIN users u ON u.id = w.uid LEFT JOIN users i ON i.id = w.issued_by LEFT JOIN users b ON b.id = w.withdrawn_by";

    /** PLVTuber: stores a warning for a player. @return its ID. */
    public int createWarning(int uid, String rule, String ruleLabel, String message, int issuedBy) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "INSERT INTO warnings (uid, rule, rule_label, message, issued_by, issued_at)" +
                " VALUES (:uid, :rule, :label, :message, :by, EXTRACT(EPOCH FROM NOW()))")
                .bind("uid", uid)
                .bind("rule", rule)
                .bind("label", ruleLabel)
                .bind("message", message)
                .bind("by", issuedBy)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Integer.class)
                .one());
    }

    public Optional<DBWarning> getWarning(int id) {
        return jdbi.withHandle(handle -> handle.createQuery(WARNING_SQL + " WHERE w.id = :id")
                .bind("id", id)
                .map(new DBWarning.Mapper())
                .findOne());
    }

    /** All warnings of one player, newest first, withdrawn ones included. */
    public List<DBWarning> getWarnings(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(WARNING_SQL + " WHERE w.uid = :uid ORDER BY w.id DESC")
                .bind("uid", uid)
                .map(new DBWarning.Mapper())
                .list());
    }

    /** The newest warnings across all players. */
    public List<DBWarning> getRecentWarnings(int limit) {
        return jdbi.withHandle(handle -> handle.createQuery(WARNING_SQL + " ORDER BY w.id DESC LIMIT :limit")
                .bind("limit", limit)
                .map(new DBWarning.Mapper())
                .list());
    }

    /** Warnings the player still has to confirm, oldest first. */
    public List<DBWarning> getUnseenWarnings(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(
                WARNING_SQL + " WHERE w.uid = :uid AND w.seen_at IS NULL AND w.withdrawn_at IS NULL ORDER BY w.id")
                .bind("uid", uid)
                .map(new DBWarning.Mapper())
                .list());
    }

    /** The player confirmed one of their warnings. @return false when there was nothing to confirm. */
    public boolean markWarningSeen(int uid, int id) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "UPDATE warnings SET seen_at = EXTRACT(EPOCH FROM NOW())" +
                " WHERE id = :id AND uid = :uid AND seen_at IS NULL AND withdrawn_at IS NULL")
                .bind("id", id)
                .bind("uid", uid)
                .execute()) > 0;
    }

    /** Staff took a warning back. @return false when it does not exist or already was. */
    public boolean withdrawWarning(int id, int staff) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "UPDATE warnings SET withdrawn_at = EXTRACT(EPOCH FROM NOW()), withdrawn_by = :staff" +
                " WHERE id = :id AND withdrawn_at IS NULL")
                .bind("id", id)
                .bind("staff", staff)
                .execute()) > 0;
    }

    private static final String REPORT_FEEDBACK_SQL =
        "SELECT * FROM (" +
        "  SELECT 'canvas' AS kind, r.id, r.time, r.x, r.y, CAST(NULL AS BIGINT) AS chat_message_id," +
        "         CAST(NULL AS TEXT) AS chat_message, r.message, r.outcome, r.reply, r.closed_at, r.reply_seen" +
        "  FROM reports r WHERE r.who = :uid AND r.who <> 0 AND r.closed AND r.outcome IS NOT NULL" +
        "  UNION ALL" +
        "  SELECT 'chat', c.id, c.time, NULL, NULL, c.cmid, m.content, c.report_message, c.outcome, c.reply, c.closed_at, c.reply_seen" +
        "  FROM chat_reports c LEFT JOIN chat_messages m ON m.id = c.cmid" +
        "  WHERE c.initiator = :uid AND c.closed AND c.outcome IS NOT NULL" +
        ") answered";

    /** Answers to the player's reports they have not dismissed yet, oldest first. */
    public List<DBReportFeedback> getUnseenReportFeedback(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(REPORT_FEEDBACK_SQL + " WHERE NOT reply_seen ORDER BY closed_at, id")
                .bind("uid", uid)
                .map(new DBReportFeedback.Mapper())
                .list());
    }

    /** The answer to one report, if the player filed it and it has one. */
    public Optional<DBReportFeedback> getReportFeedback(int uid, String kind, int id) {
        return jdbi.withHandle(handle -> handle.createQuery(REPORT_FEEDBACK_SQL + " WHERE kind = :kind AND id = :id")
                .bind("uid", uid)
                .bind("kind", kind)
                .bind("id", id)
                .map(new DBReportFeedback.Mapper())
                .findOne());
    }

    /**
     * The player dismissed the answer to their report (kind null: all of them).
     * @return How many answers were marked.
     */
    public int markReportFeedbackSeen(int uid, String kind, Integer id) {
        return jdbi.withHandle(handle -> {
            int marked = 0;
            for (String table : List.of("reports", "chat_reports")) {
                boolean chat = table.equals("chat_reports");
                if (kind != null && chat != "chat".equals(kind)) continue;
                var update = handle.createUpdate("UPDATE " + table + " SET reply_seen = true WHERE "
                        + (chat ? "initiator" : "who") + " = :uid AND NOT reply_seen"
                        + (kind == null ? "" : " AND id = :id"))
                    .bind("uid", uid);
                if (kind != null) update = update.bind("id", id);
                marked += update.execute();
            }
            return marked;
        });
    }

    /**
     * Every account that shares an IP with the given account (from the IP log and the
     * signup/last IP), the account itself included. IPs come back only as short hashes.
     * @return Account ID to the hashes of the IPs it shares.
     */
    public Map<Integer, List<String>> getIpSharingUsers(int who) {
        Map<Integer, List<String>> result = new HashMap<>();
        jdbi.useHandle(handle -> handle.createQuery(
                "WITH my_ips AS (" +
                "  SELECT ip FROM ip_log WHERE \"user\" = :who" +
                "  UNION SELECT signup_ip FROM users WHERE id = :who AND signup_ip IS NOT NULL" +
                "  UNION SELECT last_ip FROM users WHERE id = :who AND last_ip IS NOT NULL)," +
                " my_groups AS (SELECT DISTINCT plvtuber_ip_group(ip) AS g FROM my_ips)," +
                " others AS (" +
                "  SELECT \"user\" AS id, ip FROM ip_log WHERE plvtuber_ip_group(ip) IN (SELECT g FROM my_groups)" +
                "  UNION SELECT id, signup_ip FROM users WHERE plvtuber_ip_group(signup_ip) IN (SELECT g FROM my_groups)" +
                "  UNION SELECT id, last_ip FROM users WHERE plvtuber_ip_group(last_ip) IN (SELECT g FROM my_groups))" +
                " SELECT DISTINCT id, plvtuber_ip_code(ip) AS ip_hash" +
                " FROM others ORDER BY id")
                .bind("who", who)
                .map((rs, ctx) -> new SimpleEntry<>(rs.getInt("id"), rs.getString("ip_hash")))
                .forEach(e -> result.computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>()).add(e.getValue())));
        return result;
    }

    // --- PLVTuber: staff API tokens ---------------------------------------------------------

    /** A row of api_tokens, without the hash. Times are Unix seconds (0 = none). */
    public static final class ApiToken {
        public final int id;
        public final int uid;
        public final String owner;
        public final String name;
        public final long createdAt;
        public final long expiresAt;
        public final long lastUsedAt;
        public final String lastUsedIp;
        public final long revokedAt;

        ApiToken(ResultSet rs) throws java.sql.SQLException {
            this.id = rs.getInt("id");
            this.uid = rs.getInt("uid");
            this.owner = rs.getString("owner");
            this.name = rs.getString("name");
            this.createdAt = rs.getLong("created_s");
            this.expiresAt = rs.getLong("expires_s");
            this.lastUsedAt = rs.getLong("last_used_s");
            this.lastUsedIp = rs.getString("last_used_ip");
            this.revokedAt = rs.getLong("revoked_s");
        }
    }

    private static final String API_TOKEN_COLUMNS =
        "t.id, t.uid, u.username AS owner, t.name, t.last_used_ip," +
        " COALESCE(EXTRACT(EPOCH FROM t.created_at), 0)::BIGINT AS created_s," +
        " COALESCE(EXTRACT(EPOCH FROM t.expires_at), 0)::BIGINT AS expires_s," +
        " COALESCE(EXTRACT(EPOCH FROM t.last_used_at), 0)::BIGINT AS last_used_s," +
        " COALESCE(EXTRACT(EPOCH FROM t.revoked_at), 0)::BIGINT AS revoked_s" +
        " FROM api_tokens t JOIN users u ON u.id = t.uid";

    /**
     * @param days days until it stops working, 0 = never
     * @return the new token's id
     */
    public int createApiToken(int uid, String name, String tokenHash, int days) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "INSERT INTO api_tokens (uid, name, token_hash, expires_at)" +
                " VALUES (:uid, :name, :hash, CASE WHEN :days > 0 THEN NOW() + :days * INTERVAL '1 day' ELSE NULL END)" +
                " RETURNING id")
            .bind("uid", uid)
            .bind("name", name)
            .bind("hash", tokenHash)
            .bind("days", days)
            .mapTo(Integer.class)
            .one());
    }

    /** The token with this hash if it still works (not revoked, not expired). */
    public Optional<ApiToken> findActiveApiToken(String tokenHash) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT " + API_TOKEN_COLUMNS +
                " WHERE t.token_hash = :hash AND t.revoked_at IS NULL" +
                " AND (t.expires_at IS NULL OR t.expires_at > NOW())")
            .bind("hash", tokenHash)
            .map((rs, ctx) -> new ApiToken(rs))
            .findOne());
    }

    /** Records a use; ipCode is the short keyed code staff see, never the raw IP. */
    public void touchApiToken(int id, String ipCode) {
        jdbi.useHandle(handle -> handle.createUpdate("UPDATE api_tokens SET last_used_at = NOW(), last_used_ip = :ip WHERE id = :id")
            .bind("id", id)
            .bind("ip", ipCode)
            .execute());
    }

    /** Tokens of one user (uid > 0) or of everyone (uid <= 0), newest first. */
    public List<ApiToken> listApiTokens(int uid, boolean includeInactive) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT " + API_TOKEN_COLUMNS +
                " WHERE (:uid <= 0 OR t.uid = :uid)" +
                (includeInactive ? "" : " AND t.revoked_at IS NULL AND (t.expires_at IS NULL OR t.expires_at > NOW())") +
                " ORDER BY t.created_at DESC LIMIT 200")
            .bind("uid", uid)
            .map((rs, ctx) -> new ApiToken(rs))
            .list());
    }

    public int countActiveApiTokens(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT COUNT(*) FROM api_tokens WHERE uid = :uid AND revoked_at IS NULL" +
                " AND (expires_at IS NULL OR expires_at > NOW())")
            .bind("uid", uid)
            .mapTo(Integer.class)
            .one());
    }

    public Optional<ApiToken> getApiToken(int id) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT " + API_TOKEN_COLUMNS + " WHERE t.id = :id")
            .bind("id", id)
            .map((rs, ctx) -> new ApiToken(rs))
            .findOne());
    }

    /** @return true when the token was active and is now revoked */
    public boolean revokeApiToken(int id) {
        return jdbi.withHandle(handle -> handle.createUpdate("UPDATE api_tokens SET revoked_at = NOW() WHERE id = :id AND revoked_at IS NULL")
            .bind("id", id)
            .execute()) > 0;
    }

    /** Admin log line for a request made with an API token (channel pxlsApi, acting user kept). */
    public void insertApiAdminLog(int who, String message) {
        jdbi.useHandle(handle -> handle.createUpdate("INSERT INTO admin_log (channel, level, message, time, userid) VALUES ('pxlsApi', 200, :message, (SELECT EXTRACT(EPOCH FROM NOW())), :who)")
            .bind("who", who)
            .bind("message", message)
            .execute());
    }

    // --- PLVTuber: IP bans ------------------------------------------------------------------

    /** The keyed short code of an IP, as staff see it (see {@link #ipCode} and plvtuber_ip_code). */
    private static final String IP_CODE_SQL = "plvtuber_ip_code(%s)";

    public static final class IpBan {
        public final int id;
        public final String code;
        public final String reason;
        public final int createdById;
        public final String createdBy;
        public final long createdAt;
        public final long expiresAt;
        public final String liftedBy;
        public final long liftedAt;
        public final List<String> caught;

        IpBan(ResultSet rs) throws java.sql.SQLException {
            this.id = rs.getInt("id");
            this.code = rs.getString("code");
            this.reason = rs.getString("reason");
            this.createdById = rs.getInt("created_by");
            this.createdBy = rs.getString("created_by_name");
            this.createdAt = rs.getLong("created_s");
            this.expiresAt = rs.getLong("expires_s");
            this.liftedBy = rs.getString("lifted_by_name");
            this.liftedAt = rs.getLong("lifted_s");
            java.sql.Array names = rs.getArray("caught");
            this.caught = names == null ? List.of() : List.of((String[]) names.getArray());
        }

        /** Not lifted and not past its end. */
        public boolean isActive() {
            return liftedAt == 0 && (expiresAt == 0 || expiresAt * 1000L > System.currentTimeMillis());
        }
    }

    private static final String IP_BAN_COLUMNS =
        "b.id, b.code, b.reason, b.created_by, cu.username AS created_by_name, lu.username AS lifted_by_name," +
        " COALESCE(EXTRACT(EPOCH FROM b.created_at), 0)::BIGINT AS created_s," +
        " COALESCE(EXTRACT(EPOCH FROM b.expires_at), 0)::BIGINT AS expires_s," +
        " COALESCE(EXTRACT(EPOCH FROM b.lifted_at), 0)::BIGINT AS lifted_s," +
        " ARRAY(SELECT hu.username FROM ip_ban_hits h JOIN users hu ON hu.id = h.uid WHERE h.ban_id = b.id ORDER BY h.at) AS caught" +
        " FROM ip_bans b LEFT JOIN users cu ON cu.id = b.created_by LEFT JOIN users lu ON lu.id = b.lifted_by";

    /** The active ban on this IP, if any (the one that lasts longest). */
    public Optional<IpBan> findActiveIpBan(String ip) {
        try {
            return jdbi.withHandle(handle -> handle.createQuery(
                    "SELECT " + IP_BAN_COLUMNS +
                    " WHERE b.code = " + String.format(IP_CODE_SQL, "CAST(:ip AS INET)") +
                    " AND b.lifted_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > NOW())" +
                    " ORDER BY b.expires_at DESC NULLS FIRST LIMIT 1")
                .bind("ip", ip)
                .map((rs, ctx) -> new IpBan(rs))
                .findOne());
        } catch (org.jdbi.v3.core.statement.UnableToExecuteStatementException e) {
            // not a valid address (should not happen, IPReader gives one)
            return Optional.empty();
        }
    }

    /** Active bans first, then those that ended in the last 30 days. */
    public List<IpBan> listIpBans() {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT " + IP_BAN_COLUMNS +
                " WHERE b.lifted_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > NOW())" +
                "    OR COALESCE(b.lifted_at, b.expires_at) > NOW() - INTERVAL '30 days'" +
                " ORDER BY (b.lifted_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > NOW())) DESC, b.created_at DESC" +
                " LIMIT 200")
            .map((rs, ctx) -> new IpBan(rs))
            .list());
    }

    /** Player accounts (not staff) that ever used an IP with this code, oldest first. */
    public List<String> accountsOnIpCode(String code) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT u.username FROM users u WHERE u.id IN (" +
                "  SELECT \"user\" FROM ip_log WHERE " + String.format(IP_CODE_SQL, "ip") + " = :code" +
                "  UNION SELECT id FROM users WHERE signup_ip IS NOT NULL AND " + String.format(IP_CODE_SQL, "signup_ip") + " = :code" +
                "  UNION SELECT id FROM users WHERE last_ip IS NOT NULL AND " + String.format(IP_CODE_SQL, "last_ip") + " = :code)" +
                " ORDER BY u.signup_time")
            .bind("code", code)
            .mapTo(String.class)
            .list());
    }

    /**
     * @param days days until it ends, 0 = until lifted
     * @return the new ban's id
     */
    public int createIpBan(String code, String reason, int createdBy, int days) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "INSERT INTO ip_bans (code, reason, created_by, expires_at)" +
                " VALUES (:code, :reason, :by, CASE WHEN :days > 0 THEN NOW() + :days * INTERVAL '1 day' ELSE NULL END)" +
                " RETURNING id")
            .bind("code", code)
            .bind("reason", reason)
            .bind("by", createdBy)
            .bind("days", days)
            .mapTo(Integer.class)
            .one());
    }

    public Optional<IpBan> getIpBan(int id) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT " + IP_BAN_COLUMNS + " WHERE b.id = :id")
            .bind("id", id)
            .map((rs, ctx) -> new IpBan(rs))
            .findOne());
    }

    /** @return whether an active ban was lifted */
    public boolean liftIpBan(int id, int liftedBy) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "UPDATE ip_bans SET lifted_at = NOW(), lifted_by = :by WHERE id = :id AND lifted_at IS NULL")
            .bind("id", id)
            .bind("by", liftedBy)
            .execute()) > 0;
    }

    /** @return true the first time this ban catches this account */
    public boolean recordIpBanHit(int banId, int uid) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "INSERT INTO ip_ban_hits (ban_id, uid) VALUES (:ban, :uid) ON CONFLICT DO NOTHING")
            .bind("ban", banId)
            .bind("uid", uid)
            .execute()) > 0;
    }

    // --- PLVTuber: public templates ------------------------------------------------------------

    /** A row of public_templates without the image bytes. Times are Unix seconds (0 = none). */
    public static final class PublicTemplate {
        public final int id;
        public final String code;
        public final int uid;
        public final String author;
        public final String title;
        public final int imageWidth;
        public final int imageHeight;
        public final int x;
        public final int y;
        public final int width;
        public final String convertMode;
        public final String style;
        /** made from the canvas by the server (snapshot), not an uploaded image */
        public final boolean fromCanvas;
        public final String status;
        public final String reason;
        public final String reviewedBy;
        public final long reviewedAt;
        public final long createdAt;
        public final long updatedAt;

        PublicTemplate(ResultSet rs) throws SQLException {
            this.id = rs.getInt("id");
            this.code = rs.getString("code");
            this.uid = rs.getInt("uid");
            this.author = rs.getString("author");
            this.title = rs.getString("title");
            this.imageWidth = rs.getInt("image_w");
            this.imageHeight = rs.getInt("image_h");
            this.x = rs.getInt("x");
            this.y = rs.getInt("y");
            this.width = rs.getInt("width");
            this.convertMode = rs.getString("convert_mode");
            this.style = rs.getString("style");
            this.fromCanvas = rs.getBoolean("from_canvas");
            this.status = rs.getString("status");
            this.reason = rs.getString("reason");
            this.reviewedBy = rs.getString("reviewed_by_name");
            this.reviewedAt = rs.getLong("reviewed_s");
            this.createdAt = rs.getLong("created_s");
            this.updatedAt = rs.getLong("updated_s");
        }
    }

    private static final String PUBLIC_TEMPLATE_COLUMNS =
        "t.id, t.code, t.uid, u.username AS author," +
        " t.title, t.image_w, t.image_h, t.x, t.y, t.width, t.convert_mode, t.style, t.from_canvas, t.status, t.reason," +
        " ru.username AS reviewed_by_name," +
        " COALESCE(EXTRACT(EPOCH FROM t.reviewed_at), 0)::BIGINT AS reviewed_s," +
        " COALESCE(EXTRACT(EPOCH FROM t.created_at), 0)::BIGINT AS created_s," +
        " COALESCE(EXTRACT(EPOCH FROM t.updated_at), 0)::BIGINT AS updated_s" +
        " FROM public_templates t JOIN users u ON u.id = t.uid" +
        " LEFT JOIN users ru ON ru.id = t.reviewed_by";

    /** Templates with this status, newest first (hidden: most recently taken down first). */
    public List<PublicTemplate> listPublicTemplates(String status, int limit) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT " + PUBLIC_TEMPLATE_COLUMNS + " WHERE t.status = :status" +
                " ORDER BY COALESCE(t.reviewed_at, t.created_at) DESC, t.id DESC LIMIT :limit")
            .bind("status", status)
            .bind("limit", limit)
            .map((rs, ctx) -> new PublicTemplate(rs))
            .list());
    }

    /** Everything one player published, newest first. */
    public List<PublicTemplate> listPublicTemplatesOf(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT " + PUBLIC_TEMPLATE_COLUMNS + " WHERE t.uid = :uid ORDER BY t.created_at DESC, t.id DESC")
            .bind("uid", uid)
            .map((rs, ctx) -> new PublicTemplate(rs))
            .list());
    }

    public Optional<PublicTemplate> getPublicTemplate(int id) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT " + PUBLIC_TEMPLATE_COLUMNS + " WHERE t.id = :id")
            .bind("id", id)
            .map((rs, ctx) -> new PublicTemplate(rs))
            .findOne());
    }

    /** By the random code in its link. */
    public Optional<PublicTemplate> getPublicTemplateByCode(String code) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT " + PUBLIC_TEMPLATE_COLUMNS + " WHERE t.code = :code")
            .bind("code", code)
            .map((rs, ctx) -> new PublicTemplate(rs))
            .findOne());
    }

    public Optional<byte[]> getPublicTemplateImage(int id) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT image FROM public_templates WHERE id = :id")
            .bind("id", id)
            .mapTo(byte[].class)
            .findOne());
    }

    /** How many links this player has that still work. */
    public int countActivePublicTemplatesOf(int uid) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "SELECT COUNT(*)::INT FROM public_templates WHERE uid = :uid AND status = 'active'")
            .bind("uid", uid)
            .mapTo(Integer.class)
            .one());
    }

    public int countPublicTemplates(String status) {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT COUNT(*)::INT FROM public_templates WHERE status = :status")
            .bind("status", status)
            .mapTo(Integer.class)
            .one());
    }

    /** @return the new template's id (its link works at once) */
    public int createPublicTemplate(String code, int uid, String title, byte[] png, int imageW, int imageH,
                                    int x, int y, int width, String convertMode, String style) {
        return createPublicTemplate(code, uid, title, png, imageW, imageH, x, y, width, convertMode, style, false);
    }

    /** @param fromCanvas the server made the image from the canvas (a snapshot) */
    public int createPublicTemplate(String code, int uid, String title, byte[] png, int imageW, int imageH,
                                    int x, int y, int width, String convertMode, String style, boolean fromCanvas) {
        return jdbi.withHandle(handle -> handle.createQuery(
                "INSERT INTO public_templates (code, uid, title, image, image_w, image_h, x, y, width, convert_mode, style, from_canvas)" +
                " VALUES (:code, :uid, :title, :image, :iw, :ih, :x, :y, :width, :convert, :style, :fromCanvas) RETURNING id")
            .bind("style", style)
            .bind("fromCanvas", fromCanvas)
            .bind("code", code)
            .bind("uid", uid)
            .bind("title", title)
            .bind("image", png)
            .bind("iw", imageW)
            .bind("ih", imageH)
            .bind("x", x)
            .bind("y", y)
            .bind("width", width)
            .bind("convert", convertMode)
            .mapTo(Integer.class)
            .one());
    }

    /** Position and size only (the author moved their template); the image and title stay. */
    public boolean movePublicTemplate(int id, int x, int y, int width, String style) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "UPDATE public_templates SET x = :x, y = :y, width = :width, style = :style, updated_at = NOW() WHERE id = :id")
            .bind("style", style)
            .bind("id", id)
            .bind("x", x)
            .bind("y", y)
            .bind("width", width)
            .execute()) > 0;
    }

    /**
     * Staff take a link down (active -> hidden) or bring it back (hidden -> active).
     * @return false when the template is not in {@code from} any more (someone else acted first)
     */
    public boolean setPublicTemplateStatus(int id, String from, String to, Integer reviewedBy, String reason) {
        return jdbi.withHandle(handle -> handle.createUpdate(
                "UPDATE public_templates SET status = :to, reason = :reason, reviewed_by = :by, reviewed_at = NOW()," +
                " updated_at = NOW() WHERE id = :id AND status = :from")
            .bind("id", id)
            .bind("from", from)
            .bind("to", to)
            .bind("by", reviewedBy)
            .bind("reason", reason)
            .execute()) > 0;
    }

    public boolean deletePublicTemplate(int id) {
        return jdbi.withHandle(handle -> handle.createUpdate("DELETE FROM public_templates WHERE id = :id")
            .bind("id", id)
            .execute()) > 0;
    }
}
