package space.pxls.auth;

import java.util.Date;
import java.util.Optional;

import org.pac4j.core.context.CallContext;
import org.pac4j.core.profile.UserProfile;
import org.pac4j.oidc.client.OidcClient;
import org.pac4j.oidc.config.OidcConfiguration;
import org.pac4j.oidc.exceptions.OidcTokenException;
import org.pac4j.oidc.profile.OidcProfile;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PLVTuber: an OidcClient that only logs a player out when login.plvtuber.pl says the login is
 * no longer valid.
 *
 * pac4j renews the profile when the 10-minute access token expires, and drops the profile (so
 * the Pixelki session is deleted and the player is logged out) when renewing throws. On
 * 3 Dec 2026 about 1 in 200 renewals failed for a technical reason: Java reused a pooled
 * connection that had just closed, the request body never arrived, and the login server
 * answered 400 "only application/x-www-form-urlencoded content-type bodies are supported".
 * That logged out about 14 players a day.
 *
 * Now a failed renewal is tried once more (the broken connection is gone by then). If that
 * fails too and the login server did not answer invalid_grant, the player stays logged in and
 * the renewal is tried again a minute later. invalid_grant (refresh token revoked, expired or
 * the account suspended) still logs the player out, as before.
 */
public class RenewingOidcClient extends OidcClient {
    static final int RETRY_AFTER_SECONDS = 60;
    private static final Logger LOG = LogManager.getLogger("App");

    public RenewingOidcClient(OidcConfiguration configuration) {
        super(configuration);
        // pac4j names a client after its class. The login callback (/auth?client_name=OidcClient)
        // and every stored session (SessionData.PROFILE_TYPE) find this client by "OidcClient".
        setName(SessionData.PROFILE_TYPE);
    }

    @Override
    public Optional<UserProfile> renewUserProfile(CallContext ctx, UserProfile profile) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return super.renewUserProfile(ctx, profile);
            } catch (RuntimeException e) {
                last = e;
                if (isLoginRejected(e)) break;
            }
        }
        String who = profile == null ? "?" : profile.getId();
        if (isLoginRejected(last) || !(profile instanceof OidcProfile)) {
            LOG.info("Login renewal refused for {}, logging out: {}", who, last.getMessage());
            throw last;
        }
        OidcProfile oidc = (OidcProfile) profile;
        long seconds = RETRY_AFTER_SECONDS + Math.max(0, oidc.getTokenExpirationAdvance());
        oidc.setExpiration(new Date(System.currentTimeMillis() + seconds * 1000));
        LOG.warn("Login renewal failed for {} ({}), keeping the session and retrying in {} s",
                who, rootMessage(last), RETRY_AFTER_SECONDS);
        return Optional.of(oidc);
    }

    /** The login server answered with invalid_grant: the refresh token is no good any more. */
    static boolean isLoginRejected(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof OidcTokenException && t.getMessage() != null && t.getMessage().contains("error=invalid_grant,"))
                return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    // --- self-test: java -cp pxls.jar space.pxls.auth.RenewingOidcClient --------------------

    public static void main(String[] args) {
        int failed = 0;
        Throwable rejected = new org.pac4j.oidc.exceptions.OidcException(new OidcTokenException(
                "Bad token response, error=invalid_grant, description=grant request is invalid, status=400"));
        Throwable dropped = new org.pac4j.oidc.exceptions.OidcException(new java.io.IOException(
                "Server returned HTTP response code: 400 for URL: https://login.plvtuber.pl/token"));
        Throwable badRequest = new OidcTokenException(
                "Bad token response, error=invalid_request, description=only application/x-www-form-urlencoded content-type bodies are supported on POST /token, status=400");
        Throwable nothing = new RuntimeException("timeout");
        failed += check("invalid_grant logs out", isLoginRejected(rejected), true);
        failed += check("broken connection keeps the session", isLoginRejected(dropped), false);
        failed += check("invalid_request keeps the session", isLoginRejected(badRequest), false);
        failed += check("other failure keeps the session", isLoginRejected(nothing), false);
        String name = new RenewingOidcClient(new OidcConfiguration()).getName();
        failed += check("client keeps the name OidcClient (got " + name + ")", "OidcClient".equals(name), true);
        System.out.println(failed == 0 ? "Login renewal self-test passed" : failed + " login renewal self-test case(s) failed");
        if (failed > 0) System.exit(1);
    }

    private static int check(String name, boolean got, boolean want) {
        System.out.println((got == want ? "ok   " : "FAIL ") + name);
        return got == want ? 0 : 1;
    }
}
