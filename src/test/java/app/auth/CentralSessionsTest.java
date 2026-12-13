package app.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.store.FeedStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CentralSessionsTest {
    @Test
    void firstMemberSignInCreatesAnIndependentAccountAndReusesItAfterRestart(@TempDir Path folder)
            throws Exception {
        var json = new ObjectMapper();
        var bindings = folder.resolve("bindings.json");
        var database = folder.resolve("news.db");
        String issuer = "https://id.example/realms/personal";
        String email = "member@example.test";
        Files.writeString(bindings, "{\"existing-owner\":1}");
        long memberId;
        try (var store = new FeedStore(database, json)) {
            var auth = new AuthService(store, true);
            var existing = auth.createUser(email, Role.MEMBER).user();
            var accounts = new CentralAccounts(auth, json, bindings, issuer);
            memberId = accounts.loginAccount("new-member", email, Role.MEMBER, true);
            assertTrue(memberId > existing.id());
            assertEquals(memberId, accounts.loginAccount("new-member", email, Role.MEMBER, true));
            assertEquals(UserAccount.OWNER_ID, accounts.boundAccount("existing-owner"));
            assertTrue(accounts.managed(memberId));
            assertFalse(auth.findUser(memberId).hasPassword());
            assertFalse(auth.findUser(memberId).hasToken());
        }
        try (var store = new FeedStore(database, json)) {
            var auth = new AuthService(store, true);
            var accounts = new CentralAccounts(auth, json, bindings, issuer);
            assertEquals(memberId, accounts.boundAccount("new-member"));
            assertEquals(3, auth.listUsers().size());
            assertTrue(accounts.managed(memberId));
        }
    }

    @Test
    void enrollmentRequiresMemberRoleAndCannotRelinkOrRecreateAnAccount(@TempDir Path folder) throws Exception {
        var json = new ObjectMapper();
        Path bindings = folder.resolve("bindings.json");
        Files.writeString(bindings, "{}");
        try (var store = new FeedStore(folder.resolve("news.db"), json)) {
            var auth = new AuthService(store, true);
            String issuer = "https://id.example/realms/personal";
            var accounts = new CentralAccounts(auth, json, bindings, issuer);
            String email = "member@example.test";
            assertNull(accounts.loginAccount("member", email, Role.MEMBER, false));
            assertNull(accounts.loginAccount("unbound-admin", email, Role.ADMIN, true));
            long memberId = accounts.loginAccount("member", email, Role.MEMBER, true);
            assertNull(new CentralAccounts(auth, json, bindings, "https://other.example")
                    .boundAccount("member"));

            Files.writeString(bindings, "{\"other\":" + memberId + "}");
            assertNull(accounts.loginAccount("other", email, Role.MEMBER, true));
            assertNull(accounts.loginAccount("member", email, Role.MEMBER, true));
            Files.writeString(bindings, "{}");

            auth.delete(UserAccount.OWNER_ID, memberId);
            var sessions = new CentralSessions(auth, accounts, (subject, refresh) -> null);
            var now = Instant.now();
            var lease = new CentralSessions.Lease(Role.MEMBER, "fixture", now.plusSeconds(300), now);
            assertEquals(memberId, accounts.loginAccount("member", email, Role.MEMBER, true));
            assertNull(sessions.issue(memberId, "member", lease));
            assertEquals(1, auth.listUsers().size());
        }
    }

    @Test
    void boundOwnerUsesScopedMemberRoleAndCannotRevertToLegacyAfterUnbinding(@TempDir Path folder) throws Exception {
        var json = new ObjectMapper();
        var bindings = folder.resolve("bindings.json");
        Files.writeString(bindings, "{\"subject\":1}");
        try (var store = new FeedStore(folder.resolve("news.db"), json)) {
            var auth = new AuthService(store, true);
            var accounts = new CentralAccounts(auth, json, bindings, "https://id.example/realms/personal");
            var sessions = new CentralSessions(auth, accounts, (subject, refresh) -> null);
            Instant now = Instant.now();
            var lease = new CentralSessions.Lease(Role.MEMBER, "fixture", now.plusSeconds(300), now);
            var issued = sessions.issue(UserAccount.OWNER_ID, "subject", lease);
            assertNotNull(issued);
            assertTrue(auth.findUser(UserAccount.OWNER_ID).admin());
            var current = sessions.authenticate(issued.secret());
            assertNotNull(current);
            assertEquals(UserAccount.OWNER_ID, current.id());
            assertFalse(current.admin());
            assertFalse(lease.fresh(now.plusSeconds(60)));
            Files.writeString(bindings, "{}");
            assertNull(sessions.authenticate(issued.secret()));
            assertTrue(new CentralAccounts(auth, json, null, null).managed(UserAccount.OWNER_ID));
        }
    }
}
