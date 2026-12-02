package space.pxls.util;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.user.User;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * PLVTuber: staff API tokens, so moderators can work from a terminal (pxls/scripts/pixelki).
 *
 * A request with the X-Pixelki-Token header is handled as the token's owner: the same
 * permission gates and admin log apply as in the browser, and taking a role away takes it
 * away from the token too. Such a request skips sessions and pac4j entirely (no cookie, no
 * session row), and a token only reaches the staff paths in {@link #ALLOWED_PREFIXES}: it can
 * never open the canvas websocket (place pixels, chat), sign in, run the console or make or
 * revoke tokens. A bad, revoked or expired token is refused outright, with no fallback to a
 * cookie. Every request other than GET/HEAD is also written to the admin log (channel
 * pxlsApi) with the token's name, next to the log line the action itself writes.
 */
public class ApiTokenReader implements HttpHandler {
    public static final HttpString HEADER = new HttpString("X-Pixelki-Token");
    public static final String PREFIX = "pixelki_";
    /** The token a request was made with, absent for browser requests. */
    public static final AttachmentKey<Database.ApiToken> TOKEN = AttachmentKey.create(Database.ApiToken.class);

    private static final List<String> ALLOWED_PREFIXES = List.of(
        "/admin/",
        "/lookup",
        "/whoami",
        "/info",
        "/users",
        "/notifications",
        "/createNotification",
        "/setNotificationExpired",
        "/sendNotificationToDiscord",
        "/api/v1/"
    );
    private static final List<String> BLOCKED_PREFIXES = List.of("/admin/tokens");

    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpHandler next;

    public ApiTokenReader(HttpHandler next) {
        this.next = next;
    }

    /** Sends requests that carry a token to tokenChain and all others to browserChain. */
    public static HttpHandler dispatcher(HttpHandler tokenChain, HttpHandler browserChain) {
        return exchange -> {
            if (exchange.getRequestHeaders().contains(HEADER)) {
                tokenChain.handleRequest(exchange);
            } else {
                browserChain.handleRequest(exchange);
            }
        };
    }

    /** A new random token: "pixelki_" and 43 URL-safe characters (256 bits). */
    public static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean pathAllowed(String path) {
        if (BLOCKED_PREFIXES.stream().anyMatch(path::startsWith)) return false;
        return ALLOWED_PREFIXES.stream().anyMatch(path::startsWith);
    }

    @Override
    public void handleRequest(HttpServerExchange exchange) throws Exception {
        String token = exchange.getRequestHeaders().getFirst(HEADER);
        token = token == null ? "" : token.trim();
        String path = exchange.getRelativePath();

        if (!pathAllowed(path)) {
            refuse(exchange, StatusCodes.FORBIDDEN, "This path cannot be used with an API token.");
            return;
        }
        if (!token.startsWith(PREFIX) || token.length() > 200) {
            refuse(exchange, StatusCodes.UNAUTHORIZED, "Invalid API token.");
            return;
        }
        Optional<Database.ApiToken> found = App.getDatabase().findActiveApiToken(hash(token));
        User user = found.map(t -> App.getUserManager().getByID(t.uid)).orElse(null);
        if (found.isEmpty() || user == null) {
            refuse(exchange, StatusCodes.UNAUTHORIZED, "Invalid, revoked or expired API token.");
            return;
        }
        Database.ApiToken apiToken = found.get();

        String ip = exchange.getAttachment(IPReader.IP);
        App.getDatabase().touchApiToken(apiToken.id, ip == null ? null : App.getDatabase().ipCode(ip));
        exchange.putAttachment(AuthReader.USER, user);
        exchange.putAttachment(TOKEN, apiToken);

        if (!exchange.getRequestMethod().equals(Methods.GET) && !exchange.getRequestMethod().equals(Methods.HEAD)) {
            App.getDatabase().insertApiAdminLog(user.getId(), String.format("API token \"%s\" (#%d): %s %s",
                apiToken.name, apiToken.id, exchange.getRequestMethod(), path));
        }

        next.handleRequest(exchange);
    }

    private static void refuse(HttpServerExchange exchange, int status, String message) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(message);
    }
}
