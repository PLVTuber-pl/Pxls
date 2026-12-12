package space.pxls.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.DBWarning;
import space.pxls.server.packets.socket.ServerWarningClosed;
import space.pxls.server.packets.socket.ServerWarnings;
import space.pxls.user.BanRules;
import space.pxls.user.User;
import space.pxls.util.AuthReader;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static space.pxls.server.ApiTokensHandler.form;
import static space.pxls.server.ApiTokensHandler.query;
import static space.pxls.server.ApiTokensHandler.send;
import static space.pxls.server.ApiTokensHandler.sendJson;

/**
 * PLVTuber: warnings. Unlike /admin/alert, which only reaches tabs open at that moment, a
 * warning is stored: the player sees it on the canvas at every visit until they confirm it,
 * and it stays in their profile. A warning restricts nothing by itself; it is the record
 * staff look at before a ban.
 *
 *   GET  /admin/warnings          username?                (reports.view) one player's, or the newest 100
 *   POST /admin/warnings/add      username, rule, message  (user.warn) rule = an id from BanRules
 *   POST /admin/warnings/withdraw id                       (user.warn) take back a mistaken warning
 *   POST /warnings/seen           id                       (user.profile) the player confirms their own
 */
public class WarningsHandler {
    private static final int MAX_MESSAGE = 500;
    private static final int RECENT = 100;

    public void list(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        String username = query(exchange, "username");
        List<DBWarning> warnings;
        if (username == null || username.isBlank()) {
            warnings = App.getDatabase().getRecentWarnings(RECENT);
        } else {
            User target = App.getUserManager().getByName(username.trim());
            if (target == null) {
                send(exchange, StatusCodes.NOT_FOUND, "Cannot find user " + username);
                return;
            }
            warnings = App.getDatabase().getWarnings(target.getId());
        }
        sendJson(exchange, Map.of("warnings", warnings, "canWarn", staff != null && staff.hasPermission("user.warn")));
    }

    public void add(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        if (staff == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Not signed in");
            return;
        }
        String username = form(exchange, "username");
        String ruleId = form(exchange, "rule");
        String message = form(exchange, "message");
        if (username == null || username.isBlank() || message == null || message.isBlank()) {
            send(exchange, StatusCodes.BAD_REQUEST, "username, rule and message are required");
            return;
        }
        Optional<BanRules.Rule> rule = BanRules.byId(ruleId);
        if (rule.isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "rule must be one of the ids in /info banRules, e.g. canvas-1");
            return;
        }
        message = message.trim();
        if (message.length() > MAX_MESSAGE) {
            send(exchange, StatusCodes.BAD_REQUEST, "The message is longer than " + MAX_MESSAGE + " characters");
            return;
        }
        User target = App.getUserManager().getByName(username.trim());
        if (target == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Cannot find user " + username);
            return;
        }

        int id = App.getDatabase().createWarning(target.getId(), rule.get().id(), rule.get().label(), message, staff.getId());
        App.getDatabase().insertAdminLog(staff.getId(), String.format("warning #%d to %s (UID: %d), %s: %s",
            id, target.getName(), target.getId(), rule.get().id(), message));

        // Show it now if they have the canvas open; otherwise they get it on connect.
        int delivered = target.getConnections().size();
        if (delivered > 0) {
            App.getDatabase().getWarning(id)
                .ifPresent(w -> App.getServer().send(target, new ServerWarnings(List.of(w.toPlayerView()))));
        }
        sendJson(exchange, Map.of("id", id, "username", target.getName(), "delivered", delivered));
    }

    public void withdraw(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        Integer id = id(exchange);
        if (staff == null || id == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
            return;
        }
        Optional<DBWarning> warning = App.getDatabase().getWarning(id);
        if (warning.isEmpty() || !App.getDatabase().withdrawWarning(id, staff.getId())) {
            send(exchange, StatusCodes.NOT_FOUND, "No such warning, or it was already withdrawn");
            return;
        }
        App.getDatabase().insertAdminLog(staff.getId(), String.format("withdrew warning #%d to %s (UID: %d)",
            id, warning.get().username, warning.get().uid));
        User target = App.getUserManager().getByID(warning.get().uid);
        if (target != null) App.getServer().send(target, new ServerWarningClosed(id));
        sendJson(exchange, Map.of("id", id, "username", warning.get().username));
    }

    /** The player confirms a warning. Only ever touches their own. */
    public void seen(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        if (user == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Not signed in");
            return;
        }
        Integer id = id(exchange);
        if (id == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
            return;
        }
        boolean marked = App.getDatabase().markWarningSeen(user.getId(), id);
        if (marked) App.getServer().send(user, new ServerWarningClosed(id));
        sendJson(exchange, Map.of("marked", marked));
    }

    private static Integer id(HttpServerExchange exchange) {
        try {
            return Integer.parseInt(String.valueOf(form(exchange, "id")).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
