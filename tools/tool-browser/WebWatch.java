// Part of tool-browser — included via //SOURCES in BrowserTool.java. No JBang header.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitUntilState;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WebWatch — page watchers (tool-browser 2.1): a page read every few minutes, with no LLM, and the
 * owner told (owner.notify) when what is watched changes or a condition is met.
 *
 *   tool.browser.watch {op: add, url, label?, near?, selector?, when?, value?, everyMinutes?}
 *                      · list · remove {id} · check {id} (now).
 *
 * What is read: the element at {@code selector}, else the text from {@code near} (e.g. "Preço") to
 * the end of the next line, else the whole page. {@code when}: changed (the default) · contains
 * {value} · below {value} · above {value} — a number after near (1.299,90 and 1,299.90 both read).
 * A condition tells once when it becomes true, and again only after it was false. A page that
 * signs in on an allowed site is read signed in. The first read is the baseline (nothing told).
 * State: dataDir/watches.json. Limits and texts: plugin.json → "web".
 */
final class WebWatch {

    private WebWatch() {}

    static int minMinutes = 15, maxWatches = 20, maxExcerpt = 300, failuresToTell = 3;

    static void configure(JsonNode cfg) {
        minMinutes = Math.max(1, cfg.path("watchMinMinutes").asInt(minMinutes));
        maxWatches = cfg.path("maxWatches").asInt(maxWatches);
        maxExcerpt = cfg.path("watchExcerptChars").asInt(maxExcerpt);
        failuresToTell = Math.max(1, cfg.path("watchFailuresToTell").asInt(failuresToTell));
    }

    static Path file() { return WebSession.dataDir.resolve("watches.json"); }

    static synchronized ArrayNode all() {
        try {
            if (Files.isRegularFile(file())) {
                JsonNode n = KernelEvent.MAPPER.readTree(file().toFile()).path("watches");
                if (n.isArray()) return (ArrayNode) n;
            }
        } catch (Exception ignored) {}
        return KernelEvent.MAPPER.createArrayNode();
    }

    static synchronized void save(ArrayNode watches) throws Exception {
        Files.createDirectories(WebSession.dataDir);
        ObjectNode o = KernelEvent.MAPPER.createObjectNode();
        o.set("watches", watches);
        Path tmp = file().resolveSibling("watches.json.tmp");
        Files.writeString(tmp, o.toPrettyString());
        Files.move(tmp, file(), StandardCopyOption.REPLACE_EXISTING);
    }

    static ObjectNode byId(ArrayNode watches, String id) {
        for (JsonNode w : watches) if (w.path("id").asText().equals(id)) return (ObjectNode) w;
        throw new IllegalArgumentException("no watch '" + id + "'" + (watches.isEmpty() ? "" : "; watches: " + ids(watches)));
    }

    static List<String> ids(ArrayNode watches) { List<String> l = new ArrayList<>(); watches.forEach(w -> l.add(w.path("id").asText())); return l; }

    // ── tool.browser.watch ────────────────────────────────────────────────────

    /** Every op, on the browser's thread. */
    static synchronized String watch(Browser browser, JsonNode in) throws Exception {
        String op = in.path("op").asText("list");
        ArrayNode watches = all();
        return switch (op) {
            case "list" -> list(watches);
            case "add" -> add(browser, watches, in);
            case "remove" -> {
                ObjectNode w = byId(watches, in.path("id").asText(""));
                for (int i = 0; i < watches.size(); i++) if (watches.get(i) == w) { watches.remove(i); break; }
                save(watches);
                yield "removed watch " + w.path("id").asText() + " (" + w.path("label").asText() + ")";
            }
            case "check" -> {
                ObjectNode w = byId(watches, in.path("id").asText(""));
                String r = check(browser, w);
                save(watches);
                yield r;
            }
            default -> throw new IllegalArgumentException("op must be add, list, remove or check");
        };
    }

    static String list(ArrayNode watches) {
        if (watches.isEmpty()) return "No page watched.";
        StringBuilder b = new StringBuilder("Watches:\n");
        for (JsonNode w : watches)
            b.append(w.path("id").asText()).append(" · ").append(w.path("label").asText()).append(" · ").append(rule(w))
             .append(" · every ").append(w.path("everyMinutes").asInt()).append(" min · ").append(w.path("url").asText())
             .append(" · now: \"").append(BrowserTool.shorten(w.path("last").asText(""), 80)).append('"')
             .append(w.path("failures").asInt() > 0 ? " · failing: " + w.path("error").asText() : "").append('\n');
        return b.toString();
    }

