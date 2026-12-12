package space.pxls.server;

import kong.unirest.*;
import com.typesafe.config.Config;
import io.undertow.websockets.core.WebSocketChannel;

import kong.unirest.json.JSONArray;
import org.apache.commons.text.StringEscapeUtils;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;
import kong.unirest.json.JSONObject;

import space.pxls.App;
import space.pxls.data.DBChatMessage;
import space.pxls.data.DBPixelPlacementFull;
import space.pxls.data.DBWarning;
import space.pxls.server.packets.chat.*;
import space.pxls.server.packets.socket.*;
import space.pxls.user.Faction;
import space.pxls.user.IpBanGuard;
import space.pxls.user.User;
import space.pxls.filter.ChatFilterEnforcer;
import space.pxls.filter.WordFilter;
import space.pxls.filter.WordRules;
import space.pxls.util.RateLimitFactory;

import java.io.*;
import java.net.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.apache.commons.text.StringEscapeUtils.escapeHtml4;

public class PacketHandler {
    private UndertowServer server;
    private int numAllCons = 0;
    // PLVTuber: open sockets without a signed-in player (guests watching), for the "Online" count
    private final java.util.concurrent.atomic.AtomicInteger guestCons = new java.util.concurrent.atomic.AtomicInteger();
    private int previousUserCount = 0;

    public int getCooldown() {
        Config config = App.getConfig();

        String cooldownType = config.getString("cooldownType").toLowerCase();
        if (cooldownType.equalsIgnoreCase("activity")) {
            double x = server.getNonIdledUsersCount();
            double s = config.getDouble("activityCooldown.steepness");
            double u = config.getDouble("activityCooldown.userOffset");
            double t = config.getDouble("activityCooldown.globalOffset");

            // Formula by Atomic10 and c4rt
            // https://www.desmos.com/calculator/sgphb1abzi
            double cooldown = s * Math.sqrt(x + u) + t;

            double multiplier = config.getDouble("activityCooldown.multiplier");
            cooldown *= multiplier;

            return (int) Math.abs(cooldown);
        } else {
            return (int) config.getDuration("staticCooldown.time", TimeUnit.SECONDS);
        }
    }

    private final CursorTracker cursors;

    public PacketHandler(UndertowServer server) {
        this.server = server;
        this.cursors = new CursorTracker(server);
    }

    public void userdata(WebSocketChannel channel, User user) {
        if (user != null) {
            ServerUserInfo info = new ServerUserInfo(
                    user.getName(),
                    user.getAllRoles(),
                    user.getPixelCount(),
                    user.getAllTimePixelCount(),
                    user.isBanned(),
                    user.getBanExpiryTime(),
                    user.getBanReason(),
                    user.loginsWithIP() ? "ip" : "service",
                    user.getPlaceOverrides(),
                    !user.canChat(),
                    user.getEffectiveChatBanReason(),
                    user.isEffectivelyPermaChatbanned(),
                    user.getChatbanExpiryTime(),
                    user.isRenameRequested(true),
                    user.getVisibleLogins(),
                    user.getChatNameColor(),
                    user.getAllExternalLogins()
            );
            info.banRollback = user.isBanned() ? user.getBanRollbackSeconds() : 0;
            server.send(channel, info);
            sendAvailablePixels(channel, user, "auth");
        }
    }

    public void connect(WebSocketChannel channel, User user) {
        cursors.sendSnapshot(channel);
        if (user != null) {
            userdata(channel, user);
            sendCooldownData(channel, user);
            // PLVTuber: answers to the player's reports they have not dismissed yet
            var feedback = App.getDatabase().getUnseenReportFeedback(user.getId());
            if (!feedback.isEmpty()) server.send(channel, new ServerReportFeedback(feedback));
            // PLVTuber: warnings they have not confirmed yet (after the answers, so on top)
            var warnings = App.getDatabase().getUnseenWarnings(user.getId());
            if (!warnings.isEmpty()) {
                server.send(channel, new ServerWarnings(warnings.stream().map(DBWarning::toPlayerView).toList()));
            }
            user.flagForCaptcha();
            server.addAuthedUser(user);

            user.tickStack(false); // pop the whole pixel stack
            sendAvailablePixels(channel, user, "connect");
        } else {
            guestCons.incrementAndGet();
        }
        numAllCons++;
        // PLVTuber: the page asks /users before its socket is open, so it would miss itself
        server.send(channel, new ServerUsers(server.getOnlineCount()));
    }

