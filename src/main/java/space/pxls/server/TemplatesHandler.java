package space.pxls.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.form.FormData;
import io.undertow.server.handlers.form.FormDataParser;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import io.undertow.websockets.core.WebSocketChannel;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.filter.WordFilter;
import space.pxls.filter.WordRules;
import space.pxls.server.packets.socket.ServerAlert;
import space.pxls.user.User;
import space.pxls.util.AuthReader;
import space.pxls.util.JsonReader;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.apache.commons.text.StringEscapeUtils.escapeHtml4;

/**
 * PLVTuber: shared templates. A player shares the template on their canvas as a short link
 * (#tpl=CODE, a random 10-character code, so links cannot be found by counting): image, position, width and name are kept here, so a file from their computer can be
 * shared too and the link does not break when an image host does. There is no public list and
 * no review; staff see what was shared lately and take a link down when it is abused (and ban
 * the author as for anything else).
 *
 *   GET  /templates                     the caller's own links + limits           (board.info)
 *   GET  /templates/{code}              one template (what a link opens)          (board.info)
 *   GET  /templates/{code}/image        its PNG                                   (board.info)
 *   POST /templates                     share: JSON title, image (PNG data URL),
 *                                       x, y, width, convertMode, style           (templates.share)
 *   POST /templates/snapshot            from the canvas: JSON x1, y1, x2, y2,
 *                                       title, style (the server reads the board) (templates.share)
 *   POST /templates/{code}/move         author: JSON x, y, width, style           (templates.share)
 *   POST /templates/{code}/delete       author: remove the link                   (templates.share)
 *
 *   GET  /admin/templates?status=active|hidden                                    (templates.moderate)
 *   POST /admin/templates/hide    id, reason                                      (templates.moderate)
 *   POST /admin/templates/restore id                                              (templates.moderate)
 *
 * A link that staff took down opens for nobody but its author and staff; the author is told
 * why (alert when online, and the reason in their own list).
 */
public class TemplatesHandler {
    public static final String ACTIVE = "active";
    public static final String HIDDEN = "hidden";
    private static final Set<String> STATUSES = Set.of(ACTIVE, HIDDEN);
    private static final Set<String> CONVERT_MODES = Set.of("unconverted", "nearestCustom");

    private static final int MAX_TITLE = 60;
    private static final int MAX_REASON = 200;
    // The request (base64 image + JSON) has to fit nginx's default 1 MB body limit.
    private static final int MAX_IMAGE_BYTES = 700 * 1024;
    private static final int MAX_IMAGE_SIDE = 2048;
    private static final int STAFF_LIST_LIMIT = 300;
    private static final String PNG_PREFIX = "data:image/png;base64,";
    private static final String DEFAULT_TITLE = "Szablon";

    // --- what clients see ---------------------------------------------------------------------

    public static final class TemplateView {
        /** staff only (the mod panel acts by id); everyone else knows a template by its code */
        final Integer id;
        final String code;
        final String title;
        final String author;
        final int x;
        final int y;
        final int width;
        final int imageWidth;
        final int imageHeight;
        final String convertMode;
        final String style;
        final boolean fromCanvas;
        final String image;
        final String status;
        final String reason;
        final String hiddenBy;
        final long hiddenAt;
        final long createdAt;

        TemplateView(Database.PublicTemplate t, boolean withModeration) {
            this.id = withModeration ? t.id : null;
            this.code = t.code;
            this.title = t.title;
            this.author = t.author;
            this.x = t.x;
            this.y = t.y;
            this.width = t.width;
            this.imageWidth = t.imageWidth;
            this.imageHeight = t.imageHeight;
            this.convertMode = t.convertMode;
            this.style = t.style;
            this.fromCanvas = t.fromCanvas;
            // The image never changes for an id (a new image is a new link).
            this.image = "/templates/" + t.code + "/image";
            this.status = t.status;
            this.reason = withModeration ? t.reason : null;
            this.hiddenBy = withModeration && HIDDEN.equals(t.status) ? t.reviewedBy : null;
            this.hiddenAt = HIDDEN.equals(t.status) ? t.reviewedAt : 0;
            this.createdAt = t.createdAt;
        }
    }

