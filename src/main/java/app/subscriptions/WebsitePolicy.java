package app.subscriptions;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/** Restrictions on sites visited by the admin feed finder, including every redirect. */
final class WebsitePolicy {
    private static final Pattern PRIVATE_PARAMETER = Pattern.compile(
            "(?i)(?:^|[?&;])(?:key|token|access_token|api[_-]?key|auth|password|secret|signature|sig|passkey)=");

    @FunctionalInterface
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final Resolver resolver;

    WebsitePolicy(Resolver resolver) {
        this.resolver = resolver;
    }

    URI validate(String url) {
        if (url.length() > 2048) throw invalid();
        URI uri;
        try {
            uri = URI.create(url).normalize();
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        boolean http = "http".equalsIgnoreCase(uri.getScheme());
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        if (!http && !https || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() != -1 && uri.getPort() != (https ? 443 : 80)
                || uri.getQuery() != null && PRIVATE_PARAMETER.matcher(uri.getQuery()).find()) throw invalid();
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.contains("%") || host.endsWith(".local") || host.endsWith(".localhost")
                || !host.contains(".") && !host.contains(":")) throw invalid();
        try {
            InetAddress[] addresses = resolver.resolve(host);
            if (addresses.length == 0) throw invalid();
            for (var address : addresses) {
                if (!publicAddress(address)) throw invalid();
            }
        } catch (UnknownHostException e) {
            throw invalid();
        }
        // All accepted ports are defaults. Keep the escaped path and query intact.
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return URI.create((https ? "https://" : "http://") + host + path + query);
    }

    private static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 255;
        int b = bytes[1] & 255;
        int c = bytes[2] & 255;
        if (bytes.length == 16) {
            // Global unicast, excluding transition, benchmark and documentation prefixes.
            return (a & 0xe0) == 0x20 && !(a == 32 && b == 2)
                    && !(a == 32 && b == 1 && (c < 2 || c == 13 && (bytes[3] & 255) == 184))
                    && !(a == 0x3f && b == 0xff && (c & 0xf0) == 0);
        }
        return a > 0 && a < 224
                && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && (b == 0 && (c == 0 || c == 2) || b == 88 && c == 99))
                && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
                && !(a == 203 && b == 0 && c == 113);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请使用不含登录信息或密钥的公网 HTTP(S) 地址，仅支持标准端口。");
    }
}
