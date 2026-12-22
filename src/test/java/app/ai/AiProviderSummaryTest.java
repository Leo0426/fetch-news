package app.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.reader.ReaderSummaryResource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AiProviderSummaryTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"ollama,auto", "openai,chat", "openai,responses", "anthropic,auto", "gemini,auto"})
    void selectedModelGeneratesReaderSummaryWithoutPersistingCredentials(String protocol, String apiStyle)
            throws Exception {
        try (var env = new AiProviderFixture(directory)) {
            String host = "http://127.0.0.1:" + env.server.getAddress().getPort() + "/v1";
            var config = new AiConfig(host, "custom-model", true, protocol, "DO-NOT-PERSIST", 2048, true,
                    "auto", apiStyle, Map.of("temperature", 0.5));
            env.ai.save(config);
            String link = "https://example.test/article";
            env.save(link);
            try (var summaries = new ArticleSummarizer(new OllamaClient(env.ai, env.mapper), env.store, null, env.ai)) {
                var reader = new ReaderSummaryResource(env.store, summaries, env.ai);
                assertEquals(202, reader.summarize(link, "").getStatusCode().value());
                summaries.processNext();
                var progress = reader.summaryStatus(link).getBody();
                assertEquals("success", progress.state());
                assertEquals("新闻摘要已生成。", progress.summary());
            }
            var status = env.store.summaryQueue().statuses(List.of(link)).get(link);
            assertEquals("success", status.status());
            assertEquals("custom-model", status.model());
            assertNull(status.errorDetail());
            assertEquals("新闻摘要已生成。", env.store.aiCache().loadSummary(link));
        }
    }
}
