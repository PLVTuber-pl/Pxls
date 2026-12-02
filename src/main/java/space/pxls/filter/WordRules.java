package space.pxls.filter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import kong.unirest.HttpResponse;
import kong.unirest.Unirest;
import space.pxls.App;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;

/**
 * Where the word filter's terms come from: plvtuber-login (the admin panel's Names page),
 * so chat, Pixelki names and PLVTuber account names follow one list.
 *
 * At start the bundled copy of the built-in list (resources/word-rules.json, written by
 * plvtuber-login's `npm run export:word-rules`) is in force. With `wordFilter.rulesUrl` set,
 * the list is read from login.plvtuber.pl every `wordFilter.refreshInterval` with this app's
 * own client id and secret (`auth.client` / `auth.secret`). A failed or odd answer keeps the
 * last good list: an outage never switches the filter off.
 */
public final class WordRules {
    private static final WordRules INSTANCE = new WordRules();

    public static WordRules get() {
        return INSTANCE;
    }

    private volatile WordFilter filter;
    private volatile String source = "bundled";
    private Timer timer;

    private WordRules() {
        filter = bundled();
    }

    public WordFilter filter() {
        return filter;
    }

    public String source() {
        return source;
    }

    public static boolean enabled() {
        return App.getConfig().getBoolean("wordFilter.enabled");
    }

    private static WordFilter bundled() {
        try (InputStream in = WordRules.class.getResourceAsStream("/word-rules.json")) {
            Objects.requireNonNull(in, "word-rules.json missing from the jar");
            JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            return new WordFilter(parseTerms(root.getAsJsonArray("terms")), root.get("version").getAsString());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read the bundled word rules", e);
        }
    }

    static List<WordFilter.Term> parseTerms(JsonArray array) {
        List<WordFilter.Term> terms = new ArrayList<>();
        for (JsonElement el : array) {
            JsonObject o = el.getAsJsonObject();
            terms.add(new WordFilter.Term(
                o.get("term").getAsString(),
                o.get("mode").getAsString(),
                o.get("category").getAsString(),
                o.has("appliesTo") && !o.get("appliesTo").isJsonNull() ? o.get("appliesTo").getAsString() : "all"
            ));
        }
        return terms;
    }

    /** Starts polling login.plvtuber.pl when a rules URL is configured. Safe to call again (config reload). */
    public synchronized void start() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
        String url = App.getConfig().getString("wordFilter.rulesUrl").trim();
        if (url.isEmpty()) {
            App.getLogger().info("Word filter: bundled list only ({} terms, version {})", filter.size(), filter.version());
            return;
        }
        long interval = Math.max(10, App.getConfig().getDuration("wordFilter.refreshInterval", TimeUnit.SECONDS)) * 1000;
        timer = new Timer("word-rules", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                refresh(url);
            }
        }, 0, interval);
    }

    private void refresh(String url) {
        String client = App.getConfig().hasPath("auth.client") ? App.getConfig().getString("auth.client") : "";
        String secret = App.getConfig().hasPath("auth.secret") ? App.getConfig().getString("auth.secret") : "";
        if (client.isEmpty() || secret.isEmpty()) {
            App.getLogger().warn("Word filter: auth.client/auth.secret missing, keeping the {} list", source);
            return;
        }
        try {
            HttpResponse<String> response = Unirest.get(url)
                .basicAuth(client, secret)
                .header("If-None-Match", "\"" + filter.version() + "\"")
                .connectTimeout(5000)
                .socketTimeout(5000)
                .asString();
            if (response.getStatus() == 304) return;
            if (!response.isSuccess()) {
                App.getLogger().warn("Word filter: rules answered {}, keeping the {} list", response.getStatus(), source);
                return;
            }
            JsonObject data = JsonParser.parseString(response.getBody()).getAsJsonObject().getAsJsonObject("data");
            List<WordFilter.Term> terms = parseTerms(data.getAsJsonArray("terms"));
            // A list without slurs is not a real answer (a broken proxy, an empty database).
            if (terms.stream().noneMatch(t -> "slur".equals(t.category()))) {
                App.getLogger().warn("Word filter: rules answer has no slurs, ignored");
                return;
            }
            String version = data.get("version").getAsString();
            if (!version.equals(filter.version())) {
                filter = new WordFilter(terms, version);
                source = "login";
                App.getLogger().info("Word filter: {} terms from login (version {})", terms.size(), version);
            }
        } catch (Exception e) {
            App.getLogger().warn("Word filter: rules refresh failed ({}), keeping the {} list", e.getMessage(), source);
        }
    }

    /**
     * Runs the shared cases (resources/word-filter-cases.json, written with plvtuber-login's
     * answers) against the bundled list. Returns the disagreements; empty means the port
     * matches login. Console: `wordfilter selftest`.
     */
    public static List<String> selfTest() {
        WordFilter f = bundled();
        List<String> failures = new ArrayList<>();
        try (InputStream in = WordRules.class.getResourceAsStream("/word-filter-cases.json")) {
            Objects.requireNonNull(in, "word-filter-cases.json missing from the jar");
            JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement el : root.getAsJsonArray("chat")) {
                JsonObject c = el.getAsJsonObject();
                String text = c.get("text").getAsString();
                JsonObject want = c.getAsJsonObject("verdict");
                WordFilter.ChatVerdict got = f.checkChat(text);
                String wantAction = want.get("action").getAsString();
                boolean same = got.action().name().equalsIgnoreCase(wantAction);
                if (same && "mask".equals(wantAction)) {
                    same = want.get("masked").getAsString().equals(got.masked());
                    List<String> wantTerms = new ArrayList<>();
                    want.getAsJsonArray("terms").forEach(t -> wantTerms.add(t.getAsString()));
                    same = same && wantTerms.equals(got.terms());
                }
                if (same && "block".equals(wantAction)) {
                    same = want.get("term").getAsString().equals(got.term()) && want.get("category").getAsString().equals(got.category());
                }
                if (!same) failures.add("chat \"" + text + "\": login " + want + ", pixelki " + got);
            }
            for (JsonElement el : root.getAsJsonArray("names")) {
                JsonObject c = el.getAsJsonObject();
                String name = c.get("name").getAsString();
                WordFilter.Origin origin = "chosen".equals(c.get("origin").getAsString()) ? WordFilter.Origin.CHOSEN : WordFilter.Origin.PLATFORM;
                JsonObject want = c.getAsJsonObject("verdict");
                WordFilter.NameVerdict got = f.checkName(name, origin);
                boolean same = got.allowed() == want.get("allowed").getAsBoolean();
                if (same && !got.allowed()) {
                    same = want.get("term").getAsString().equals(got.term()) && want.get("category").getAsString().equals(got.category());
                }
                if (!same) failures.add("name \"" + name + "\" (" + origin + "): login " + want + ", pixelki " + got);
            }
        } catch (Exception e) {
            failures.add("self-test could not run: " + e);
        }
        return failures;
    }

    /** Runs the self-test without the server: `java -cp pxls.jar space.pxls.filter.WordRules`. */
    public static void main(String[] args) {
        List<String> failures = selfTest();
        failures.forEach(System.out::println);
        System.out.println(failures.isEmpty() ? "word filter self-test: all cases agree with login" : failures.size() + " case(s) disagree");
        System.exit(failures.isEmpty() ? 0 : 1);
    }
}
