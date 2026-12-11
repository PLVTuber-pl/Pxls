package space.pxls.protection;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.util.AuthReader;
import space.pxls.util.JsonReader;
import space.pxls.user.Faction;
import space.pxls.user.FactionManager;
import space.pxls.user.FactionRoster;
import space.pxls.user.User;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PLVTuber: HTTP side of protected works.
 *
 * Everyone (board.info):
 *   GET  /protection                 works (no reference), rules, and for a signed-in player
 *                                    which works are theirs
 *   GET  /protection/{id}            one work with its reference (base64, palette index per
 *                                    cell, 255 = not part)
 *   GET  /protection/{id}/damage     recent damage (who, where), for its faction and staff
 *   GET  /protection/faction/{fid}   the faction's works, its allowance (how many works its
 *                                    size allows) and change wait
 * Owner or officer of the faction (faction.edit):
 *   POST /protection/faction/{fid}   {template: code of a template on the faction's list
 *                                    (FactionTemplates), name, replace: work id or none,
 *                                    cutOverlap: true = leave out the pixels on other works}
 *                                    protect in a free place, or instead of that work
 *   POST /protection/faction/{fid}/check   the same, only checks
 *   POST /protection/faction/{fid}/remove  {id}  ends a protection (starts the change wait)
 *   POST /protection/faction/{fid}/reactivate  {id}  a lapsed work back on after repair
 * Staff (protection.manage):
 *   POST /admin/protection/assign    {faction, x1,y1,x2,y2, onlyMembers, name, force, replace, cutOverlap}
 *                                    or {faction, template, name, force, replace, cutOverlap}; the
 *                                    allowance holds for staff too (force skips the other checks)
 *   POST /admin/protection/remove    {id, note}
 *   POST /admin/protection/note      {id, note}
 *   POST /admin/protection/liftWait  {faction}
 *   POST /admin/protection/reactivate {id}
 */
public class ProtectionHandler {
    private static final Pattern TPL = Pattern.compile("(?:tpl=)?([A-Za-z0-9]{6,16})\\s*$");
    private static final int MAX_NAME = 60;

    // ---- public ----

    public void list(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        ProtectionManager pm = ProtectionManager.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", ProtectionManager.enabled());
        body.put("works", pm.summaries());
        body.put("rules", rules());
        if (user != null) {
            List<Integer> mine = new ArrayList<>();
            List<Integer> manage = new ArrayList<>();
            for (ProtectionManager.Work w : pm.works()) {
                if (pm.isEstablishedMember(w.row.fid(), user.getId())) mine.add(w.row.id());
                if (FactionRoster.canManage(w.row.fid(), user.getId())) manage.add(w.row.id());
            }
            body.put("mine", mine);
            body.put("manage", manage);
        }
        json(exchange, StatusCodes.OK, body);
    }

