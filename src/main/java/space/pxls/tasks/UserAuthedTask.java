package space.pxls.tasks;

import io.undertow.websockets.core.WebSocketChannel;
import space.pxls.App;
import space.pxls.server.packets.socket.ServerReceivedReport;
import space.pxls.user.User;

import java.util.ArrayList;
import java.util.List;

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
    }

    // PLVTuber: staff (anyone with the mod panel) never get an automatic IP-match report, and
    // are left out of other accounts' matches. Staff share connections with their own team
    // accounts (e.g. the PLVTuberpl account), which only filled the report list with noise.
    private static boolean isStaff(User u) {
        return u != null && u.hasPermission("user.admin");
    }

    private void lastIPAlert() {
        if (isStaff(user)) return;
        if (!App.getDatabase().hasLastIPAlertFlag(user.getId())) {
            List<Integer> found = App.getDatabase().getDuplicateUsers(user.getId(), authIP);
            List<User> matches = new ArrayList<>();
            if (found != null) {
                for (Integer uid : found) {
                    User fetched = App.getUserManager().getByID(uid);
                    if (fetched == null) {
                        System.err.printf("    ID from database (%d) resulted in a null user lookup (triggered by UserDupeIP task for %s (ID: %d))%n", uid, user.getName(), user.getId());
                    } else if (!isStaff(fetched)) {
                        matches.add(fetched);
                    }
                }
            }
            if (!matches.isEmpty()) {
                StringBuilder toReport = new StringBuilder(String.format("User has %d IP matches (IP: %s) in the database. Matched accounts:", matches.size(), App.getDatabase().ipCode(authIP)));
                for (int i = 0; i < matches.size(); i++) {
                    User fetched = matches.get(i);
                    toReport.append(String.format(" %s (ID: %d)%s", fetched.getName(), fetched.getId(), (i == matches.size()-1) ? "" : ", "));
                }
                Integer rid = App.getDatabase().insertServerReport(user.getId(), toReport.toString());
                if (rid != null)
                    App.getServer().broadcastToStaff(new ServerReceivedReport(rid, ServerReceivedReport.REPORT_TYPE_CANVAS));
                App.getDatabase().setLastIPAlertFlag(user.getId(), true);
            }
        }
    }

    private void updateLastIP() {
        App.getDatabase().updateUserIP(this.user, this.authIP);
    }

    private void maybeLogLastIP() {
        App.getDatabase().insertOrUpdateIPLog(this.user.getId(), this.authIP);
    }
}