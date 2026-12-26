package app.support;

import app.core.Feed;
import app.core.FeedItem;
import app.core.RouteError;
import app.core.RouteException;
import java.util.List;
import java.util.stream.Collectors;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;

/**
 * Parses upstream RSS 2.0, Atom and JSON Feed documents into the normalized Feed model.
 */
public final class FeedParser {
    public record Parsed(Feed feed, boolean allowSnapshot) {}

    private FeedParser() {}

    /**
     * Parses an RSS 2.0, Atom or JSON Feed document into a normalized feed.
     *
     * @param body    raw feed document
     * @param baseUrl source URL, used to resolve relative links
     * @return normalized feed
     * @throws RouteException when the document is not a recognized feed format
     */
    public static Feed parse(String body, String baseUrl) {
        return parseDocument(body, baseUrl).feed();
    }

    public static Parsed parseDocument(String body, String baseUrl) {
        String input = body.stripLeading();
        if (input.startsWith("\uFEFF")) input = input.substring(1).stripLeading();
        if (input.startsWith("{") || input.startsWith("[")) return JsonFeedParser.parse(input, baseUrl);
        Document doc = Jsoup.parse(input, baseUrl, Parser.xmlParser());
        if (doc.selectFirst("channel") != null) {
            return new Parsed(parseRss(doc, baseUrl), true);
        }
        if (doc.selectFirst("feed") != null) {
            return new Parsed(parseAtom(doc, baseUrl), true);
        }
        throw new RouteException(RouteError.UPSTREAM_INVALID_CONTENT,
                "not a recognized RSS, Atom or JSON Feed document");
    }

    // ── RSS 2.0 ──────────────────────────────────────────────────────────────

    private static Feed parseRss(Document doc, String baseUrl) {
        Element channel = doc.selectFirst("channel");
        String title = text(channel.selectFirst("title"));
        String link  = text(channel.selectFirst("link"));
        String desc  = text(channel.selectFirst("description"));

        List<FeedItem> items = channel.select("item").stream()
                .map(item -> parseRssItem(item, baseUrl))
                .filter(i -> i.title() != null || i.link() != null)
                .toList();

        return new Feed(
                title != null ? title : "(feed)",
                link  != null && !link.isBlank() ? link : baseUrl,
                desc  != null ? desc : "",
                items);
    }

    private static FeedItem parseRssItem(Element item, String baseUrl) {
        String title = text(item.selectFirst("title"));
        String link  = text(item.selectFirst("link"));
        if (link == null || link.isBlank()) {
            Element guid = item.selectFirst("guid");
            if (guid != null && !"false".equalsIgnoreCase(guid.attr("isPermaLink"))) {
                link = guid.text().strip();
            }
        }
        String desc    = inner(item.selectFirst("content|encoded"));
        if (desc == null) desc = inner(item.selectFirst("description"));
        String pubDate = text(item.selectFirst("pubDate"));
        String author  = text(item.selectFirst("author"));
        if (author == null) author = text(item.selectFirst("dc|creator"));
        if (author == null) author = text(item.selectFirst("creator"));
        List<String> cats = item.select("category").stream()
                .map(Element::text).filter(t -> !t.isBlank()).toList();
        String articleUrl = link != null && !link.isBlank() ? Urls.resolve(baseUrl, link) : null;

        return new FeedItem(
                title,
                articleUrl,
                desc,
                DateParser.parseDateOrNull(pubDate),
                author,
                cats,
                entryImage(item, desc, articleUrl, baseUrl));
    }

    // ── Atom ─────────────────────────────────────────────────────────────────

    private static Feed parseAtom(Document doc, String baseUrl) {
        Element feed = doc.selectFirst("feed");
        String title = text(feed.selectFirst("title"));
        Element linkEl = preferredLink(feed.select("> link"));
        String link  = linkEl != null ? linkEl.attr("href") : baseUrl;
        String desc  = text(feed.selectFirst("subtitle"));

        List<FeedItem> items = feed.select("entry").stream()
                .map(entry -> parseAtomEntry(entry, baseUrl))
                .filter(i -> i.title() != null || i.link() != null)
                .toList();

        return new Feed(
                title != null ? title : "(feed)",
                link  != null && !link.isBlank() ? link : baseUrl,
                desc  != null ? desc : "",
                items);
    }

    private static FeedItem parseAtomEntry(Element entry, String baseUrl) {
        String title = text(entry.selectFirst("title"));
        Element linkEl = preferredLink(entry.select("link"));
        String link  = linkEl != null ? linkEl.attr("href") : null;
        String desc  = inner(entry.selectFirst("content"));
        if (desc == null) desc = inner(entry.selectFirst("summary"));
        String published = text(entry.selectFirst("published"));
        if (published == null) published = text(entry.selectFirst("updated"));
        String author = text(entry.selectFirst("author > name"));
        List<String> cats = entry.select("category").stream()
                .map(c -> c.hasAttr("term") ? c.attr("term") : c.text())
                .filter(t -> !t.isBlank()).toList();
        String articleUrl = link != null && !link.isBlank() ? Urls.resolve(baseUrl, link) : null;

        return new FeedItem(
                title,
                articleUrl,
                desc,
                DateParser.parseInstantOrNull(published),
                author,
                cats,
                entryImage(entry, desc, articleUrl, baseUrl));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static String entryImage(Element entry, String body, String articleUrl, String feedUrl) {
        String image = CoverImages.fromFeedEntry(entry, feedUrl);
        String baseUrl = articleUrl == null ? feedUrl : articleUrl;
        if (image == null) image = CoverImages.firstInHtml(body, baseUrl);
        if (image == null) image = CoverImages.firstInHtml(inner(entry.selectFirst("description, summary")), baseUrl);
        return image;
    }

    private static Element preferredLink(Iterable<Element> links) {
        Element fallback = null;
        for (Element el : links) {
            if (!el.hasAttr("href")) continue;
            String rel = el.attr("rel");
            if ("alternate".equals(rel) || rel.isBlank()) return el;
            if (!"self".equals(rel) && fallback == null) fallback = el;
        }
        return fallback;
    }

    private static String text(Element el) {
        return el == null ? null : el.text().strip();
    }

    /** Body HTML of an element: CDATA and entity-escaped text are the HTML itself; XHTML children are kept as markup. */
    private static String inner(Element el) {
        if (el == null) return null;
        String content = el.childNodes().stream()
                .map(node -> node instanceof TextNode text ? text.getWholeText() : node.outerHtml())
                .collect(Collectors.joining()).strip();
        return content.isBlank() ? null : content;
    }
}
