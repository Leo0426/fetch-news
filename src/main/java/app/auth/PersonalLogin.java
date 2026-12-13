package app.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.Instant;
import java.util.Base64;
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
    record TokenReply(String id_token, String refresh_token) {}

    private final AuthService auth;
    private final CentralAccounts accounts;
    private final Config config;
    private final boolean enrollment;
    private final URI endpoint;
    private final RestClient http;
    private final NimbusJwtDecoder decoder;
    private final CentralSessions sessions;
    private final NativeCredentials nativeCredentials;
    private final Cache<String, Flow> pending = Caffeine.newBuilder()
            .maximumSize(2048).expireAfterWrite(FLOW_LIFETIME).build();

    public PersonalLogin(AuthService auth, ObjectMapper json,
                         @Value("${fetch-news.oidc.config:}") String configFile,
                         @Value("${fetch-news.oidc.native:false}") boolean nativeSignIn,
                         @Value("${fetch-news.oidc.enrollment:false}") boolean enrollment) throws IOException {
        this.auth = auth;
        this.enrollment = enrollment;
        config = configFile.isBlank() ? null : json.readValue(Path.of(configFile).toFile(), Config.class);
        if (!configFile.isBlank() && (config == null || !config.valid())) {
            throw new IllegalStateException("Invalid fetch-news OIDC configuration");
        }
        accounts = new CentralAccounts(auth, json,
                config == null ? null : Path.of(configFile).resolveSibling("bindings.json"),
                config == null ? null : config.issuer().toString());
        sessions = new CentralSessions(auth, accounts, this::refresh);
        if (config == null) {
            if (nativeSignIn || enrollment) throw new IllegalStateException("Sign-in options require OIDC configuration");
            endpoint = null;
            http = null;
            decoder = null;
            nativeCredentials = null;
            return;
        }
        endpoint = URI.create(config.issuer() + "/protocol/openid-connect/");
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        requests.setReadTimeout(Duration.ofSeconds(8));
        http = RestClient.builder().requestFactory(requests).build();
        nativeCredentials = nativeSignIn ? new NativeCredentials(config, http) : null;
        decoder = NimbusJwtDecoder.withJwkSetUri(endpoint.resolve("certs").toString())
                .restOperations(new RestTemplate(requests)).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(config.issuer().toString()));
    }

    boolean configured() {
        return auth.enabled() && config != null;
    }

    NativeCredentials nativeCredentials() {
        return nativeCredentials;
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

        return complete(code, flow, request, true);
    }

    ResponseEntity<String> complete(NativeCredentials.Authorized authorization, HttpServletRequest request)
            throws SQLException {
        requireOrigin(request);
        return complete(authorization.code(), new Flow(authorization.nonce(), authorization.verifier(),
                authorization.next()), request, false);
    }

    private <T> ResponseEntity<T> complete(String code, Flow flow, HttpServletRequest request, boolean browserFlow)
            throws SQLException {
        Jwt identity;
        TokenReply response;
        var started = Instant.now();
        try {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("grant_type", "authorization_code");
            form.add("code", code);
            if (browserFlow) form.add("redirect_uri", config.redirectUri().toString());
            form.add("code_verifier", flow.verifier());
            response = token(form);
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
        Role role = role(identity, config.clientId());
        if (role == null || response.refresh_token() == null || response.refresh_token().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此统一账号尚未获准登录 fetch-news");
        }
        Long userId = accounts.loginAccount(identity.getSubject(), identity.getClaimAsString("email"), role, enrollment);
        if (userId == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此统一账号尚未绑定应用账号");
        AuthService.IssuedSession session = sessions.issue(userId, identity.getSubject(),
                new CentralSessions.Lease(role, response.refresh_token(), identity.getExpiresAt(), started));
        if (session == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        logout(AuthFilter.cookieValue(request));
        auth.logout(AuthFilter.cookieValue(request));
        String next = !session.user().admin() && flow.next().startsWith("/index") ? "/reader" : flow.next();
        return redirect(next).header(HttpHeaders.SET_COOKIE,
                browserFlow ? flowCookie("", 0) : NativeCredentials.cookie(""),
                AuthFilter.cookieHeader(request, session.secret(), AuthService.OIDC_SESSION_LIFETIME.toSeconds()))
                .build();
    }

    static boolean validIdentity(Jwt jwt, String nonce, String clientId) {
        return validToken(jwt, clientId) && nonce.equals(jwt.getClaimAsString("nonce"));
    }

    private static boolean validToken(Jwt jwt, String clientId) {
        return jwt.getSubject() != null && !jwt.getSubject().isBlank() && jwt.getExpiresAt() != null
                && jwt.getAudience() != null && jwt.getAudience().equals(List.of(clientId))
                && clientId.equals(jwt.getClaimAsString("azp"))
                && "ID".equals(jwt.getClaimAsString("typ"));
    }

    static boolean mayLogin(Jwt jwt, String clientId) {
        return jwt.getClaims().get("resource_access") instanceof Map<?, ?> clients
                && clients.get(clientId) instanceof Map<?, ?> access
                && access.get("roles") instanceof List<?> roles && roles.contains("login");
    }

    static Role role(Jwt jwt, String clientId) {
        if (!Boolean.TRUE.equals(jwt.getClaims().get("email_verified")) || !mayLogin(jwt, clientId)) return null;
        var clients = (Map<?, ?>) jwt.getClaims().get("resource_access");
        var access = (Map<?, ?>) clients.get(clientId);
        var roles = (List<?>) access.get("roles");
        if (roles.contains("admin")) return Role.ADMIN;
        return roles.contains("member") ? Role.MEMBER : null;
    }

    private CentralSessions.Lease refresh(String subject, String refreshToken) {
        var started = Instant.now();
        try {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("grant_type", "refresh_token");
            form.add("refresh_token", refreshToken);
            TokenReply response = token(form);
            if (response == null || response.id_token() == null || response.refresh_token() == null
                    || response.refresh_token().isBlank()) return null;
            Jwt identity = decoder.decode(response.id_token());
            if (!validToken(identity, config.clientId()) || !subject.equals(identity.getSubject())) return null;
            Role role = role(identity, config.clientId());
            return role == null ? null
                    : new CentralSessions.Lease(role, response.refresh_token(), identity.getExpiresAt(), started);
        } catch (JwtException | RestClientException exception) {
            return null;
        }
    }

    private TokenReply token(LinkedMultiValueMap<String, String> form) {
        return http.post().uri(endpoint.resolve("token"))
                .headers(headers -> headers.setBasicAuth(config.clientId(), config.clientSecret()))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(TokenReply.class);
    }

    UserAccount authenticate(String cookie) throws SQLException {
        return sessions.authenticate(cookie);
    }

    boolean managed(long id) throws SQLException {
        return accounts.managed(id);
    }

    void logout(String cookie) {
        sessions.logout(cookie);
    }

    boolean acceptsOrigin(HttpServletRequest request) {
        return configured() && config.redirectUri().getRawAuthority().equalsIgnoreCase(request.getHeader("Host"))
                && (request.isSecure() || "https".equals(request.getHeader("X-Forwarded-Proto")));
    }

    private void requireOrigin(HttpServletRequest request) {
        if (!acceptsOrigin(request)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static ResponseEntity.BodyBuilder redirect(String location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy", "no-referrer");
    }

    private static String flowCookie(String value, long seconds) {
        return FLOW_COOKIE + "=" + value + "; Path=/; Max-Age=" + seconds + "; HttpOnly; Secure; SameSite=Lax";
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
