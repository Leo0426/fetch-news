package app.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Persists {@link CredentialConfig} to a JSON file.
 *
 * <p>Environment variables always override stored values:
 * <ul>
 *   <li>{@code BILIBILI_COOKIE} → global Bilibili cookie</li>
 *   <li>{@code BILIBILI_COOKIE_{uid}} → per-UID Bilibili cookie</li>
 *   <li>{@code TWITTER_COOKIE} → Twitter cookie</li>
 * </ul>
 */
public class CredentialConfigStore {
    private static final Logger log = LoggerFactory.getLogger(CredentialConfigStore.class);

    private final Path filePath;
    private final ObjectMapper mapper;
    private volatile CredentialConfig current;
    private String revision = UUID.randomUUID().toString();
    private boolean loadFailed;

    public synchronized String revision() {
        return revision;
    }

    public CredentialConfigStore(Path filePath, ObjectMapper mapper) {
        this.filePath = filePath;
        this.mapper   = mapper;
        this.current  = load();
    }

    // ── read accessors (env var overrides stored value) ───────────────────────

    /** Global Bilibili cookie. Env {@code BILIBILI_COOKIE} takes precedence. */
    public String getBilibiliCookie() {
        String env = System.getenv("BILIBILI_COOKIE");
        if (env != null && !env.isBlank()) return env;
        return current.bilibiliCookie();
    }

    /**
     * Bilibili cookie for a specific UID.
     * Priority: {@code BILIBILI_COOKIE_{uid}} env var → stored per-UID cookie
     * → global Bilibili cookie.
     */
    public String getBilibiliCookieForUid(String uid) {
        String envSpecific = System.getenv("BILIBILI_COOKIE_" + uid);
        if (envSpecific != null && !envSpecific.isBlank()) return envSpecific;
        String stored = current.bilibiliUidCookies().get(uid);
        if (stored != null && !stored.isBlank()) return stored;
        return getBilibiliCookie();
    }

    /** Returns true if any Bilibili cookie is available for the given UID. */
    public boolean hasBilibiliCookieForUid(String uid) {
        String cookie = getBilibiliCookieForUid(uid);
        return cookie != null && !cookie.isBlank();
    }

    /** Twitter cookie. Env {@code TWITTER_COOKIE} takes precedence. */
    public String getTwitterCookie() {
        String env = System.getenv("TWITTER_COOKIE");
        if (env != null && !env.isBlank()) return env;
        return current.twitterCookie();
    }

    /** Returns the stored config (without env var overrides), for display in the UI. */
    public CredentialConfig getStored() { return current; }

    // ── write ─────────────────────────────────────────────────────────────────

    public synchronized CredentialConfig save(CredentialConfig config) {
        if (loadFailed) throw new IllegalStateException("Credential file could not be loaded");
        try {
            Path parent = filePath.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, ".credentials-", ".tmp");
            try {
                mapper.writeValue(temp.toFile(), config);
                Files.move(temp, filePath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            current = config;
            revision = UUID.randomUUID().toString();
            return config;
        } catch (IOException e) {
            throw new IllegalStateException("Credential file could not be saved");
        }
    }

    // ── persistence ───────────────────────────────────────────────────────────

    private CredentialConfig load() {
        if (!Files.exists(filePath)) return CredentialConfig.defaults();
        try {
            // Deserialize; Map<String,String> needs type handling
            var node = mapper.readTree(filePath.toFile());
            if (node == null || !node.isObject()) throw new IOException();
            String bili = node.path("bilibiliCookie").asText("");
            String twit = node.path("twitterCookie").asText("");
            var uidMap   = new HashMap<String, String>();
            var nameMap  = new HashMap<String, String>();
            node.path("bilibiliUidCookies").fields()
                    .forEachRemaining(e -> uidMap.put(e.getKey(), e.getValue().asText("")));
            node.path("bilibiliUidNames").fields()
                    .forEachRemaining(e -> nameMap.put(e.getKey(), e.getValue().asText("")));
            return new CredentialConfig(bili, uidMap, nameMap, twit);
        } catch (IOException e) {
            loadFailed = true;
            log.warn("Credential configuration unavailable, writes disabled");
            return CredentialConfig.defaults();
        }
    }
}
