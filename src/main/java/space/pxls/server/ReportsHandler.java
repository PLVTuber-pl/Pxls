package space.pxls.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.form.FormData;
import io.undertow.server.handlers.form.FormDataParser;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.DBStaffReport;
import space.pxls.palette.Color;
import space.pxls.server.packets.socket.ServerReportFeedback;
import space.pxls.server.packets.socket.ServerReportFeedbackSeen;
import space.pxls.server.packets.socket.ServerReportUpdated;
import space.pxls.user.User;
import space.pxls.util.AuthReader;

import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PLVTuber: reports in the mod panel.
 *
 * Players could always report a pixel or a chat message, and Pxls files its own report when
 * an account signs in from an IP another account used, but nothing let staff read them.
 * These endpoints list every report and let a moderator claim, close (with a note on what
 * was done) or reopen one. Changes go out to all staff, so open panels stay in step.
 *
 *   GET  /admin/reports?status=open|closed   (reports.view)
 *   GET  /admin/reports/alts?username=…      (reports.view) accounts sharing an IP, IPs hashed
 *   POST /admin/reports/claim   kind, id, release=1 to let go     (reports.manage)
 *   POST /admin/reports/close   kind, id, resolution, outcome, reply?   (reports.manage)
 *   POST /admin/reports/reopen  kind, id                          (reports.manage)
 *
 * Reporters are answered: closing a player's report needs an outcome (OUTCOMES) and may
 * carry a reply written for the reporter. The resolution stays a staff-only note. The
 * reporter gets a notice right away if online, otherwise the next time they open the
 * canvas, until they dismiss it, and the answer stays in their profile (Zgłoszenia).
 *
 *   POST /reports/seen   kind?, id?   (board.report) the player dismissed an answer; no kind = all
 */
public class ReportsHandler {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 300;
    private static final int MAX_RESOLUTION = 500;
    private static final Set<String> KINDS = Set.of("canvas", "chat", "system");
    /**
     * What a reporter can be told. action: staff acted (ban, cleanup, warning; the reporter is
     * not told which); no_violation: checked, nothing against the rules; duplicate: the case
     * was already handled through another report.
     */
    public static final Set<String> OUTCOMES = Set.of("action", "no_violation", "duplicate");
    private static final int MAX_REPLY = 500;

    // --- responses ----------------------------------------------------------------------

    public static class Person {
        final int id;
        final String name;
        final boolean banned;
        final boolean permaBanned;

        Person(User user) {
            this.id = user.getId();
            this.name = user.getName();
            this.banned = user.isBanned() || user.isShadowBanned();
            this.permaBanned = user.isPermaBanned() || user.isShadowBanned();
        }
    }

    public static class ReportView {
        final String kind;
        final int id;
        final Integer time;
        final Person reporter;
        final Person reported;
        final Integer x;
        final Integer y;
        final Integer pixelId;
        final String pixelColor;
        final Long pixelTime;
        final Boolean pixelCurrent;
        final String message;
        final String chatMessage;
        final Long chatMessageId;
        final Person claimedBy;
        final boolean closed;
        final Person closedBy;
        final Integer closedAt;
        final String resolution;
        final Integer ipDays;
        final String outcome;
        final String reply;

        ReportView(DBStaffReport r, Map<Integer, Person> people) {
            this.kind = r.kind;
            this.id = r.id;
            this.time = r.time;
            this.reporter = people.get(r.reporterId);
            this.reported = people.get(r.reportedId);
            this.x = "canvas".equals(r.kind) ? r.x : null;
            this.y = "canvas".equals(r.kind) ? r.y : null;
            this.pixelId = "canvas".equals(r.kind) ? r.pixelId : null;
            this.pixelColor = colorHex(r.pixelColor);
            this.pixelTime = r.pixelTime;
            this.pixelCurrent = r.pixelCurrent;
            this.message = "system".equals(r.kind) ? maskIps(r.message) : r.message;
            this.chatMessage = r.chatMessage;
            this.chatMessageId = r.chatMessageId;
            this.claimedBy = people.get(r.claimedBy);
            this.closed = r.closed;
            this.closedBy = r.closedBy == null ? null : people.get(r.closedBy);
            this.closedAt = r.closedAt;
            this.resolution = r.resolution;
            this.ipDays = r.ipDays;
            this.outcome = r.outcome;
            this.reply = r.reply;
        }
    }

    public static class ReportList {
        final List<ReportView> reports;
        final int openCount;

        ReportList(List<ReportView> reports, int openCount) {
            this.reports = reports;
            this.openCount = openCount;
        }
    }

    public static class AltAccount {
        final int id;
        final String name;
        final boolean self;
        final long signupTime;
        final int pixels;
        final int pixelsAllTime;
        final boolean banned;
        final boolean permaBanned;
        final List<String> sharedIps;
        /** Different days this account and the checked one used the same IP (counted since 2 Dec 2026). */
        final int daysTogether;

