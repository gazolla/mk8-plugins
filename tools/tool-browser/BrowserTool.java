///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS com.microsoft.playwright:playwright:1.65.2
//DEPS com.vladsch.flexmark:flexmark-html2md-converter:0.64.8
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Net.java
//SOURCES ../../helpers/Chromium.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES WebSession.java
//SOURCES WebRoutine.java
//SOURCES WebWatch.java

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.microsoft.playwright.options.WaitUntilState;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * BrowserTool — HTTP fetch, JS-aware page reading, and binary download.
 *
 * Capability: tool.browser.fetch
 *   op:read     → Opens the URL in a real browser (helpers/Chromium: the Edge or Chrome installed,
 *                 headless), runs its JavaScript and returns the main content as Markdown. Sites that
 *                 refuse plain HTTP clients (403) or build the page in JavaScript read here. Only when
 *                 no local browser exists does it fall back to the third-party r.jina.ai.
 *   op:fetch    → Raw GET, returns HTML/JSON/plain text. Fast but no JS rendering.
 *   op:download → GET URL, save bytes to workspace/. Rejects HTML responses.
 *
 * The browser that acts (2.0) — sessions, the step that cannot be undone, the allowed sites and
 * sign-ins — is WebSession.java: tool.browser.session / commit / sites / login. Routines (2.1: a
 * task kept as steps and done again with no LLM) are WebRoutine.java: tool.browser.routine / replay;
 * page watchers are WebWatch.java: tool.browser.watch — read every few minutes, the owner told.
 *
 * Marked internal:true — visible to researcher/writer (seeInternalTools), not to assistant.
 * Every URL — and every redirect — must reach the public internet (helpers/Net.java: no localhost,
 * no private network); in op:read every request of the page is checked the same way, and images,
 * media, fonts, WebSockets, service workers and downloads are refused. A download stops at
 * MAX_DOWNLOAD_BYTES.
 */
public class BrowserTool {

    static final int     DEFAULT_MAX_CHARS = 8000;
    static final int     MAX_CHARS_LIMIT   = 100_000;
    static final long    MAX_TEXT_BYTES    = 4L * 1024 * 1024;
    static final long    MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    static final String  JINA_PREFIX       = "https://r.jina.ai/";
    static final String  USER_AGENT        =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/125.0.0.0 Safari/537.36";

    static final Path    WORKSPACE = Workspace.ROOT;

