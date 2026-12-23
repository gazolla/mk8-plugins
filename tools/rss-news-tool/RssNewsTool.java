///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/Net.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * RssNewsTool — finds a site's RSS/Atom feed and returns its latest items (at most 20).
 *
 * Capability: tool.rss.fetch {url}
 *   1. the page itself is a feed, or it links one (<link type="application/rss+xml">);
 *   2. otherwise the common feed paths (/rss, /feed, …) are tried, within a total deadline.
 * Only public internet URLs (helpers/Net.java). The text is decoded with the charset the server or
 * the XML declaration names (many Brazilian feeds are ISO-8859-1), UTF-8 otherwise.
 * A feed whose newest item is older than {@link #STALE_AFTER} is reported stale (some big outlets
 * left their feeds frozen years ago — CNN's stopped in 2023), so the caller turns to a news search
 * instead of presenting old items as the latest news.
 */
public class RssNewsTool {

    static final String SOURCE = "rss-news-tool";
    static final int MAX_ITEMS = 20;
    static final int DESC_MAX  = 200;   // 20 items stay within what an agent reads of one tool result
    static final int MAX_FEED_BYTES = 4 * 1024 * 1024;
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    /** The whole discovery must fit well inside the caller's tool timeout (90 s). */
    static final Duration DEADLINE = Duration.ofSeconds(60);
    static final Duration STALE_AFTER = Duration.ofDays(7);
    static final String FEED_ACCEPT = "application/rss+xml, application/atom+xml, application/xml, text/xml";

    // Realistic browser UA — anti-bot defenses (Cloudflare etc.) reject obvious bot agents.
    static final String USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    static final String[] COMMON_FEED_PATHS = {
            "/rss", "/feed", "/rss.xml", "/feed.xml",
            "/atom.xml", "/feeds/posts/default",
            "/index.xml", "/feed/rss", "/news/rss",
            "/rss/feed", "/?feed=rss2"
    };

    static final Pattern LINK_RSS_PATTERN = Pattern.compile(
            "<link[^>]+type\\s*=\\s*[\"']application/(?:rss|atom)\\+xml[\"'][^>]*>", Pattern.CASE_INSENSITIVE);
    static final Pattern HREF_PATTERN = Pattern.compile("href\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    static final Pattern CHARSET_HEADER = Pattern.compile("charset\\s*=\\s*\"?([\\w.:-]+)", Pattern.CASE_INSENSITIVE);
    static final Pattern XML_ENCODING = Pattern.compile("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([\\w.:-]+)[\"']");
    static final Pattern HTML_CHARSET = Pattern.compile("<meta[^>]+charset\\s*=\\s*[\"']?([\\w.:-]+)", Pattern.CASE_INSENSITIVE);

    public static void main(String[] args) throws Exception {
        PqTls.enable();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, RssNewsTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if ("capability.tool.rss.fetch".equals(event.type())) handleFetch(event, out);
    }

    static void handleFetch(KernelEvent event, OutputStream out) throws Exception {
        try {
            String siteUrl = KernelEvent.MAPPER.readTree(event.payload()).path("input").path("url").asText("").trim();
            if (siteUrl.isEmpty()) throw new IllegalArgumentException("'url' is required, e.g. https://g1.globo.com");
            if (!siteUrl.startsWith("http://") && !siteUrl.startsWith("https://")) siteUrl = "https://" + siteUrl;
            if (siteUrl.endsWith("/")) siteUrl = siteUrl.substring(0, siteUrl.length() - 1);
            Net.requirePublic(URI.create(siteUrl));          // a clear error now, not a silent "no feed"

            long deadline = System.nanoTime() + DEADLINE.toNanos();
            String feedUrl;
            try { feedUrl = discoverFeedUrl(siteUrl); }
            catch (IOException e) { throw new IOException(unreachable(siteUrl, e), e); }
            if (feedUrl == null) feedUrl = tryCommonPaths(siteUrl, deadline);

            ObjectNode result = KernelEvent.MAPPER.createObjectNode();
            result.put("site", siteUrl);
            if (feedUrl == null) {
                result.put("result", "No RSS/Atom feed found for " + siteUrl + ". Use a news search instead.");
                result.put("rssSupported", false);
                result.put("text", "");
                reply(event, "capability.result", result, out);
                return;
            }
            List<Map<String, String>> items = parseFeed(feedUrl);
            Instant newest = newest(items);
            boolean stale = newest != null && newest.isBefore(Instant.now().minus(STALE_AFTER));
            result.put("result", items.isEmpty()
                    ? "Feed found at " + feedUrl + " but no items could be extracted."
                    : stale
                    ? "STALE FEED: the newest of " + items.size() + " items in " + feedUrl + " is from "
                      + newest.toString().substring(0, 10) + " — this feed is no longer updated, so these are"
                      + " NOT the latest news. Use a news search instead."
                    : items.size() + " news items from the RSS feed of " + siteUrl + ".");
            result.put("rssSupported", true);
            result.put("feedUrl", feedUrl);
            if (newest != null) result.put("newest", newest.toString());
            result.put("stale", stale);
            result.put("newsCount", items.size());
            ArrayNode news = result.putArray("news");
            StringBuilder text = new StringBuilder();
            int number = 0;
            for (Map<String, String> item : items) {
                item.forEach(news.addObject()::put);
                if (number > 0) text.append("\n\n");
                text.append(++number).append(". ").append(item.getOrDefault("title", ""))
                        .append('\n').append(item.getOrDefault("link", ""));
            }
            result.put("text", text.toString());
            reply(event, "capability.result", result, out);

        } catch (Exception e) {
            ObjectNode err = KernelEvent.MAPPER.createObjectNode();
            err.put("reason", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            reply(event, "capability.error", err, out);
        }
    }

    /**
     * The site itself if it is a feed, else the feed its HTML links to, else null. Throws when the
     * site cannot be reached at all (timeout, connection refused): that is a network problem, not
     * a site without a feed, and the caller must be able to tell the two apart.
     */
    static String discoverFeedUrl(String siteUrl) throws IOException {
        String body;
        try { body = get(siteUrl, "text/html,application/xhtml+xml"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted", e); }
        if (body == null) return null;
        if (isRssContent(body)) return siteUrl;
        Matcher link = LINK_RSS_PATTERN.matcher(body);
        if (link.find()) {
            Matcher href = HREF_PATTERN.matcher(link.group());
            if (href.find()) return resolveUrl(siteUrl, href.group(1).replace("&amp;", "&"));
        }
        return null;
    }

    static String tryCommonPaths(String siteUrl, long deadline) {
        for (String path : COMMON_FEED_PATHS) {
            if (System.nanoTime() > deadline) return null;
            String candidate = siteUrl + path;
            String body = fetch(candidate, FEED_ACCEPT);
            if (body != null && isRssContent(body)) return candidate;
        }
        return null;
    }

    /** The error when the site cannot be reached: says it is the network, and that a retry may work. */
    static String unreachable(String siteUrl, Exception e) {
        String why = e instanceof HttpTimeoutException ? "timed out after " + REQUEST_TIMEOUT.toSeconds() + " s"
                : e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        return "Could not reach " + siteUrl + " (" + why + "): a network problem, not a missing feed."
                + " Try again later.";
    }

    /** {@link #get}, null on any failure (callers fall through to the next strategy). */
    static String fetch(String url, String accept) {
        try { return get(url, accept); } catch (Exception e) { return null; }
    }

    /**
     * GETs a URL and returns the body decoded with its declared charset, transparently un-gzipping
     * (some CDNs send Content-Encoding: gzip unasked; the JDK client does not decompress).
     * Null on non-200; throws when the request itself fails (timeout, no connection).
     */
    static String get(String url, String accept) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = Net.get(URI.create(url), u -> HttpRequest.newBuilder(u)
                .header("User-Agent", USER_AGENT)
                .header("Accept", accept)
                .timeout(REQUEST_TIMEOUT), Net.limitedBytes(MAX_FEED_BYTES));
        if (response.statusCode() != 200) return null;
        byte[] body = response.body();
        boolean gzipped = response.headers().firstValue("Content-Encoding")
                .map(e -> e.toLowerCase().contains("gzip")).orElse(false);
        if (gzipped) {
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(body))) {
                var baos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int total = 0, n;
                while ((n = gz.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_FEED_BYTES) return null;
                    baos.write(buf, 0, n);
                }
                body = baos.toByteArray();
            }
        }
        return decode(body, response.headers().firstValue("Content-Type").orElse(""));
    }

    /** Charset: Content-Type header, else the XML declaration or HTML meta, else UTF-8. BOM dropped. */
    static String decode(byte[] body, String contentType) {
        Charset cs = charset(CHARSET_HEADER.matcher(contentType));
        if (cs == null) {
            String head = new String(body, 0, Math.min(body.length, 2048), StandardCharsets.ISO_8859_1);
            cs = charset(XML_ENCODING.matcher(head.replace("\uFEFF", "").replace("ï»¿", "")));
            if (cs == null) cs = charset(HTML_CHARSET.matcher(head));
        }
        String s = new String(body, cs != null ? cs : StandardCharsets.UTF_8);
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    static Charset charset(Matcher m) {
        if (!m.find()) return null;
        try { return Charset.forName(m.group(1)); } catch (Exception e) { return null; }
    }

    static boolean isRssContent(String content) {
        if (content == null || content.isBlank()) return false;
        String lower = content.toLowerCase();
        return lower.contains("<rss") || lower.contains("<feed") || lower.contains("<channel>") || lower.contains("xmlns:atom");
    }

    /** An anti-bot interstitial (Cloudflare "Just a moment...") returned with HTTP 200 instead of a feed. */
    static boolean looksLikeChallenge(String content) {
        String lower = content.toLowerCase();
        return lower.contains("just a moment") || lower.contains("cf-browser-verification")
                || lower.contains("challenge-platform") || lower.contains("enable javascript and cookies");
    }

    /** The most recent item date (RSS RFC 1123 or Atom ISO-8601), or null when no date parses. */
    static Instant newest(List<Map<String, String>> items) {
        Instant max = null;
        for (Map<String, String> item : items) {
            Instant t = parseDate(item.getOrDefault("pubDate", ""));
            if (t != null && (max == null || t.isAfter(max))) max = t;
        }
        return max;
    }

    static Instant parseDate(String s) {
        s = s.trim();
        if (s.isEmpty()) return null;
        String noWeekday = s.replaceFirst("^[A-Za-z]{3},\\s*", "");     // feeds often get the weekday wrong
        try { return ZonedDateTime.parse(noWeekday, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(); } catch (Exception ignored) {}
        try { return OffsetDateTime.parse(s).toInstant(); } catch (Exception ignored) {}
        try { return Instant.parse(s); } catch (Exception ignored) {}
        return null;
    }

    static List<Map<String, String>> parseFeed(String feedUrl) throws Exception {
        String xml = fetch(feedUrl, FEED_ACCEPT);
        if (xml == null) return List.of();
        int lt = xml.indexOf('<');                       // stray bytes before <?xml break the strict parser
        if (lt > 0) xml = xml.substring(lt);
        if (looksLikeChallenge(xml) || !isRssContent(xml)) return List.of();

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);   // no XXE
        factory.setNamespaceAware(true);
        // Parsed from the already-decoded text: the reader's characters win over the declared encoding.
        Document doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        doc.getDocumentElement().normalize();

        List<Map<String, String>> items = doc.getDocumentElement().getTagName().toLowerCase().contains("feed")
                ? parseAtomFeed(doc) : parseRssFeed(doc);
        return items.size() > MAX_ITEMS ? items.subList(0, MAX_ITEMS) : items;
    }

    static List<Map<String, String>> parseRssFeed(Document doc) {
        List<Map<String, String>> items = new ArrayList<>();
        NodeList nodes = doc.getElementsByTagName("item");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element item = (Element) nodes.item(i);
            Map<String, String> n = new LinkedHashMap<>();
            n.put("title", text(item, "title"));
            n.put("link", text(item, "link"));
            n.put("description", cleanHtml(text(item, "description")));
            n.put("pubDate", text(item, "pubDate"));
            n.put("author", text(item, "author"));
            n.values().removeIf(String::isBlank);
            if (!n.isEmpty()) items.add(n);
        }
        return items;
    }

    static List<Map<String, String>> parseAtomFeed(Document doc) {
        List<Map<String, String>> items = new ArrayList<>();
        NodeList nodes = doc.getElementsByTagNameNS("*", "entry");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element entry = (Element) nodes.item(i);
            Map<String, String> n = new LinkedHashMap<>();
            n.put("title", text(entry, "title"));
            n.put("link", atomLink(entry));
            n.put("description", cleanHtml(text(entry, "summary")));
            n.put("pubDate", text(entry, "updated"));
            n.put("author", atomAuthor(entry));
            n.values().removeIf(String::isBlank);
            if (!n.isEmpty()) items.add(n);
        }
        return items;
    }

    static String text(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        if (nodes.getLength() == 0) nodes = parent.getElementsByTagNameNS("*", tagName);
        return nodes.getLength() > 0 ? nodes.item(0).getTextContent().trim() : "";
    }

    static String atomLink(Element entry) {
        NodeList links = entry.getElementsByTagNameNS("*", "link");
        for (int i = 0; i < links.getLength(); i++) {
            Element link = (Element) links.item(i);
            String rel = link.getAttribute("rel");
            if (rel.isEmpty() || "alternate".equals(rel)) return link.getAttribute("href");
        }
        return "";
    }

    static String atomAuthor(Element entry) {
        NodeList authors = entry.getElementsByTagNameNS("*", "author");
        return authors.getLength() > 0 ? text((Element) authors.item(0), "name") : "";
    }

    static String cleanHtml(String html) {
        if (html == null || html.isBlank()) return "";
        String cleaned = html.replaceAll("<[^>]+>", "")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
                .replaceAll("\\s+", " ").trim();
        return cleaned.length() > DESC_MAX ? cleaned.substring(0, DESC_MAX - 3) + "..." : cleaned;
    }

    static String resolveUrl(String baseUrl, String href) {
        if (href.startsWith("http://") || href.startsWith("https://")) return href;
        try {
            return URI.create(baseUrl + "/").resolve(href).toString();
        } catch (Exception e) {
            return baseUrl + (href.startsWith("/") ? href : "/" + href);
        }
    }

    static void reply(KernelEvent event, String type, JsonNode body, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(body),
                SOURCE, event.correlationId(), event.sessionId()), out);
    }
}