package space.pxls.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import io.undertow.websockets.core.WebSocketChannel;
import space.pxls.App;
import space.pxls.data.DBAreaPixel;
import space.pxls.data.DBPixelPlacementFull;
import space.pxls.data.DBRollbackPixel;
import space.pxls.server.packets.socket.ServerAlert;
import space.pxls.user.Role;
import space.pxls.user.User;
import space.pxls.util.AuthReader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.apache.commons.text.StringEscapeUtils.escapeHtml4;
import static space.pxls.server.ApiTokensHandler.form;
import static space.pxls.server.ApiTokensHandler.query;
import static space.pxls.server.ApiTokensHandler.send;
import static space.pxls.server.ApiTokensHandler.sendJson;

/**
 * PLVTuber: mod actions that had no HTTP endpoint (the alert was websocket-only, roles were
 * console-only), so they work from the terminal tool too.
 *
 *   POST /admin/alert   username, message          (user.alert) same as the panel's alert
 *   GET  /admin/roles   username                   (user.roles) the user's roles + all role ids
 *   POST /admin/roles   username, roles            (user.roles) comma-separated ids, "-" = none
 *   POST /admin/rollbackRegion x1, y1, x2, y2, seconds, users?, reason, dry?   (board.rollback.region)
 *        puts a rectangle back the way it was before the last `seconds`, or before the
 *        listed players drew over it, without banning anyone; dry=1 only counts
 *   GET  /admin/pause                              (board.pause) whether placing is paused, and the message
 *   POST /admin/pause   paused (1/0), message?     (board.pause) stop or resume placing for everyone
 *        (administrators with board.event.ignore can still place); the message is shown to
 *        every player at once; blank = the default text
 *   GET  /admin/refused limit?                     (reports.view) place packets refused while the
 *        canvas was closed, per account, since the current pause began (count, first/last,
 *        median gap and its variation: near 0 = steady like a script)
 *   GET  /admin/history x1, y1, x2, y2, seconds?, limit?   (board.history)
 *        every placement in a rectangle, newest first, including painted-over, undone and
 *        rolled-back pixels; seconds 0 or missing = the whole event
 */
public class StaffActionsHandler {
    private static final int MAX_ALERT = 500;

    public static final class RoleView {
        final String id;
        final String name;

        RoleView(Role role) {
            this.id = role.getID();
            this.name = role.getName();
        }
    }

    public void alert(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        String username = form(exchange, "username");
        String message = form(exchange, "message");
        if (staff == null || username == null || message == null || message.isBlank()) {
            send(exchange, StatusCodes.BAD_REQUEST, "username and message are required");
            return;
        }
        if (message.length() > MAX_ALERT) {
            send(exchange, StatusCodes.BAD_REQUEST, "message is longer than " + MAX_ALERT + " characters");
            return;
        }
        User target = App.getUserManager().getByName(username.trim());
        if (target == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Cannot find user " + username);
            return;
        }
        String escaped = escapeHtml4(message);
        ServerAlert packet = new ServerAlert(staff.getName(), escaped);
        App.getDatabase().insertAdminLog(staff.getId(), String.format("Sent an alert to %s (UID: %d) with the content: %s",
            target.getName(), target.getId(), escaped));
        int delivered = 0;
        for (WebSocketChannel channel : target.getConnections()) {
            App.getServer().send(channel, packet);
            delivered++;
        }
        sendJson(exchange, Map.of("username", target.getName(), "delivered", delivered));
    }