    static String rule(JsonNode w) {
        String when = w.path("when").asText("changed");
        return when.equals("changed") ? "when it changes" : when + " " + w.path("value").asText();
    }

    static String add(Browser browser, ArrayNode watches, JsonNode in) throws Exception {
        if (watches.size() >= maxWatches) throw new IllegalStateException("already " + maxWatches + " watches (the most): remove one first");
        String url = in.path("url").asText("").strip();
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new IllegalArgumentException("url must be http(s)");
        if (WebSession.fixture == null) Net.requirePublic(URI.create(url));
        String when = in.path("when").asText("changed").strip().toLowerCase(Locale.ROOT);
        if (!when.matches("changed|contains|below|above")) throw new IllegalArgumentException("when: changed, contains, below or above");
        String value = in.path("value").asText("").strip();
        if (!when.equals("changed") && value.isEmpty()) throw new IllegalArgumentException("when " + when + " needs a value");
        if (when.matches("below|above") && number(value) == null) throw new IllegalArgumentException("value must be a number for " + when);
        int every = Math.max(minMinutes, in.path("everyMinutes").asInt(60));
        String id = "w" + Integer.toHexString((url + in.path("near").asText() + in.path("selector").asText() + when + value + System.nanoTime()).hashCode() & 0xfffff);
        ObjectNode w = KernelEvent.MAPPER.createObjectNode().put("id", id).put("url", url)
                .put("label", in.path("label").asText(WebSession.host(url)).strip())
                .put("near", in.path("near").asText("").strip()).put("selector", in.path("selector").asText("").strip())
                .put("when", when).put("value", value).put("everyMinutes", every)
                .put("created", LocalDateTime.now().withNano(0).toString());
        String first = check(browser, w);
        if (w.path("failures").asInt() > 0) throw new IllegalStateException("could not read what to watch: " + w.path("error").asText() + " — nothing kept");
        watches.add(w);
        save(watches);
        return "watching " + id + " (" + w.path("label").asText() + ", " + rule(w) + ", every " + every + " min). " + first;
    }

    /** Reads the watch's page now; tells the owner when it triggers. Updates {@code w}; the caller saves. */
    static String check(Browser browser, ObjectNode w) {
        w.put("checked", System.currentTimeMillis());
        String now;
        try {
            now = excerpt(read(browser, w.path("url").asText(), w.path("selector").asText("")), w.path("near").asText(""));
        } catch (Exception e) {
            int f = w.path("failures").asInt() + 1;
            String why = e.getMessage() == null ? e.toString() : e.getMessage().lines().findFirst().orElse("");
            w.put("failures", f).put("error", why);
            if (f == failuresToTell) WebRoutine.notifier.accept(WebRoutine.msg("watchFailing", "label", w.path("label").asText(), "url", w.path("url").asText(),
                    "reason", why, "times", String.valueOf(f)));
            return "could not read it now: " + why;
        }
        w.put("failures", 0).remove("error");
        boolean first = !w.has("last");
        String before = w.path("last").asText("");
        w.put("last", now);
        String when = w.path("when").asText("changed"), value = w.path("value").asText("");
        String label = w.path("label").asText(), url = w.path("url").asText();
        if (when.equals("changed")) {
            if (first || now.equals(before)) return first ? "Now: \"" + now + "\"" : "unchanged: \"" + now + "\"";
            WebRoutine.notifier.accept(WebRoutine.msg("watchChanged", "label", label, "before", before, "now", now, "url", url));
            return "CHANGED (owner told): \"" + before + "\" → \"" + now + "\"";
        }
        boolean met = switch (when) {
            case "contains" -> WebSession.fold(now).contains(WebSession.fold(value));
            default -> {
                Double n = number(now.substring(Math.min(now.length(), w.path("near").asText("").length())));
                if (n == null) yield false;
                yield when.equals("below") ? n < number(value) : n > number(value);
            }
        };
        boolean was = w.path("met").asBoolean(false);
        w.put("met", met);
        if (met && !was) {
            WebRoutine.notifier.accept(WebRoutine.msg("watchMet", "label", label, "rule", WebRoutine.msg("rule-" + when, "value", value), "now", now, "url", url));
            return "MET (owner told): \"" + now + "\" — " + rule(w);
        }
        return (met ? "still met" : "not met") + " (" + rule(w) + "): \"" + now + "\"";
    }

