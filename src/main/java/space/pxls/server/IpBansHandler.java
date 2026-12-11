package space.pxls.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.form.FormData;
import io.undertow.server.handlers.form.FormDataParser;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.user.IpBanGuard;
import space.pxls.user.User;
import space.pxls.util.AuthReader;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PLVTuber: IP bans in the mod panel ("Bany IP"). Staff ban the short IP code they see in the
 * panel; the real IP is never shown, typed or stored. See IpBanGuard for what a ban does.
 *
 *   GET  /admin/ipbans                         list (reports.view)
 *   GET  /admin/ipbans/accounts?code=…         accounts that used the code (reports.view)
 *   POST /admin/ipbans/add    code, days (1, 7, 30, 0 = until lifted), reason   (ipbans.manage)
 *   POST /admin/ipbans/lift   id                                                (ipbans.manage)
 *
 * Lifting a ban does not unban the accounts it caught: each has its own report, and staff
 * decide per account.
 */
public class IpBansHandler {
    private static final Pattern CODE = Pattern.compile("^[0-9a-f]{8}$");
    private static final Set<Integer> DAYS = Set.of(0, 1, 7, 30);
    private static final int MAX_REASON = 200;

    public static final class BanView {
        final int id;
        final String code;
        final String reason;
        final String createdBy;
        final long createdAt;
        final long expiresAt;
        final String liftedBy;
        final long liftedAt;
        final boolean active;
        final List<String> caught;

        BanView(Database.IpBan b) {
            this.id = b.id;
            this.code = b.code;
            this.reason = b.reason;
            this.createdBy = b.createdBy;
            this.createdAt = b.createdAt;
            this.expiresAt = b.expiresAt;
            this.liftedBy = b.liftedBy;
            this.liftedAt = b.liftedAt;
            this.active = b.isActive();
            this.caught = b.caught;
        }
    }

    public void list(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        List<BanView> bans = new ArrayList<>();
        for (Database.IpBan b : App.getDatabase().listIpBans()) bans.add(new BanView(b));
        sendJson(exchange, Map.of("bans", bans, "canManage", user != null && user.hasPermission("ipbans.manage")));
    }

    public void accounts(HttpServerExchange exchange) {
        String code = normalize(query(exchange, "code"));
        if (code == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "An IP code is 8 characters, 0-9 and a-f");
            return;
        }
        sendJson(exchange, Map.of("code", code, "accounts", playerAccounts(code)));
    }

    public void add(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        String code = normalize(form(exchange, "code"));
        if (staff == null || code == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "An IP code is 8 characters, 0-9 and a-f");
            return;
        }
        int days;
        try {
            String raw = form(exchange, "days");
            days = raw == null ? 7 : Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            days = -1;
        }
        if (!DAYS.contains(days)) {
            send(exchange, StatusCodes.BAD_REQUEST, "days must be 1, 7, 30 or 0 (until lifted)");
            return;
        }
        String reason = form(exchange, "reason");
        reason = reason == null ? "" : reason.replaceAll("\\s+", " ").trim();
        if (reason.isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "A reason is required");
            return;
        }
        var problem = space.pxls.user.BanRules.check(reason);
        if (problem.isPresent()) {
            send(exchange, StatusCodes.BAD_REQUEST, problem.get());
            return;
        }
        if (reason.length() > MAX_REASON) reason = reason.substring(0, MAX_REASON);
        List<String> accounts = playerAccounts(code);
        if (accounts.isEmpty()) {
            // A typo would ban nobody we know of, or a stranger later: only codes seen on players.
            send(exchange, StatusCodes.BAD_REQUEST, "No player account has used this IP code");
            return;
        }
        int id = App.getDatabase().createIpBan(code, reason, staff.getId(), days);
        IpBanGuard.clearCache();
        App.getDatabase().insertAdminLog(staff.getId(), String.format("ipban #%d code %s for %s: %s",
                id, code, days == 0 ? "until lifted" : days + " days", reason));
        sendJson(exchange, Map.of("id", id, "accounts", accounts));
    }

    public void lift(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        int id;
        try {
            id = Integer.parseInt(String.valueOf(form(exchange, "id")));
        } catch (NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
            return;
        }
        if (staff == null || !App.getDatabase().liftIpBan(id, staff.getId())) {
            send(exchange, StatusCodes.NOT_FOUND, "No such active IP ban");
            return;
        }
        IpBanGuard.clearCache();
        App.getDatabase().insertAdminLog(staff.getId(), String.format("ipban #%d lifted", id));
        sendJson(exchange, Map.of("lifted", id));
    }

    // --- helpers --------------------------------------------------------------------------

    /** Accounts that used the code, without staff (staff are never linked, as in the reports). */
    private static List<String> playerAccounts(String code) {
        List<String> out = new ArrayList<>();
        for (String name : App.getDatabase().accountsOnIpCode(code)) {
            User u = App.getUserManager().getByName(name);
            if (u != null && !u.hasPermission("user.admin")) out.add(name);
        }
        return out;
    }

    private static String normalize(String code) {
        if (code == null) return null;
        code = code.trim().toLowerCase();
        return CODE.matcher(code).matches() ? code : null;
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

    private static void send(HttpServerExchange exchange, int status, String text) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(text);
    }
}
