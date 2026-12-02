package space.pxls.util;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;

import java.net.URI;
import java.util.Set;

/**
 * PLVTuber: CSRF protection for browser (cookie) requests.
 *
 * Mod actions are plain form posts authorised by the session cookie, so a page on another site
 * could make a signed-in moderator's browser post to /admin/ban. Browsers send Origin (or at
 * least Referer) with such a request; it must name this site's own host. Safe methods are not
 * checked, nor /auth (the sign-in callback). A request with neither header comes from a
 * non-browser client, which a foreign page cannot make carry the moderator's cookie.
 * Together with SameSite=Lax on the cookies (UndertowServer) this closes cross-site requests.
 */
public class OriginCheck implements HttpHandler {
    private static final Set<HttpString> SAFE = Set.of(Methods.GET, Methods.HEAD, Methods.OPTIONS);

    private final HttpHandler next;

    public OriginCheck(HttpHandler next) {
        this.next = next;
    }

    @Override
    public void handleRequest(HttpServerExchange exchange) throws Exception {
        if (SAFE.contains(exchange.getRequestMethod()) || exchange.getRelativePath().startsWith("/auth")) {
            next.handleRequest(exchange);
            return;
        }
        String source = exchange.getRequestHeaders().getFirst(Headers.ORIGIN);
        if (source == null) source = exchange.getRequestHeaders().getFirst(Headers.REFERER);
        if (source == null || sameHost(source, exchange.getHostName())) {
            next.handleRequest(exchange);
            return;
        }
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(StatusCodes.FORBIDDEN);
        exchange.getResponseSender().send("Cross-site request refused.");
    }

    static boolean sameHost(String source, String host) {
        if (host == null || source.equals("null")) return false;
        try {
            String sourceHost = URI.create(source).getHost();
            return sourceHost != null && sourceHost.equalsIgnoreCase(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