    private static boolean isOwnerOrStaff(User user, Database.PublicTemplate t) {
        return user != null && (user.getId() == t.uid || user.hasPermission("templates.moderate"));
    }

    private static boolean canSee(User user, Database.PublicTemplate t) {
        return ACTIVE.equals(t.status) || isOwnerOrStaff(user, t);
    }

    // --- player endpoints ---------------------------------------------------------------------

    public void list(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("signedIn", user != null);
        body.put("canShare", user != null && user.hasPermission("templates.share") && !user.isBanned());
        body.put("limits", Map.of(
            "links", maxLinks(),
            "titleLength", MAX_TITLE,
            "imageSide", MAX_IMAGE_SIDE,
            "imageBytes", MAX_IMAGE_BYTES,
            "snapshotSide", snapshotMaxSide()));
        List<TemplateView> mine = new ArrayList<>();
        if (user != null) {
            for (Database.PublicTemplate t : App.getDatabase().listPublicTemplatesOf(user.getId())) {
                mine.add(new TemplateView(t, true));
            }
        }
        body.put("mine", mine);
        body.put("factions", user == null ? List.of() : factionLists(user));
        sendJson(exchange, StatusCodes.OK, body);
    }

    // --- PLVTuber: faction template lists (see FactionTemplates) ---------------------------------

    /** One faction's list as the Templates panel shows it. */
    record FactionTemplateView(TemplateView template, String addedBy, long addedAt, boolean canRemove, boolean isProtected,
                               boolean protectionActive) {}

    record FactionList(int id, String name, String tag, int color, boolean canManage, int max,
                       List<ProtectedView> works, int allowance, int membersPerExtraWork, List<FactionTemplateView> templates) {}

    /** One of the faction's protected works, so the panel can offer "instead of" when it is full. */
    record ProtectedView(int id, String name, String code, boolean active, String lapseReason) {}

    private static List<FactionList> factionLists(User user) {
        List<FactionList> out = new ArrayList<>();
        for (space.pxls.data.DBFaction f : App.getDatabase().getFactionsForUID(user.getId())) {
            boolean manage = space.pxls.user.FactionRoster.canManage(f.id, user.getId());
            space.pxls.protection.ProtectionManager pm = space.pxls.protection.ProtectionManager.get();
            List<space.pxls.protection.ProtectionManager.Work> works = pm.worksOf(f.id);
            List<ProtectedView> protectedViews = new ArrayList<>();
            java.util.Set<String> protectedCodes = new java.util.HashSet<>();
            java.util.Set<String> activeCodes = new java.util.HashSet<>();
            for (var w : works) {
                protectedViews.add(new ProtectedView(w.row.id(), w.row.name(), w.row.templateCode(), w.active(), w.row.lapseReason()));
                if (w.row.templateCode() == null) continue;
                protectedCodes.add(w.row.templateCode());
                if (w.active()) activeCodes.add(w.row.templateCode());
            }
            List<FactionTemplateView> views = new ArrayList<>();
            for (space.pxls.user.FactionTemplates.Entry e : space.pxls.user.FactionTemplates.of(f.id)) {
                Optional<Database.PublicTemplate> t = App.getDatabase().getPublicTemplate(e.templateId());
                if (t.isEmpty()) continue;
                views.add(new FactionTemplateView(new TemplateView(t.get(), false), e.addedByName(), e.addedAt(),
                    manage || e.addedBy() == user.getId(), protectedCodes.contains(e.code()), activeCodes.contains(e.code())));
            }
            out.add(new FactionList(f.id, f.name, f.tag, f.color, manage, space.pxls.user.FactionTemplates.MAX_PER_FACTION,
                protectedViews, pm.allowance(f.id), space.pxls.protection.ProtectionManager.membersPerExtraWork(), views));
        }
        return out;
    }

