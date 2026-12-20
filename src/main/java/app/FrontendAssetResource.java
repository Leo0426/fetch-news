package app;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves local frontend assets before the public feed catch-all route.
 *
 * <p>Assets are read once and served with an ETag; browsers revalidate on every page load
 * (asset URLs are not fingerprinted) and receive 304 when nothing changed.
 */
@RestController
public class FrontendAssetResource {
    /** Asset files served below; they are reachable without signing in. */
    public static final Set<String> ASSETS = Set.of(
            "account.css", "admin.css", "admin-controls.css", "admin-stats.css", "admin-users.css", "admin-views.css",
            "admin.js",
            "ai-settings.css", "ai-settings.js", "alpine.min.js", "article.css", "article.js", "briefing.css",
            "compact-summary.js", "digest.css", "hot.css", "hot.js", "htmx.min.js", "login.css", "login.js",
            "login-cover.webp", "login-wind.js",
            "radar.css", "radar.js", "radar-community.js",
            "reader.css", "reader.js", "reader-page.js", "search.css", "theme-control.css", "theme.js",
            "ui-controls.css", "ui.js");

    private final Map<String, Asset> cache = new ConcurrentHashMap<>();

    @GetMapping({"/favicon.svg", "/favicon.ico"})
    public ResponseEntity<byte[]> favicon() {
        return serve("favicon.svg", MediaType.valueOf("image/svg+xml;charset=UTF-8"));
    }

    @GetMapping("/login-cover.webp")
    public ResponseEntity<byte[]> loginCover() {
        return serve("login-cover.webp", MediaType.valueOf("image/webp"));
    }

    @GetMapping({
            "/{file:account\\.css}", "/{file:admin-users\\.css}",
            "/{file:admin\\.css}", "/{file:admin-controls\\.css}", "/{file:admin-stats\\.css}",
            "/{file:admin-views\\.css}", "/{file:admin\\.js}", "/{file:ai-settings\\.css}", "/{file:ai-settings\\.js}",
            "/{file:alpine\\.min\\.js}", "/{file:article\\.css}", "/{file:article\\.js}",
            "/{file:briefing\\.css}", "/{file:compact-summary\\.js}", "/{file:digest\\.css}",
            "/{file:hot\\.css}", "/{file:hot\\.js}",
            "/{file:htmx\\.min\\.js}", "/{file:login\\.css}", "/{file:login\\.js}", "/{file:login-wind\\.js}",
            "/{file:radar\\.css}", "/{file:radar\\.js}",
            "/{file:radar-community\\.js}", "/{file:reader\\.css}", "/{file:reader\\.js}",
            "/{file:reader-page\\.js}", "/{file:search\\.css}", "/{file:theme-control\\.css}", "/{file:theme\\.js}",
            "/{file:ui-controls\\.css}", "/{file:ui\\.js}"})
    public ResponseEntity<byte[]> asset(@PathVariable String file) {
        MediaType mediaType = file.endsWith(".css")
                ? MediaType.valueOf("text/css;charset=UTF-8")
                : MediaType.valueOf("text/javascript;charset=UTF-8");
        return serve(file, mediaType);
    }

    private ResponseEntity<byte[]> serve(String file, MediaType mediaType) {
        Asset asset = cache.computeIfAbsent(file, FrontendAssetResource::readAsset);
        // Spring answers 304 itself when If-None-Match matches. The ETag is weak because Tomcat
        // skips compression for responses with a strong ETag.
        return ResponseEntity.ok()
                .eTag(asset.etag())
                .cacheControl(CacheControl.noCache())
                .contentType(mediaType)
                .body(asset.content());
    }

    private record Asset(byte[] content, String etag) {}

    private static Asset readAsset(String file) {
        String path = "static/" + file;
        try (InputStream stream = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalArgumentException("asset not found: " + file);
            }
            byte[] bytes = stream.readAllBytes();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            String etag = "W/\"" + HexFormat.of().formatHex(digest, 0, 16) + "\"";
            return new Asset(bytes, etag);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (IOException e) {
            throw new IllegalStateException("failed to read asset: " + file, e);
        }
    }
}