    public void disconnect(WebSocketChannel channel, User user) {
        if (user != null && user.getConnections().size() == 0) {
            server.removeAuthedUser(user);
            cursors.remove(user);
        }
        if (user == null) guestCons.updateAndGet(n -> Math.max(0, n - 1));
        numAllCons--;
    }

    public void accept(WebSocketChannel channel, User user, Object obj, String ip) {
        if (user == null) return;
        // PLVTuber: an IP ban made while the player is online catches them at their next action
        if ((obj instanceof ClientPlace || obj instanceof ClientUndo || obj instanceof ClientChatMessage)
                && IpBanGuard.enforce(user, ip)) return;
        if (obj instanceof ClientPlace && user.hasPermission("board.place")) handlePlace(channel, user, ((ClientPlace) obj), ip);
        if (obj instanceof ClientCursor) cursors.update(user, ((ClientCursor) obj).getX(), ((ClientCursor) obj).getY());
        if (obj instanceof ClientUndo && user.hasPermission("board.undo")) handleUndo(channel, user, ((ClientUndo) obj), ip);
        if (obj instanceof ClientCaptcha) handleCaptcha(channel, user, ((ClientCaptcha) obj));
        if (obj instanceof ClientShadowBanMe) handleShadowBanMe(channel, user, ((ClientShadowBanMe) obj));
        if (obj instanceof ClientBanMe) handleBanMe(channel, user, ((ClientBanMe) obj));
        if (App.isChatEnabled()) {
            if (obj instanceof ClientChatbanState) handleChatbanState(channel, user, ((ClientChatbanState) obj));
            if (obj instanceof ClientChatMessage && user.hasPermission("chat.send")) handleChatMessage(channel, user, ((ClientChatMessage) obj));
            if (obj instanceof ClientChatLookup && user.hasPermission("chat.lookup")) handleChatLookup(channel, user, ((ClientChatLookup) obj));
        }
        if (obj instanceof ClientAdminPlacementOverrides && user.hasPermission("user.admin")) handlePlacementOverrides(channel, user, ((ClientAdminPlacementOverrides) obj));
        if (obj instanceof ClientAdminMessage && user.hasPermission("user.alert")) handleAdminMessage(channel, user, ((ClientAdminMessage) obj));
    }

    private void handleAdminMessage(WebSocketChannel channel, User user, ClientAdminMessage obj) {
        User u = App.getUserManager().getByName(obj.getUsername());
        if (u != null) {
            ServerAlert msg = new ServerAlert(user.getName(), escapeHtml4(obj.getMessage()));
            App.getDatabase().insertAdminLog(user.getId(), String.format("Sent an alert to %s (UID: %d) with the content: %s", u.getName(), u.getId(), escapeHtml4(obj.getMessage())));
            for (WebSocketChannel ch : u.getConnections()) {
                server.send(ch, msg);
            }
        }
    }

    private void handleChatLookup(WebSocketChannel channel, User user, ClientChatLookup obj) {
        ServerChatLookup scl;
        String username = obj.getArg();
        if (obj.getMode().equalsIgnoreCase("cmid")) {
            Integer i = null;
            try {
                i = Integer.parseInt(obj.getArg());
            } catch (NumberFormatException nfe) {
                server.send(channel, new ServerError("Invalid message ID supplied"));
            }
            if (i != null) {
                DBChatMessage chatMessage = App.getDatabase().getChatMessageByID(i);
                if (chatMessage != null) {
                    User fromChatMessage = App.getUserManager().getByID(chatMessage.author_uid);
                    username = fromChatMessage != null ? fromChatMessage.getName() : null;
                }
            }
        }
        scl = username != null ? App.getDatabase().runChatLookupForUsername(username, App.getConfig().getInt("chat.chatLookupScrollbackAmount")) : null;
        server.send(channel, scl == null ? new ServerError("User doesn't exist") : scl);
    }

