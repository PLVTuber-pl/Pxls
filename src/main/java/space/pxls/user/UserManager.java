package space.pxls.user;

import space.pxls.App;
import space.pxls.data.DBUser;
import space.pxls.util.MD5;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.jdbi.v3.core.JdbiException;
import org.pac4j.oidc.profile.OidcProfile;

public class UserManager {
    private Map<String, User> usersByToken = new ConcurrentHashMap<>();
    private Map<Integer, User> userCache = new ConcurrentHashMap<>();

    public UserManager() {

    }

    public void reload() {
        for (User u : userCache.values()) {
            u.reloadFromDatabase();
        }
        for (User u : App.getServer().getAuthedUsers().values()) {
            u.reloadFromDatabase();
        }
    }

    public User getByLogin(String login) {
        return getByDB(App.getDatabase().getUserByLogin(login));
    }

    public User getByID(int uid) {
        return getByDB(App.getDatabase().getUserByID(uid));
    }

    public User getSnipByIP(String ip) {
        return getByDB(App.getDatabase().getSnipUserByIP(ip));
    }

    private User getByDB(Optional<DBUser> optionalUser) {
        if (!optionalUser.isPresent()) return null;
        DBUser user = optionalUser.get();
        List<Role> roles = App.getDatabase().getUserRoles(user.id);
        return userCache.computeIfAbsent(user.id, (k) -> new User(
            user.id,
            user.stacked,
            user.username,
            user.login,
            user.signup_time,
            user.cooldownExpiry,
            roles,
            user.loginWithIP,
            user.pixelCount,
            user.pixelCountAllTime,
            user.banExpiry,
            user.shadowBanned,
            user.isPermaChatbanned,
            user.chatbanExpiry,
            user.isRenameRequested,
            user.chatbanReason,
            user.chatNameColor,
            user.displayedFaction,
            user.factionBlocked
        ));
    }

    private String findNewUsername(String username) {
        List<String> usedUsernames = App.getDatabase().getUsernamesByPrefix(username);

        for (int i = 0; i < usedUsernames.size(); i++) {
            String newUsername = username + (i + 2);
            if (!usedUsernames.contains(newUsername)) {
                return newUsername;
            }
        }

        return username + (usedUsernames.size() + 2);
    }

    // synchronized so generated usernames cannot become invalid after checking
    // the database.
    public synchronized User signUp(OidcProfile profile, String ip) {
        // PLVTuber: fold accents first (Polish names), so "Zażółć Gęślą" becomes
        // "Zazolc_Gesla" rather than "Za_____G__l_".
        final String cleaned = foldAccents(profile.getUsername())
            .replaceAll("\s", "_")
            .replaceAll("[^a-zA-Z0-9-_]", "_");
        // usernames are VARCHAR(32); keep room for the number a taken name gets
        final String username = cleaned.isEmpty()
            ? "pixelek"
            : cleaned.substring(0, Math.min(cleaned.length(), 28));
        final String subject = profile.getId();

        DBUser dbUser;
        try {
            dbUser = App.getDatabase().createUser(username, subject, ip);
        } catch(JdbiException e) {
            // assume e is caused by a username conflict
            String newUsername = findNewUsername(username);
            dbUser = App.getDatabase().createUser(newUsername, subject, ip);
        }

        User user = getByDB(Optional.of(dbUser));
        // PLVTuber: only when the name had to change because it was taken; making a
        // display name URL-safe is not a reason to ask for a new one.
        if (!user.getName().equals(username)) {
            // give users who didn't get their desired username the chance to 
            // choose another.
            user.setRenameRequested(true);
        }
        return user;
    }

    static String foldAccents(String name) {
        if (name == null) return "";
        String withL = name.replace('ł', 'l').replace('Ł', 'L');
        return java.text.Normalizer.normalize(withL, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
    }

    public User signUpByIp(String ip) {
        final String iphash = MD5.compute(ip);
        DBUser user = App.getDatabase().createUser(iphash, iphash, ip);
        return getByDB(Optional.of(user));
    }

    public User getByName(String name) {
        return getByDB(App.getDatabase().getUserByName(name));
    }

    public Map<String, User> getAllUsersByToken() {
        return usersByToken;
    }
}
