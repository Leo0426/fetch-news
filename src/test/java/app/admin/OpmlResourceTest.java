package app.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.auth.CurrentUser;
import app.auth.UserAccount;
import app.core.Route;
import app.core.RouteConfigStore;
import app.routes.GenericRssRoute;
import app.subscriptions.OpmlImport;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OpmlResourceTest {
    @TempDir Path directory;

    @Test
    void uploadPreviewAndConfirmAreSeparateAndEscapeUntrustedText() throws Exception {
        var configs = new RouteConfigStore(directory.resolve("routes.json"), new ObjectMapper());
        var runtime = TestPages.runtime(configs, new Route("/rss", new GenericRssRoute(url -> "")));
        var mvc = MockMvcBuilders.standaloneSetup(new OpmlResource(new OpmlImport(runtime), TestPages.engine()))
                .defaultRequest(get("/").requestAttr(CurrentUser.ATTRIBUTE, UserAccount.owner())).build();
        String path = "/index/subscriptions/opml";
        String form = mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(form.contains("multipart/form-data"));
        mvc.perform(multipart(path + "/preview").file("file", new byte[0])).andExpect(status().is(422));
        String xml = """
                <opml><body><outline text="&lt;script&gt; &amp; 测试" xmlUrl="https://example.test/a"/>
                    <outline text="密钥" xmlUrl="https://example.test/b?key=personal-secret"/>
                </body></opml>
                """;
        var response = mvc.perform(multipart(path + "/preview").file("file", xml.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk()).andReturn().getResponse();
        String html = response.getContentAsString();
        assertFalse(html.contains("personal-secret"));
        assertFalse(html.contains("<script>"));
        var preview = Jsoup.parse(html);
        assertEquals(1, preview.select("input[name=selected]").size());
        assertEquals(1, configs.list(List.of("/rss")).size());
        String id = preview.selectFirst("[name=draft]").val();
        var result = mvc.perform(post(path + "/confirm").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("draft", id).param("selected", "0"))
                .andExpect(status().isOk()).andExpect(header().string("HX-Trigger-After-Swap", "routeSaved"))
                .andReturn().getResponse().getContentAsString();
        assertTrue(result.contains("导入完成"));
        assertFalse(result.contains("<script>"));
        assertEquals(2, configs.list(List.of("/rss")).size());
        mvc.perform(post(path + "/confirm").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("draft", id).param("selected", "0")).andExpect(status().is(422));
    }
}
