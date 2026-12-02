package space.pxls.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.form.FormData;
import io.undertow.server.handlers.form.FormDataParser;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.user.User;
import space.pxls.util.ApiTokenReader;
import space.pxls.util.AuthReader;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * PLVTuber: staff manage their API tokens in the mod panel ("Tokeny API").
 *
 *   GET  /admin/tokens            own tokens; all=1 lists everyone's (apitokens.manage)
 *   POST /admin/tokens/create     name, days (30, 90, 365, 0 = never; default 90)
 *   POST /admin/tokens/revoke     id (own token, or any with apitokens.manage)
 *
 * All need apitokens.use and a browser session: a token cannot make or revoke tokens
 * (ApiTokenReader refuses /admin/tokens). The token itself is returned once by create.
 */
public class ApiTokensHandler {
    private static final int MAX_ACTIVE_PER_USER = 10;
    private static final int MAX_NAME = 60;
    private static final Set<Integer> DAYS = Set.of(0, 30, 90, 365);

    public static final class TokenView {
        final int id;
        final String name;
        final String owner;
        final long createdAt;
        final long expiresAt;
        final long lastUsedAt;
        final String lastUsedIp;
        final long revokedAt;

        TokenView(Database.ApiToken t) {
            this.id = t.id;
            this.name = t.name;
            this.owner = t.owner;
            this.createdAt = t.createdAt;
            this.expiresAt = t.expiresAt;
            this.lastUsedAt = t.lastUsedAt;
            this.lastUsedIp = t.lastUsedIp;
            this.revokedAt = t.revokedAt;
        }
    }

    public void list(HttpServerExchange exchange) {
        User user = browserUser(exchange);
        if (user == null) return;
        boolean all = "1".equals(query(exchange, "all"));
        if (all && !user.hasPermission("apitokens.manage")) {
            send(exchange, StatusCodes.FORBIDDEN, "Brak uprawnień do tokenów innych osób.");
            return;
        }
        List<TokenView> tokens = App.getDatabase().listApiTokens(all ? 0 : user.getId(), "1".equals(query(exchange, "inactive")))
            .stream().map(TokenView::new).collect(Collectors.toList());
        sendJson(exchange, Map.of("tokens", tokens, "canManageAll", user.hasPermission("apitokens.manage")));
    }

    public void create(HttpServerExchange exchange) {
        User user = browserUser(exchange);
        if (user == null) return;
        String name = form(exchange, "name");
        name = name == null ? "" : name.trim();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            send(exchange, StatusCodes.BAD_REQUEST, "Nazwa tokenu: od 1 do " + MAX_NAME + " znaków.");
            return;
        }
        int days = 90;
        String rawDays = form(exchange, "days");
        if (rawDays != null && !rawDays.isBlank()) {
            try {
                days = Integer.parseInt(rawDays.trim());
            } catch (NumberFormatException e) {
                days = -1;
            }
        }
        if (!DAYS.contains(days)) {
            send(exchange, StatusCodes.BAD_REQUEST, "Ważność: 30, 90, 365 dni albo 0 (bez końca).");
            return;
        }
        if (App.getDatabase().countActiveApiTokens(user.getId()) >= MAX_ACTIVE_PER_USER) {
            send(exchange, StatusCodes.BAD_REQUEST, "Masz już " + MAX_ACTIVE_PER_USER + " aktywnych tokenów. Unieważnij któryś.");
            return;
        }
        String token = ApiTokenReader.generate();
        int id = App.getDatabase().createApiToken(user.getId(), name, ApiTokenReader.hash(token), days);
        App.getDatabase().insertAdminLog(user.getId(), String.format("Created API token \"%s\" (#%d), %s",
            name, id, days == 0 ? "no expiry" : days + " days"));
        Database.ApiToken created = App.getDatabase().getApiToken(id).orElseThrow();
        sendJson(exchange, Map.of("token", token, "info", new TokenView(created)));
    }

    public void revoke(HttpServerExchange exchange) {
        User user = browserUser(exchange);
        if (user == null) return;
        int id;
        try {
            id = Integer.parseInt(String.valueOf(form(exchange, "id")).trim());
        } catch (NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "Brak id tokenu.");
            return;
        }
        Database.ApiToken token = App.getDatabase().getApiToken(id).orElse(null);
        if (token == null || (token.uid != user.getId() && !user.hasPermission("apitokens.manage"))) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiego tokenu.");
            return;
        }
        boolean revoked = App.getDatabase().revokeApiToken(id);
        if (revoked) {
            App.getDatabase().insertAdminLog(user.getId(), String.format("Revoked API token \"%s\" (#%d) of %s",
                token.name, token.id, token.owner));
        }
        sendJson(exchange, Map.of("revoked", revoked));
    }

    /** The signed-in user of a browser request, or null after answering. */
    private static User browserUser(HttpServerExchange exchange) {
        if (exchange.getAttachment(ApiTokenReader.TOKEN) != null) {
            send(exchange, StatusCodes.FORBIDDEN, "Tokenami zarządza się tylko w przeglądarce.");
            return null;
        }
        User user = exchange.getAttachment(AuthReader.USER);
        if (user == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Zaloguj się.");
        }
        return user;
    }

    static String query(HttpServerExchange exchange, String name) {
        var values = exchange.getQueryParameters().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    static String form(HttpServerExchange exchange, String name) {
        FormData data = exchange.getAttachment(FormDataParser.FORM_DATA);
        if (data == null || !data.contains(name)) return null;
        FormData.FormValue value = data.getFirst(name);
        return value == null || value.isFileItem() ? null : value.getValue();
    }

    static void sendJson(HttpServerExchange exchange, Object body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.setStatusCode(StatusCodes.OK);
        exchange.getResponseSender().send(App.getGson().toJson(body));
    }

    static void send(HttpServerExchange exchange, int status, String body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(body);
    }
}