    private void handleShadowBanMe(WebSocketChannel channel, User user, ClientShadowBanMe obj) {
        if (!user.isBanned() && !user.isShadowBanned()) {
            App.getDatabase().insertAdminLog(user.getId(), String.format("shadowban %s with reason: self-shadowban via script; %s", user.getName(), obj.getReason()));
            int pixels = user.getPixelCount();
            user.shadowBan(space.pxls.user.BanRules.reason(space.pxls.user.BanRules.CANVAS_BOTS,
                    String.format("Automatyczny ban: strona wykryła skrypt (%s).", obj.getReason())), 999*24*3600, user);
            reportAutoBan(user, String.format(
                    "Automatyczny shadowban: strona wykryła bota (%s). Gracz tego nie widzi, jego piksele (%d) zostały cofnięte. Sprawdź, czy to nie pomyłka.",
                    clientReason(obj.getReason()), pixels));
        }
    }

    private void handleBanMe(WebSocketChannel channel, User user, ClientBanMe obj) {
        if (!user.isBanned() && !user.isShadowBanned()) {
            String app = obj.getReason();
            App.getDatabase().insertAdminLog(user.getId(), String.format("permaban %s with reason: auto-ban via script; %s", user.getName(), app));
            user.ban(0, space.pxls.user.BanRules.reason(space.pxls.user.BanRules.CANVAS_BOTS,
                    String.format("Automatyczny ban: strona wykryła skrypt (%s).", app)), 0, user);
            reportAutoBan(user, String.format(
                    "Automatyczny ban stały: strona wykryła bota (%s). Piksele (%d) zostały na płótnie. Sprawdź, czy to nie pomyłka, i zdecyduj o cofnięciu.",
                    clientReason(app), user.getPixelCount()));
        }
    }