    /**
     * POST /templates/{code}/faction  JSON fid, add (true = add to the faction's list, false =
     * take it off). Any member adds; whoever added it, the owner and officers take it off.
     */
    public void faction(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        Optional<Database.PublicTemplate> found = byPathCode(exchange);
        Integer fid = body == null ? null : integer(body, "fid");
        if (user == null || fid == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Brak frakcji.");
            return;
        }
        if (found.isEmpty() || !ACTIVE.equals(found.get().status)) {
            send(exchange, StatusCodes.NOT_FOUND, "Ten szablon nie istnieje albo został usunięty.");
            return;
        }
        if (space.pxls.user.FactionRoster.roleOf(fid, user.getId()).isEmpty()) {
            send(exchange, StatusCodes.FORBIDDEN, "Nie należysz do tej frakcji.");
            return;
        }
        if (user.isBanned()) {
            send(exchange, StatusCodes.FORBIDDEN, "Masz bana.");
            return;
        }
        Database.PublicTemplate t = found.get();
        boolean add = !"false".equals(string(body, "add"));
        if (add) {
            if (space.pxls.user.FactionTemplates.find(fid, t.id).isEmpty()
                && space.pxls.user.FactionTemplates.count(fid) >= space.pxls.user.FactionTemplates.MAX_PER_FACTION) {
                send(exchange, StatusCodes.BAD_REQUEST, "Frakcja ma już " + space.pxls.user.FactionTemplates.MAX_PER_FACTION + " szablonów. Usuń któryś z listy, żeby dodać nowy.");
                return;
            }
            space.pxls.user.FactionTemplates.add(fid, t.id, user.getId());
        } else {
            Optional<space.pxls.user.FactionTemplates.Entry> entry = space.pxls.user.FactionTemplates.find(fid, t.id);
            if (entry.isEmpty()) {
                send(exchange, StatusCodes.NOT_FOUND, "Tego szablonu nie ma na liście frakcji.");
                return;
            }
            if (entry.get().addedBy() != user.getId() && !space.pxls.user.FactionRoster.canManage(fid, user.getId())) {
                send(exchange, StatusCodes.FORBIDDEN, "Szablon z listy usuwa osoba, która go dodała, właściciel albo oficer frakcji.");
                return;
            }
            space.pxls.user.FactionTemplates.remove(fid, t.id);
        }
        sendJson(exchange, StatusCodes.OK, Map.of("factions", factionLists(user)));
    }

    public void get(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Optional<Database.PublicTemplate> found = byPathCode(exchange);
        if (found.isEmpty() || !canSee(user, found.get())) {
            send(exchange, StatusCodes.NOT_FOUND, "Ten szablon nie istnieje albo został usunięty.");
            return;
        }
        sendJson(exchange, StatusCodes.OK, new TemplateView(found.get(), isOwnerOrStaff(user, found.get())));
    }

