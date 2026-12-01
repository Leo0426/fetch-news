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
    void boundOwnerUsesScopedMemberRoleAndCannotRevertToLegacyAfterUnbinding(@TempDir Path folder) throws Exception {
        var json = new ObjectMapper();
        var bindings = folder.resolve("bindings.json");
        Files.writeString(bindings, "{\"subject\":1}");
        try (var store = new FeedStore(folder.resolve("news.db"), json)) {
            var auth = new AuthService(store, true);
            var accounts = new CentralAccounts(auth, json, bindings);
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
            assertTrue(new CentralAccounts(auth, json, null).managed(UserAccount.OWNER_ID));
        }
    }
}
