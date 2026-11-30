package space.pxls.event;

import kong.unirest.HttpResponse;
import kong.unirest.JsonNode;
import kong.unirest.Unirest;
import kong.unirest.json.JSONObject;
import space.pxls.App;

import java.time.Instant;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;

/**
 * When pixels may be placed. The dates and status live in PLVTuber's admin (the Pixelki
 * community event), so Pxls reads them from vtuber-api instead of keeping its own copy.
 *
 * With `event.statusUrl` empty the canvas is always open (a plain Pxls install). With a
 * URL, it stays closed until the first successful read, and keeps the last known event
 * when a refresh fails: an API hiccup never opens or closes the canvas by itself.
 *
 * `event.startsAt` / `event.endsAt` (ISO-8601 with offset) fix the window in Pixelki's own
 * config instead; when either is set, the status URL is not read at all.
 */
public class EventWindow {
    public enum State { OPEN, NOT_STARTED, ENDED, NO_EVENT }

    private record Snapshot(String status, Instant start, Instant end) {}

    private final String statusUrl;
    private final Instant fixedStart;
    private final Instant fixedEnd;
    private volatile Snapshot snapshot;

    public EventWindow() {
        this.statusUrl = App.getConfig().getString("event.statusUrl").trim();
        this.fixedStart = configInstant("event.startsAt");
        this.fixedEnd = configInstant("event.endsAt");
        if (isFixed()) {
            snapshot = new Snapshot("active", fixedStart, fixedEnd);
            App.getLogger().info("Event window fixed in config: {} to {}", fixedStart, fixedEnd);
        }
    }

    private boolean isFixed() {
        return fixedStart != null || fixedEnd != null;
    }

    private static Instant configInstant(String path) {
        if (!App.getConfig().hasPath(path)) return null;
        String value = App.getConfig().getString(path).trim();
        if (value.isEmpty()) return null;
        try {
            return java.time.OffsetDateTime.parse(value).toInstant();
        } catch (Exception e) {
            App.getLogger().error("Ignoring {}: \"{}\" is not an ISO-8601 time with offset", path, value);
            return null;
        }
    }

    public void start() {
        if (statusUrl.isEmpty() || isFixed()) return;
        long interval = Math.max(10, App.getConfig().getDuration("event.refreshInterval", TimeUnit.SECONDS)) * 1000;
        new Timer("event-window", true).schedule(new TimerTask() {
            @Override
            public void run() {
                refresh();
            }
        }, 0, interval);
    }

    private void refresh() {
        try {
            HttpResponse<JsonNode> response = Unirest.get(statusUrl).asJson();
            if (response.getStatus() == 404) {
                snapshot = new Snapshot("none", null, null);
                return;
            }
            if (!response.isSuccess()) return;
            JSONObject data = response.getBody().getObject().optJSONObject("data");
            if (data == null) return;
            snapshot = new Snapshot(data.optString("status", "draft"), instant(data, "startDate"), instant(data, "endDate"));
        } catch (Exception e) {
            System.err.println("Event window refresh failed: " + e.getMessage());
        }
    }

    private static Instant instant(JSONObject data, String key) {
        if (!data.has(key) || data.isNull(key)) return null;
        try {
            return Instant.parse(data.getString(key));
        } catch (Exception e) {
            return null;
        }
    }

    public State state() {
        if (isFixed()) {
            Instant now = Instant.now();
            if (fixedEnd != null && !now.isBefore(fixedEnd)) return State.ENDED;
            if (fixedStart != null && now.isBefore(fixedStart)) return State.NOT_STARTED;
            return State.OPEN;
        }
        if (statusUrl.isEmpty()) return State.OPEN;
        Snapshot s = snapshot;
        if (s == null || s.status().equals("none") || s.status().equals("draft")) return State.NO_EVENT;
        Instant now = Instant.now();
        if (s.status().equals("completed") || s.status().equals("archived")) return State.ENDED;
        if (s.end() != null && !now.isBefore(s.end())) return State.ENDED;
        if (s.start() != null && now.isBefore(s.start())) return State.NOT_STARTED;
        return s.status().equals("active") ? State.OPEN : State.NOT_STARTED;
    }

    /** What /info tells the canvas client, so it can show a countdown or an "ended" banner. */
    public record Info(String state, String startsAt, String endsAt) {}

    public Info info() {
        Snapshot s = snapshot;
        return new Info(
            state().name().toLowerCase(),
            s == null || s.start() == null ? null : s.start().toString(),
            s == null || s.end() == null ? null : s.end().toString()
        );
    }

    public boolean isOpen() {
        return state() == State.OPEN;
    }

    /** Polish message shown to someone who tries to place while the canvas is closed. */
    public String closedMessage() {
        return switch (state()) {
            case NOT_STARTED -> "Pixelki jeszcze się nie zaczęły. Wróć, gdy wystartuje event!";
            case ENDED -> "Pixelki dobiegły końca. Dziękujemy za udział!";
            default -> "Płótno jest teraz zamknięte.";
        };
    }
}