    public void refused(HttpServerExchange exchange) {
        int limit = 50;
        String raw = query(exchange, "limit");
        if (raw != null) {
            try {
                limit = Math.max(1, Math.min(500, Integer.parseInt(raw.trim())));
            } catch (NumberFormatException e) {
                send(exchange, StatusCodes.BAD_REQUEST, "limit must be a whole number");
                return;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(RefusedPlacements.snapshot(limit));
        out.put("state", App.getEventWindow().state().name().toLowerCase());
        sendJson(exchange, out);
    }

    public void pause(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        if (staff == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Not signed in");
            return;
        }
        space.pxls.event.EventWindow window = App.getEventWindow();
        if (exchange.getRequestMethod().equals(Methods.POST)) {
            String pausedRaw = form(exchange, "paused");
            String message = form(exchange, "message");
            if (pausedRaw == null || !(pausedRaw.equals("1") || pausedRaw.equals("0") || pausedRaw.equalsIgnoreCase("true") || pausedRaw.equalsIgnoreCase("false"))) {
                send(exchange, StatusCodes.BAD_REQUEST, "paused must be 1 or 0");
                return;
            }
            boolean paused = pausedRaw.equals("1") || pausedRaw.equalsIgnoreCase("true");
            if (message != null && message.length() > space.pxls.event.EventWindow.MAX_PAUSE_MESSAGE) {
                send(exchange, StatusCodes.BAD_REQUEST, "message is longer than " + space.pxls.event.EventWindow.MAX_PAUSE_MESSAGE + " characters");
                return;
            }
            window.setPaused(paused, message, staff.getName());
            App.getDatabase().insertAdminLog(staff.getId(), paused
                ? "Paused the canvas: " + window.pause().message()
                : "Resumed the canvas");
        }
        space.pxls.event.EventWindow.Pause p = window.pause();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paused", p != null);
        out.put("state", window.state().name().toLowerCase());
        out.put("message", p == null ? null : p.message());
        out.put("since", p == null ? null : p.since().toString());
        out.put("by", p == null ? null : p.by());
        out.put("defaultMessage", space.pxls.event.EventWindow.DEFAULT_PAUSE_MESSAGE);
        sendJson(exchange, out);
    }

    /** Biggest box one region rollback may touch (a 200x200 square). */
    private static final int MAX_REGION_AREA = 40_000;
    /** How far back a region rollback may reach. */
    private static final int MAX_REGION_SECONDS = 7 * 24 * 3600;

    public void rollbackRegion(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        int x1, y1, x2, y2, seconds;
        try {
            x1 = Integer.parseInt(form(exchange, "x1").trim());
            y1 = Integer.parseInt(form(exchange, "y1").trim());
            x2 = Integer.parseInt(form(exchange, "x2").trim());
            y2 = Integer.parseInt(form(exchange, "y2").trim());
            seconds = Integer.parseInt(form(exchange, "seconds").trim());
        } catch (NullPointerException | NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "x1, y1, x2, y2 and seconds are required whole numbers");
            return;
        }
        String reason = form(exchange, "reason");
        String usersRaw = form(exchange, "users");
        boolean dry = "1".equals(form(exchange, "dry")) || "true".equalsIgnoreCase(form(exchange, "dry"));
        if (staff == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Not signed in");
            return;
        }
        if (!dry && (reason == null || reason.isBlank())) {
            send(exchange, StatusCodes.BAD_REQUEST, "reason is required");
            return;
        }
        int w = App.getWidth(), h = App.getHeight();
        if (Math.min(x1, x2) < 0 || Math.min(y1, y2) < 0 || Math.max(x1, x2) >= w || Math.max(y1, y2) >= h) {
            send(exchange, StatusCodes.BAD_REQUEST, "The box must lie on the canvas (0-" + (w - 1) + ", 0-" + (h - 1) + ")");
            return;
        }
        long area = (long) (Math.abs(x2 - x1) + 1) * (Math.abs(y2 - y1) + 1);
        if (area > MAX_REGION_AREA) {
            send(exchange, StatusCodes.BAD_REQUEST, "The box is " + area + " pixels; the limit is " + MAX_REGION_AREA);
            return;
        }
        if (seconds <= 0 || seconds > MAX_REGION_SECONDS) {
            send(exchange, StatusCodes.BAD_REQUEST, "seconds must be between 1 and " + MAX_REGION_SECONDS);
            return;
        }
        Set<Integer> authorIds = new HashSet<>();
        List<String> authorNames = new ArrayList<>();
        if (usersRaw != null && !usersRaw.isBlank()) {
            for (String name : usersRaw.split(",")) {
                if (name.isBlank()) continue;
                User author = App.getUserManager().getByName(name.trim());
                if (author == null) {
                    send(exchange, StatusCodes.NOT_FOUND, "Cannot find user " + name.trim());
                    return;
                }
                authorIds.add(author.getId());
                authorNames.add(author.getName());
            }
        }

        List<DBRollbackPixel> pixels = App.getDatabase().getRegionRollbackPixels(x1, y1, x2, y2, seconds, authorIds);
        Map<String, Integer> byAuthor = new TreeMap<>();
        for (DBRollbackPixel p : pixels) {
            DBPixelPlacementFull from = App.getDatabase().getPixelByID(p.fromId);
            User author = from == null ? null : App.getUserManager().getByID(from.userId);
            byAuthor.merge(author == null ? "<server>" : author.getName(), 1, Integer::sum);
        }
        int changed = pixels.size();
        if (!dry) {
            changed = App.applyRegionRollback(staff, pixels);
            App.getDatabase().insertAdminLog(staff.getId(), String.format(
                "Region rollback %d,%d to %d,%d, last %ds%s: %d pixels reverted (%s). Reason: %s",
                Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2), seconds,
                authorNames.isEmpty() ? "" : ", by " + String.join(", ", authorNames),
                changed, byAuthor, escapeHtml4(reason.trim())));
        }
        sendJson(exchange, Map.of("dry", dry, "pixels", changed, "authors", byAuthor));
    }

