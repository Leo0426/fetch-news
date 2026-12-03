package app.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.TestPages;
import app.auth.CurrentUser;
import app.auth.Role;
import app.auth.UserAccount;
import app.radar.RadarTestEnvironment;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import org.hamcrest.Matchers;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RadarReaderTest {
    @TempDir
    Path directory;

    @Test
    void pagesAndDownloadsAreReadOnlyAndStatusesAreDistinct() throws Exception {
        try (var env = new RadarTestEnvironment(directory, "{\"enabled\":true}")) {
            var engine = TestPages.engine();
            var resource =
                    new RadarResource(env.service, env.store, env.config, new ReaderTemplateRenderer(engine, null));
            var mvc = MockMvcBuilders.standaloneSetup(resource).build();
            String date = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
            mvc.perform(get("/reader/radar").param("date", date))
                    .andExpect(status().isOk())
                    .andExpect(content().string(Matchers.containsString("尚未生成")));
            mvc.perform(get("/reader/radar").param("date", "bad")).andExpect(status().isBadRequest());
            mvc.perform(get("/reader/radar/runs/missing")).andExpect(status().isNotFound());
            assertEquals(0, env.requests.get());
            env.save("https://a.test/article?a=1&b=2");
            var submitted = mvc.perform(post("/reader/radar/runs")
                            .param("date", date)
                            .param("zoneId", "Asia/Shanghai")
                            .param("requestKey", "reader"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            String id = env.mapper
                    .readTree(submitted.getResponse().getContentAsString())
                    .path("runId")
                    .asText();
            env.worker.processNext();
            int calls = env.requests.get();
            String html = mvc.perform(get("/reader/radar").param("date", date))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            assertTrue(html.contains("站内阅读"));
            assertTrue(html.contains("摘要"));
            var document = Jsoup.parse(html);
            assertEquals("Technical event https://a.test/article?a=1&b=2", document.select(".radar-story h3").text());
            assertTrue(document.select(".radar-heading").text().contains("入选 1 条"));
            mvc.perform(get("/reader/radar/runs/" + id))
                    .andExpect(jsonPath("state").value("success"));
            mvc.perform(get("/reader/radar/runs/" + id + "/markdown"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Disposition", Matchers.containsString("attachment")));
            assertEquals(calls, env.requests.get());
            assertFalse(env.store.reading().isRead(UserAccount.OWNER_ID, "https://a.test/article?a=1&b=2"));
        }
    }

    @Test
    void landingOpensLatestPublishedDayInTheSelectedZoneAndKeepsExplicitDates() throws Exception {
        try (var env = new RadarTestEnvironment(directory, "{\"enabled\":true}")) {
            var resource = new RadarResource(env.service, env.store, env.config,
                    new ReaderTemplateRenderer(TestPages.engine(), null));
            var mvc = MockMvcBuilders.standaloneSetup(resource).build();
            var member = new UserAccount(2, "reader", Role.MEMBER, null, null, null, false, false);
            String zone = "Asia/Shanghai";
            env.service.submit("2025-02-02", zone, "sunday");
            env.worker.processNext();
            env.service.submit("2025-02-01", zone, "late-saturday-backfill");
            env.worker.processNext();
            env.service.submit("2025-02-04", "UTC", "other-zone");
            env.worker.processNext();
            var failed = env.service.submit("2025-02-03", zone, "failed-monday");
            env.store.radar().updateState(failed.runId(), "failed", "score", "fixture");

            var landing = page(mvc, member, null, zone);
            assertEquals("2025-02-02", landing.select("time").attr("datetime"));
            assertTrue(landing.select(".radar-heading").text().contains("入选 0 条"));
            assertTrue(landing.select("#radar-generate, #radar-resume").isEmpty());
            assertEquals("2025-02-04", page(mvc, member, null, "UTC").select("time").attr("datetime"));

            var archive = page(mvc, member, "2025-02-03", zone);
            assertEquals("2025-02-03", archive.select("time").text());
            assertEquals("/reader/briefing?date=2025-02-03", archive.select(".radar-empty a").attr("href"));
            assertTrue(archive.select("#radar-feedback").text().contains("生成失败"));

            env.store.radar().updateState(failed.runId(), "paused", "score", null);
            assertTrue(page(mvc, member, "2025-02-03", zone).select("#radar-resume").isEmpty());
            var admin = page(mvc, UserAccount.owner(), "2025-02-03", zone);
            assertEquals(1, admin.select("details #radar-resume").size());
            assertEquals(1, admin.select("details #radar-generate").size());

            env.ai.save(env.ai.get().withEnabled(false));
            var offline = page(mvc, UserAccount.owner(), null, zone);
            assertEquals("2025-02-02", offline.select("time").text());
            assertEquals(1, offline.select("a[href$=/markdown]").size());
            assertTrue(offline.select("#radar-generate, #radar-resume").isEmpty());
        }
    }

    private Document page(MockMvc mvc, UserAccount viewer, String date, String zone) throws Exception {
        var request = get("/reader/radar").requestAttr(CurrentUser.ATTRIBUTE, viewer).param("zoneId", zone);
        if (date != null) request.param("date", date);
        return Jsoup.parse(mvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }
}
