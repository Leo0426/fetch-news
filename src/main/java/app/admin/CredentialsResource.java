package app.admin;

import app.AppRuntime;
import app.core.CredentialCheck;
import app.core.CredentialConfig;
import app.core.RouteConfig;
import app.fetch.FetchScheduler;
import app.routes.bilibili.BilibiliCookieVerifier;
import app.routes.twitter.TwitterCookieVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.util.HtmlUtils;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

/**
 * The credentials page under /index#credentials: saving cookies, checking them against their services,
 * and refetching the subscribed sources that depend on a changed cookie.
 */
@Controller
@RequestMapping(value = "/index/credentials", produces = "text/html;charset=UTF-8")
@ResponseBody
public class CredentialsResource {
    private static final List<String> TWITTER_SOURCES = List.of("/x/", "/twitter/");
    private static final List<String> BILIBILI_SOURCES = List.of("/bilibili/");

    private final AppRuntime runtime;
    private final FetchScheduler scheduler;
    private final TemplateEngine templates;
    private final TwitterCookieVerifier twitterVerifier;
    private final BilibiliCookieVerifier bilibiliVerifier;

    @Autowired
    public CredentialsResource(AppRuntime runtime, FetchScheduler scheduler, TemplateEngine templates,
                               ObjectMapper objectMapper) {
        this(runtime, scheduler, templates,
                new TwitterCookieVerifier(runtime.fetchClient(), objectMapper, runtime.cacheService()),
                new BilibiliCookieVerifier(runtime.fetchClient(), objectMapper));
    }

    CredentialsResource(AppRuntime runtime, FetchScheduler scheduler, TemplateEngine templates,
                        TwitterCookieVerifier twitterVerifier, BilibiliCookieVerifier bilibiliVerifier) {
        this.runtime = runtime;
        this.scheduler = scheduler;
        this.templates = templates;
        this.twitterVerifier = twitterVerifier;
        this.bilibiliVerifier = bilibiliVerifier;
    }

    @GetMapping
    public String page() {
        var store = runtime.credentialConfigStore();
        synchronized (store) {
            return page(store.getStored(), null, store.revision());
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public String save(@RequestParam MultiValueMap<String, String> fields) {
        var store = runtime.credentialConfigStore();
        CredentialConfig previous;
        CredentialConfig saved;
        String revision;
        synchronized (store) {
            previous = store.getStored();
            saved = store.save(new CredentialForm(fields).merge(previous, store.revision()));
            revision = store.revision();
        }
        int refetched = 0;
        if (!saved.twitterCookie().isBlank() && !saved.twitterCookie().equals(previous.twitterCookie())) {
            refetched += refetch(TWITTER_SOURCES);
        }
        if (!saved.bilibiliCookie().equals(previous.bilibiliCookie())
                || !saved.bilibiliUidCookies().equals(previous.bilibiliUidCookies())) {
            refetched += refetch(BILIBILI_SOURCES);
        }
        return page(saved, refetched == 0 ? "已保存" : "已保存，正在重新抓取 " + refetched + " 个使用该凭据的订阅", revision);
    }

    /** Checks the cookies currently in the form without saving them. */
    @PostMapping(value = "/verify", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public String verify(@RequestParam MultiValueMap<String, String> fields) {
        var store = runtime.credentialConfigStore();
        CredentialConfig config;
        synchronized (store) {
            config = new CredentialForm(fields).merge(store.getStored(), store.revision());
        }
        List<CredentialCheck> checks = new ArrayList<>();
        if (!config.twitterCookie().isBlank()) checks.add(twitterVerifier.verify(config.twitterCookie()));
        if (!config.bilibiliCookie().isBlank()) checks.add(bilibiliVerifier.verifyPublic(config.bilibiliCookie()));
        config.bilibiliUidCookies().forEach((uid, cookie) ->
                checks.add(bilibiliVerifier.verifyLogin(uid, config.bilibiliUidNames().get(uid), cookie)));
        Context context = new Context();
        context.setVariable("checks", checks);
        return templates.process("index/credential-checks", context);
    }

    @PostMapping("/uid-cookie")
    public ResponseEntity<String> retiredEditor() {
        return ResponseEntity.status(410).body("请刷新页面并前往凭据管理。");
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<String> invalid(RuntimeException error) {
        boolean failed = error instanceof IllegalStateException;
        String message = failed ? "无法保存凭据，请检查配置文件。" : error.getMessage();
        return ResponseEntity.status(failed ? 503 : 422)
                .body("<p class='form-msg err' role='alert'>" + HtmlUtils.htmlEscape(message) + "</p>");
    }

    private String page(CredentialConfig config, String message, String revision) {
        Context context = new Context();
        context.setVariable("revision", revision);
        context.setVariable("config", config);
        context.setVariable("message", message);
        return templates.process("index/credentials", context);
    }

    /** Fetches the enabled sources served by the given route prefixes now, so their status reflects the new cookie. */
    private int refetch(List<String> prefixes) {
        int count = 0;
        for (RouteConfig config : runtime.routeConfigStore().list(runtime.routeRegistry().paths())) {
            if (config.enabled() && !runtime.isTemplate(config)
                    && prefixes.stream().anyMatch(config.sourcePath()::startsWith)) {
                scheduler.triggerFetch(config.path());
                count++;
            }
        }
        return count;
    }
}
