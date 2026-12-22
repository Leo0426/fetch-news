package app.ai;

import app.core.FeedItem;
import app.store.FeedStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

final class AiProviderFixture implements AutoCloseable {
    final ObjectMapper mapper = new ObjectMapper();
    final FeedStore store;
    final AiConfigStore ai;
    final HttpServer server;

    AiProviderFixture(Path directory) throws Exception {
        store = new FeedStore(directory.resolve("feed.db"), mapper);
        ai = new AiConfigStore(directory.resolve("ai.json"), mapper);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", e -> {
            var input = mapper.readTree(e.getRequestBody());
            String output = prompt(input).startsWith("你是一位新闻编辑") ? "新闻摘要已生成。" : "Unexpected prompt";
            byte[] body = mapper.writeValueAsBytes(response(e.getRequestURI().getPath(), output));
            e.sendResponseHeaders(200, body.length);
            try (var out = e.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    private static String prompt(JsonNode input) {
        if (input.has("messages")) return input.at("/messages/0/content").asText();
        if (input.has("contents")) return input.at("/contents/0/parts/0/text").asText();
        return input.path(input.has("input") ? "input" : "prompt").asText();
    }

    private static Object response(String path, String output) {
        if (path.endsWith("/messages")) {
            return Map.of("content", List.of(Map.of("type", "text", "text", output)), "stop_reason", "end_turn");
        }
        if (path.endsWith("/chat/completions")) {
            return Map.of("choices", List.of(Map.of("message", Map.of("content", output), "finish_reason", "stop")));
        }
        if (path.endsWith("/responses")) {
            var block = Map.of("type", "output_text", "text", output);
            return Map.of("status", "completed", "output", List.of(
                    Map.of("type", "message", "status", "completed", "content", List.of(block))));
        }
        if (path.endsWith(":generateContent")) {
            var content = Map.of("role", "model", "parts", List.of(Map.of("text", output)));
            return Map.of("candidates", List.of(Map.of("content", content, "finishReason", "STOP")));
        }
        return Map.of("response", output, "done", true);
    }

    void save(String link) throws Exception {
        store.saveItems(
                "/a",
                List.of(new FeedItem(
                        "Technical event " + link,
                        link,
                        "Concrete evidence and engineering details. ".repeat(20),
                        null,
                        null,
                        List.of())));
    }

    @Override
    public void close() throws Exception {
        server.stop(0);
        store.close();
    }
}
