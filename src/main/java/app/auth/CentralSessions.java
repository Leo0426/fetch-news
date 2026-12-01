package app.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.function.BiFunction;

final class CentralSessions {
    private static final Duration RECHECK = Duration.ofSeconds(60);
    private final Cache<String, Session> sessions = Caffeine.newBuilder().maximumSize(4096)
            .expireAfterWrite(AuthService.OIDC_SESSION_LIFETIME).build();
    private final AuthService auth;
    private final CentralAccounts accounts;
    private final BiFunction<String, String, Lease> refresh;

    record Lease(Role role, String refreshToken, Instant tokenExpires, Instant started) {
        boolean fresh(Instant now) {
            return now.isBefore(tokenExpires) && now.isBefore(started.plus(RECHECK));
        }
    }

    private static final class Session {
        private final long userId;
        private final String subject;
        private final Instant expires;
        private Lease lease;

        Session(long userId, String subject, Instant expires, Lease lease) {
            this.userId = userId;
            this.subject = subject;
            this.expires = expires;
            this.lease = lease;
        }
    }

    CentralSessions(AuthService auth, CentralAccounts accounts, BiFunction<String, String, Lease> refresh) {
        this.auth = auth;
        this.accounts = accounts;
        this.refresh = refresh;
    }

    AuthService.IssuedSession issue(long id, String subject, Lease lease) throws SQLException {
        UserAccount user = auth.findUser(id);
        Instant now = Instant.now();
        if (user == null || user.disabled() || !lease.fresh(now)) return null;
        String cookie = AuthTokens.newSession();
        Instant expires = now.plus(AuthService.OIDC_SESSION_LIFETIME);
        sessions.put(AuthTokens.hash(cookie), new Session(id, subject, expires, lease));
        return new AuthService.IssuedSession(user.withRole(lease.role()), cookie, expires);
    }

    UserAccount authenticate(String cookie) throws SQLException {
        if (cookie == null || !cookie.startsWith("fs_")) return null;
        String key = AuthTokens.hash(cookie);
        Session session = sessions.getIfPresent(key);
        if (session == null) return null;
        synchronized (session) {
            if (sessions.getIfPresent(key) != session || !Instant.now().isBefore(session.expires)) return null;
            Long binding = accounts.boundAccount(session.subject);
            if (binding == null || binding != session.userId) return null;
            UserAccount user = auth.findUser(session.userId);
            if (user == null || user.disabled()) return null;
            if (!session.lease.fresh(Instant.now())) {
                Lease renewed = refresh.apply(session.subject, session.lease.refreshToken());
                if (renewed == null || !renewed.fresh(Instant.now())) {
                    sessions.invalidate(key);
                    return null;
                }
                session.lease = renewed;
            }
            if (sessions.getIfPresent(key) != session || !Instant.now().isBefore(session.expires)) return null;
            return user.withRole(session.lease.role());
        }
    }

    void logout(String cookie) {
        if (cookie != null && cookie.startsWith("fs_")) sessions.invalidate(AuthTokens.hash(cookie));
    }
}
