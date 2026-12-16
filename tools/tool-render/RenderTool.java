///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS com.microsoft.playwright:playwright:1.65.2
//DEPS com.vladsch.flexmark:flexmark:0.64.8
//DEPS com.vladsch.flexmark:flexmark-ext-tables:0.64.8
//DEPS com.vladsch.flexmark:flexmark-ext-gfm-strikethrough:0.64.8
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Chromium.java

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import java.io.OutputStream;
import java.nio.file.*;
import java.util.*;

/**
 * RenderTool — turns text that describes something visual into an image or a PDF, so a result
 * can be shown where it is read (a chat shows a PNG, not an SVG or a Markdown file).
 *
 * Capability: tool.render
 *   input  source (a workspace file) or content + kind; format png (default) or pdf; output; width
 *   kinds  svg · html · markdown · mermaid · vega-lite  (from the extension: .svg .html .htm .md
 *          .mmd .mermaid .vl.json)
 *   result the file written in the workspace (announced, so Telegram sends it)
 *
 * Engine: a headless Chromium through Playwright — the Edge or Chrome already installed (no
 * download), or the executable/channel in MK8_BROWSER (helpers/Chromium). Markdown becomes HTML with flexmark;
 * Mermaid and Vega-Lite are drawn by their JavaScript libraries, kept in lib/ (no CDN).
 *
 * The page never reaches the network: every request is answered by the tool itself — the page,
 * the libraries of lib/ and files of the workspace (a relative image of a Markdown file) — and
 * everything else is aborted; WebSockets are closed and service workers blocked. So a rendered
 * file cannot send what it holds anywhere, and nothing leaves the machine.
 */
public class RenderTool {