    /**
     * Files an automatic report so a ban the page triggered by itself shows up in Zgłoszenia,
     * not only in the admin log.
     */
    private void reportAutoBan(User user, String message) {
        Integer rid = App.getDatabase().insertServerReport(user.getId(), message);
        if (rid != null)
            App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CANVAS));
    }

    /** The detection reason comes from the client, so keep it short and one line. */
    private static String clientReason(String reason) {
        if (reason == null || reason.isBlank()) return "bez powodu";
        String oneLine = reason.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 80 ? oneLine.substring(0, 80) + "…" : oneLine;
    }

    private void handlePlacementOverrides(WebSocketChannel channel, User user, ClientAdminPlacementOverrides obj) {
        if (obj.hasIgnoreCooldown() != null) {
            user.maybeSetIgnoreCooldown(obj.hasIgnoreCooldown());
        }
        if (obj.getCanPlaceAnyColor() != null) {
            user.maybeSetCanPlaceAnyColor(obj.getCanPlaceAnyColor());
        }
        if (obj.hasIgnorePlacemap() != null) {
            user.maybeSetIgnorePlacemap(obj.hasIgnorePlacemap());
        }

        for (WebSocketChannel ch : user.getConnections()) {
            sendPlacementOverrides(ch, user);
            sendCooldownData(ch, user);
        }
    }

    private void handleUndo(WebSocketChannel channel, User user, ClientUndo cu, String ip){
        boolean _canUndo = user.canUndo(true);
        if (!_canUndo || user.undoWindowPassed()) {
            return;
        }
        if (user.isShadowBanned()) {
            user.setCooldown(0);
            sendCooldownData(user);
            return;
        }
        boolean gotLock = user.tryGetUndoLock();
        if (gotLock) {
            try {
                DBPixelPlacementFull thisPixel = App.getDatabase().getUserUndoPixel(user);
                Optional<DBPixelPlacementFull> recentPixel = App.getDatabase().getFullPixelAt(thisPixel.x, thisPixel.y);
                if (!recentPixel.isPresent()) return;
                if (thisPixel.id != recentPixel.get().id) return;

                if (user.lastPlaceWasStack()) {
                    user.setStacked(Math.min(user.getStacked() + 1, App.getConfig().getInt("stacking.maxStacked")));
                    sendAvailablePixels(user, "undo");
                }
                user.setCooldown(0);
                // PLVTuber protected works: an undone damage pixel takes its penalty with it
                if (user.lastPlaceWasDamage()) {
                    space.pxls.protection.ProtectionManager.get().afterUndo(user, thisPixel.x, thisPixel.y);
                }
                user.restorePenaltyState();
                DBPixelPlacementFull lastPixel = App.getDatabase().getPixelByID(thisPixel.secondaryId);
                if (lastPixel != null) {
                    App.getDatabase().putUserUndoPixel(lastPixel, user, thisPixel.id);
                    App.putPixel(lastPixel.x, lastPixel.y, lastPixel.color, user, false, ip, false, "user undo");
                    user.decreasePixelCounts();
                    broadcastPixelUpdate(lastPixel.x, lastPixel.y, lastPixel.color);
                    ackUndo(user, lastPixel.x, lastPixel.y);
                } else {
                    byte defaultColor = App.getDefaultPixel(thisPixel.x, thisPixel.y);
                    App.getDatabase().putUserUndoPixel(thisPixel.x, thisPixel.y, defaultColor, user, thisPixel.id);
                    user.decreasePixelCounts();
                    App.putPixel(thisPixel.x, thisPixel.y, defaultColor, user, false, ip, false, "user undo");
                    broadcastPixelUpdate(thisPixel.x, thisPixel.y, defaultColor);
                    ackUndo(user, thisPixel.x, thisPixel.y);
                }
                // PLVTuber: an undone first painting of a protected cell takes the cell out of the work again
                space.pxls.protection.ProtectionManager.get().afterUndoFinish(user, thisPixel.x, thisPixel.y);
                sendAvailablePixels(user, "undo");
                sendCooldownData(user);
                sendPixelCountUpdate(user);
            } finally {
                user.releaseUndoLock();
            }
        }
    }

    private void handlePlace(WebSocketChannel channel, User user, ClientPlace cp, String ip) {
        if (!cp.getType().equals("pixel")) {
            handlePlaceMaybe(channel, user, cp, ip);
        }
        if (cp.getX() < 0 || cp.getX() >= App.getWidth() || cp.getY() < 0 || cp.getY() >= App.getHeight()) return;
        if (user.isBanned()) return;
        if (!user.canPlaceColor(cp.getColor())) return;
        if (!App.getEventWindow().isOpen() && !user.hasPermission("board.event.ignore")) {
            RefusedPlacements.record(user, cp.getX(), cp.getY(), cp.getColor(), App.getEventWindow().state().name().toLowerCase());
            server.send(channel, new ServerAlert("PLVTuber", App.getEventWindow().closedMessage()));
            return;
        }

        if (user.canPlace()) {
            boolean gotLock = user.tryGetPlacingLock();
            if (gotLock) {
                try {
                    boolean doCaptcha = (user.isOverridingCaptcha() || App.isCaptchaEnabled()) && App.isCaptchaConfigured();
                    if (doCaptcha) {
                        int pixels = App.getConfig().getInt("captcha.maxPixels");
                        if (!user.isOverridingCaptcha() && pixels != 0) {
                            boolean allTime = App.getConfig().getBoolean("captcha.allTime");
                            doCaptcha = (allTime ? user.getAllTimePixelCount() : user.getPixelCount()) < pixels;
                        }
                    }
                    if (user.updateCaptchaFlagPrePlace() && doCaptcha) {
                        server.send(channel, new ServerCaptchaRequired());
                    } else {
                        int c = App.getPixel(cp.getX(), cp.getY());
                        boolean isInsidePlacemap = App.getCanPlace(cp.getX(), cp.getY());
                        boolean isColorDifferent = c != cp.getColor();
                        
                        int c_old = c;
                        if (user.hasIgnorePlacemap() || (isInsidePlacemap && isColorDifferent)) {
                            int seconds = getCooldown();
                            // PLVTuber protected works: a repair or damage on a protected cell has its own
                            // cooldown instead of the "painting over" one.
                            int baseCooldown = seconds;
                            space.pxls.protection.ProtectionManager.Classification protection =
                                user.hasIgnoreCooldown() || user.hasIgnorePlacemap()
                                    ? new space.pxls.protection.ProtectionManager.Classification(space.pxls.protection.ProtectionManager.Kind.NONE, null)
                                    : space.pxls.protection.ProtectionManager.get().classify(user, cp.getX(), cp.getY(), cp.getColor());
                            if (protection.kind() == space.pxls.protection.ProtectionManager.Kind.REPAIR) {
                                seconds = (int) Math.max(1, Math.round(baseCooldown * space.pxls.protection.ProtectionManager.repairMultiplier()));
                            } else if (protection.kind() == space.pxls.protection.ProtectionManager.Kind.DAMAGE) {
                                seconds = (int) Math.round(baseCooldown * space.pxls.protection.ProtectionManager.damageMultiplier());
                            } else if (c_old != 0xFF && c_old != -1 && App.getDatabase().shouldPixelTimeIncrease(user.getId(), cp.getX(), cp.getY()) && App.getConfig().getBoolean("backgroundPixel.enabled")) {
                                seconds = (int)Math.round(seconds * App.getConfig().getDouble("backgroundPixel.multiplier"));
                            }
                            boolean isDamage = protection.kind() == space.pxls.protection.ProtectionManager.Kind.DAMAGE;
                            if (user.isShadowBanned()) {
                                // ok let's just pretend to set a pixel...
                                App.logShadowbannedPixel(cp.getX(), cp.getY(), cp.getColor(), user.getName(), ip);
                                ServerPlace msg = new ServerPlace(Collections.singleton(new ServerPlace.Pixel(cp.getX(), cp.getY(), cp.getColor())));
                                for (WebSocketChannel ch : user.getConnections()) {
                                    server.send(ch, msg);
                                }
                                ackPlace(user, cp.getX(), cp.getY());
                                if (user.canUndo(false)) {
                                    server.send(channel, new ServerCanUndo(App.getConfig().getDuration("undo.window", TimeUnit.SECONDS)));
                                }
                            } else {
                                boolean modAction = cp.getColor() == 0xFF || user.hasIgnoreCooldown() || (user.hasIgnorePlacemap() && !isInsidePlacemap);
                                App.putPixel(cp.getX(), cp.getY(), cp.getColor(), user, modAction, ip, true, "");
                                broadcastPixelUpdate(cp.getX(), cp.getY(), cp.getColor());
                                ackPlace(user, cp.getX(), cp.getY());
                                sendPixelCountUpdate(user);
                                if (!modAction) {
                                    try {
                                        space.pxls.protection.ProtectionManager.get().afterPlace(user, cp.getX(), cp.getY(), cp.getColor(), protection);
                                    } catch (Exception e) {
                                        App.getLogger().error("Protection bookkeeping failed", e);
                                    }
                                }
                            }
                            if (!user.hasIgnoreCooldown()) {
                                if (user.isIdled()) {
                                    user.setIdled(false);
                                }
                                user.setLastPixelTime();
                                user.rememberPenaltyState(isDamage);
                                if (user.getStacked() > 0) {
                                    user.setLastPlaceWasStack(true);
                                    user.setStacked(user.getStacked()-1);
                                    // PLVTuber: damage from the stack is allowed; its penalty waits for the next cooldown
                                    if (isDamage) user.setPendingPenaltySeconds(Math.max(user.getPendingPenaltySeconds(), seconds));
                                    sendAvailablePixels(user, "consume");
                                } else {
                                    user.setLastPlaceWasStack(false);
                                    boolean penalised = isDamage || user.getPendingPenaltySeconds() > 0;
                                    seconds = Math.max(seconds, user.getPendingPenaltySeconds());
                                    user.setPendingPenaltySeconds(0);
                                    user.setCooldown(seconds);
                                    // PLVTuber: no stack refills while a damage penalty runs
                                    if (penalised) user.setStackBlockedUntil(System.currentTimeMillis() + seconds * 1000L);
                                    App.getDatabase().updateUserTime(user.getId(), seconds);
                                    sendAvailablePixels(user, "consume");
                                }

                                if (user.canUndo(false)) {
                                    server.send(channel, new ServerCanUndo(App.getConfig().getDuration("undo.window", TimeUnit.SECONDS)));
                                }
                            }

                            sendCooldownData(user);
                        }
                    }
                } finally {
                    user.releasePlacingLock();
                }
            }
        }
    }

    private void handlePlaceMaybe(WebSocketChannel channel, User user, ClientPlace cp, String ip) {
    }

    private void handleCaptcha(WebSocketChannel channel, User user, ClientCaptcha cc) {
        if (!user.isFlaggedForCaptcha()) return;
        if (user.isBanned()) return;

        Unirest
                .post("https://www.google.com/recaptcha/api/siteverify")
                .field("secret", App.getConfig().getString("captcha.secret"))
                .field("response", cc.getToken())
                //.field("remoteip", "null")
                .asJsonAsync(new Callback<JsonNode>() {
                    @Override
                    public void completed(HttpResponse<JsonNode> response) {
                        JsonNode body = response.getBody();

                        String hostname = App.getHost().getHost();

                        boolean success = body.getObject().getBoolean("success") && body.getObject().getString("hostname").equals(hostname);
                        if (success) {
                            user.validateCaptcha();
                        }

                        server.send(channel, new ServerCaptchaStatus(success));
                    }

                    @Override
                    public void failed(UnirestException e) {

                    }

                    @Override
                    public void cancelled() {

                    }
                });
    }

    public void handleChatbanState(WebSocketChannel channel, User user, ClientChatbanState clientChatbanState) {
        server.send(channel, new ServerChatbanState(user.isEffectivelyPermaChatbanned(), user.isChatbanned() ? user.getChatbanReason() : user.getEffectiveChatBanReason(), user.getChatbanExpiryTime()));
    }

    public void handleChatMessage(WebSocketChannel channel, User user, ClientChatMessage clientChatMessage) {
        int charLimit = Math.min(App.getConfig().getInt("chat.characterLimit"), 2048);
        if (charLimit <= 0) {
            charLimit = 2048;
        }
        Long nowMS = System.currentTimeMillis();
        String message = clientChatMessage.getMessage();
        int replyingToId = clientChatMessage.getReplyingToId();
        if (replyingToId == -1) { // Old clients may send -1 when they mean 0
            replyingToId = 0;
        }
        boolean replyShouldMention = clientChatMessage.getReplyShouldMention();
        if (message.contains("\r")) message = message.replaceAll("\r", "");
        if (message.endsWith("\n")) message = message.replaceFirst("\n$", "");
        if (message.length() > charLimit) message = message.substring(0, charLimit);
        if (user == null) { //console
            Integer cmid = App.getDatabase().createChatMessage(0, nowMS / 1000L, message, "", replyingToId, replyShouldMention, false);
            server.broadcast(new ServerChatMessage(new ChatMessage(cmid, "CONSOLE", nowMS / 1000L, message, replyingToId, replyShouldMention, null, null, 0, false, null)));
        } else {
            if (!user.canChat()) return;
            if (message.trim().length() == 0) return;
            if (user.isRenameRequested(false)) return;
            int remaining = RateLimitFactory.getTimeRemaining(DBChatMessage.class, String.valueOf(user.getId()));
            if (!user.hasPermission("chat.cooldown.ignore") && remaining > 0) {
                server.send(user, new ServerChatCooldown(remaining, message));
                return;
            }
            try {
                String toSend = message;
                if (App.getConfig().getBoolean("chat.trimInput"))
                    toSend = toSend.trim();
                Faction usersFaction = user.fetchDisplayedFaction();
                String toFilter = "";
                if (WordRules.enabled()) {
                    // Slurs: not shown, automatic chat ban, report (ChatFilterEnforcer).
                    // Swearing: shown with the words starred out; the original stays in `content`.
                    WordFilter.ChatVerdict verdict = WordRules.get().filter().checkChat(toSend);
                    if (verdict.action() == WordFilter.ChatAction.BLOCK) {
                        ChatFilterEnforcer.onBlocked(user, toSend, verdict, nowMS, replyingToId, replyShouldMention);
                        return;
                    }
                    if (verdict.action() == WordFilter.ChatAction.MASK) {
                        toSend = verdict.masked();
                        toFilter = toSend;
                    }
                }
                var messageHasLinkPattern = Pattern.compile("((?!-))(xn--)?[a-z0-9 ][a-z0-9_ -]{0,61}[a-z0-9 ]{0,1}\\.(xn--)?([a-z0-9-]{1,61}|[a-z0-9 -]{1,30}\\.[a-z ]{2,})", Pattern.MULTILINE);
                var messageHasLink = messageHasLinkPattern.matcher(message).find();
                // If chat message contains a link and the user's pixel count is below linkMinimumPixelCount in the app configuration, return
                if (user.getAllTimePixelCount() < App.getConfig().getInt("chat.linkMinimumPixelCount") && messageHasLink) {
                    server.send(user, new ServerChatMessageBlocked("You must have at least " + App.getConfig().getInt("chat.linkMinimumPixelCount") + " pixels to send links."));
                    if (App.getConfig().getBoolean("chat.linkSendToStaff")) {
                        // Blocked link messages should appear as shadow-banned messages
                        Integer cmid = App.getDatabase().createChatMessage(user.getId(), nowMS / 1000L, message, toFilter, replyingToId, replyShouldMention, true);
                        var chatMessage = new ChatMessage(cmid, user.getName(), nowMS / 1000L, toSend, replyingToId, replyShouldMention, null, user.getChatBadges(), user.getChatNameColor(), true, usersFaction);
                        server.broadcastToStaff(new ServerChatMessage(chatMessage));
                        return;
                    }
                }
                Integer cmid = App.getDatabase().createChatMessage(user.getId(), nowMS / 1000L, message, toFilter, replyingToId, replyShouldMention, user.isShadowBanned());
                var chatMessage = new ChatMessage(cmid, user.getName(), nowMS / 1000L, toSend, replyingToId, replyShouldMention, null, user.getChatBadges(), user.getChatNameColor(), user.isShadowBanned(), usersFaction);

                var barePacket = new ServerChatMessage(chatMessage);
                var userPacket = App.getSnipMode() ? barePacket.asSnipRedacted() : barePacket;
                var staffPacket = barePacket;
                if (user.isShadowBanned()) {
                    // To the user, it looks like their message was sent successfully.
                    server.send(user, userPacket.asShadowBanned());
                    // To other users, nothing was sent.
                    userPacket = null;
                    // To staff, if enabled in the config, they will be the only ones to also get the message.
                    staffPacket = App.getConfig().getBoolean("chat.showShadowBannedMessagesToStaff") ? staffPacket : null;
                }
                if (userPacket != null || staffPacket != null) {
                    Predicate<PxlsWebSocketConnection> userCanReadChat = con -> con.getUser()
                        .map(predicateUser -> predicateUser.hasPermission("chat.read"))
                        .orElse(false);
                    server.broadcastPredicateSeparateForStaff(userPacket, staffPacket, userCanReadChat);
                    if(userPacket != null) {
                        relayChatMessageToWebhooks(userPacket.getMessage(), App.getConfig().getStringList("chat.publicWebhooks"));
                    }

                    if(staffPacket != null) {
                        relayChatMessageToWebhooks(staffPacket.getMessage(), App.getConfig().getStringList("chat.staffWebhooks"));
                    }
                }
            } catch (UnableToExecuteStatementException utese) {
                utese.printStackTrace();
                System.err.println("Failed to execute the ChatMessage insert statement.");
            }
        }
    }

    private void relayChatMessageToWebhooks(ChatMessage message, List<String> webhooks) {
        // NOTE ([  ]): these are very much discord embeds at the moment.
        // see https://discord.com/developers/docs/resources/channel#embed-object
        var embed = new JSONObject();

        var description = message.getMessage_raw()
                // NOTE (Flying): This suffices for breaking markdown links.
                .replaceAll("\\[", "\\\\[");

        embed.put("description", description);
        embed.put("timestamp", Instant.ofEpochSecond(message.getDate()).toString());
        if (message.getAuthorNameColor().intValue() >= 0) {
            embed.put("color", Long.decode("0x" + App.getPalette().getColors().get(message.getAuthorNameColor().intValue()).getValue()));
        }

        var author = new JSONObject();
        var authorProfile = App.getHost()
            .resolve("profile/")
            .resolve(message.getAuthor() + "/");

        // NOTE (Flying): The pixel count badge seems to always come last.
        var pixelCount = "?k+ ";
        if (message.getBadges().size() > 0) {
            pixelCount = message.getBadges().get(message.getBadges().size() - 1).getDisplayName() + " ";
        }
        var factionTag = message.getStrippedFaction() != null ? "[" + message.getStrippedFaction().getTag() + "] " : "";
        author.put("name", pixelCount + factionTag + message.getAuthor());
        author.put("url", authorProfile);

        embed.put("author", author);

        var footer = new JSONObject();

        var footerText = String.valueOf(message.getId());

        if (message.getReplyingToId() != 0) {
            footerText += " • Replying to " + message.getReplyingToId();
        }

        footer.put("text", footerText);

        embed.put("footer", footer);

        var postDataBuilder = new JSONObject();

        postDataBuilder.put("embeds", new JSONObject[] { embed });

        var postData = postDataBuilder.toString();

        for(var hook : webhooks) {
            try {
                var connection = (HttpURLConnection) new URL(hook).openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);

                OutputStreamWriter postDataStream = new OutputStreamWriter(connection.getOutputStream(), StandardCharsets.UTF_8);
                postDataStream.write(postData);
                postDataStream.flush();
                postDataStream.close();

                // NOTE ([  ]): this error code might be a bit cryptic when printed,
                // but I don't want to clean it up and it's better than failing silently.
                if(connection.getResponseCode() >= 400) {
                    var response = new BufferedReader(new InputStreamReader(connection.getErrorStream()));

                    System.err.println("Error(s) relaying chat message to webhooks:");
                    for(var line: response.lines().collect(Collectors.toList())) {
                        System.err.println(line);
                    }

                    response.close();
                }
            } catch(Exception e) {
                e.printStackTrace();
            }
        }
    }

    public void sendChatban(User user, ServerChatBan chatban) {
        server.send(user, chatban);
    }

    public void sendChatPurge(User target, User initiator, int amount, String reason, boolean announce) {
        var barePacket = new ServerChatPurge(target.getName(), initiator == null ? "CONSOLE" : initiator.getName(), amount, reason, announce);
        var redactedPacket = App.getSnipMode() ? barePacket.asSnipRedacted() : barePacket;
        server.broadcastSeparateForStaff(redactedPacket, barePacket);
    }

    public void sendSpecificPurge(User target, User initiator, Integer cmid, String reason, boolean announce) {
        sendSpecificPurge(target, initiator, Collections.singletonList(cmid), reason, announce);
    }

    public void sendSpecificPurge(User target, User initiator, List<Integer> cmids, String reason, boolean announce) {
        var barePacket = new ServerChatSpecificPurge(target.getName(), initiator == null ? "CONSOLE" : initiator.getName(), cmids, reason, announce);
        var redactedPacket = App.getSnipMode() ? barePacket.asSnipRedacted() : barePacket;
        server.broadcastSeparateForStaff(redactedPacket, barePacket);
    }

    public int getGuestConnections() {
        return guestCons.get();
    }

    /**
     * PLVTuber: "Online" shows who has the canvas open (signed-in players once each, plus guest
     * tabs). It used to show the non-idle count (placed a pixel in the last userIdleTimeout), which
     * fell to 0 while the canvas was paused; that count still drives the cooldown.
     */
    public void updateUserData() {
        int userCount = App.getServer().getOnlineCount();
        if (previousUserCount != userCount) {
            previousUserCount = userCount;
            server.broadcast(new ServerUsers(userCount));
        }
    }

    private void sendPlacementOverrides(WebSocketChannel channel, User user) {
        server.send(channel, new ServerAdminPlacementOverrides(user.getPlaceOverrides()));
    }

    public void sendPlacementOverrides(User user) {
        for (WebSocketChannel ch : user.getConnections()) {
            sendPlacementOverrides(ch, user);
        }
    }

    private void sendCooldownData(WebSocketChannel channel, User user) {
        server.send(channel, new ServerCooldown(user.getRemainingCooldown()));
    }

    private void sendCooldownData(User user) {
        for (WebSocketChannel ch : user.getConnections()) {
            sendCooldownData(ch, user);
        }
    }

    private void broadcastPixelUpdate(int x, int y, int color) {
        server.broadcast(new ServerPlace(Collections.singleton(new ServerPlace.Pixel(x, y, color))));
    }

    public void sendAvailablePixels(WebSocketChannel ch, User user, String cause) {
        server.send(ch, new ServerPixels(user.getAvailablePixels(), cause, user.getSecondsToNextStack()));
    }
    public void sendAvailablePixels(User user, String cause) {
        for (WebSocketChannel ch : user.getConnections()) {
            sendAvailablePixels(ch, user, cause);
        }
    }

    public void sendPixelCountUpdate(User user) {
        for (WebSocketChannel ch : user.getConnections()) {
            server.send(ch, new ServerPixelCountUpdate(user));
        }
    }

    private void ackUndo(User user, int x, int y) {
        ack(user, "UNDO", x, y);
    }

    private void ackPlace(User user, int x, int y) {
        ack(user, "PLACE", x, y);
    }

    private void ack(User user, String _for, int x, int y) {
        for (WebSocketChannel ch : user.getConnections()) {
            server.send(ch, new ServerACK(_for, x, y));
        }
    }

    public int getNumAllCons() {
        return numAllCons;
    }
}