    /** Biggest box one area history may cover (101x101, i.e. 50 pixels around a point). */
    private static final int MAX_HISTORY_AREA = 101 * 101;
    private static final int DEFAULT_HISTORY_LIMIT = 500;
    private static final int MAX_HISTORY_LIMIT = 5000;

    public void history(HttpServerExchange exchange) {
        int x1, y1, x2, y2, seconds, limit;
        try {
            x1 = Integer.parseInt(query(exchange, "x1").trim());
            y1 = Integer.parseInt(query(exchange, "y1").trim());
            x2 = Integer.parseInt(query(exchange, "x2").trim());
            y2 = Integer.parseInt(query(exchange, "y2").trim());
            String s = query(exchange, "seconds");
            seconds = s == null || s.isBlank() ? 0 : Integer.parseInt(s.trim());
            String l = query(exchange, "limit");
            limit = l == null || l.isBlank() ? DEFAULT_HISTORY_LIMIT : Integer.parseInt(l.trim());
        } catch (NullPointerException | NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "x1, y1, x2 and y2 are required whole numbers (seconds and limit too, when given)");
            return;
        }
        int w = App.getWidth(), h = App.getHeight();
        if (Math.min(x1, x2) < 0 || Math.min(y1, y2) < 0 || Math.max(x1, x2) >= w || Math.max(y1, y2) >= h) {
            send(exchange, StatusCodes.BAD_REQUEST, "The box must lie on the canvas (0-" + (w - 1) + ", 0-" + (h - 1) + ")");
            return;
        }
        long area = (long) (Math.abs(x2 - x1) + 1) * (Math.abs(y2 - y1) + 1);
        if (area > MAX_HISTORY_AREA) {
            send(exchange, StatusCodes.BAD_REQUEST, "The box is " + area + " pixels; the limit is " + MAX_HISTORY_AREA);
            return;
        }
        if (seconds < 0) {
            send(exchange, StatusCodes.BAD_REQUEST, "seconds must be 0 (whole event) or more");
            return;
        }
        if (limit < 1 || limit > MAX_HISTORY_LIMIT) {
            send(exchange, StatusCodes.BAD_REQUEST, "limit must be between 1 and " + MAX_HISTORY_LIMIT);
            return;
        }

        List<DBAreaPixel> rows = App.getDatabase().getAreaHistory(x1, y1, x2, y2, seconds, limit);
        boolean truncated = rows.size() > limit;
        if (truncated) rows = rows.subList(0, limit);