        AltAccount(User user, boolean self, List<String> sharedIps, int daysTogether) {
            this.id = user.getId();
            this.name = user.getName();
            this.self = self;
            this.signupTime = user.getSignupTime() == null ? 0 : user.getSignupTime().getTime();
            this.pixels = user.getPixelCount();
            this.pixelsAllTime = user.getAllTimePixelCount();
            this.banned = user.isBanned() || user.isShadowBanned();
            this.permaBanned = user.isPermaBanned() || user.isShadowBanned();
            this.sharedIps = sharedIps;
            this.daysTogether = daysTogether;
        }
    }

    // --- handlers -------------------------------------------------------------------------

    public void list(HttpServerExchange exchange) {
        if (!exchange.getRequestMethod().equals(Methods.GET)) {
            send(exchange, StatusCodes.METHOD_NOT_ALLOWED, "GET only");
            return;
        }
        boolean closed = "closed".equals(query(exchange, "status"));
        int limit = DEFAULT_LIMIT;
        try {
            String raw = query(exchange, "limit");
            if (raw != null) limit = Math.max(1, Math.min(MAX_LIMIT, Integer.parseInt(raw)));
        } catch (NumberFormatException ignored) {
        }

        List<DBStaffReport> rows = App.getDatabase().getStaffReports(closed, limit);
        Map<Integer, Person> people = new HashMap<>();
        for (DBStaffReport r : rows) {
            remember(people, r.reporterId);
            remember(people, r.reportedId);
            remember(people, r.claimedBy);
            if (r.closedBy != null) remember(people, r.closedBy);
        }
        List<ReportView> views = new ArrayList<>(rows.size());
        for (DBStaffReport r : rows) views.add(new ReportView(r, people));
        sendJson(exchange, new ReportList(views, App.getDatabase().countOpenReports()));
    }

    public void alts(HttpServerExchange exchange) {
        String username = query(exchange, "username");
        User target = username == null ? null : App.getUserManager().getByName(username);
        if (target == null) {
            send(exchange, StatusCodes.NOT_FOUND, "User not found");
            return;
        }
        // Staff are never linked to other accounts, in either direction (as in the automatic
        // reports, UserAuthedTask): a staff account shows only itself, and staff accounts are
        // left out of a player's list. Team accounts share connections with their staff.
        boolean targetIsStaff = target.hasPermission("user.admin");
        Map<Integer, Integer> days = App.getDatabase().getIpPairDays(target.getId());
        List<AltAccount> accounts = new ArrayList<>();
        App.getDatabase().getIpSharingUsers(target.getId()).forEach((id, ips) -> {
            User user = App.getUserManager().getByID(id);
            if (user == null) return;
            boolean self = id == target.getId();
            if (!self && (targetIsStaff || user.hasPermission("user.admin"))) return;
            accounts.add(new AltAccount(user, self, ips, self ? 0 : days.getOrDefault(id, 0)));
        });
        // the account itself first, then the others by signup time
        accounts.sort((a, b) -> a.self != b.self ? (a.self ? -1 : 1) : Long.compare(a.signupTime, b.signupTime));
        sendJson(exchange, accounts);
    }

    public void claim(HttpServerExchange exchange) {
        Target t = target(exchange);
        if (t == null) return;
        boolean release = "1".equals(form(exchange, "release"));
        if (!App.getDatabase().setReportClaim(t.kind, t.id, release ? 0 : t.staff.getId())) {
            send(exchange, StatusCodes.NOT_FOUND, "Report not found");
            return;
        }
        log(t, release ? "released" : "claimed", null);
        updated(exchange, t);
    }

    public void close(HttpServerExchange exchange) {
        Target t = target(exchange);
        if (t == null) return;
        String resolution = form(exchange, "resolution");
        resolution = resolution == null ? "" : resolution.trim();
        if (resolution.isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "A note on what was done is required");
            return;
        }
        if (resolution.length() > MAX_RESOLUTION) resolution = resolution.substring(0, MAX_RESOLUTION);

        // A player's report gets an answer; a server report has nobody to answer.
        int reporter = "system".equals(t.kind) ? 0 : App.getDatabase().getReporter(t.kind, t.id);
        String outcome = null;
        String reply = null;
        if (reporter > 0) {
            outcome = form(exchange, "outcome");
            outcome = outcome == null ? null : outcome.trim();
            if (outcome == null || !OUTCOMES.contains(outcome)) {
                send(exchange, StatusCodes.BAD_REQUEST, "outcome is required for a player's report: one of " + String.join(", ", OUTCOMES));
                return;
            }
            reply = form(exchange, "reply");
            reply = reply == null || reply.isBlank() ? null : reply.trim();
            if (reply != null && reply.length() > MAX_REPLY) {
                send(exchange, StatusCodes.BAD_REQUEST, "The reply is longer than " + MAX_REPLY + " characters");
                return;
            }
        }

        if (!App.getDatabase().closeReport(t.kind, t.id, t.staff.getId(), resolution, outcome, reply)) {
            send(exchange, StatusCodes.NOT_FOUND, "Report not found");
            return;
        }
        log(t, "closed", resolution + (outcome == null ? "" : " [reporter told: " + outcome + (reply == null ? "" : ", \"" + reply + "\"") + "]"));

