package app.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Controller;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@Controller
public class PersonalLogin {
    private static final String CALLBACK = "/login/sso/callback";
    private static final String FLOW_COOKIE = "__Host-fn_sso_flow";
    private static final Duration FLOW_LIFETIME = Duration.ofMinutes(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    record Config(URI issuer, URI redirectUri, String clientId, String clientSecret) {
        boolean valid() {
            return secureUrl(issuer) && !issuer.getPath().endsWith("/") && secureUrl(redirectUri)
                    && CALLBACK.equals(redirectUri.getPath()) && clientId != null && clientId.matches("[a-z0-9-]+")
                    && clientSecret != null && clientSecret.length() >= 32;
        }

        private static boolean secureUrl(URI url) {
            return url != null && "https".equals(url.getScheme()) && url.getHost() != null
                    && url.getUserInfo() == null && url.getRawQuery() == null && url.getRawFragment() == null;
        }
    }

    private record Flow(String nonce, String verifier, String next) {}
    private record TokenReply(String id_token) {}

    private final AuthService auth;
    private final ObjectMapper json;
    private final Path bindingFile;
    private final Config config;
    private final URI endpoint;
    private final RestClient http;
    private final NimbusJwtDecoder decoder;
    private final Cache<String, Flow> pending = Caffeine.newBuilder()
            .maximumSize(2048).expireAfterWrite(FLOW_LIFETIME).build();

    public PersonalLogin(AuthService auth, ObjectMapper json,
                         @Value("${fetch-news.oidc.config:}") String configFile) throws IOException {
        this.auth = auth;
        this.json = json;
        bindingFile = configFile.isBlank() ? null : Path.of(configFile).resolveSibling("bindings.json");
        if (configFile.isBlank()) {
            config = null;
            endpoint = null;
            http = null;
            decoder = null;
            return;
        }
        config = json.readValue(Path.of(configFile).toFile(), Config.class);
        if (config == null || !config.valid()) throw new IllegalStateException("Invalid fetch-news OIDC configuration");
        endpoint = URI.create(config.issuer() + "/protocol/openid-connect/");
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        requests.setReadTimeout(Duration.ofSeconds(8));
        http = RestClient.builder().requestFactory(requests).build();
        decoder = NimbusJwtDecoder.withJwkSetUri(endpoint.resolve("certs").toString())
                .restOperations(new RestTemplate(requests)).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(config.issuer().toString()));
    }

    boolean configured() {
        return auth.enabled() && config != null;
    }

    @GetMapping("/login/sso")
    public ResponseEntity<Void> start(@RequestParam(defaultValue = "") String next, HttpServletRequest request) {
        requireOrigin(request);
        String state = randomToken();
        Flow flow = new Flow(randomToken(), randomToken(), AuthResource.safeNext(next));
        pending.put(state, flow);
        String destination = UriComponentsBuilder.fromUri(endpoint.resolve("auth"))
                .queryParam("client_id", config.clientId())
                .queryParam("redirect_uri", config.redirectUri())
                .queryParam("response_type", "code").queryParam("scope", "openid")
                .queryParam("code_challenge_method", "S256").queryParam("code_challenge", challenge(flow.verifier()))
                .queryParam("state", state).queryParam("nonce", flow.nonce()).build().encode().toUriString();
        return redirect(destination).header(HttpHeaders.SET_COOKIE, flowCookie(state, FLOW_LIFETIME.toSeconds())).build();
    }

    @GetMapping(CALLBACK)
    public ResponseEntity<Void> callback(@RequestParam(defaultValue = "") String code,
                                         @RequestParam(defaultValue = "") String state,
                                         @RequestParam(defaultValue = "") String iss,
                                         HttpServletRequest request) throws SQLException {
        requireOrigin(request);
        if (state.isBlank() || request.getCookies() == null || !config.issuer().toString().equals(iss)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        boolean browserMatches = false;
        for (var cookie : request.getCookies()) {
            if (FLOW_COOKIE.equals(cookie.getName()) && state.equals(cookie.getValue())) browserMatches = true;
        }
        Flow flow = browserMatches ? pending.asMap().remove(state) : null;
        if (flow == null || code.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);

        Jwt identity;
        try {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("grant_type", "authorization_code");
            form.add("code", code);
            form.add("redirect_uri", config.redirectUri().toString());
            form.add("code_verifier", flow.verifier());
            TokenReply response = http.post().uri(endpoint.resolve("token"))
                    .headers(headers -> headers.setBasicAuth(config.clientId(), config.clientSecret()))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(TokenReply.class);
            if (response == null || response.id_token() == null) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            identity = decoder.decode(response.id_token());
        } catch (JwtException | RestClientException exception) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!validIdentity(identity, flow.nonce(), config.clientId())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!Boolean.TRUE.equals(identity.getClaims().get("email_verified"))
                || !mayLogin(identity, config.clientId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此统一账号尚未获准登录 fetch-news");
        }
        Long userId = boundAccount(identity.getSubject());
        if (userId == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此统一账号尚未绑定应用账号");
        AuthService.IssuedSession session = auth.loginWithOidc(userId);
        if (session == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        auth.logout(AuthFilter.cookieValue(request));
        String next = !session.user().admin() && flow.next().startsWith("/index") ? "/reader" : flow.next();
        return redirect(next).header(HttpHeaders.SET_COOKIE, flowCookie("", 0),
                AuthFilter.cookieHeader(request, session.secret(), AuthService.OIDC_SESSION_LIFETIME.toSeconds()))
                .build();
    }

    static boolean validIdentity(Jwt jwt, String nonce, String clientId) {
        return jwt.getSubject() != null && !jwt.getSubject().isBlank() && jwt.getExpiresAt() != null
                && jwt.getAudience() != null && jwt.getAudience().equals(List.of(clientId))
                && clientId.equals(jwt.getClaimAsString("azp")) && nonce.equals(jwt.getClaimAsString("nonce"))
                && "ID".equals(jwt.getClaimAsString("typ"));
    }

    static boolean mayLogin(Jwt jwt, String clientId) {
        return jwt.getClaims().get("resource_access") instanceof Map<?, ?> clients
                && clients.get(clientId) instanceof Map<?, ?> access
                && access.get("roles") instanceof List<?> roles && roles.contains("login");
    }

    private Long boundAccount(String subject) {
        try {
            Map<String, Long> bindings = json.readValue(bindingFile.toFile(), new TypeReference<>() {});
            if (bindings == null || bindings.entrySet().stream()
                    .anyMatch(entry -> entry.getKey().isBlank() || entry.getValue() == null || entry.getValue() <= 0)
                    || new HashSet<>(bindings.values()).size() != bindings.size()) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            return bindings.get(subject);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private void requireOrigin(HttpServletRequest request) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String expectedAuthority = config.redirectUri().getRawAuthority();
        if (!expectedAuthority.equalsIgnoreCase(request.getHeader("Host"))
                || (!request.isSecure() && !"https".equals(request.getHeader("X-Forwarded-Proto")))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private static ResponseEntity.BodyBuilder redirect(String location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy", "no-referrer");
    }

    private static String flowCookie(String value, long seconds) {
        return FLOW_COOKIE + "=" + value + "; Path=/; Max-Age=" + seconds + "; HttpOnly; Secure; SameSite=Lax";
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