    static final String ID      = "tool-render";
    static final String ORIGIN  = "http://render.invalid/";
    static final String PAGE    = "__render__.html";
    static Path         LIB     = Path.of("lib").toAbsolutePath().normalize();   // the plugin folder is the working dir
    static final java.util.concurrent.atomic.AtomicInteger BLOCKED = new java.util.concurrent.atomic.AtomicInteger();
    static final Set<String> LIBS = Set.of("mermaid.min.js", "vega.min.js", "vega-lite.min.js", "vega-embed.min.js");
    static final List<String> KINDS = List.of("svg", "html", "markdown", "mermaid", "vega-lite");
    static final long   MAX_SOURCE_BYTES = 5L * 1024 * 1024;
    static final int    TIMEOUT_MS = 30_000;
    /** Root of the per-agent scratches; agents of this plugin's workspace.isolated write there. */
    static Path         SCRATCH  = Workspace.SCRATCH_ROOT;
    static Set<String>  ISOLATED = Set.of();

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-RENDER] Starting. Workspace: " + Workspace.ROOT);
        ISOLATED = Workspace.isolatedAgents(PluginConfig.load("plugin.json").raw());
        Chromium.closeAtExit();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, RenderTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!"capability.tool.render".equals(event.type())) return;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            REQUEST.set(payload);                                          // its area: whose workspace (Workspace.locate)
            JsonNode input = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            String caller = Workspace.caller(payload, event);
            String agent = caller != null && ISOLATED.contains(caller) ? caller : null;
            Job job = job(input, agent);
            Path written = render(job);
            boolean preview = input.path("preview").asBoolean(false);
            String result = "rendered " + job.outputRel() + " (" + Math.max(1, Files.size(written) / 1024) + " KB)";
            if (agent != null)
                result += " in your scratch (scratch/" + agent + "); the owner's workspace is unchanged until it is promoted";
            else if (preview)
                result += " — preview: not sent to the owner";
            else
                Workspace.announce(written, event, ID, out);
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)), ID,
                    event.correlationId(), event.sessionId()), out);
            log(result);
        } catch (Exception e) {
            PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))), ID,
                    event.correlationId(), event.sessionId()), out);
            log("ERROR: " + e.getMessage());
        } finally {
            REQUEST.remove();
        }
    }

    /** The payload of the request being handled (null: none — the workspace itself). */
    static final ThreadLocal<JsonNode> REQUEST = new ThreadLocal<>();

    // ── The request ───────────────────────────────────────────────────────────

    /**
     * What one render needs: the text, its kind, the folder its relative files resolve from (relative
     * to the workspace), the target and the isolated agent it is for (null: the owner's workspace).
     */
    record Job(String text, String kind, String baseRel, Path output, String outputRel, String format, int width, String agent,
               Path root, Path scratch) {
        /** A job in the owner's workspace (and the agent's own scratch). */
        Job(String text, String kind, String baseRel, Path output, String outputRel, String format, int width, String agent) {
            this(text, kind, baseRel, output, outputRel, format, width, agent, Workspace.ROOT, agent == null ? null : scratchOf(agent));
        }
    }

    static Path render(Job job) throws Exception {
        byte[] bytes = draw(job);
        Files.createDirectories(job.output().getParent());
        Path tmp = Files.createTempFile(job.output().getParent(), "." + job.output().getFileName(), ".tmp");
        try {
            Files.write(tmp, bytes);
            Workspace.copyAtomic(tmp, job.output());
        } finally {
            Files.deleteIfExists(tmp);
        }
        return job.output();
    }

    /** Reads and checks the input: a source file or inline content, its kind, format and output. */
    static Job job(JsonNode in, String agent) throws Exception {
        String source  = in.path("source").asText("").strip();
        String content = in.path("content").asText("");
        if (source.isEmpty() == content.isEmpty())
            throw new IllegalArgumentException("give either 'source' (a workspace file) or 'content' (with 'kind'), not both");
        String format = in.path("format").asText("png").strip().toLowerCase(Locale.ROOT);
        if (!format.equals("png") && !format.equals("pdf"))
            throw new IllegalArgumentException("format must be png or pdf, not '" + format + "'");
        String kind = in.path("kind").asText("").strip().toLowerCase(Locale.ROOT);
        String output = in.path("output").asText("").strip();
        // Whose files: the area the source (else the output) names — the asker's home, or "<area>:…"
        Workspace.Where at = Workspace.locate(REQUEST.get(), source.isEmpty() ? output : source);
        Path root = at.root().toAbsolutePath().normalize();
        Path scratch = agent == null ? null : root.equals(Workspace.ROOT.toAbsolutePath().normalize()) ? scratchOf(agent)
                : scratchOf(agent).resolve("@" + at.area()).normalize();
        if (!source.isEmpty()) source = at.path();
        else if (!output.isEmpty()) output = at.path();
        Path src = null;
        if (!source.isEmpty()) {
            src = visible(root, scratch, source);
            if (!Files.isRegularFile(src)) throw new IllegalArgumentException("file not found in the workspace: " + source);
            if (Files.size(src) > MAX_SOURCE_BYTES) throw new IllegalArgumentException(source + " is larger than 5 MB");
            content = Files.readString(src);
            if (kind.isEmpty()) kind = kindOf(source);
        }
        if (kind.isEmpty()) throw new IllegalArgumentException("'kind' is required with 'content': one of " + KINDS);
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("unknown kind '" + kind + "': one of " + KINDS);
        if (!source.isEmpty() && !output.isEmpty()) {
            Workspace.Where o = Workspace.locate(REQUEST.get(), output);
            if (!o.root().toAbsolutePath().normalize().equals(root)) throw new IllegalArgumentException("the output goes in the source's area");
            output = o.path();
        }
        if (output.isEmpty()) {
            if (src == null) throw new IllegalArgumentException("'output' is required with 'content' (e.g. diagrama.png)");
            output = baseName(source) + "." + format;
        } else if (!output.toLowerCase(Locale.ROOT).endsWith("." + format)) {
            output = output + "." + format;
        }
        String outRel = rel(output);
        Path out = within(agent == null ? root : scratch, outRel);
        if (src != null && out.equals(src)) throw new IllegalArgumentException("output would replace the source");
        int width = Math.clamp(in.path("width").asInt(kind.equals("markdown") ? 820 : 1000), 200, 4000);
        String baseRel = source.isEmpty() || !rel(source).contains("/") ? "" : rel(source).substring(0, rel(source).lastIndexOf('/'));
        return new Job(content, kind, baseRel, out, outRel, format, width, agent, root, scratch);
    }

    /** The kind a file name implies; "" when the extension says nothing. */
    static String kindOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".svg")) return "svg";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "html";
        if (n.endsWith(".md") || n.endsWith(".markdown")) return "markdown";
        if (n.endsWith(".mmd") || n.endsWith(".mermaid")) return "mermaid";
        if (n.endsWith(".vl.json") || n.endsWith(".vegalite.json")) return "vega-lite";
        return "";
    }

    static String baseName(String name) {
        String f = Path.of(name).toString();
        for (String ext : List.of(".vl.json", ".vegalite.json")) if (f.toLowerCase(Locale.ROOT).endsWith(ext)) return f.substring(0, f.length() - ext.length());
        int dot = f.lastIndexOf('.');
        return dot > f.lastIndexOf(java.io.File.separatorChar) && dot > 0 ? f.substring(0, dot) : f;
    }

    /** A relative path inside the workspace; anything that leaves it is refused. */
    static Path inWorkspace(String rel) { return within(Workspace.ROOT, rel(rel)); }

    /** The workspace-relative form of a path ("workspace/" prefix dropped, forward slashes). */
    static String rel(String path) {
        String r = path.replace('\\', '/').strip();
        return r.startsWith("workspace/") ? r.substring("workspace/".length()) : r;
    }

    /** A relative path under root; an absolute path, or one that leaves root, is refused. */
    static Path within(Path root, String rel) {
        Path p = Path.of(rel);
        if (p.isAbsolute() || rel.startsWith("/")) throw new SecurityException("use a path relative to the workspace: " + rel);
        Path abs = root.resolve(p).normalize();
        if (!abs.startsWith(root) || abs.equals(root)) throw new SecurityException("outside the workspace: " + rel);
        return abs;
    }

    static Path scratchOf(String agent) {
        if (!Workspace.AGENT_ID.matcher(agent).matches()) throw new IllegalArgumentException("invalid agent id: " + agent);
        return SCRATCH.resolve(agent).normalize();
    }

    /** The file an agent sees: an isolated agent's own scratch copy first, else the owner's workspace. */
    static Path visible(String agent, String path) {
        return visible(Workspace.ROOT, agent == null ? null : scratchOf(agent), path);
    }

    /** The same, in the area {@code root} (and the agent's scratch for it; null: not isolated). */
    static Path visible(Path root, Path scratch, String path) {
        Path owners = within(root, rel(path));
        if (scratch == null) return owners;
        Path own = within(scratch, rel(path));
        return Files.exists(own) ? own : owners;
    }

    // ── The page ──────────────────────────────────────────────────────────────

    /** The HTML page the browser draws for a kind; it sets window.__done (or __error) when drawn. */
    static String page(String kind, String text) throws Exception {
        return switch (kind) {
            case "html" -> text;
            case "svg" -> frame("", "<div id=\"r\">" + text + "</div>", "window.__done = true;");
            case "markdown" -> frame(MARKDOWN_CSS, "<article id=\"r\">" + markdown(text) + "</article>", "window.__done = true;");
            case "mermaid" -> frame("", "<div id=\"r\"><pre class=\"mermaid\">" + escapeHtml(text) + "</pre></div>"
                    + "<script src=\"/_lib/mermaid.min.js\"></script>",
                    "mermaid.initialize({startOnLoad: false, securityLevel: 'strict'});"
                    + "mermaid.run({querySelector: '.mermaid'}).then(() => {"
                    // Mermaid sizes its SVG as width=100% + max-width: give it its natural width instead
                    + "document.querySelectorAll('#r svg').forEach(s => { const w = parseFloat(s.style.maxWidth);"
                    + " if (w) { s.setAttribute('width', w); s.style.maxWidth = 'none'; } }); window.__done = true; })"
                    + ".catch(e => window.__error = 'mermaid: ' + (e && e.message || e));");
            case "vega-lite" -> {
                KernelEvent.MAPPER.readTree(text);                      // a broken spec: a clear error, not a timeout
                yield frame("", "<div id=\"r\"></div><script src=\"/_lib/vega.min.js\"></script>"
                        + "<script src=\"/_lib/vega-lite.min.js\"></script><script src=\"/_lib/vega-embed.min.js\"></script>",
                        "vegaEmbed('#r', " + scriptSafe(text) + ", {renderer: 'svg', actions: false})"
                        + ".then(() => window.__done = true).catch(e => window.__error = 'vega-lite: ' + (e && e.message || e));");
            }
            default -> throw new IllegalArgumentException("unknown kind " + kind);
        };
    }

    static String frame(String css, String body, String script) {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><style>"
                + "html,body{margin:0;background:#fff}#r{display:inline-block;padding:16px}" + css
                + "</style></head><body>" + body + "<script>" + script + "</script></body></html>";
    }

    static final String MARKDOWN_CSS = "#r{display:block;box-sizing:border-box;max-width:100%;padding:32px 40px;"
            + "font:16px/1.6 -apple-system,'Segoe UI',Roboto,Arial,sans-serif;color:#222}"
            + "#r h1,#r h2,#r h3{line-height:1.25;margin:1.2em 0 .5em}#r h1{font-size:1.9em}#r h2{font-size:1.45em;"
            + "border-bottom:1px solid #e5e5e5;padding-bottom:.2em}#r code{background:#f3f3f3;padding:.1em .3em;"
            + "border-radius:3px;font-size:.9em}#r pre{background:#f6f8fa;padding:12px;overflow:auto;border-radius:6px}"
            + "#r pre code{background:none;padding:0}#r table{border-collapse:collapse;margin:1em 0}"
            + "#r th,#r td{border:1px solid #ddd;padding:6px 10px}#r th{background:#f3f3f3}"
            + "#r blockquote{margin:0;padding:0 1em;color:#555;border-left:4px solid #ddd}#r img{max-width:100%}";

    static final MutableDataSet MD_OPTIONS = new MutableDataSet()
            .set(Parser.EXTENSIONS, List.of(TablesExtension.create(), StrikethroughExtension.create()));

    static String markdown(String text) {
        return HtmlRenderer.builder(MD_OPTIONS).build().render(Parser.builder(MD_OPTIONS).build().parse(text));
    }

    static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** JSON placed inside a script: "</" cannot close the script element early. */
    static String scriptSafe(String json) {
        return json.replace("</", "<\\/");
    }

    // ── The browser ───────────────────────────────────────────────────────────

    /** On the browser's thread (helpers/Chromium: one render at a time); it starts on the first. */
    static byte[] draw(Job job) throws Exception {
        String html = page(job.kind(), job.text());
        return Chromium.call(browser -> draw(browser, job, html));
    }

    static byte[] draw(Browser browser, Job job, String html) {
        boolean whole = job.kind().equals("html") || job.kind().equals("markdown");   // a page, not one drawing
        try (BrowserContext ctx = browser.newContext(new Browser.NewContextOptions()
                .setViewportSize(job.width(), 800).setDeviceScaleFactor(whole ? 1 : 2)     // a drawing: sharp in a chat
                .setServiceWorkers(ServiceWorkerPolicy.BLOCK))) {
            ctx.routeWebSocket("**", WebSocketRoute::close);
            ctx.route("**/*", route -> answer(route, html, job));
            Page page = ctx.newPage();
            page.navigate(ORIGIN + (job.baseRel().isEmpty() ? "" : job.baseRel() + "/") + PAGE,
                    new Page.NavigateOptions().setTimeout(TIMEOUT_MS));
            if (!job.kind().equals("html")) {
                page.waitForFunction("() => window.__done || window.__error", null,
                        new Page.WaitForFunctionOptions().setTimeout(TIMEOUT_MS));
                Object err = page.evaluate("() => window.__error || null");
                if (err != null) throw new IllegalArgumentException(String.valueOf(err));
            }
            if (job.format().equals("pdf"))
                return page.pdf(new Page.PdfOptions().setFormat("A4").setPrintBackground(true));
            return whole ? page.screenshot(new Page.ScreenshotOptions().setFullPage(true))
                         : page.locator("#r").screenshot();
        }
    }

    /** Every request of the page: the page itself, lib/, workspace files — the rest never leaves. */
    static void answer(Route route, String html, Job job) {
        String url = route.request().url();
        try {
            if (!url.startsWith(ORIGIN)) { BLOCKED.incrementAndGet(); log("blocked " + url); route.abort("blockedbyclient"); return; }
            String path = java.net.URLDecoder.decode(url.substring(ORIGIN.length()).replaceAll("[?#].*", ""),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (path.endsWith(PAGE)) { route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(html)); return; }
            if (path.startsWith("_lib/") && LIBS.contains(path.substring(5))) {
                route.fulfill(new Route.FulfillOptions().setContentType("text/javascript; charset=utf-8")
                        .setBodyBytes(Files.readAllBytes(LIB.resolve(path.substring(5))))); return;
            }
            Path f = visible(job.root(), job.scratch(), path);
            if (Files.isRegularFile(f)) { route.fulfill(new Route.FulfillOptions().setPath(f)); return; }
            route.fulfill(new Route.FulfillOptions().setStatus(404));
        } catch (Exception e) {
            route.abort("blockedbyclient");
        }
    }

    static void log(String msg) { System.out.println("[TOOL-RENDER] " + msg); }
}