    /** The page's text (or the element's at selector), read in a fresh context — signed in when the site keeps a sign-in. */
    static String read(Browser browser, String url, String selector) {
        String site = WebSession.allowedSite(WebSession.host(url));
        Browser.NewContextOptions o = new Browser.NewContextOptions().setUserAgent(BrowserTool.userAgent(browser.version()))
                .setLocale("pt-BR").setViewportSize(1280, 900).setAcceptDownloads(false);
        if (site != null && Files.isRegularFile(WebSession.loginFile(site))) o.setStorageStatePath(WebSession.loginFile(site));
        try (BrowserContext ctx = browser.newContext(o)) {
            WebSession.route(ctx);
            Page p = ctx.newPage();
            Response r;
            try {
                r = p.navigate(url, new Page.NavigateOptions().setTimeout(WebSession.ms() * 2).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            } catch (PlaywrightException e) {
                throw new IllegalStateException(e.getMessage().contains("ERR_BLOCKED_BY_CLIENT") ? "blocked: a local or private address" : e.getMessage().lines().findFirst().orElse(""));
            }
            if (r != null && r.status() >= 400) throw new IllegalStateException("HTTP " + r.status());
            WebSession.settle(p);
            if (selector.isBlank()) return String.valueOf(p.evaluate("() => document.body ? document.body.innerText : ''"));
            Locator l = p.locator(selector).first();
            if (l.count() == 0) throw new IllegalStateException("nothing at " + selector);
            return l.innerText(new Locator.InnerTextOptions().setTimeout(WebSession.ms()));
        }
    }

    /** From near to the end of the next non-empty line (or all, without near), spaces folded, at most maxExcerpt. */
    static String excerpt(String text, String near) {
        String t = text.replace('\u00a0', ' ');
        if (!near.isBlank()) {
            int at = WebSession.fold(t).indexOf(WebSession.fold(near));
            if (at < 0) throw new IllegalStateException("\"" + near + "\" is not on the page");
            String rest = t.substring(at);
            String[] lines = rest.split("\n");
            StringBuilder b = new StringBuilder(lines[0].strip());
            for (int i = 1; i < lines.length; i++) if (!lines[i].isBlank()) { b.append(' ').append(lines[i].strip()); break; }
            t = b.toString();
        }
        t = t.replaceAll("\\s+", " ").strip();
        return t.length() > maxExcerpt ? t.substring(0, maxExcerpt) + "…" : t;
    }

    static final Pattern NUMBER = Pattern.compile("-?\\d[\\d.,]*");

    /** The first number in {@code s}: "R$ 1.299,90" → 1299.9, "$1,299.90" → 1299.9, "1,5" → 1.5, "12.000" → 12000. */
    static Double number(String s) {
        Matcher m = NUMBER.matcher(s == null ? "" : s);
        if (!m.find()) return null;
        String n = m.group().replaceFirst("[.,]+$", "");
        int dot = n.lastIndexOf('.'), comma = n.lastIndexOf(',');
        if (dot >= 0 && comma >= 0) n = dot > comma ? n.replace(",", "") : n.replace(".", "").replace(',', '.');
        else if (dot >= 0 || comma >= 0) {                                  // one kind: thousands when repeated or 3 digits follow
            String sep = dot >= 0 ? "." : ",";
            int last = Math.max(dot, comma);
            boolean thousands = n.indexOf(sep) != last || n.length() - last - 1 == 3;
            n = thousands ? n.replace(sep, "") : n.replace(',', '.');
        }
        try { return Double.parseDouble(n); } catch (NumberFormatException e) { return null; }
    }

    static boolean anyDue() {
        long now = System.currentTimeMillis();
        for (JsonNode w : all()) if (now - w.path("checked").asLong(0) >= w.path("everyMinutes").asInt(60) * 60_000L) return true;
        return false;
    }

    /** The watches whose time came: each read once (called every minute by BrowserTool). */
    static void due(Browser browser) throws Exception {
        ArrayNode watches;
        synchronized (WebWatch.class) { watches = all(); }
        long now = System.currentTimeMillis();
        boolean any = false;
        for (JsonNode w : watches)
            if (now - w.path("checked").asLong(0) >= w.path("everyMinutes").asInt(60) * 60_000L) { check(browser, (ObjectNode) w); any = true; }
        if (any) synchronized (WebWatch.class) {
            ArrayNode fresh = all();                                         // keep watches added or removed meanwhile
            for (int i = 0; i < fresh.size(); i++)
                for (JsonNode w : watches) if (w.path("id").asText().equals(fresh.get(i).path("id").asText())) fresh.set(i, w);
            save(fresh);
        }
    }
}