    public void image(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Optional<Database.PublicTemplate> found = byPathCode(exchange);
        Optional<byte[]> png = found.isPresent() && canSee(user, found.get())
            ? App.getDatabase().getPublicTemplateImage(found.get().id)
            : Optional.empty();
        if (png.isEmpty()) {
            send(exchange, StatusCodes.NOT_FOUND, "Ten szablon nie istnieje albo został usunięty.");
            return;
        }
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "image/png");
        exchange.getResponseHeaders().put(Headers.X_CONTENT_TYPE_OPTIONS, "nosniff");
        // Short, so a link staff take down stops showing soon; hidden ones are never shared-cached.
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, ACTIVE.equals(found.get().status)
            ? "public, max-age=300"
            : "private, no-store");
        exchange.setStatusCode(StatusCodes.OK);
        exchange.getResponseSender().send(java.nio.ByteBuffer.wrap(png.get()));
    }

    public void create(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        String title = sharerTitle(exchange, user, body, "Zmień ją w ustawieniach szablonu.");
        if (title == null) return;

        String convertMode = string(body, "convertMode");
        if (convertMode == null || !CONVERT_MODES.contains(convertMode)) convertMode = "unconverted";

        DecodedImage image;
        try {
            image = decodePng(string(body, "image"));
        } catch (BadImage e) {
            send(exchange, StatusCodes.BAD_REQUEST, e.getMessage());
            return;
        }

        Placement place = placement(body, image.width);
        if (place == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Szablon musi leżeć choć częściowo na płótnie.");
            return;
        }

        int id = App.getDatabase().createPublicTemplate(newCode(), user.getId(), title, image.png,
            image.width, image.height, place.x, place.y, place.width, convertMode, style(body));
        sendJson(exchange, StatusCodes.OK, new TemplateView(App.getDatabase().getPublicTemplate(id).orElseThrow(), true));
    }

    /**
     * What sharing and snapshots both check first: signed in, not banned, enough pixels, a free
     * link, an allowed name. Sends the refusal and returns null, or returns the cleaned title.
     */
    private static String sharerTitle(HttpServerExchange exchange, User user, JsonObject body, String renameHint) {
        if (user == null) {
            send(exchange, StatusCodes.UNAUTHORIZED, "Zaloguj się, żeby udostępnić szablon.");
            return null;
        }
        if (user.isBanned()) {
            send(exchange, StatusCodes.FORBIDDEN, "Zablokowane konto nie może udostępniać szablonów.");
            return null;
        }
        if (body == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Brak danych szablonu.");
            return null;
        }
        int minPixels = App.getConfig().hasPath("templates.minPixels") ? App.getConfig().getInt("templates.minPixels") : 0;
        if (user.getAllTimePixelCount() < minPixels) {
            send(exchange, StatusCodes.FORBIDDEN, "Szablony można udostępniać po postawieniu " + minPixels + " pikseli.");
            return null;
        }
        if (App.getDatabase().countActivePublicTemplatesOf(user.getId()) >= maxLinks()) {
            send(exchange, StatusCodes.TOO_MANY_REQUESTS, "Osiągnięto limit linków do szablonów (" + maxLinks() + "). Usuń stary link w panelu Szablony, żeby dodać nowy.");
            return null;
        }
        String title = cleanText(string(body, "title"), MAX_TITLE);
        if (title.isEmpty()) title = DEFAULT_TITLE;
        if (!textAllowed(title)) {
            send(exchange, StatusCodes.BAD_REQUEST, "Ta nazwa szablonu jest niedozwolona. " + renameHint);
            return null;
        }
        return title;
    }

    /**
     * PLVTuber: "Utwórz szablon z zaznaczenia". The server reads the box from the board itself
     * (only pixels players placed; the background and starting art become transparent, empty
     * edges are cut off), so the image is exactly what is painted there, at one image pixel per
     * canvas pixel, in palette colours. The template is
     * marked from_canvas: protecting it needs the faction's members to have painted most of it.
     */
    public void snapshot(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        JsonObject body = jsonBody(exchange);
        String title = sharerTitle(exchange, user, body, "Wpisz inną.");
        if (title == null) return;
        Integer x1 = integer(body, "x1"), y1 = integer(body, "y1"), x2 = integer(body, "x2"), y2 = integer(body, "y2");
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Zaznacz obszar na płótnie.");
            return;
        }
        // whatever lies outside the canvas is simply not part of the box
        int left = Math.max(0, Math.min(x1, x2)), top = Math.max(0, Math.min(y1, y2));
        int right = Math.min(App.getWidth() - 1, Math.max(x1, x2)), bottom = Math.min(App.getHeight() - 1, Math.max(y1, y2));
        if (left > right || top > bottom) {
            send(exchange, StatusCodes.BAD_REQUEST, "Zaznaczenie leży poza płótnem.");
            return;
        }
        int maxSide = snapshotMaxSide();
        if (right - left + 1 > maxSide || bottom - top + 1 > maxSide) {
            send(exchange, StatusCodes.BAD_REQUEST, String.format("Zaznaczenie może mieć najwyżej %d×%d pikseli.", maxSide, maxSide));
            return;
        }
        space.pxls.protection.ReferenceBuilder.Reference ref = space.pxls.protection.ReferenceBuilder.paintedOnCanvas(left, top, right, bottom);
        if (ref.count() == 0) {
            send(exchange, StatusCodes.BAD_REQUEST, "W zaznaczeniu nie ma żadnych pikseli postawionych przez graczy.");
            return;
        }
        byte[] png;
        try {
            png = canvasPng(ref);
        } catch (IOException e) {
            send(exchange, StatusCodes.INTERNAL_SERVER_ERROR, "Nie udało się zapisać obrazka.");
            return;
        }
        int id = App.getDatabase().createPublicTemplate(newCode(), user.getId(), title, png,
            ref.width(), ref.height(), ref.x(), ref.y(), -1, "unconverted", style(body), true);
        App.getLogger().info("Templates: {} made a template from the canvas, {}x{} at {},{}", user.getName(), ref.width(), ref.height(), ref.x(), ref.y());
        sendJson(exchange, StatusCodes.OK, new TemplateView(App.getDatabase().getPublicTemplate(id).orElseThrow(), true));
    }

    /** One image pixel per cell, in the palette's colours; cells outside the work are transparent. */
    private static byte[] canvasPng(space.pxls.protection.ReferenceBuilder.Reference ref) throws IOException {
        List<space.pxls.palette.Color> palette = App.getPalette().getColors();
        int[] argb = new int[palette.size()];
        for (int i = 0; i < argb.length; i++) argb[i] = 0xFF000000 | Integer.parseInt(palette.get(i).getValue(), 16);
        BufferedImage img = new BufferedImage(ref.width(), ref.height(), BufferedImage.TYPE_INT_ARGB);
        for (int cy = 0; cy < ref.height(); cy++) {
            for (int cx = 0; cx < ref.width(); cx++) {
                int c = ref.cells()[cy * ref.width() + cx] & 0xFF;
                img.setRGB(cx, cy, c < argb.length ? argb[c] : 0);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(img, "png", out)) throw new IOException("no png writer");
        return out.toByteArray();
    }

    private static int snapshotMaxSide() {
        return App.getConfig().hasPath("templates.snapshotMaxSide") ? App.getConfig().getInt("templates.snapshotMaxSide") : 500;
    }

    public void move(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Optional<Database.PublicTemplate> found = byPathCode(exchange);
        if (user == null || found.isEmpty() || found.get().uid != user.getId()) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiego szablonu wśród Twoich.");
            return;
        }
        Database.PublicTemplate t = found.get();
        if (!ACTIVE.equals(t.status)) {
            send(exchange, StatusCodes.CONFLICT, "Ten link zdjęła moderacja.");
            return;
        }
        JsonObject body = jsonBody(exchange);
        Placement place = body == null ? null : placement(body, t.imageWidth);
        if (place == null) {
            send(exchange, StatusCodes.BAD_REQUEST, "Szablon musi leżeć choć częściowo na płótnie.");
            return;
        }
        App.getDatabase().movePublicTemplate(t.id, place.x, place.y, place.width, body.has("style") ? style(body) : t.style);
        sendJson(exchange, StatusCodes.OK, new TemplateView(App.getDatabase().getPublicTemplate(t.id).orElseThrow(), true));
    }

    public void delete(HttpServerExchange exchange) {
        User user = exchange.getAttachment(AuthReader.USER);
        Optional<Database.PublicTemplate> found = byPathCode(exchange);
        if (user == null || found.isEmpty() || found.get().uid != user.getId()) {
            send(exchange, StatusCodes.NOT_FOUND, "Nie ma takiego szablonu wśród Twoich.");
            return;
        }
        Database.PublicTemplate t = found.get();
        if (HIDDEN.equals(t.status)) {
            // kept for staff: deleting would also clear the record of why it was taken down
            send(exchange, StatusCodes.CONFLICT, "Ten link zdjęła moderacja, nie można go usunąć.");
            return;
        }
        App.getDatabase().deletePublicTemplate(t.id);
        sendJson(exchange, StatusCodes.OK, Map.of("deleted", t.code));
    }

    // --- staff --------------------------------------------------------------------------------

    public void adminList(HttpServerExchange exchange) {
        String status = query(exchange, "status");
        if (status == null || status.isEmpty()) status = ACTIVE;
        if (!STATUSES.contains(status)) {
            send(exchange, StatusCodes.BAD_REQUEST, "status: active or hidden");
            return;
        }
        List<TemplateView> out = new ArrayList<>();
        for (Database.PublicTemplate t : App.getDatabase().listPublicTemplates(status, STAFF_LIST_LIMIT)) {
            out.add(new TemplateView(t, true));
        }
        sendJson(exchange, StatusCodes.OK, Map.of(
            "status", status,
            "templates", out,
            "counts", Map.of(
                ACTIVE, App.getDatabase().countPublicTemplates(ACTIVE),
                HIDDEN, App.getDatabase().countPublicTemplates(HIDDEN))));
    }

    public void hide(HttpServerExchange exchange) {
        moderate(exchange, ACTIVE, HIDDEN, true);
    }

    public void restore(HttpServerExchange exchange) {
        moderate(exchange, HIDDEN, ACTIVE, false);
    }

    private void moderate(HttpServerExchange exchange, String from, String to, boolean needsReason) {
        User staff = exchange.getAttachment(AuthReader.USER);
        int id;
        try {
            id = Integer.parseInt(String.valueOf(form(exchange, "id")).trim());
        } catch (NumberFormatException e) {
            send(exchange, StatusCodes.BAD_REQUEST, "Bad id");
            return;
        }
        Optional<Database.PublicTemplate> found = App.getDatabase().getPublicTemplate(id);
        if (staff == null || found.isEmpty()) {
            send(exchange, StatusCodes.NOT_FOUND, "No such template");
            return;
        }
        Database.PublicTemplate t = found.get();
        String reason = cleanText(form(exchange, "reason"), MAX_REASON);
        if (needsReason && reason.isEmpty()) {
            send(exchange, StatusCodes.BAD_REQUEST, "A reason is required");
            return;
        }
        if (!App.getDatabase().setPublicTemplateStatus(id, from, to, staff.getId(), needsReason ? reason : null)) {
            send(exchange, StatusCodes.CONFLICT, "The template is " + t.status + " now");
            return;
        }
        App.getDatabase().insertAdminLog(staff.getId(), String.format("template #%d \"%s\" by %s: %s%s",
            id, t.title, t.author, HIDDEN.equals(to) ? "taken down" : "restored", reason.isEmpty() ? "" : " (" + reason + ")"));
        if (HIDDEN.equals(to)) tellAuthor(t, reason);
        sendJson(exchange, StatusCodes.OK, new TemplateView(App.getDatabase().getPublicTemplate(id).orElseThrow(), true));
    }

    private static void tellAuthor(Database.PublicTemplate t, String reason) {
        User author = App.getUserManager().getByID(t.uid);
        if (author == null || author.getConnections().isEmpty()) return;
        String message = "Moderacja zdjęła Twój szablon „" + t.title + "”, link już nie działa. Powód: " + reason;
        ServerAlert packet = new ServerAlert("PLVTuber", escapeHtml4(message));
        for (WebSocketChannel channel : author.getConnections()) App.getServer().send(channel, packet);
    }

    // --- validation ---------------------------------------------------------------------------

    private static final Set<String> STYLE_NAMES = Set.of("source", "one", "one-keep", "dotted-small", "dotted-big", "symbols", "numbers");

    /**
     * The template style from the body: a built-in style name (pxls-web data-style-key) or a
     * custom style's address; null for none or anything else.
     */
    private static String style(JsonObject body) {
        String style = string(body, "style");
        if (style == null || style.isBlank() || "source".equals(style)) return null;
        if (STYLE_NAMES.contains(style)) return style;
        if (style.length() <= 500 && style.matches("(?i)^https?://\\S+$")) return style;
        return null;
    }

    private record Placement(int x, int y, int width) {}

    /**
     * x, y and width (-1 = the image's own width) from the body, or null when the template would
     * not touch the canvas at all.
     */
    private static Placement placement(JsonObject body, int imageWidth) {
        Integer x = integer(body, "x");
        Integer y = integer(body, "y");
        Integer width = integer(body, "width");
        if (x == null || y == null) return null;
        int w = width == null || width <= 0 || width == imageWidth ? -1 : width;
        if (w > MAX_IMAGE_SIDE * 4) return null;
        int shownWidth = w == -1 ? imageWidth : w;
        if (x <= -shownWidth || x >= App.getWidth() || y < -MAX_IMAGE_SIDE * 4 || y >= App.getHeight()) return null;
        return new Placement(x, y, w);
    }

    private record DecodedImage(byte[] png, int width, int height) {}

    private static final class BadImage extends Exception {
        BadImage(String message) {
            super(message);
        }
    }

    /**
     * The client sends the template as a PNG data URL. The size is read before the image is
     * decoded (a small file can claim a huge size), and the image is written out again, so only
     * plain pixels are kept (no metadata, nothing that only looks like a PNG).
     */
    private static DecodedImage decodePng(String dataUrl) throws BadImage {
        if (dataUrl == null || !dataUrl.startsWith(PNG_PREFIX)) throw new BadImage("Brak obrazka szablonu.");
        if (dataUrl.length() - PNG_PREFIX.length() > (MAX_IMAGE_BYTES / 3 + 1) * 4) {
            throw new BadImage("Obrazek jest za duży (najwyżej " + (MAX_IMAGE_BYTES / 1024) + " KB).");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(dataUrl.substring(PNG_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new BadImage("Nie udało się odczytać obrazka.");
        }
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("png");
            if (in == null || !readers.hasNext()) throw new BadImage("Nie udało się odczytać obrazka.");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w < 1 || h < 1 || w > MAX_IMAGE_SIDE || h > MAX_IMAGE_SIDE) {
                    throw new BadImage("Obrazek może mieć najwyżej " + MAX_IMAGE_SIDE + " × " + MAX_IMAGE_SIDE + " pikseli.");
                }
                BufferedImage img = reader.read(0);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (!ImageIO.write(img, "png", out)) throw new BadImage("Nie udało się zapisać obrazka.");
                return new DecodedImage(out.toByteArray(), w, h);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new BadImage("To nie jest poprawny obrazek PNG.");
        }
    }

    /** One line, no control characters, at most max characters. */
    private static String cleanText(String text, int max) {
        if (text == null) return "";
        text = text.replaceAll("[\\p{Cc}\\p{Cf}]", " ").replaceAll("\\s+", " ").trim();
        if (text.codePointCount(0, text.length()) > max) {
            text = text.substring(0, text.offsetByCodePoints(0, max)).trim();
        }
        return text;
    }

    /** The word filter's name rules, as for faction names. */
    private static boolean textAllowed(String text) {
        return !WordRules.enabled() || WordRules.get().filter().checkName(text, WordFilter.Origin.PLATFORM).allowed();
    }

    private static int maxLinks() {
        return App.getConfig().hasPath("templates.maxLinks") ? App.getConfig().getInt("templates.maxLinks") : 20;
    }

    // --- request helpers ----------------------------------------------------------------------

    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    private static final int CODE_LENGTH = 10;
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("^[A-Za-z0-9]{" + CODE_LENGTH + "}$");

    /**
     * A new link code: 10 characters from 57 (no 0/O, 1/l/I, which look alike when typed from a
     * stream), about 58 bits, so codes cannot be guessed. Checked against the table anyway.
     */
    private static String newCode() {
        for (int attempt = 0; attempt < 5; attempt++) {
            StringBuilder sb = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
            String code = sb.toString();
            if (App.getDatabase().getPublicTemplateByCode(code).isEmpty()) return code;
        }
        throw new IllegalStateException("could not find a free template code");
    }

    /** The template whose code is in the path ({code}). */
    private static Optional<Database.PublicTemplate> byPathCode(HttpServerExchange exchange) {
        String code = query(exchange, "code");
        if (code == null || !CODE.matcher(code).matches()) return Optional.empty();
        return App.getDatabase().getPublicTemplateByCode(code);
    }

    private static JsonObject jsonBody(HttpServerExchange exchange) {
        JsonElement el = exchange.getAttachment(JsonReader.ATTACHMENT_KEY);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static String string(JsonObject body, String key) {
        JsonElement el = body.get(key);
        return el == null || el.isJsonNull() || !el.isJsonPrimitive() ? null : el.getAsString();
    }

    private static Integer integer(JsonObject body, String key) {
        JsonElement el = body.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        try {
            double d = el.getAsDouble();
            if (Double.isNaN(d) || Double.isInfinite(d) || Math.abs(d) > 1_000_000) return null;
            return (int) Math.round(d);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String query(HttpServerExchange exchange, String name) {
        Deque<String> values = exchange.getQueryParameters().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static String form(HttpServerExchange exchange, String name) {
        FormData data = exchange.getAttachment(FormDataParser.FORM_DATA);
        if (data == null) return null;
        FormData.FormValue value = data.getFirst(name);
        return value == null ? null : value.getValue();
    }

    private static void sendJson(HttpServerExchange exchange, int status, Object body) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-store");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(App.getGson().toJson(body));
    }

    private static void send(HttpServerExchange exchange, int status, String text) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; charset=utf-8");
        exchange.setStatusCode(status);
        exchange.getResponseSender().send(text);
    }
}
