package space.pxls.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.HttpString;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import space.pxls.App;
import space.pxls.palette.Color;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * PLVTuber: public canvas statistics for the /stats page (pxls.space runs a separate
 * stats service; this is the small built-in version). Rankings, totals, colour use and
 * pixels per day, rebuilt at most once a minute so page views never load the database.
 *
 * Rankings leave out shadowbanned and currently banned players. Only names, counts and
 * the faction tag shown in chat are published, which the canvas already shows to anyone
 * (chat, pixel lookup).
 */
public class StatsHandler {
    private static final Logger logger = LogManager.getLogger("Stats");
    private static final long MAX_AGE_MS = 60_000;
    private static final int RANK_SIZE = 25;

    private volatile String cached;
    private volatile long cachedAt;

    public void handle(HttpServerExchange exchange) {
        exchange.getResponseHeaders()
                .put(HttpString.tryFromString("Content-Type"), "application/json")
                .put(HttpString.tryFromString("Cache-Control"), "public, max-age=60");
        exchange.getResponseSender().send(current());
    }

    private String current() {
        long now = System.currentTimeMillis();
        String body = cached;
        if (body == null || now - cachedAt > MAX_AGE_MS) {
            synchronized (this) {
                if (cached == null || System.currentTimeMillis() - cachedAt > MAX_AGE_MS) {
                    try {
                        cached = build().toString();
                        cachedAt = System.currentTimeMillis();
                    } catch (RuntimeException e) {
                        logger.error("Building stats failed", e);
                        if (cached == null) return "{\"error\":\"unavailable\"}";
                    }
                }
                body = cached;
            }
        }
        return body;
    }

    private JsonObject build() {
        var db = App.getDatabase();
        List<Color> palette = App.getPalette().getColors();
        JsonObject out = new JsonObject();
        out.addProperty("generatedAt", System.currentTimeMillis());
        out.addProperty("canvasCode", App.getCanvasCode());
        out.addProperty("width", App.getWidth());
        out.addProperty("height", App.getHeight());

        // board: colour per cell now, and how many cells differ from the starting board
        long[] onCanvas = new long[256];
        long changed = 0;
        ByteBuffer board = App.getBoardData();
        ByteBuffer start = App.getDefaultBoardData();
        int background = App.getPalette().getDefaultColorIndex() & 0xFF;
        int cells = App.getWidth() * App.getHeight();
        for (int i = 0; i < cells && board.hasRemaining(); i++) {
            int c = board.get() & 0xFF;
            int s = start.hasRemaining() ? start.get() & 0xFF : background;
            if (s == 0xFF) s = background;
            onCanvas[c]++;
            if (c != 0xFF && c != s) changed++;
        }

        Map<Integer, Long> placed = db.getStatsPlacedByColor();
        long totalPlaced = placed.values().stream().mapToLong(Long::longValue).sum();

        JsonObject totals = new JsonObject();
        totals.addProperty("pixels", totalPlaced);
        totals.addProperty("players", db.getStatsPlayerCount());
        totals.addProperty("changedCells", changed);
        totals.addProperty("cells", cells);
        totals.addProperty("online", App.getServer().getNonIdledUsersCount());
        out.add("totals", totals);

        out.add("topCanvas", rank(db.getStatsRanking("pixel_count", RANK_SIZE)));
        out.add("topAllTime", rank(db.getStatsRanking("pixel_count_alltime", RANK_SIZE)));

        JsonArray factions = new JsonArray();
        for (Map<String, Object> row : db.getStatsFactionRanking(RANK_SIZE)) {
            JsonObject f = new JsonObject();
            f.addProperty("id", ((Number) row.get("id")).intValue());
            f.addProperty("name", (String) row.get("name"));
            f.addProperty("tag", (String) row.get("tag"));
            f.addProperty("color", ((Number) row.get("color")).intValue());
            f.addProperty("members", ((Number) row.get("members")).longValue());
            f.addProperty("pixels", ((Number) row.get("pixels")).longValue());
            factions.add(f);
        }
        out.add("topFactions", factions);

        JsonArray colors = new JsonArray();
        for (int i = 0; i < palette.size(); i++) {
            JsonObject c = new JsonObject();
            c.addProperty("index", i);
            c.addProperty("name", palette.get(i).getName());
            c.addProperty("value", palette.get(i).getValue());
            c.addProperty("onCanvas", onCanvas[i]);
            c.addProperty("placed", placed.getOrDefault(i, 0L));
            colors.add(c);
        }
        out.add("colors", colors);

        JsonArray days = new JsonArray();
        for (Map<String, Object> row : db.getStatsPixelsPerDay()) {
            JsonObject d = new JsonObject();
            d.addProperty("date", String.valueOf(row.get("day")));
            d.addProperty("pixels", ((Number) row.get("pixels")).longValue());
            days.add(d);
        }
        out.add("days", days);
        return out;
    }

    private static JsonArray rank(List<Map<String, Object>> rows) {
        JsonArray arr = new JsonArray();
        for (Map<String, Object> row : rows) {
            JsonObject o = new JsonObject();
            o.addProperty("name", (String) row.get("username"));
            o.addProperty("pixels", ((Number) row.get("pixels")).longValue());
            // the faction the player shows next to their name in chat, if any
            if (row.get("faction_tag") != null) {
                o.addProperty("factionTag", (String) row.get("faction_tag"));
                o.addProperty("factionColor", ((Number) row.get("faction_color")).intValue());
            }
            arr.add(o);
        }
        return arr;
    }
}
