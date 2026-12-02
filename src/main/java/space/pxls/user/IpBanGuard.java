package space.pxls.user;

import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.server.packets.socket.ServerReceivedReport;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PLVTuber: applies IP bans (table ip_bans, managed in the mod panel under "Bany IP").
 *
 * An account seen on a banned IP is banned too, until the IP ban ends (or for good when the
 * IP ban has no end), its pixels from the last 48 hours are rolled back, and staff get one
 * report per account and ban. Staff accounts are never touched: they share connections with
 * team accounts, and a staff member could otherwise lock themselves out.
 *
 * Checked when an account connects (UserAuthedTask) and when it places or chats
 * (PacketHandler), so a ban made while someone is online still catches them. Lookups are
 * cached per IP for a minute; a change in the panel clears the cache.
 */
public final class IpBanGuard {
    private static final long CACHE_MS = 60_000;
    private static final int CACHE_MAX = 20_000;
    public static final int ROLLBACK_SECONDS = 48 * 3600;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d.MM.yyyy HH:mm").withZone(ZoneId.of("Europe/Warsaw"));

    private static final class Entry {
        final Database.IpBan ban; // null = not banned
        final long loadedAt;

        Entry(Database.IpBan ban, long loadedAt) {
            this.ban = ban;
            this.loadedAt = loadedAt;
        }
    }

    private static final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

    private IpBanGuard() {
    }

    /** Call after an IP ban is made or lifted. */
    public static void clearCache() {
        cache.clear();
    }

    private static Database.IpBan lookup(String ip) {
        long now = System.currentTimeMillis();
        Entry e = cache.get(ip);
        if (e == null || now - e.loadedAt > CACHE_MS) {
            if (cache.size() > CACHE_MAX) cache.clear();
            Optional<Database.IpBan> found = App.getDatabase().findActiveIpBan(ip);
            e = new Entry(found.orElse(null), now);
            cache.put(ip, e);
        }
        return e.ban != null && e.ban.isActive() ? e.ban : null;
    }

    /**
     * Bans the account if it is on a banned IP.
     * @return whether the account was banned now
     */
    public static boolean enforce(User user, String ip) {
        if (user == null || ip == null) return false;
        if (user.hasPermission("user.admin")) return false;
        if (user.isBanned() || user.isShadowBanned()) return false;
        Database.IpBan ban = lookup(ip);
        if (ban == null) return false;

        synchronized (user) {
            if (user.isBanned() || user.isShadowBanned()) return false;
            int pixels = user.getPixelCount();
            String reason = String.format("Ban na IP (kod %s): %s", ban.code, ban.reason);
            if (reason.length() > 500) reason = reason.substring(0, 500);
            Integer seconds;
            String until;
            if (ban.expiresAt == 0) {
                seconds = 0; // for good
                until = "na stałe";
            } else {
                seconds = (int) Math.max(60, ban.expiresAt - System.currentTimeMillis() / 1000);
                until = "do " + WHEN.format(Instant.ofEpochSecond(ban.expiresAt));
            }
            App.getDatabase().insertAdminLog(ban.createdById, String.format("ipban caught %s (code %s, ban #%d)", user.getName(), ban.code, ban.id));
            user.ban(seconds, reason, ROLLBACK_SECONDS, null);

            if (App.getDatabase().recordIpBanHit(ban.id, user.getId())) {
                String message = String.format(
                        "Konto weszło z zablokowanego IP (kod %s, ban IP #%d). Konto zbanowane %s, piksele z ostatnich 48 h (%d) cofnięte. Powód bana IP: %s. Jeśli to ktoś inny z tej samej sieci, odbanuj konto.",
                        ban.code, ban.id, until, pixels, ban.reason);
                Integer rid = App.getDatabase().insertServerReport(user.getId(), message);
                if (rid != null)
                    App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CANVAS));
            }
            return true;
        }
    }
}
