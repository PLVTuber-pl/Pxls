package space.pxls.filter;

import space.pxls.App;
import space.pxls.server.packets.chat.ServerChatMessageBlocked;
import space.pxls.server.packets.socket.ServerReceivedReport;
import space.pxls.user.Chatban;
import space.pxls.user.User;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What happens when the word filter blocks a chat message (a slur). The message is never
 * shown, but is kept for staff; a chat report lands in Zgłoszenia with the original text.
 *
 * Automatic chat ban (`wordFilter.chat` in the config):
 * - a new account (younger than `newAccountAge`, or fewer than `newAccountPixels` pixels
 *   all-time): permanent at the first slur. The 2026-12-02 troll made eight accounts in an
 *   evening; a 15-minute mute would only have paused them.
 * - anyone else: `strikes` in order for each slur within `strikeWindow`, permanent after the last.
 * Staff are never banned automatically; their message is still not shown.
 */
public final class ChatFilterEnforcer {
    private ChatFilterEnforcer() {}

    /** The rule players read in the info panel; mods use the same wording for manual bans. */
    private static final String RULE = "Zasada nr 1: Nienawistne/obraźliwe wypowiedzi lub symbole";

    public static void onBlocked(User user, String message, WordFilter.ChatVerdict verdict, long nowMS, int replyingToId, boolean replyShouldMention) {
        var config = App.getConfig();
        var db = App.getDatabase();
        String term = verdict.term();
        Integer cmid = db.createFilteredChatMessage(user.getId(), nowMS / 1000L, message, replyingToId, replyShouldMention, "Filtr czatu: " + term);

        if (user.hasPermission("user.admin")) {
            db.insertChatFilterHit(user.getId(), cmid, term, verdict.category(), "staff");
            App.getServer().send(user, new ServerChatMessageBlocked("Wiadomość nie została wysłana: filtr czatu (słowo „" + term + "”)."));
            return;
        }

        long sinceSeconds = nowMS / 1000L - config.getDuration("wordFilter.chat.strikeWindow", TimeUnit.SECONDS);
        int earlier = db.countChatFilterSlurHits(user.getId(), sinceSeconds);
        boolean newAccount = isNewAccount(user, nowMS);
        List<Duration> strikes = config.getDurationList("wordFilter.chat.strikes");

        String action;
        String outcome;
        String reason = RULE + " (filtr czatu)";
        if (newAccount || earlier >= strikes.size()) {
            action = "perma";
            outcome = newAccount
                ? "Nowe konto: czat wyłączony na stałe."
                : "Czat wyłączony na stałe (" + (earlier + 1) + ". raz w ciągu " + human(config.getDuration("wordFilter.chat.strikeWindow")) + ").";
            Chatban.PERMA(user, null, reason, false, 0, false).commit();
        } else {
            Duration length = strikes.get(earlier);
            action = "temp:" + length.toSeconds();
            outcome = "Czat wyłączony na " + human(length) + " (" + (earlier + 1) + ". raz w ciągu " + human(config.getDuration("wordFilter.chat.strikeWindow")) + ").";
            Chatban.TEMP(user, null, nowMS + length.toMillis(), reason, false, 0, false).commit();
        }
        db.insertChatFilterHit(user.getId(), cmid, term, verdict.category(), action);

        Integer rid = db.insertChatReport(cmid, user.getId(), 0, "Filtr czatu: słowo „" + term + "”. " + outcome);
        if (rid != null) App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CHAT));
        App.getServer().send(user, new ServerChatMessageBlocked("Wiadomość zablokowana: obraźliwe słowo. " + outcome));
    }

    /**
     * Younger than `newAccountAge` or under `newAccountPixels` pixels all-time. signup_time is a
     * timestamp without zone, so the age may be off by the server's UTC offset: an hour or two
     * does not matter for a day-long threshold.
     */
    static boolean isNewAccount(User user, long nowMS) {
        var config = App.getConfig();
        Timestamp signup = user.getSignupTime();
        long age = signup == null ? 0 : nowMS - signup.getTime();
        return age < config.getDuration("wordFilter.chat.newAccountAge", TimeUnit.MILLISECONDS)
            || user.getAllTimePixelCount() < config.getInt("wordFilter.chat.newAccountPixels");
    }

    /** 30 s, 15 min, 24 h, 7 dni. */
    static String human(Duration d) {
        if (d.toSeconds() < 60) return d.toSeconds() + " s";
        long minutes = d.toMinutes();
        if (minutes < 60) return minutes + " min";
        long hours = d.toHours();
        if (hours < 48 && minutes % 60 == 0) return hours + " h";
        if (d.toDays() >= 2 && hours % 24 == 0) return d.toDays() + " dni";
        return hours + " h";
    }
}
