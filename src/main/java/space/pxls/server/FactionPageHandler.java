package space.pxls.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.user.Faction;
import space.pxls.user.FactionManager;

import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PLVTuber: GET /api/v1/factions/{fid}, the public page of one faction (pixelki /faction/{id}):
 * name, tag, colour, owner and every member with their canvas pixels, opened from the /stats
 * faction ranking, a chat faction tag or the profile's faction list.
 *
 * Membership is public by the user's decision (2026-12-10). Banned and shadowbanned players are
 * left out, as in the /stats rankings, so the totals match the ranking row. Built at most once
 * a minute per faction so page views never load the database.
 */
public class FactionPageHandler {
    private static final long MAX_AGE_MS = 60_000;
    private static final int MAX_CACHED = 500;

    private record Cached(String body, long at) {}

    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();

    public void handle(HttpServerExchange exchange) {
        int fid;
        try {
            Deque<String> param = exchange.getQueryParameters().get("fid");
            fid = Integer.parseInt(param.getFirst());
        } catch (Exception e) {
            send(exchange, StatusCodes.NOT_FOUND, "{\"error\":\"not_found\"}");
            return;
        }

        long now = System.currentTimeMillis();
        Cached hit = cache.get(fid);
        if (hit != null && now - hit.at() <= MAX_AGE_MS) {
            send(exchange, StatusCodes.OK, hit.body());
            return;
        }

        Optional<Faction> found = FactionManager.getInstance().getByID(fid);
        if (found.isEmpty()) {
            cache.remove(fid);
            send(exchange, StatusCodes.NOT_FOUND, "{\"error\":\"not_found\"}");
            return;
        }

        String body = build(found.get()).toString();
        if (cache.size() >= MAX_CACHED) cache.clear();
        cache.put(fid, new Cached(body, now));
        send(exchange, StatusCodes.OK, body);
    }

    private JsonObject build(Faction faction) {
        List<Map<String, Object>> rows = App.getDatabase().getFactionMembersPublic(faction.getId());

        JsonObject out = new JsonObject();
        out.addProperty("generatedAt", System.currentTimeMillis());
        out.addProperty("id", faction.getId());
        out.addProperty("name", faction.getName());
        out.addProperty("tag", faction.getTag());
        out.addProperty("color", faction.getColor());
        out.addProperty("createdAt", faction.getCreated().toInstant().toEpochMilli());

        long pixels = 0;
        String owner = null;
        JsonArray members = new JsonArray();
        for (Map<String, Object> row : rows) {
            JsonObject m = new JsonObject();
            String name = (String) row.get("username");
            long count = ((Number) row.get("pixels")).longValue();
            boolean isOwner = Boolean.TRUE.equals(row.get("owner"));
            m.addProperty("name", name);
            m.addProperty("pixels", count);
            m.addProperty("owner", isOwner);
            members.add(m);
            pixels += count;
            if (isOwner) owner = name;
        }
        // a banned owner is left out with the other banned members
        out.addProperty("owner", owner);
        out.addProperty("memberCount", members.size());
        out.addProperty("pixels", pixels);
        out.add("members", members);
        return out;
    }

    private static void send(HttpServerExchange exchange, int status, String json) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "public, max-age=60");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(json);
    }
}
