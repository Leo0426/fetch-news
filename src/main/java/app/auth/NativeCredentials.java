package app.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

final class NativeCredentials {
    private static final String COOKIE = "__Host-fn_native";
    private static final Duration LIFETIME = Duration.ofMinutes(5);

    sealed interface Result permits Authorized, NeedOtp, Rejected {}
    record Authorized(String code, String verifier, String nonce, String next) implements Result {}
    record NeedOtp(String ticket, String next, boolean retry) implements Result {}
    enum Rejected implements Result { CREDENTIALS, WEB_REQUIRED, EXPIRED, UNAVAILABLE }

    private record Challenge(String id, String type) {}
    private record Reply(String authorization_code, String auth_session, String error, List<Challenge> challenges) {
        Challenge challenge(String type) {
            if (!"insufficient_authorization".equals(error) || auth_session == null || auth_session.isBlank()
                    || challenges == null) return null;
            for (Challenge challenge : challenges) {
                if (type.equals(challenge.type()) && challenge.id() != null && !challenge.id().isBlank()) {
                    return challenge;
                }
            }
            return null;
        }
    }

    private record Flow(String verifier, String nonce, String next) {}
    private record Pending(Flow flow, Reply reply, Challenge challenge) {}

    private final URI endpoint;
    private final PersonalLogin.Config config;
    private final RestClient http;
    private final Cache<String, Pending> pending = Caffeine.newBuilder()
            .maximumSize(1024).expireAfterWrite(LIFETIME).build();

    NativeCredentials(PersonalLogin.Config config, RestClient http) {
        this.endpoint = URI.create(config.issuer() + "/native-auth/challenge");
        this.config = config;
        this.http = http;
    }

    Result start(String username, String password, String next, HttpServletRequest request) {
        discard(request);
        var flow = new Flow(PersonalLogin.randomToken(), PersonalLogin.randomToken(), next);
        try {
            var form = form();
            form.add("response_type", "code");
            form.add("scope", "openid");
            form.add("nonce", flow.nonce());
            form.add("code_challenge", PersonalLogin.challenge(flow.verifier()));
            form.add("code_challenge_method", "S256");
            Reply initial = call(form);
            Challenge name = initial.challenge("username");
            if (name == null) return rejection(initial);
            Reply identified = answer(initial, name, username);
            Challenge secret = identified.challenge("password");
            if (secret == null) return rejection(identified);
            return finish(flow, answer(identified, secret, password), false);
        } catch (RestClientException exception) {
            return Rejected.UNAVAILABLE;
        }
    }

    Result verify(String otp, HttpServletRequest request) {
        Pending step = discard(request);
        if (step == null) return Rejected.EXPIRED;
        try {
            Reply reply = otp.matches("[0-9]{6,8}") ? answer(step.reply(), step.challenge(), otp) : step.reply();
            return finish(step.flow(), reply, true);
        } catch (RestClientException exception) {
            return Rejected.UNAVAILABLE;
        }
    }

    Pending discard(HttpServletRequest request) {
        var cookies = request.getCookies();
        if (cookies == null) return null;
        for (var cookie : cookies) {
            if (COOKIE.equals(cookie.getName()) && cookie.getValue().matches("[A-Za-z0-9_-]{43}")) {
                return pending.asMap().remove(AuthTokens.hash(cookie.getValue()));
            }
        }
        return null;
    }

    static String cookie(String ticket) {
        long seconds = ticket.isEmpty() ? 0 : LIFETIME.toSeconds();
        return COOKIE + "=" + ticket + "; Path=/; Max-Age=" + seconds + "; HttpOnly; Secure; SameSite=Strict";
    }

    private Result finish(Flow flow, Reply reply, boolean retry) {
        if (reply.error() == null && reply.authorization_code() != null && !reply.authorization_code().isBlank()) {
            return new Authorized(reply.authorization_code(), flow.verifier(), flow.nonce(), flow.next());
        }
        Challenge totp = reply.challenge("totp");
        if (totp == null) return rejection(reply);
        String ticket = PersonalLogin.randomToken();
        pending.put(AuthTokens.hash(ticket), new Pending(flow, reply, totp));
        return new NeedOtp(ticket, flow.next(), retry);
    }

    private static Rejected rejection(Reply reply) {
        return switch (reply.error() == null ? "" : reply.error()) {
            case "redirect_to_web" -> Rejected.WEB_REQUIRED;
            case "invalid_session" -> Rejected.EXPIRED;
            case "access_denied", "insufficient_authorization" -> Rejected.CREDENTIALS;
            default -> Rejected.UNAVAILABLE;
        };
    }

    private Reply answer(Reply reply, Challenge challenge, String value) {
        var form = form();
        form.add("auth_session", reply.auth_session());
        form.add("challenge_id", challenge.id());
        form.add("challenge_type", challenge.type());
        form.add(challenge.type(), value);
        return call(form);
    }

    private LinkedMultiValueMap<String, String> form() {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", config.clientId());
        return form;
    }

    private Reply call(LinkedMultiValueMap<String, String> form) {
        return http.post().uri(endpoint)
                .headers(headers -> headers.setBasicAuth(config.clientId(), config.clientSecret()))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 200 || status == 400 || status == 403) {
                        Reply reply = response.bodyTo(Reply.class);
                        if (reply != null) return reply;
                    }
                    throw new RestClientException("Native sign-in unavailable");
                });
    }
}
