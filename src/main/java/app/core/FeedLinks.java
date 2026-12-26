package app.core;

import java.net.URI;
import java.util.regex.Pattern;

/** Credential checks for structured feed links, independent of the caller's network policy. */
public final class FeedLinks {
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(?:^|[?&;])(?:key|api[-_]?key|passkey|password|auth|authorization|sig|signature|"
            + "(?:client[-_]?)?secret|(?:(?:access|auth|refresh|id|private|feed)[-_]?)?token|"
            + "x-(?:amz|goog)-(?:signature|credential|security-token))=");

    private FeedLinks() {}

    public static boolean hasCredentials(URI uri) {
        return uri.getRawUserInfo() != null || sensitive(uri.getQuery()) || sensitive(uri.getFragment());
    }

    public static boolean isHttpWithoutCredentials(URI uri) {
        return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && !hasCredentials(uri);
    }

    private static boolean sensitive(String part) {
        return part != null && SECRET_FIELD.matcher(part).find();
    }
}
