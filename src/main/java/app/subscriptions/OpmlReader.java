package app.subscriptions;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

final class OpmlReader {
    private static final int MAX_BYTES = 1_048_576;
    private static final int MAX_FEEDS = 500;
    private static final int MAX_DEPTH = 32;

    record Entry(String name, String url, String folder) {}

    static List<Entry> parse(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("请选择非空的 OPML 文件，最大 1 MiB。");
        }
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
            try {
                return entries(reader);
            } finally {
                reader.close();
            }
        } catch (XMLStreamException error) {
            throw new IllegalArgumentException("无法解析 OPML。请检查文件格式和字符编码。");
        }
    }

    private static List<Entry> entries(XMLStreamReader reader) throws XMLStreamException {
        List<Entry> entries = new ArrayList<>();
        List<String> folders = new ArrayList<>();
        int depth = 0;
        boolean inBody = false;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamReader.DTD || event == XMLStreamReader.ENTITY_REFERENCE) {
                throw new IllegalArgumentException("不支持含 DTD 或外部实体的文件。");
            }
            if (event == XMLStreamReader.END_ELEMENT) {
                if (depth == 2) inBody = false;
                if (inBody && depth == folders.size() + 2 && !folders.isEmpty()) folders.removeLast();
                depth--;
                continue;
            }
            if (event != XMLStreamReader.START_ELEMENT) continue;
            String tag = reader.getLocalName();
            if (++depth > MAX_DEPTH) throw new IllegalArgumentException("目录嵌套过深，请先精简 OPML 文件。");
            if (depth == 1 && !"opml".equals(tag)) throw new IllegalArgumentException("请选择 OPML 订阅列表。");
            if (depth == 2) inBody = "body".equals(tag);
            if (!inBody || !"outline".equals(tag) || depth != folders.size() + 3) continue;
            String name = attribute(reader, "text");
            if (name.isBlank()) name = attribute(reader, "title");
            String url = attribute(reader, "xmlUrl");
            String type = attribute(reader, "type");
            if (url.isEmpty() && !"rss".equalsIgnoreCase(type) && !"atom".equalsIgnoreCase(type)) {
                folders.add(shortLabel(name.isEmpty() ? "未命名目录" : name));
                continue;
            }
            if (entries.size() >= MAX_FEEDS) throw new IllegalArgumentException("一次最多预览 500 个来源，请分批导入。");
            entries.add(new Entry(name, url, String.join(" / ", folders)));
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("没有找到订阅地址。请确认文件包含 xmlUrl。");
        return List.copyOf(entries);
    }

    static String shortLabel(String name) {
        if (name.codePointCount(0, name.length()) <= 80) return name;
        return name.substring(0, name.offsetByCodePoints(0, 79)) + "…";
    }

    private static String attribute(XMLStreamReader reader, String field) {
        String value = reader.getAttributeValue(null, field);
        return value == null ? "" : value.strip();
    }

    private OpmlReader() {}
}
