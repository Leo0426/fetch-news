package app.subscriptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.TestPages;
import app.core.Route;
import app.core.RouteConfig;
import app.core.RouteConfigStore;
import app.core.RouteException;
import app.core.Topic;
import app.routes.GenericRssRoute;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpmlImportTest {
    private static final String DOCUMENT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0"><head><title>Import</title></head><body>
              <outline text="阅读"><outline text="科技资讯">
                <outline text="研发 &amp; 观察" xmlUrl="https://example.test/a?kind=a&amp;p=2"/>
                <outline title="第二份" xmlUrl="https://example.test/b"/>
                <outline text="重复" xmlUrl="https://EXAMPLE.test/b"/>
                <outline text="原有" xmlUrl="https://example.test/old"/>
              </outline></outline>
              <outline type="rss" text="缺少地址"/>
              <outline text="带密钥" xmlUrl="https://example.test/a?%6bey=secret-value"/>
              <outline text="内嵌身份" xmlUrl="https://name:secret-value@example.test/"/>
              <outline text="本地文件" xmlUrl="file:///feed.xml"/>
              <outline xmlUrl="https://example.test/c"/>
            </body></opml>
            """;
    @TempDir Path directory;
    private RouteConfigStore configs;
    private OpmlImport importer;
    private Path configFile;

    @BeforeEach
    void setup() {
        configFile = directory.resolve("routes.json");
        configs = new RouteConfigStore(configFile, new ObjectMapper());
        var rss = new GenericRssRoute(url -> { throw new AssertionError("must not fetch"); });
        importer = new OpmlImport(TestPages.runtime(configs, new Route("/rss", rss, "RSS", Topic.GENERAL)));
    }

    @Test
    void previewsAndCommitsOnlySelectedNewSourcesWithUserChosenTopics() throws Exception {
        RouteConfig saved = new RouteConfig("/existing", "/rss", true, 99, 100, 15,
                null, "https://example.test/old", "原有", "AI");
        configs.save(saved);
        String before = Files.readString(configFile);
        var preview = importer.preview(1, DOCUMENT.getBytes(StandardCharsets.UTF_8));
        assertEquals(before, Files.readString(configFile));
        assertEquals(3, preview.available());
        assertEquals(9, preview.rows().size());
        assertEquals("研发 & 观察", preview.rows().getFirst().name());
        assertEquals("阅读 / 科技资讯", preview.groups().getFirst().folder());
        assertEquals("科技资讯", preview.groups().getFirst().category());
        assertFalse(preview.toString().contains("secret-value"));
        assertThrows(IllegalArgumentException.class, () -> importer.confirm(2, preview.id(), List.of(0), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> importer.confirm(1, preview.id(), List.of(0),
                Map.of("category0", "其他任意值")));
        assertThrows(IllegalArgumentException.class, () -> importer.confirm(1, preview.id(), List.of(5), Map.of()));
        var result = importer.confirm(1, preview.id(), List.of(0, 0, 8), Map.of("category0", "软件开发"));
        assertEquals(2, result.size());
        var reloaded = new RouteConfigStore(configFile, new ObjectMapper());
        assertEquals(saved, reloaded.get("/existing"));
        assertEquals(4, reloaded.list(List.of("/rss")).size());
        RouteConfig first = reloaded.get(result.getFirst().path());
        assertEquals("软件开发", first.category());
        assertEquals("https://example.test/a?kind=a&p=2", first.feedUrl());
        assertFalse(first.enabled());
        assertFalse(first.hasSchedule());
        assertFalse(Files.readString(configFile).contains("\"autoSummary\""));
        assertNull(result.getLast().category());
        assertThrows(IllegalArgumentException.class, () -> importer.confirm(1, preview.id(), List.of(1), Map.of()));
        assertEquals(1, importer.preview(1, DOCUMENT.getBytes(StandardCharsets.UTF_8)).available());
    }

    @Test
    void skipsSignedAddressesWithoutEchoingTheUrlOrSourceName() {
        var preview = importer.preview(1, """
                <opml><body>
                  <outline text="private" xmlUrl="https://example.test/file?X-Amz-Signature=private"/>
                  <outline text="private" xmlUrl="https://example.test/feed?Auth%2DToken=private"/>
                  <outline text="站点" xmlUrl="https://example.test/news?keyword=auth"/>
                </body></opml>
                """.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, preview.available());
        assertFalse(preview.toString().contains("private"));
    }

    @Test
    void previewSkipsOverlongNamesWithoutReservingATruncatedAlias() {
        String name = "🗞".repeat(80);
        String xml = """
                <opml><body>
                  <outline text="%s长" xmlUrl="https://example.test/long"/>
                  <outline text="%s" xmlUrl="https://example.test/valid"/>
                </body></opml>
                """.formatted(name, name);
        var preview = importer.preview(1, xml.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, preview.available());
        assertEquals("来源名称过长", preview.rows().getFirst().reason());
        assertNull(preview.rows().getLast().reason());
        assertEquals(name, preview.rows().getLast().name());
    }

    @Test
    void rechecksConcurrentEditsAndLeavesOtherSourcesUntouchedOnFailure() throws Exception {
        var preview = importer.preview(1, DOCUMENT.getBytes(StandardCharsets.UTF_8));
        assertFalse(Files.exists(configFile));
        var other = new RouteConfig("/other", "/rss", false, 60, 60, 10, null, "https://example.test/b", "别名");
        configs.save(other);
        Files.move(configFile, directory.resolve("previous.json"));
        Files.createDirectory(configFile);
        assertThrows(RouteException.class, () -> importer.confirm(1, preview.id(), List.of(0, 1), Map.of()));
        assertEquals(2, configs.list(List.of("/rss")).size());
        Files.delete(configFile);
        assertEquals(1, importer.confirm(1, preview.id(), List.of(0, 1), Map.of()).size());
        assertEquals(other, configs.get("/other"));
    }

    @Test
    void rejectsMalformedUnsafeAndOversizedInputWithoutSaving() {
        for (String xml : List.of("<opml>", "<rss/>", "<opml><body/></opml>",
                "<!DOCTYPE opml [<!ENTITY x 'test'>]>" + DOCUMENT.substring(DOCUMENT.indexOf("<opml")),
                "<opml><body>" + "<outline>".repeat(40) + "</outline>".repeat(40) + "</body></opml>",
                "<opml><body>" + "<outline xmlUrl='https://example.test'/>".repeat(501) + "</body></opml>")) {
            assertThrows(IllegalArgumentException.class,
                    () -> importer.preview(1, xml.getBytes(StandardCharsets.UTF_8)));
        }
        assertThrows(IllegalArgumentException.class, () -> importer.preview(1, new byte[1_048_577]));
        assertTrue(Files.notExists(configFile));
    }
}
