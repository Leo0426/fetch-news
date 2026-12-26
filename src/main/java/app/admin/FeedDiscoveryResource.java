package app.admin;

import app.core.RouteException;
import app.subscriptions.FeedDiscovery;
import app.subscriptions.FeedDiscovery.Candidate;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

@RestController
public class FeedDiscoveryResource {
    private final FeedDiscovery discovery;
    private final TemplateEngine templates;

    public FeedDiscoveryResource(FeedDiscovery discovery, TemplateEngine templates) {
        this.discovery = discovery;
        this.templates = templates;
    }

    @PostMapping(value = "/index/subscriptions/discover", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = "text/html;charset=UTF-8")
    public ResponseEntity<String> find(@RequestParam(defaultValue = "") String website) {
        try {
            return render(200, discovery.find(website), null);
        } catch (IllegalArgumentException error) {
            return render(422, List.of(), error.getMessage());
        } catch (RouteException error) {
            return render(503, List.of(), error.getMessage());
        }
    }

    private ResponseEntity<String> render(int status, List<Candidate> candidates, String error) {
        Context context = new Context();
        context.setVariable("candidates", candidates);
        context.setVariable("error", error);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(templates.process("index/feed-candidates", context));
    }
}
