package space.pxls.tasks;

import io.undertow.websockets.core.WebSocketChannel;
import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.server.packets.socket.ServerReceivedReport;
import space.pxls.user.IpBanGuard;
import space.pxls.user.User;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.time.LocalDate;
import java.time.ZoneId;

public class UserAuthedTask implements Runnable {
    private final User user;
    private final WebSocketChannel channel;
    private final String authIP;

    public UserAuthedTask(WebSocketChannel channel, User user, String authIP) {
        this.user = user;
        this.channel = channel;
        this.authIP = authIP;

        if (authIP == null) throw new IllegalArgumentException("The 'authIP' parameter was null!");
    }

    @Override
    public void run() {
        lastIPAlert();
        updateLastIP();
        maybeLogLastIP();
        IpBanGuard.enforce(user, authIP);
    }

    // PLVTuber: staff (anyone with the mod panel) never get an automatic IP-match report, and
    // are left out of other accounts' matches. Staff share connections with their own team
    // accounts (e.g. the PLVTuberpl account), which only filled the report list with noise.
    private static boolean isStaff(User u) {
        return u != null && u.hasPermission("user.admin");
    }

    // PLVTuber: a pair of accounts on the same IP is reported when it reaches one of these
    // numbers of different days together. One day can be a coincidence (a friend's Wi-Fi), a
    // pair that keeps meeting is worth a look, and later thresholds keep it from going quiet.
    private static final Set<Integer> REPORT_AT_DAYS = Set.of(1, 2, 5, 10);
    private static final ZoneId POLISH_TIME = ZoneId.of("Europe/Warsaw");

    // PLVTuber: once staff have dealt with a pair, its later days are not reported again:
    //  - one of the two accounts is permanently banned (the multi-account case was decided),
    //  - a report about the pair was closed (e.g. checked and found to be two people),
    //  - a report about the pair is still open: the new day is added to that report as a note
    //    instead of a second report.
    // Something new still gets a report: a new account on the IP, or a timing verdict saying
    // "one person" (LockstepDetector) after a pair was closed as two people.
    private void lastIPAlert() {
        if (isStaff(user)) return;
        List<Integer> found = App.getDatabase().getDuplicateUsers(user.getId(), authIP);
        if (found == null || found.isEmpty()) return;

        LocalDate today = LocalDate.now(POLISH_TIME);
        List<String> fresh = new ArrayList<>();
        List<Integer> freshIds = new ArrayList<>();
        List<String> known = new ArrayList<>();
        Map<Integer, List<String>> notesForOpen = new LinkedHashMap<>();
        Map<Integer, Integer> daysForOpen = new LinkedHashMap<>();
        boolean thresholdReached = false;
        int mostDays = 0;
        for (Integer uid : found) {
            User other = App.getUserManager().getByID(uid);
            if (other == null) {
                System.err.printf("    ID from database (%d) resulted in a null user lookup (triggered by UserDupeIP task for %s (ID: %d))%n", uid, user.getName(), user.getId());
                continue;
            }
            if (isStaff(other)) continue;
            Database.IpPairDays pair = App.getDatabase().recordIpPairDay(user.getId(), other.getId(), today);
            boolean atThreshold = pair.newDay && REPORT_AT_DAYS.contains(pair.days);
            String line = String.format("%s (ID %d, %d. dzień)", other.getName(), other.getId(), pair.days);

            if (user.isPermaBanned() || other.isPermaBanned()) {
                known.add(String.format("%s (ID %d, ban na stałe)", other.getName(), other.getId()));
                continue;
            }
            Database.IpPairReports reports = App.getDatabase().getIpPairReports(user.getId(), other.getId());
            if (reports.openReport != null) {
                if (atThreshold) {
                    notesForOpen.computeIfAbsent(reports.openReport, k -> new ArrayList<>()).add(line);
                    daysForOpen.merge(reports.openReport, pair.days, Math::max);
                }
                known.add(String.format("%s (ID %d, otwarte zgłoszenie #%d)", other.getName(), other.getId(), reports.openReport));
                continue;
            }
            if (reports.closedReport != null) {
                known.add(String.format("%s (ID %d, sprawdzone w zgłoszeniu #%d)", other.getName(), other.getId(), reports.closedReport));
                continue;
            }
            if (atThreshold) thresholdReached = true;
            mostDays = Math.max(mostDays, pair.days);
            fresh.add(line);
            freshIds.add(other.getId());
        }

        for (Map.Entry<Integer, List<String>> e : notesForOpen.entrySet()) {
            App.getDatabase().appendToIpMatchReport(e.getKey(),
                    String.format("Ponowne wspólne IP (%s, %s): %s.", user.getName(), today, String.join(", ", e.getValue())),
                    daysForOpen.get(e.getKey()));
        }
        if (!thresholdReached) return;

        String message = String.format("Wspólne IP (kod %s) z kontami: %s",
                App.getDatabase().ipCode(authIP), String.join(", ", fresh));
        if (!known.isEmpty()) message += ". Na tym IP również znane konta: " + String.join(", ", known);
        Integer rid = App.getDatabase().insertIpMatchReport(user.getId(), message, mostDays, freshIds);
        if (rid != null)
            App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CANVAS));
    }

    private void updateLastIP() {
        App.getDatabase().updateUserIP(this.user, this.authIP);
    }

    private void maybeLogLastIP() {
        App.getDatabase().insertOrUpdateIPLog(this.user.getId(), this.authIP);
    }
}