        // Per author: placements in the list and how many of them are still on the canvas.
        Map<String, int[]> perAuthor = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<Map<String, Object>> pixels = new ArrayList<>(rows.size());
        for (DBAreaPixel p : rows) {
            String name = p.username == null ? "<server>" : p.username;
            int[] counts = perAuthor.computeIfAbsent(name, k -> new int[2]);
            if (!p.rollbackAction && !p.undoAction) counts[0]++;
            if (p.current) counts[1]++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", p.id);
            row.put("x", p.x);
            row.put("y", p.y);
            row.put("color", p.color);
            row.put("time", p.time);
            row.put("username", name);
            row.put("current", p.current);
            List<String> kind = new ArrayList<>();
            if (p.modAction) kind.add("mod");
            if (p.rollbackAction) kind.add("rollback");
            if (p.undoAction) kind.add("undo");
            if (p.undone) kind.add("undone");
            row.put("flags", kind);
            pixels.add(row);
        }
        List<Map<String, Object>> authors = new ArrayList<>();
        perAuthor.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
            .forEach(e -> authors.add(Map.of("username", e.getKey(), "placed", e.getValue()[0], "current", e.getValue()[1])));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("x1", Math.min(x1, x2));
        body.put("y1", Math.min(y1, y2));
        body.put("x2", Math.max(x1, x2));
        body.put("y2", Math.max(y1, y2));
        body.put("seconds", seconds);
        body.put("truncated", truncated);
        body.put("authors", authors);
        body.put("pixels", pixels);
        sendJson(exchange, body);
    }

    public void roles(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        boolean write = exchange.getRequestMethod().equals(Methods.POST);
        if (!write && !exchange.getRequestMethod().equals(Methods.GET)) {
            send(exchange, StatusCodes.METHOD_NOT_ALLOWED, "GET or POST");
            return;
        }
        String username = write ? form(exchange, "username") : query(exchange, "username");
        if (staff == null || username == null || username.isBlank()) {
            send(exchange, StatusCodes.BAD_REQUEST, "username is required");
            return;
        }
        User target = App.getUserManager().getByName(username.trim());
        if (target == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Cannot find user " + username);
            return;
        }

        if (write) {
            if (target.getId() == staff.getId()) {
                send(exchange, StatusCodes.FORBIDDEN, "You cannot change your own roles");
                return;
            }
            String raw = form(exchange, "roles");
            if (raw == null) {
                send(exchange, StatusCodes.BAD_REQUEST, "roles is required (comma-separated ids, - for none)");
                return;
            }
            List<String> ids = raw.trim().equals("-") ? List.of() : Arrays.stream(raw.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).distinct().collect(Collectors.toList());
            List<Role> roles = new ArrayList<>();
            for (String id : ids) {
                Role role = Role.fromID(id);
                if (role == null) {
                    send(exchange, StatusCodes.BAD_REQUEST, "Unknown role " + id);
                    return;
                }
                if (role.isGuest() || role.isDefault()) {
                    send(exchange, StatusCodes.BAD_REQUEST, "Guest/default roles cannot be assigned");
                    return;
                }
                roles.add(role);
            }
            String before = target.getRoleIDsString();
            target.setRoles(roles);
            App.getDatabase().insertAdminLog(staff.getId(), String.format("Set %s's roles (UID: %d) from [%s] to [%s]",
                target.getName(), target.getId(), before, target.getRoleIDsString()));
        }

        List<RoleView> current = target.getRoles().stream().map(RoleView::new).collect(Collectors.toList());
        List<RoleView> available = Role.getAll().stream()
            .filter(r -> !r.isGuest() && !r.isDefault())
            .sorted(Comparator.comparing(Role::getID))
            .map(RoleView::new)
            .collect(Collectors.toList());
        sendJson(exchange, Map.of("username", target.getName(), "roles", current, "available", available));
    }
}
