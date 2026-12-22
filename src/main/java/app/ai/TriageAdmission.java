package app.ai;

import app.store.PickStore.Evaluation;
import app.store.StoredItem;
import app.store.TriageBudget;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolve unfinished work before growing a contest with another batch of nominations. */
record TriageAdmission(List<StoredItem> selected, Set<String> reprints, List<String> order) {
    static TriageAdmission plan(LocalRanking ranking, List<LocalRanking.Entry> entries, Set<String> incumbents,
                                Map<String, Evaluation> evaluations, Set<String> changed, TriageBudget.Usage usage,
                                ZonedDateTime now) {
        Set<String> reprints = reprints(entries, incumbents, changed);
        Map<String, List<LocalRanking.Entry>> groups = new HashMap<>();
        for (var entry : entries) {
            if (!reprints.contains(entry.item().link()))
                groups.computeIfAbsent(entry.category(), key -> new ArrayList<>()).add(entry);
        }
        Set<String> resume = new HashSet<>();
        Set<String> urgent = new HashSet<>();
        for (var group : groups.entrySet()) {
            boolean pending = false;
            int must = 0;
            int quality = 0;
            Set<String> revised = new HashSet<>();
            for (var entry : group.getValue()) {
                String link = entry.item().link();
                Evaluation prior = evaluations.get(link);
                if (prior == null || changed.contains(link)) {
                    if (incumbents.contains(link)) revised.add(link);
                    if (prior != null && prior.pending() && incumbents.contains(link)) pending = true;
                    continue;
                }
                pending |= prior.pending();
                if (prior.pick().mustKnow()) must++;
                if (prior.pick().quality()) quality++;
            }
            boolean contested = must > ArticleTriage.MAX_PICKS || quality > ArticleTriage.MAX_PICKS;
            if (pending && (!revised.isEmpty() || contested)) {
                resume.add(group.getKey());
                urgent.addAll(revised);
            }
        }
        List<LocalRanking.Entry> pool = entries.stream()
                .filter(e -> !reprints.contains(e.item().link()))
                .map(e -> resume.contains(e.category()) && !urgent.contains(e.item().link())
                        ? new LocalRanking.Entry(e.item(), e.category(), e.seen(), false) : e).toList();
        // Carryover finalists also spend unique IDs. Leave two per remaining hour for later discoveries.
        int headroom = TriageBudget.MAX_ARTICLES - usage.articles() - 2 * (23 - now.getHour());
        int slots = Math.min(usage.available(), Math.max(urgent.size(), headroom));
        List<StoredItem> selected = ranking.select(pool, slots, now.toInstant(), urgent);
        var order = groups.keySet().stream().sorted(Comparator.<String>comparingInt(c -> resume.contains(c) ? 0 : 1)
                .thenComparing(Comparator.naturalOrder())).toList();
        return new TriageAdmission(selected, reprints, order);
    }

    /** Keep an unchanged representative when two previously distinct model inputs converge. */
    private static Set<String> reprints(List<LocalRanking.Entry> entries, Set<String> incumbents, Set<String> changed) {
        var order = Comparator.<String>comparingInt(link -> changed.contains(link) ? 1 : 0)
                .thenComparingInt(link -> incumbents.contains(link) ? 0 : 1).thenComparing(Comparator.naturalOrder());
        Map<String, String> representatives = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (var entry : entries) {
            if (!entry.seen()) continue;
            String key = LocalRanking.event(entry.item());
            String link = entry.item().link();
            String previous = representatives.putIfAbsent(key, link);
            if (previous == null) continue;
            if (order.compare(previous, link) <= 0) duplicates.add(link);
            else {
                duplicates.add(previous);
                representatives.put(key, link);
            }
        }
        return duplicates;
    }
}
