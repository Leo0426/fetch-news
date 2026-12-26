package app.admin;

import app.auth.CurrentUser;
import app.core.RouteConfig;
import app.core.RouteException;
import app.subscriptions.OpmlImport;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

@RestController
@RequestMapping(value = "/index/subscriptions/opml", produces = "text/html;charset=UTF-8")
public class OpmlResource {
    private final OpmlImport importer;
    private final TemplateEngine templates;

    public OpmlResource(OpmlImport importer, TemplateEngine templates) {
        this.importer = importer;
        this.templates = templates;
    }

    @GetMapping
    public String form() {
        return render(null, null, null);
    }

    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public String preview(@RequestParam("file") MultipartFile file) throws IOException {
        if (file.getSize() > 1_048_576) throw new IllegalArgumentException("文件过大，请选择不超过 1 MiB 的文件。");
        return render(importer.preview(CurrentUser.id(), file.getBytes()), null, null);
    }

    @PostMapping(value = "/confirm", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> confirm(@RequestParam String draft,
                                          @RequestParam(required = false) List<Integer> selected,
                                          @RequestParam Map<String, String> fields) {
        var result = importer.confirm(CurrentUser.id(), draft, selected == null ? List.of() : selected, fields);
        return ResponseEntity.ok().header("HX-Trigger-After-Swap", "routeSaved").body(render(null, result, null));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> invalid(IllegalArgumentException error) {
        return ResponseEntity.status(422).body(render(null, null, error.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<String> largeFile() {
        return ResponseEntity.status(422).body(render(null, null, "文件过大，请选择不超过 1 MiB 的文件。"));
    }

    @ExceptionHandler({RouteException.class, IOException.class})
    public ResponseEntity<String> unavailable() {
        return ResponseEntity.status(503).body(render(null, null, "导入未完成，请检查配置目录和文件后重试。"));
    }

    private String render(OpmlImport.Preview preview, List<RouteConfig> result, String error) {
        Context context = new Context();
        context.setVariable("preview", preview);
        context.setVariable("result", result);
        context.setVariable("error", error);
        return templates.process("index/opml", context);
    }
}