    static Map<String, Object> rules() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("damageMultiplier", ProtectionManager.damageMultiplier());
        r.put("repairMultiplier", ProtectionManager.repairMultiplier());
        r.put("maxWidth", ProtectionManager.maxWidth());
        r.put("maxHeight", ProtectionManager.maxHeight());
        r.put("minFinished", ProtectionManager.minFinished());
        r.put("minByMembers", ProtectionManager.minByMembers());
        r.put("memberAgeSeconds", ProtectionManager.memberAgeSeconds());
        r.put("changeWaitSeconds", ProtectionManager.changeWaitSeconds());
        r.put("worksBase", ProtectionManager.worksBase());
        r.put("membersPerExtraWork", ProtectionManager.membersPerExtraWork());
        r.put("overLimitAfterSeconds", ProtectionManager.overLimitAfterSeconds());
        r.put("lapseBelow", ProtectionManager.lapseBelow());
        r.put("lapseAfterSeconds", ProtectionManager.lapseAfterSeconds());
        return r;
    }

    public void get(HttpServerExchange exchange) {
        ProtectionManager.Work w = workFromPath(exchange);
        if (w == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej chronionej pracy.");
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("work", ProtectionManager.get().summary(w));
        body.put("reference", ProtectionManager.referenceBase64(w));
        // cells protected so far (one bit per cell, lowest bit first); null = all of them
        byte[] joined = w.joinedCopy();
        body.put("joined", joined == null ? null : java.util.Base64.getEncoder().encodeToString(joined));
        body.put("lowSince", w.lowSince == null ? null : w.lowSince.toEpochMilli());
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-cache");
        json(exchange, StatusCodes.OK, body);
    }

    public void damage(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        ProtectionManager.Work w = workFromPath(exchange);
        if (w == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej chronionej pracy.");
            return;
        }
        boolean staff = user != null && user.hasPermission("protection.manage");
        boolean member = user != null && FactionRoster.roleOf(w.row.fid(), user.getId()).isPresent();
        if (!staff && !member) {
            send(exchange, StatusCodes.FORBIDDEN, "Szkody widzą członkowie frakcji.");
            return;
        }
        int hours = 24;
        try {
            hours = Math.max(1, Math.min(24 * 14, Integer.parseInt(query(exchange, "hours"))));
        } catch (Exception ignored) {
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ProtectionStore.Damage d : ProtectionStore.damage(w.row.id(), hours * 3600, 500)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("username", d.username());
            r.put("x", d.x());
            r.put("y", d.y());
            r.put("color", d.color());
            r.put("time", d.time().toEpochMilli());
            r.put("fixed", (App.getPixel(d.x(), d.y()) & 0xFF) == w.refAt(d.x(), d.y()));
            rows.add(r);
        }
        json(exchange, StatusCodes.OK, Map.of("hours", hours, "damage", rows));
    }

    // ---- faction (owner or officer) ----

    public void factionStatus(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Faction f = factionFromPath(exchange);
        if (f == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej frakcji.");
            return;
        }
        ProtectionManager pm = ProtectionManager.get();
        List<Map<String, Object>> works = new ArrayList<>();
        for (ProtectionManager.Work w : pm.worksOf(f.getId())) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("work", pm.summary(w));
            one.put("lowSince", w.lowSince == null ? null : w.lowSince.toEpochMilli());
            works.add(one);
        }
        int established = pm.establishedMembers(f.getId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("works", works);
        body.put("members", established);
        body.put("allowance", ProtectionManager.allowanceFor(established));
        body.put("waitSeconds", pm.waitSeconds(f.getId()));
        body.put("canManage", user != null && FactionRoster.canManage(f.getId(), user.getId()));
        body.put("rules", rules());
        json(exchange, StatusCodes.OK, body);
    }

    public void factionProtect(HttpServerExchange exchange) {
        factionChoose(exchange, false);
    }

    public void factionCheck(HttpServerExchange exchange) {
        factionChoose(exchange, true);
    }

    private void factionChoose(HttpServerExchange exchange, boolean dryRun) {
        User user = exchange.getAttachment(AuthReader.USER);
        Faction f = managedFaction(exchange, user);
        if (f == null) return;
        JsonObject body = jsonBody(exchange);
        String code = templateCode(body == null ? null : string(body, "template"));
        if (code == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Wybierz szablon z listy szablonów frakcji.");
            return;
        }
        Optional<Database.PublicTemplate> tpl = App.getDatabase().getPublicTemplateByCode(code);
        if (tpl.isEmpty() || !"active".equals(tpl.get().status)) {
            send(exchange, StatusCodes.BAD_REQUEST, "Nie znaleziono tego szablonu.");
            return;
        }
        // the protected work is chosen from the faction's own template list
        if (space.pxls.user.FactionTemplates.find(f.getId(), tpl.get().id).isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "Najpierw dodaj ten szablon do listy szablonów frakcji (panel Szablony na płótnie).");
            return;
        }
        ProtectionManager pm = ProtectionManager.get();
        Integer replace = body == null ? null : integer(body, "replace");
        // the wait is for changing a work (replace, remove); adding one in a free place is
        // always allowed (the user, 2026-12-11)
        long wait = replace == null ? 0 : pm.waitSeconds(f.getId());
        if (!dryRun && wait > 0) {
            send(exchange, StatusCodes.BAD_REQUEST, String.format("Chronione prace można zmienić za %s.", duration(wait)));
            return;
        }
        String name = cleanName(body == null ? null : string(body, "name"), tpl.get().title);
        try {
            pm.checkSlot(f, replace);
            ReferenceBuilder.Reference ref = ReferenceBuilder.fromTemplate(tpl.get());
            // authorship is judged on the whole art, protection on what is left after the cut
            pm.checkTemplateOwner(f, tpl.get(), ref);
            int cut = 0;
            if (bool(body, "cutOverlap")) {
                ProtectionManager.Cut c = pm.cutOverlap(ref, replace);
                ref = c.ref();
                cut = c.removed();
            }
            ProtectionManager.Check check = pm.check(f.getId(), ref, false, replace);
            Map<String, Object> out = checkBody(ref, check);
            out.put("cut", cut);
            out.put("waitSeconds", wait);
            if (!dryRun) {
                int id = pm.protect(f.getId(), replace, name, ref, "template", code, user.getId(), false, null);
                out.put("id", id);
                App.getLogger().info("Protection: {} protected \"{}\" for [{}] ({}x{} at {},{})",
                    user.getName(), name, f.getTag(), ref.width(), ref.height(), ref.x(), ref.y());
            }
            out.put("ok", true);
            json(exchange, StatusCodes.OK, out);
        } catch (ReferenceBuilder.Invalid | ProtectionManager.Refused e) {
            send(exchange, StatusCodes.BAD_REQUEST, e.getMessage());
        }
    }

    public void factionRemove(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Faction f = managedFaction(exchange, user);
        if (f == null) return;
        ProtectionManager.Work w = factionWork(exchange, f);
        if (w == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Ta frakcja nie ma takiej chronionej pracy.");
            return;
        }
        long wait = ProtectionManager.get().waitSeconds(f.getId());
        if (wait > 0) {
            send(exchange, StatusCodes.BAD_REQUEST, String.format("Chronione prace można zmienić za %s.", duration(wait)));
            return;
        }
        ProtectionManager.get().unprotect(w.row.id(), user.getId(), false);
        json(exchange, StatusCodes.OK, Map.of("ok", true));
    }

    public void factionReactivate(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Faction f = managedFaction(exchange, user);
        if (f == null) return;
        ProtectionManager.Work w = factionWork(exchange, f);
        if (w == null || w.active()) {
            send(exchange, StatusCodes.BAD_REQUEST, "Ta frakcja nie ma takiej wygasłej pracy.");
            return;
        }
        try {
            ProtectionManager.get().reactivate(w, false);
            json(exchange, StatusCodes.OK, Map.of("ok", true));
        } catch (ProtectionManager.Refused e) {
            send(exchange, StatusCodes.BAD_REQUEST, e.getMessage());
        }
    }

    // ---- staff ----

    public void adminAssign(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        if (body == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Brak danych.");
            return;
        }
        Faction f = factionByRef(string(body, "faction"));
        if (f == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Nie ma takiej frakcji.");
            return;
        }
        boolean force = bool(body, "force");
        boolean dryRun = bool(body, "dryRun");
        Integer replace = integer(body, "replace");
        ProtectionManager pm = ProtectionManager.get();
        try {
            pm.checkSlot(f, replace);
            ReferenceBuilder.Reference ref;
            String source;
            String code = templateCode(string(body, "template"));
            String defaultName;
            if (code != null) {
                Database.PublicTemplate t = App.getDatabase().getPublicTemplateByCode(code)
                    .orElseThrow(() -> new ReferenceBuilder.Invalid("Nie znaleziono tego szablonu."));
                ref = ReferenceBuilder.fromTemplate(t);
                if (!force) pm.checkTemplateOwner(f, t, ref);
                source = "template";
                defaultName = t.title;
            } else {
                Integer x1 = integer(body, "x1"), y1 = integer(body, "y1"), x2 = integer(body, "x2"), y2 = integer(body, "y2");
                if (x1 == null || y1 == null || x2 == null || y2 == null) {
                    send(exchange, StatusCodes.BAD_REQUEST, "Podaj szablon albo obszar (x1 y1 x2 y2).");
                    return;
                }
                if (Math.min(x1, x2) < 0 || Math.min(y1, y2) < 0 || Math.max(x1, x2) >= App.getWidth() || Math.max(y1, y2) >= App.getHeight()) {
                    send(exchange, StatusCodes.BAD_REQUEST, "Obszar wychodzi poza płótno.");
                    return;
                }
                Set<Integer> members = null;
                if (bool(body, "onlyMembers")) {
                    members = new HashSet<>(FactionRoster.joinTimes(f.getId()).keySet());
                    members.add(f.getOwner());
                }
                ref = ReferenceBuilder.fromCanvas(x1, y1, x2, y2, members);
                source = "canvas";
                defaultName = f.getName();
                code = null;
            }
            int cut = 0;
            if (bool(body, "cutOverlap")) {
                ProtectionManager.Cut c = pm.cutOverlap(ref, replace);
                ref = c.ref();
                cut = c.removed();
            }
            ProtectionManager.Check check = pm.check(f.getId(), ref, force, replace);
            if (force) {
                ProtectionManager.Work overlap = pm.overlapping(ref, replace);
                if (overlap != null) throw new ProtectionManager.Refused("Nachodzi na chronioną pracę \"" + overlap.row.name() + "\". Najpierw ją zmień albo usuń.");
            }
            Map<String, Object> out = checkBody(ref, check);
            out.put("cut", cut);
            if (!dryRun) {
                String name = cleanName(string(body, "name"), defaultName);
                String note = string(body, "note");
                int id = pm.protect(f.getId(), replace, name, ref, source, code, staff.getId(), true, note);
                out.put("id", id);
                App.getDatabase().insertAdminLog(staff.getId(), String.format(
                    "Protected work \"%s\" (#%d) for faction [%s] %d: %dx%d at %d,%d from %s%s%s",
                    name, id, f.getTag(), f.getId(), ref.width(), ref.height(), ref.x(), ref.y(), source,
                    replace == null ? "" : " instead of #" + replace, force ? " (forced)" : ""));
            }
            out.put("ok", true);
            json(exchange, StatusCodes.OK, out);
        } catch (ReferenceBuilder.Invalid | ProtectionManager.Refused e) {
            send(exchange, StatusCodes.BAD_REQUEST, e.getMessage());
        }
    }

    public void adminRemove(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        Integer id = body == null ? null : integer(body, "id");
        Optional<ProtectionStore.Row> row = id == null ? Optional.empty() : ProtectionStore.byId(id);
        if (row.isEmpty() || ProtectionStore.REMOVED.equals(row.get().status())) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej chronionej pracy.");
            return;
        }
        String note = string(body, "note");
        if (note != null && !note.isBlank()) ProtectionStore.setNote(id, note.trim());
        ProtectionManager.get().unprotect(id, staff.getId(), true);
        App.getDatabase().insertAdminLog(staff.getId(), String.format("Removed protected work #%d \"%s\"%s", id, row.get().name(),
            note == null || note.isBlank() ? "" : ": " + note.trim()));
        json(exchange, StatusCodes.OK, Map.of("ok", true));
    }

    public void adminNote(HttpServerExchange exchange) {
        JsonObject body = jsonBody(exchange);
        Integer id = body == null ? null : integer(body, "id");
        if (id == null || ProtectionStore.byId(id).isEmpty()) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej chronionej pracy.");
            return;
        }
        String note = string(body, "note");
        ProtectionStore.setNote(id, note == null || note.isBlank() ? null : note.trim());
        ProtectionManager.get().reload();
        json(exchange, StatusCodes.OK, Map.of("ok", true));
    }

    public void adminLiftWait(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        Faction f = factionByRef(body == null ? null : string(body, "faction"));
        if (f == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej frakcji.");
            return;
        }
        ProtectionManager.get().liftWait(f.getId());
        App.getDatabase().insertAdminLog(staff.getId(), String.format("Lifted the protected work change wait of faction [%s] %d", f.getTag(), f.getId()));
        json(exchange, StatusCodes.OK, Map.of("ok", true));
    }

    public void adminReactivate(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        Integer id = body == null ? null : integer(body, "id");
        ProtectionManager.Work w = id == null ? null : ProtectionManager.get().work(id);
        if (w == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej chronionej pracy.");
            return;
        }
        try {
            ProtectionManager.get().reactivate(w, true);
            App.getDatabase().insertAdminLog(staff.getId(), String.format("Reactivated protected work #%d \"%s\"", id, w.row.name()));
            json(exchange, StatusCodes.OK, Map.of("ok", true));
        } catch (ProtectionManager.Refused e) {
            send(exchange, StatusCodes.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * PLVTuber one-faction rule, for the players who were in several factions before it:
     *   GET  /admin/protection/multi   who is in more than one faction
     *   POST /admin/protection/leave   {user, faction}: takes the player out of that faction
     */
    public void adminMulti(HttpServerExchange exchange) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (space.pxls.user.FactionRoster.MultiMember m : space.pxls.user.FactionRoster.multiMembers()) {
            List<Map<String, Object>> fs = new java.util.ArrayList<>();
            for (int fid : m.factions()) {
                FactionManager.getInstance().getByID(fid).ifPresent(f -> fs.add(Map.of(
                    "id", f.getId(), "tag", f.getTag(), "name", f.getName(), "owner", f.getOwner() == m.uid())));
            }
            out.add(Map.of("user", m.username(), "uid", m.uid(), "factions", fs));
        }
        json(exchange, StatusCodes.OK, out);
    }

    public void adminLeave(HttpServerExchange exchange) {
        User staff = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        Faction f = factionByRef(body == null ? null : string(body, "faction"));
        User player = body == null || string(body, "user") == null ? null : App.getUserManager().getByName(string(body, "user"));
        if (f == null || player == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej frakcji albo gracza.");
            return;
        }
        if (f.getOwner() == player.getId()) {
            send(exchange, StatusCodes.BAD_REQUEST, "To właściciel tej frakcji. Najpierw przekaż frakcję komuś innemu.");
            return;
        }
        if (space.pxls.user.FactionRoster.roleOf(f.getId(), player.getId()).isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "Ten gracz nie należy do tej frakcji.");
            return;
        }
        FactionManager.getInstance().leaveFaction(f.getId(), player.getId());
        if (player.getDisplayedFaction().map(df -> df.getId() == f.getId()).orElse(false)) {
            player.setDisplayedFaction(null, false, true);
        }
        App.getDatabase().insertAdminLog(staff.getId(), String.format("Took %s out of faction [%s] %d (one faction per player)", player.getName(), f.getTag(), f.getId()));
        json(exchange, StatusCodes.OK, Map.of("ok", true));
    }

    /** Staff overview: every current work with notes, change waits and the last day's damage count. */
    public void adminList(HttpServerExchange exchange) {
        ProtectionManager pm = ProtectionManager.get();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ProtectionManager.Work w : pm.works()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("work", pm.summary(w));
            r.put("source", w.row.source());
            r.put("templateCode", w.row.templateCode());
            r.put("staffNote", w.row.staffNote());
            r.put("lowSince", w.lowSince == null ? null : w.lowSince.toEpochMilli());
            r.put("waitSeconds", pm.waitSeconds(w.row.fid()));
            r.put("allowance", pm.allowance(w.row.fid()));
            r.put("damage24h", ProtectionStore.damage(w.row.id(), 24 * 3600, 10_000).size());
            rows.add(r);
        }
        json(exchange, StatusCodes.OK, Map.of("works", rows, "rules", rules()));
    }

    // ---- helpers ----

    private static Map<String, Object> checkBody(ReferenceBuilder.Reference ref, ProtectionManager.Check check) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("x", ref.x());
        out.put("y", ref.y());
        out.put("width", ref.width());
        out.put("height", ref.height());
        out.put("cells", check.cells());
        out.put("matching", check.matching());
        out.put("byMembers", check.byMembers());
        out.put("finished", check.finished());
        out.put("byMembersShare", check.theirs());
        return out;
    }

    static String duration(long seconds) {
        long h = seconds / 3600, m = (seconds % 3600) / 60;
        if (h > 0) return m > 0 ? String.format("%d h %d min", h, m) : String.format("%d h", h);
        return String.format("%d min", Math.max(1, m));
    }

    private static String cleanName(String name, String fallback) {
        String n = name == null || name.isBlank() ? fallback : name;
        if (n == null || n.isBlank()) n = "Chroniona praca";
        n = n.replaceAll("[\\p{Cntrl}]", "").trim();
        return n.length() > MAX_NAME ? n.substring(0, MAX_NAME) : n;
    }

    /** A code, a "#tpl=code" fragment or a whole link. */
    static String templateCode(String input) {
        if (input == null || input.isBlank()) return null;
        Matcher m = TPL.matcher(input.trim());
        return m.find() ? m.group(1) : null;
    }

    private static Faction managedFaction(HttpServerExchange exchange, User user) {
        Faction f = factionFromPath(exchange);
        if (f == null) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiej frakcji.");
            return null;
        }
        if (user == null || !FactionRoster.canManage(f.getId(), user.getId())) {
            send(exchange, StatusCodes.FORBIDDEN, "Chronioną pracą zarządza właściciel albo oficer frakcji.");
            return null;
        }
        if (user.isBanned()) {
            send(exchange, StatusCodes.FORBIDDEN, "Masz bana.");
            return null;
        }
        return f;
    }

    private static Faction factionFromPath(HttpServerExchange exchange) {
        try {
            return FactionManager.getInstance().getByID(Integer.parseInt(query(exchange, "fid"))).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** A faction by id or by tag (CLI convenience). */
    static Faction factionByRef(String ref) {
        if (ref == null || ref.isBlank()) return null;
        String r = ref.trim();
        try {
            return FactionManager.getInstance().getByID(Integer.parseInt(r)).orElse(null);
        } catch (NumberFormatException ignored) {
        }
        Integer id = App.getDatabase().jdbi().withHandle(h -> h.select("SELECT id FROM faction WHERE LOWER(tag) = LOWER(:t) ORDER BY id LIMIT 1")
            .bind("t", r).mapTo(Integer.class).findOne().orElse(null));
        return id == null ? null : FactionManager.getInstance().getByID(id).orElse(null);
    }

    /**
     * The faction's work named by {id} in the body; without an id, its only work (older clients
     * and factions with one work).
     */
    private static ProtectionManager.Work factionWork(HttpServerExchange exchange, Faction f) {
        List<ProtectionManager.Work> mine = ProtectionManager.get().worksOf(f.getId());
        Integer id = integer(jsonBody(exchange), "id");
        if (id == null) return mine.size() == 1 ? mine.get(0) : null;
        for (ProtectionManager.Work w : mine) if (w.row.id() == id) return w;
        return null;
    }

    private static ProtectionManager.Work workFromPath(HttpServerExchange exchange) {
        try {
            return ProtectionManager.get().work(Integer.parseInt(query(exchange, "id")));
        } catch (Exception e) {
            return null;
        }
    }

    static String query(HttpServerExchange exchange, String name) {
        var values = exchange.getQueryParameters().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static JsonObject jsonBody(HttpServerExchange exchange) {
        JsonElement el = exchange.getAttachment(JsonReader.ATTACHMENT_KEY);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static String string(JsonObject body, String key) {
        if (body == null) return null;
        JsonElement el = body.get(key);
        return el == null || el.isJsonNull() || !el.isJsonPrimitive() ? null : el.getAsString();
    }

    private static Integer integer(JsonObject body, String key) {
        String s = string(body, key);
        try {
            return s == null ? null : (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean bool(JsonObject body, String key) {
        String s = string(body, key);
        return s != null && (s.equals("true") || s.equals("1"));
    }

    static void json(HttpServerExchange exchange, int status, Object body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(App.getGson().toJson(body));
    }

    static void send(HttpServerExchange exchange, int status, String body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(body);
    }
}