        // Tell the reporter now if they have the canvas open; otherwise they get it on connect.
        if (reporter > 0) {
            User reporterUser = App.getUserManager().getByID(reporter);
            if (reporterUser != null && !reporterUser.getConnections().isEmpty()) {
                App.getDatabase().getReportFeedback(reporter, t.kind, t.id)
                    .ifPresent(f -> App.getServer().send(reporterUser, new ServerReportFeedback(List.of(f))));
            }
        }
        updated(exchange, t);
    }

    /** The player dismissed the answer to one of their reports (or, without kind, all of them). */
    public void seen(HttpServerExchange exchange) {
        if (!exchange.getRequestMethod().equals(Methods.POST)) {
            send(exchange, StatusCodes.METHOD_NOT_ALLOWED, "POST only");
            return;
        }
        User user = exchange.getAttachment(AuthReader.USER);
        if (user == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Not signed in");
            return;
        }
        String kind = form(exchange, "kind");
        Integer id = null;
        if (kind != null && !kind.isBlank()) {
            if (!"canvas".equals(kind) && !"chat".equals(kind)) {
                send(exchange, StatusCodes.BAD_REQUEST, "kind must be canvas or chat");
                return;
            }
            try {
                id = Integer.parseInt(String.valueOf(form(exchange, "id")).trim());
            } catch (NumberFormatException e) {
                send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
                return;
            }
        } else {
            kind = null;
        }
        int marked = App.getDatabase().markReportFeedbackSeen(user.getId(), kind, id);
        if (marked > 0) App.getServer().send(user, new ServerReportFeedbackSeen(kind, id));
        sendJson(exchange, Map.of("marked", marked));
    }

    public void reopen(HttpServerExchange exchange) {
        Target t = target(exchange);
        if (t == null) return;
        if (!App.getDatabase().reopenReport(t.kind, t.id)) {
            send(exchange, StatusCodes.NOT_FOUND, "Report not found");
            return;
        }
        log(t, "reopened", null);
        updated(exchange, t);
    }

    // --- helpers --------------------------------------------------------------------------

    private static final class Target {
        final String kind;
        final int id;
        final User staff;

        Target(String kind, int id, User staff) {
            this.kind = kind;
            this.id = id;
            this.staff = staff;
        }
    }

    /** The report a POST acts on, or null after answering with an error. */
    private Target target(HttpServerExchange exchange) {
        if (!exchange.getRequestMethod().equals(Methods.POST)) {
            send(exchange, StatusCodes.METHOD_NOT_ALLOWED, "POST only");
            return null;
        }
        User staff = exchange.getAttachment(AuthReader.USER);
        String kind = form(exchange, "kind");
        String rawId = form(exchange, "id");
        if (staff == null || kind == null || !KINDS.contains(kind) || rawId == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "kind and id are required");
            return null;
        }
        try {
            return new Target(kind, Integer.parseInt(rawId), staff);
        } catch (NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
            return null;
        }
    }

    private void updated(HttpServerExchange exchange, Target t) {
        int openCount = App.getDatabase().countOpenReports();
        App.getServer().broadcastToStaff(new ServerReportUpdated(t.kind, t.id, openCount));
        sendJson(exchange, Map.of("openCount", openCount));
    }

    private static void log(Target t, String action, String note) {
        String line = String.format("report %s #%d %s", t.kind, t.id, action) + (note == null ? "" : ": " + note);
        App.getDatabase().insertAdminLog(t.staff.getId(), line);
    }

    private static void remember(Map<Integer, Person> people, int id) {
        if (id <= 0 || people.containsKey(id)) return;
        User user = App.getUserManager().getByID(id);
        if (user != null) people.put(id, new Person(user));
    }

    private static final Pattern AUTH_IP = Pattern.compile("AuthIP: ([0-9A-Fa-f:.]+)");

    /**
     * Automatic reports carry the raw IP ("AuthIP: 1.2.3.4"). Staff see the same short code
     * as in the same-IP list instead (keyed, see Database.ipCode), which is enough to match
     * accounts and does not give the IP away.
     */
    static String maskIps(String message) {
        if (message == null) return null;
        Matcher m = AUTH_IP.matcher(message);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement("IP: " + App.getDatabase().ipCode(m.group(1))));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String colorHex(Integer index) {
        if (index == null) return null;
        List<Color> colors = App.getPalette().getColors();
        if (index < 0 || index >= colors.size()) return null;
        String value = colors.get(index).getValue();
        return value.startsWith("#") ? value : "#" + value;
    }

    private static String query(HttpServerExchange exchange, String name) {
        Deque<String> values = exchange.getQueryParameters().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static String form(HttpServerExchange exchange, String name) {
        FormData data = exchange.getAttachment(FormDataParser.FORM_DATA);
        if (data == null) return null;
        FormData.FormValue value = data.getFirst(name);
        return value == null ? null : value.getValue();
    }

    private static void sendJson(HttpServerExchange exchange, Object body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.setStatusCode(StatusCodes.OK);
        exchange.getResponseSender().send(App.getGson().toJson(body));
    }

    private static void send(HttpServerExchange exchange, int status, String body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(body);
    }
}