    public static void main(String[] args) throws Exception {
        PqTls.enable();
        Files.createDirectories(WORKSPACE);
        System.out.println("[TOOL-BROWSER] Starting. Workspace: " + WORKSPACE);
        Chromium.closeAtExit();
        JsonNode web = PluginConfig.load("plugin.json").raw().path("config").path("web");
        WebSession.configure(web);
        WebRoutine.configure(web);
        WebWatch.configure(web);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, BrowserTool::handle, out -> {
            WebRoutine.notifier = text -> {
                try {
                    PluginBase.publishSafe(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(Map.of("text", text, "icon", "")), "tool-browser"), out);
                    log("owner told: " + shorten(text.replace('\n', ' '), 160), null);
                }
                catch (Exception e) { log("note not sent: " + e.getMessage(), null); }
            };
            Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "sessions and watches"); t.setDaemon(true); return t; })
                    .scheduleWithFixedDelay(BrowserTool::everyMinute, 1, 1, TimeUnit.MINUTES);
        });
    }

    static volatile long lastAsked = System.currentTimeMillis();

    /**
     * Closes idle sessions; reads the watches whose time came; closes the browser itself when
     * nothing used it for idleMinutes (the plugin stays up for the watches; the next call starts it).
     */
    static void everyMinute() {
        try {
            if (!WebSession.sessions.isEmpty()) Chromium.call(b -> { WebSession.closeIdle(); return null; });
            if (WebWatch.anyDue()) Chromium.call(b -> { WebWatch.due(b); lastAsked = System.currentTimeMillis(); return null; });
            if (WebSession.sessions.isEmpty() && System.currentTimeMillis() - lastAsked > WebSession.idleMinutes * 60_000L) Chromium.close();
        } catch (Exception e) { log("every minute: " + e.getMessage(), null); }
    }

    static final String CAP = "capability.tool.browser.";

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        String type = String.valueOf(event.type());
        if (!type.startsWith(CAP)) return;
        lastAsked = System.currentTimeMillis();
        if (!type.equals(CAP + "fetch")) { act(event, type.substring(CAP.length()), out); return; }

        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode input   = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            String op  = input.path("op").asText("");
            String url = input.path("url").asText("").trim();

            if (url.isBlank()) throw new IllegalArgumentException("'url' is required");
            if (!url.startsWith("http://") && !url.startsWith("https://"))
                throw new IllegalArgumentException("Only http/https URLs are supported");
            int maxChars = Math.clamp(input.path("maxChars").asInt(DEFAULT_MAX_CHARS), 1, MAX_CHARS_LIMIT);
            boolean preview = input.path("preview").asBoolean(false);

            String result = switch (op) {
                case "read"     -> opRead(url, maxChars);
                case "fetch"    -> opFetch(url, maxChars);
                case "download" -> opDownload(payload, url, input.path("dest").asText(""),
                        preview ? null : saved -> Workspace.announce(saved, event, "tool-browser", out));
                default         -> throw new IllegalArgumentException(
                        "Unknown op: '" + op + "'. Use 'read' (JS-rendered Markdown), " +
                        "'fetch' (raw HTML), or 'download' (binary to workspace/)");
            };

            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.result",
                            KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                            "tool-browser", event.correlationId(), event.sessionId()),
                    out);
            log("op=" + op + " url=" + shorten(url, 80), out);

        } catch (Exception e) {
            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.error",
                            KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))),
                            "tool-browser", event.correlationId(), event.sessionId()),
                    out);
            log("ERROR: " + e.getMessage(), out);
        }
    }

    // ── 2.0: the browser that acts (WebSession.java) ─────────────────────────

    static void act(KernelEvent event, String cap, OutputStream out) {
        String op = "";
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode in = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            op = in.path("op").asText("");
            Path root = Workspace.root(payload);
            Consumer<Path> show = f -> Workspace.announce(f, event, "tool-browser", out);
            String result = switch (cap) {
                case "session" -> Chromium.call(b -> WebSession.session(b, in, root, show));
                case "commit"  -> Chromium.call(b -> WebSession.commit(in, show));
                case "sites"   -> WebSession.sitesChange(in);
                case "routine" -> op.equals("record") ? WebRoutine.record(in.path("url").asText("").strip(), in.path("name").asText(""))
                        : Chromium.call(b -> WebRoutine.routine(b, in, root, event.sessionId(), show));
                case "replay"  -> Chromium.call(b -> WebRoutine.replay(b, in, root, event.sessionId(), show));
                case "watch"   -> Chromium.call(b -> WebWatch.watch(b, in));
                case "login"   -> switch (op) {
                    case "window" -> WebSession.window(in.path("url").asText("").strip());
                    case "fill"   -> Chromium.call(b -> WebSession.fill(in, event.sessionId()));
                    case "forget" -> WebSession.forget(in.path("site").asText(""));
                    case "code"   -> WebSession.code(in, event.sessionId());
                    case "list"   -> WebSession.sitesList();
                    default -> throw new IllegalArgumentException("op must be window, fill, code, forget or list");
                };
                default -> throw new IllegalArgumentException("unknown capability tool.browser." + cap);
            };
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                    "tool-browser", event.correlationId(), event.sessionId()), out);
            log(cap + " op=" + op, out);
        } catch (Exception e) {
            Throwable c = e.getCause() != null && e instanceof java.util.concurrent.ExecutionException ? e.getCause() : e;
            String reason = c.getMessage() == null ? c.toString() : c.getMessage().lines().findFirst().orElse(c.toString());
            try {
                PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                        KernelEvent.MAPPER.writeValueAsString(Map.of("reason", reason)),
                        "tool-browser", event.correlationId(), event.sessionId()), out);
            } catch (Exception ignored) {}
            log(cap + " op=" + op + " ERROR: " + reason, out);
        }
    }

    // ── op: read (a real browser, the page's main content as Markdown) ───────

    static final int READ_TIMEOUT_MS = 30_000;
    static final Set<String> SKIPPED = Set.of("image", "media", "font");    // not needed to read; their URLs stay in the text

    /** The page's main region (the largest of main / article, unless it is a small part of the
     *  page), without scripts, menus and footers; links and images made absolute. */
    static final String MAIN_JS = """
            () => {
              const len = e => (e.innerText || '').length;
              const all = len(document.body);
              let root = document.body;
              for (const c of document.querySelectorAll('main, [role=main], article'))
                if (len(c) > 0.3 * all && (root === document.body || len(c) > len(root))) root = c;
              const copy = root.cloneNode(true);
              copy.querySelectorAll('script, style, noscript, template, svg, iframe, form, button, nav, aside, footer')
                  .forEach(e => e.remove());
              copy.querySelectorAll('a[href]').forEach(a => a.setAttribute('href', a.href));
              copy.querySelectorAll('img[src]').forEach(i => i.setAttribute('src', i.src));
              return copy.innerHTML;
            }""";

    static String opRead(String url, int maxChars) throws Exception {
        Net.requirePublic(URI.create(url));
        try { return Chromium.call(browser -> read(browser, url, maxChars)); }     // one page at a time
        catch (Chromium.Unavailable none) {
            log("no local browser (" + none.getMessage() + ") — reading through r.jina.ai", null);
            return viaJina(url, maxChars);
        }
    }

    static String read(Browser browser, String url, int maxChars) {
        Map<String, Boolean> publicHosts = new java.util.concurrent.ConcurrentHashMap<>();
        try (BrowserContext ctx = browser.newContext(new Browser.NewContextOptions()
                .setUserAgent(userAgent(browser.version())).setLocale("pt-BR").setViewportSize(1280, 900)
                .setServiceWorkers(ServiceWorkerPolicy.BLOCK).setAcceptDownloads(false))) {
            ctx.routeWebSocket("**", WebSocketRoute::close);
            ctx.route("**/*", route -> allow(route, publicHosts));
            Page page = ctx.newPage();
            Response resp;
            try {
                resp = page.navigate(url, new Page.NavigateOptions()
                        .setTimeout(READ_TIMEOUT_MS).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            } catch (PlaywrightException e) {
                String m = e.getMessage();
                if (m.contains("Download is starting"))
                    throw new IllegalStateException("URL is a file, not a page. Use op:download to save it to workspace/.");
                if (m.contains("ERR_BLOCKED_BY_CLIENT"))
                    throw new SecurityException("blocked: " + url + " leads to a local or private network address; only public internet URLs are allowed");
                var net = java.util.regex.Pattern.compile("net::ERR_[A-Z_]+|Timeout \\d+ms exceeded").matcher(m);
                throw new IllegalStateException("could not open " + url + ": " + (net.find() ? net.group() : m.lines().findFirst().orElse(m)));
            }
            if (resp != null && resp.status() >= 400) throw new RuntimeException("HTTP " + resp.status() + " for " + url);
            String type = resp == null ? "" : String.valueOf(resp.headerValue("content-type")).toLowerCase();
            if (isBinary(type))
                throw new IllegalStateException("URL returns a file (" + type + "), not a page. Use op:download to save it to workspace/.");
            try { page.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(5_000)); }
            catch (TimeoutError stillBusy) { /* a page that never goes quiet: read what is there */ }
            String markdown = FlexmarkHtmlConverter.builder(new com.vladsch.flexmark.util.data.MutableDataSet()
                            .set(FlexmarkHtmlConverter.OUTPUT_ATTRIBUTES_ID, false)).build()
                    .convert(String.valueOf(page.evaluate(MAIN_JS))).strip();
            return truncate("Title: " + page.title() + "\nURL Source: " + page.url()
                    + "\n\nMarkdown Content:\n" + markdown, maxChars);
        }
    }

    /** A request of the page goes out only to public hosts (each host checked once per page). The
     *  tool fetches it itself without following redirects, so each hop's target is checked too
     *  (the browser's own redirects would bypass the route). */
    static void allow(Route route, Map<String, Boolean> publicHosts) { allow(route, publicHosts, SKIPPED); }

    /** Lets a request of the page go out only to public hosts (each redirect too); {@code skipped}: resource types refused. */
    static void allow(Route route, Map<String, Boolean> publicHosts, Set<String> skipped) {
        String url = route.request().url();
        try {
            if (skipped.contains(route.request().resourceType())) { route.abort("blockedbyclient"); return; }
            URI u = URI.create(url);
            if (isPublic(u, publicHosts)) {
                APIResponse r = route.fetch(new Route.FetchOptions().setMaxRedirects(0));
                String location = r.status() >= 300 && r.status() < 400 ? r.headers().get("location") : null;
                if (location == null || isPublic(u.resolve(location.strip()), publicHosts)) {
                    route.fulfill(new Route.FulfillOptions().setResponse(r));
                    return;
                }
                url = u.resolve(location.strip()).toString();
            }
            log("blocked " + shorten(url, 120), null);
        } catch (Exception e) {
            log("blocked " + shorten(url, 120) + " (" + e.getMessage() + ")", null);
        }
        route.abort("blockedbyclient");
    }

    static boolean isPublic(URI u, Map<String, Boolean> publicHosts) {
        return publicHosts.computeIfAbsent(u.getScheme() + "://" + u.getHost(), k -> {
            try { Net.requirePublic(u); return true; } catch (Exception e) { return false; }
        });
    }

    /** The installed browser's version, as a normal (not "Headless") desktop browser announces it. */
    static String userAgent(String version) {
        String major = version.split("\\.")[0];
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + major + ".0.0.0 Safari/537.36";
    }

    /** Fallback without a local browser: the third-party r.jina.ai fetches and renders the URL. */
    static String viaJina(String url, int maxChars) throws Exception {
        String jinaUrl = JINA_PREFIX + url;
        var resp = Net.get(URI.create(jinaUrl), u -> request(u, 45), Net.limitedBytes(MAX_TEXT_BYTES));
        assertOk(resp.statusCode(), jinaUrl);
        return truncate(new String(resp.body(), java.nio.charset.StandardCharsets.UTF_8), maxChars);
    }

    // ── op: fetch (raw HTTP, no JS) ───────────────────────────────────────────

    static String opFetch(String url, int maxChars) throws Exception {
        var resp = Net.get(URI.create(url), u -> request(u, 30), Net.limitedBytes(MAX_TEXT_BYTES));
        assertOk(resp.statusCode(), url);

        String ct = contentType(resp);
        if (isBinary(ct))
            throw new IllegalStateException(
                    "URL returns binary content (" + ct + "). Use op:download to save it to workspace/.");

        return truncate(new String(resp.body(), java.nio.charset.StandardCharsets.UTF_8), maxChars);
    }

    static String truncate(String body, int maxChars) {
        if (body.length() <= maxChars) return body;
        return body.substring(0, maxChars) + "\n...[truncated at " + maxChars + " of " + body.length() + " chars]";
    }

    // ── op: download ──────────────────────────────────────────────────────────

    static String opDownload(String url, String dest,
                             java.util.function.Consumer<Path> onSaved) throws Exception {
        return opDownload(null, url, dest, onSaved);
    }

    /** The same, into the area of the request with {@code payload} ("<area>:file" for another of its areas). */
    static String opDownload(JsonNode payload, String url, String dest,
                             java.util.function.Consumer<Path> onSaved) throws Exception {
        Workspace.Where at = Workspace.locate(payload, dest);
        Path root = at.root().equals(Workspace.ROOT) ? WORKSPACE : at.root();            // the area's folder
        dest = at.path();
        String filename = dest.isBlank() ? filenameFromUrl(url) : stripWorkspacePrefix(dest);
        Path target = SafePath.resolveWithin(root, filename);
        Files.createDirectories(target.getParent());

        Files.createDirectories(root);
        Path temp = Files.createTempFile(root, ".dl-", ".tmp");
        try {
            var resp = Net.get(URI.create(url), u -> request(u, 120), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = resp.body()) {
                assertOk(resp.statusCode(), url);
                copyLimited(in, temp);
            }

            if (dest.isBlank()) {
                String better = resolveFilename(url, resp);
                if (!better.equals(filename)) {
                    try {
                        Path candidate = SafePath.resolveWithin(root, better);
                        target   = candidate;
                        filename = better;
                    } catch (SecurityException ignored) {}
                }
            }

            String ct = contentType(resp);
            if (ct.contains("text/html") || ct.contains("text/xhtml")) {
                Files.deleteIfExists(temp);
                throw new IllegalStateException(
                        "URL returned HTML, not a binary file. " +
                        "Use op:read or op:fetch to retrieve the page and find the direct file URL, " +
                        "then call op:download with that direct URL.");
            }

            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Files.deleteIfExists(temp);
            throw e;
        }

        String shown = root == WORKSPACE ? filename : at.area() + ":" + filename;   // how the asker names it again
        return finishDownload(shown, target, onSaved);
    }

    static String finishDownload(String filename, Path target,
                                 java.util.function.Consumer<Path> onSaved) throws java.io.IOException {
        long size = Files.size(target);
        if (onSaved != null) onSaved.accept(target);
        log("download → workspace/" + filename + " (" + size + " bytes)" + (onSaved == null ? " [preview]" : ""), null);
        return "saved " + filename + " (" + humanSize(size) + ") → " + (filename.contains(":") ? "" : "workspace/") + filename
                + (onSaved == null ? " — preview: not sent to the owner" : "");
    }

    /** Copies the body to {@code temp}, refusing anything larger than MAX_DOWNLOAD_BYTES. */
    static void copyLimited(InputStream in, Path temp) throws java.io.IOException {
        try (OutputStream os = Files.newOutputStream(temp)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > MAX_DOWNLOAD_BYTES)
                    throw new java.io.IOException("download larger than " + humanSize(MAX_DOWNLOAD_BYTES) + ": refused");
                os.write(buf, 0, n);
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static HttpRequest.Builder request(URI uri, int timeoutSecs) {
        return HttpRequest.newBuilder()
                .uri(uri)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.5")
                .timeout(Duration.ofSeconds(timeoutSecs));
    }

    static void assertOk(int status, String url) {
        if (status >= 200 && status < 300) return;
        String hint = status == 403 || status == 429 || status == 503
                ? " (the site may refuse robots: op:read opens it in a real browser)" : "";
        throw new RuntimeException("HTTP " + status + " for " + url + hint);
    }

    static String contentType(HttpResponse<?> resp) {
        return resp.headers().firstValue("Content-Type").orElse("").toLowerCase();
    }

    static boolean isBinary(String ct) {
        return ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/")
                || ct.contains("octet-stream") || ct.contains("pdf");
    }

    static String filenameFromUrl(String url) {
        String path = URI.create(url).getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        return last.isBlank() ? "download.bin" : last;
    }

    static String stripWorkspacePrefix(String dest) {
        if (dest.startsWith("workspace/")) return dest.substring("workspace/".length());
        if (dest.equals("workspace"))      return "";
        return dest;
    }

    static String humanSize(long bytes) {
        if (bytes < 1024)           return bytes + " B";
        if (bytes < 1024 * 1024)    return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }

    static String resolveFilename(String url, HttpResponse<?> resp) {
        String cd = resp.headers().firstValue("Content-Disposition").orElse("");
        if (cd.contains("filename=")) {
            String fn = cd.replaceAll(".*filename=[\"']?([^\"';]+)[\"']?.*", "$1").trim();
            if (!fn.isBlank() && !fn.equals(cd)) return fn;
        }
        String path = URI.create(url).getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (!last.isBlank()) return last;
        String ct  = contentType(resp);
        String ext = ct.contains("jpeg") || ct.contains("jpg") ? ".jpg"
                   : ct.contains("png")  ? ".png"
                   : ct.contains("gif")  ? ".gif"
                   : ct.contains("webp") ? ".webp"
                   : ct.contains("pdf")  ? ".pdf"
                   : ".bin";
        return "download" + ext;
    }

    static void log(String msg, OutputStream out) {
        System.out.println("[TOOL-BROWSER] " + msg);
    }

    static String shorten(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
