package app.ai;

import app.store.StoredItem;
import java.net.URI;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Local signals decide admission only. Scores never become reader labels or model inputs. */
final class LocalRanking {
    private static final Pattern SEPARATORS =
            Pattern.compile("[\\s\\p{Z}，,。:：!！?？“”‘’「」【】|—]+");
    private static final Pattern NUMBER = Pattern.compile("[-+]?\\p{N}+(?:[.,:/-]\\p{N}+)*%?");
    private static final String DEFAULTS =
            "发布,开源,突破,研究,数据,漏洞,安全,报告,release,security,research,analysis";
    private final List<String> keywords;
    private final Map<String, Integer> weights = new HashMap<>();

    LocalRanking() {
        this(System.getProperty("fetch-news.triage.keywords", DEFAULTS),
                System.getProperty("fetch-news.triage.sources", ""));
    }

    LocalRanking(String terms, String sources) {
        keywords = Arrays.stream(terms.split(",")).map(LocalRanking::normalize)
                .filter(s -> !s.isEmpty()).distinct().limit(64).toList();
        for (String entry : sources.split(",")) {
            int split = entry.lastIndexOf('=');
            if (split <= 0) continue;
            try {
                int weight = Integer.parseInt(entry.substring(split + 1).strip());
                weights.put(entry.substring(0, split).strip(), Math.clamp(weight, -4, 4));
            } catch (NumberFormatException ignored) {
                // Malformed overrides retain the neutral weight.
            }
        }
    }

    private static String normalize(String title) {
        String folded = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SEPARATORS.matcher(folded).replaceAll(" ").strip();
    }

    static String event(StoredItem item) {
        String title = normalize(item.title());
        long letters = title.codePoints().filter(Character::isLetter).count();
        boolean han = title.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
        if (letters < (han ? 10 : 20)) return "link:" + item.link();
        String numbers = NUMBER.matcher(Normalizer.normalize(item.title(), Normalizer.Form.NFKC))
                .results().map(m -> m.group()).toList().toString();
        return "title:" + (han ? title.replace(" ", "") : title) + numbers;
    }

    static String source(StoredItem item) {
        try {
            String host = URI.create(item.link()).getHost();
            if (host != null) return host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        } catch (IllegalArgumentException ignored) {
            // Some feeds supply opaque identifiers.
        }
        return item.routePath();
    }

    int score(StoredItem item, int reports, Instant now) {
        String title = normalize(item.title());
        int matches = (int) keywords.stream().filter(title::contains).limit(2).count();
        Instant date = item.pubDate();
        if (date == null || date.isAfter(item.firstSeenAt())) date = item.firstSeenAt();
        long age = Math.max(0, Duration.between(date, now).toHours());
        int freshness = 4 - Math.clamp(age / 6, 0, 6);
        return freshness + 3 * matches + 4 * Math.min(2, reports - 1)
                + weights.getOrDefault(item.routePath(), 0);
    }

    record Entry(StoredItem item, String category, boolean seen, boolean eligible) {}
    private record Ranked(Entry entry, String source, String event, int score) {}

    List<StoredItem> select(List<Entry> entries, int slots, Instant now) {
        return select(entries, slots, now, Set.of());
    }

    List<StoredItem> select(List<Entry> entries, int slots, Instant now, Set<String> urgent) {
        if (slots <= 0) return List.of();
        Map<String, Set<String>> reports = new HashMap<>();
        Set<String> covered = new HashSet<>();
        Map<String, Integer> sources = new HashMap<>();
        Map<String, Integer> categories = new HashMap<>();
        for (Entry e : entries) {
            String key = event(e.item());
            String source = source(e.item());
            reports.computeIfAbsent(key, k -> new HashSet<>()).add(source);
            if (e.seen()) {
                covered.add(key);
                sources.merge(source, 1, Integer::sum);
                categories.merge(e.category(), 1, Integer::sum);
            }
        }
        List<Ranked> pool = new ArrayList<>();
        for (Entry e : entries) {
            if (!e.eligible()) continue;
            String key = event(e.item());
            if (!e.seen() && covered.contains(key) && !urgent.contains(e.item().link())) continue;
            pool.add(new Ranked(e, source(e.item()), key, score(e.item(), reports.get(key).size(), now)));
        }
        Comparator<Ranked> order = Comparator.<Ranked>comparingInt(r -> r.score()
                - Math.min(8, sources.getOrDefault(r.source(), 0) * 2)
                - Math.min(8, categories.getOrDefault(r.entry().category(), 0) * 2))
                .thenComparing(r -> r.entry().item().firstSeenAt())
                .thenComparing(r -> r.entry().item().link());
        var fair = Comparator.<Ranked>comparingInt(r -> -categories.getOrDefault(r.entry().category(), 0))
                .thenComparing(order);
        List<StoredItem> result = new ArrayList<>();
        Map<String, Integer> taken = new HashMap<>();
        while (result.size() < slots) {
            var priority = Comparator.<Ranked>comparingInt(r -> urgent.contains(r.entry().item().link()) ? 1 : 0)
                    .thenComparing(result.size() % 4 == 3 ? fair : order);
            Ranked best = pool.stream().filter(r -> taken.getOrDefault(r.entry().category(), 0)
                    < ArticleTriage.MAX_CANDIDATES).max(priority).orElse(null);
            if (best == null) break;
            StoredItem item = best.entry().item();
            result.add(item);
            taken.merge(best.entry().category(), 1, Integer::sum);
            categories.merge(best.entry().category(), 1, Integer::sum);
            sources.merge(best.source(), 1, Integer::sum);
            pool.removeIf(r -> best.event().equals(r.event()));
        }
        return result;
    }
}
