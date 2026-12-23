///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * ObsidianTool — native Markdown vault reader/writer (zero desktop CLI required).
 *
 * All vault path, daily note folder/date format, search/note size caps and ignored folders come
 * dynamically from plugin.json "config" and OBSIDIAN_VAULT_PATH. Enforces strict confinement
 * inside the configured vault directory.
 */
public class ObsidianTool {

    static final String PREFIX = "capability.tool.obsidian.";
    static final Pattern WIKILINK = Pattern.compile("\\[\\[([^\\]|#\\r\\n]+)(?:#[^\\]|\\r\\n]+)?(?:\\|[^\\]\\r\\n]+)?\\]\\]");
    static final Pattern INLINE_TAG = Pattern.compile("(?<!\\S)#([A-Za-z0-9_/-]+)");
    static volatile PluginConfig config;
    static volatile Path vaultOverride;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "list",   ObsidianTool::list,
            PREFIX + "search", ObsidianTool::search,
            PREFIX + "read",   ObsidianTool::read,
            PREFIX + "write",  ObsidianTool::write
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, ObsidianTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object list(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String folder = normalizeFolderInput(ToolKit.optStr(in, "folder", ""));
        String tagFilter = normalizeTag(ToolKit.optStr(in, "tag", ""));
        int maxCap = ToolKit.cfgInt(config, "maxListResults", 100, 1, 500);
        int limit = ToolKit.optInt(in, "limit", maxCap, 1, maxCap);

        Path vault = vaultRoot();
        Path base = folder.isEmpty() ? vault : resolveSubdir(vault, folder);
        List<Path> notes = listMarkdownFiles(vault, base);

        ObjectNode res = ToolKit.resultEnvelope("tool-obsidian", ToolKit.UNTRUSTED_DATA_NOTE);
        ArrayNode items = res.putArray("notes");
        for (Path p : notes) {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            NoteMeta meta = parseMeta(text);
            if (!tagFilter.isEmpty() && !meta.tags().contains(tagFilter)) continue;
            ObjectNode row = items.addObject();
            String rel = relUnix(vault, p);
            row.put("path", rel);
            row.put("title", titleOf(p, meta));
            row.put("modifiedAt", Instant.ofEpochMilli(Files.getLastModifiedTime(p).toMillis()).toString());
            row.set("tags", KernelEvent.MAPPER.valueToTree(meta.tags()));
            if (items.size() >= limit) break;
        }
        res.put("count", items.size());
        return res;
    }

    static Object search(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String query = ToolKit.reqStr(in, "query");
        String folder = normalizeFolderInput(ToolKit.optStr(in, "folder", ""));
        String tagFilter = normalizeTag(ToolKit.optStr(in, "tag", ""));
        boolean caseSensitive = ToolKit.optBool(in, "caseSensitive", false);
        int maxCap = ToolKit.cfgInt(config, "maxSearchResults", 25, 1, 200);
        int limit = ToolKit.optInt(in, "limit", maxCap, 1, maxCap);

        Path vault = vaultRoot();
        Path base = folder.isEmpty() ? vault : resolveSubdir(vault, folder);
        String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);

        ObjectNode res = ToolKit.resultEnvelope("tool-obsidian", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("query", query);
        ArrayNode matches = res.putArray("matches");
        for (Path p : listMarkdownFiles(vault, base)) {
            String rel = relUnix(vault, p);
            String text = Files.readString(p, StandardCharsets.UTF_8);
            NoteMeta meta = parseMeta(text);
            if (!tagFilter.isEmpty() && !meta.tags().contains(tagFilter)) continue;

            String hayRel = caseSensitive ? rel : rel.toLowerCase(Locale.ROOT);
            String hayText = caseSensitive ? text : text.toLowerCase(Locale.ROOT);
            if (!hayRel.contains(needle) && !hayText.contains(needle)) continue;

            ObjectNode row = matches.addObject();
            row.put("path", rel);
            row.put("title", titleOf(p, meta));
            ArrayNode snippets = row.putArray("snippets");
            String[] lines = text.split("\\R", -1);
            for (int i = 0; i < lines.length && snippets.size() < 5; i++) {
                String hayLine = caseSensitive ? lines[i] : lines[i].toLowerCase(Locale.ROOT);
                if (hayLine.contains(needle)) {
                    ObjectNode sn = snippets.addObject();
                    sn.put("line", i + 1);
                    sn.put("text", ToolKit.cut(lines[i].strip(), 220));
                }
            }
            if (matches.size() >= limit) break;
        }
        res.put("count", matches.size());
        return res;
    }

    static Object read(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String rawPath = ToolKit.reqStr(in, "path");
        validateRelNotePath(rawPath);
        boolean includeLinks = ToolKit.optBool(in, "includeLinks", true);
        int maxChars = ToolKit.optInt(in, "maxChars",
                ToolKit.cfgInt(config, "maxNoteChars", 20000, 500, 200_000), 200, 200_000);

        Path vault = vaultRoot();
        Path note = resolveNote(vault, rawPath, true);
        String text = Files.readString(note, StandardCharsets.UTF_8);
        NoteMeta meta = parseMeta(text);

        ObjectNode res = ToolKit.resultEnvelope("tool-obsidian", ToolKit.UNTRUSTED_DATA_NOTE);
        String rel = relUnix(vault, note);
        res.put("path", rel);
        res.put("title", titleOf(note, meta));
        res.set("frontmatter", KernelEvent.MAPPER.valueToTree(meta.frontmatter()));
        res.set("tags", KernelEvent.MAPPER.valueToTree(meta.tags()));
        res.put("content", ToolKit.cut(meta.body(), maxChars));

        if (includeLinks) {
            res.set("links", KernelEvent.MAPPER.valueToTree(extractLinks(text)));
            String stem = stripExt(note.getFileName().toString());
            String relNoExt = stripExt(rel);
            ArrayNode backlinks = res.putArray("backlinks");
            for (Path other : listMarkdownFiles(vault, vault)) {
                if (other.equals(note)) continue;
                String oText = Files.readString(other, StandardCharsets.UTF_8);
                for (String target : extractLinks(oText)) {
                    String normTarget = stripExt(target.replace('\\', '/'));
                    if (normTarget.equalsIgnoreCase(stem) || normTarget.equalsIgnoreCase(relNoExt)) {
                        backlinks.add(relUnix(vault, other));
                        break;
                    }
                }
            }
        }
        return res;
    }

    static Object write(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("create", "update", "append", "daily_append").contains(op)) {
            throw new IllegalArgumentException("unsupported obsidian write op: " + op);
        }
        String content = ToolKit.reqStr(in, "content");
        String relPath = "daily_append".equals(op) ? dailyNotePath() : ToolKit.reqStr(in, "path");
        validateRelNotePath(relPath);
        boolean overwrite = ToolKit.optBool(in, "overwrite", false);
        JsonNode fmNode = in.path("frontmatter");

        Path vault = vaultRoot();
        Path target = resolveNote(vault, relPath, "update".equals(op));
        synchronized (Workspace.lockOf(target)) {
            boolean exists = Files.exists(target);
            switch (op) {
                case "create" -> {
                    if (exists && !overwrite) throw new IllegalStateException("note already exists: " + relPath);
                    Workspace.writeAtomic(target, prependFrontmatter(fmNode, content));
                }
                case "update" -> {
                    if (!exists) throw new IllegalArgumentException("note not found: " + relPath);
                    Workspace.writeAtomic(target, prependFrontmatter(fmNode, content));
                }
                case "append", "daily_append" -> {
                    if (!exists) {
                        Workspace.writeAtomic(target, prependFrontmatter(fmNode, content));
                    } else {
                        String cur = Files.readString(target, StandardCharsets.UTF_8);
                        String sep = cur.isEmpty() || cur.endsWith("\n") ? "" : "\n";
                        Workspace.writeAtomic(target, cur + sep + content);
                    }
                }
            }
        }
        ObjectNode res = ToolKit.resultEnvelope("tool-obsidian", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);
        res.put("path", relUnix(vault, target));
        res.put("bytes", Files.size(target));
        return res;
    }

    // ── Security & path resolution ────────────────────────────────────────────

    static Path vaultRoot() throws IOException {
        if (vaultOverride != null) return vaultOverride.toRealPath().normalize();
        String envVar = ToolKit.cfgStr(config, "vaultEnvVar", null, "OBSIDIAN_VAULT_PATH");
        String raw = ToolKit.cfgStr(config, "vaultPath", envVar, "");
        if (raw.isEmpty()) {
            throw new IllegalStateException(envVar + " is not set: configure the Obsidian vault path in .env or config.vaultPath");
        }
        Path p = Path.of(raw);
        if (!Files.isDirectory(p)) throw new IllegalStateException("Obsidian vault directory does not exist: " + raw);
        return p.toRealPath().normalize();
    }

    static String validateRelNotePath(String raw) {
        String p = raw.replace('\\', '/').strip();
        if (p.isEmpty()) throw new IllegalArgumentException("path must not be empty");
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*")) throw new SecurityException("path must be relative to the Obsidian vault: " + raw);
        String[] parts = p.split("/");
        Set<String> ignored = new HashSet<>(ToolKit.cfgStrList(config, "ignoredDirs", List.of(".git", ".obsidian", ".trash")));
        for (String seg : parts) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.startsWith(".") || ignored.contains(seg)) {
                throw new SecurityException("invalid or restricted path segment in vault: " + raw);
            }
        }
        String last = parts[parts.length - 1];
        if (last.contains(".") && !last.toLowerCase(Locale.ROOT).endsWith(".md")) {
            throw new IllegalArgumentException("only Markdown (.md) notes are supported: " + raw);
        }
        return last.toLowerCase(Locale.ROOT).endsWith(".md") ? p : p + ".md";
    }

    static String normalizeFolderInput(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String f = raw.replace('\\', '/').replaceAll("^/+|/+$", "");
        Set<String> ignored = new HashSet<>(ToolKit.cfgStrList(config, "ignoredDirs", List.of(".git", ".obsidian", ".trash")));
        for (String seg : f.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.startsWith(".") || ignored.contains(seg)) {
                throw new SecurityException("invalid or restricted folder: " + raw);
            }
        }
        return f;
    }

    static Path resolveSubdir(Path vault, String relFolder) throws IOException {
        Path p = vault.resolve(relFolder).normalize();
        if (!p.startsWith(vault)) throw new SecurityException("folder escapes vault: " + relFolder);
        if (!Files.isDirectory(p)) throw new IllegalArgumentException("folder does not exist: " + relFolder);
        Path real = p.toRealPath().normalize();
        if (!real.startsWith(vault)) throw new SecurityException("symlink escapes vault: " + relFolder);
        return real;
    }

    static Path resolveNote(Path vault, String rawPath, boolean mustExist) throws IOException {
        String rel = validateRelNotePath(rawPath);
        Path p = vault.resolve(rel).normalize();
        if (!p.startsWith(vault)) throw new SecurityException("path escapes vault: " + rawPath);
        if (Files.exists(p)) {
            Path real = p.toRealPath().normalize();
            if (!real.startsWith(vault)) throw new SecurityException("symlink escapes vault: " + rawPath);
            if (!Files.isRegularFile(real)) throw new IllegalArgumentException("not a regular note file: " + rel);
            return real;
        }
        if (mustExist) throw new IllegalArgumentException("note not found: " + rel);
        Path ancestor = p.getParent();
        while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
        if (ancestor != null && !ancestor.toRealPath().normalize().startsWith(vault)) {
            throw new SecurityException("parent directory escapes vault: " + rawPath);
        }
        return p;
    }

    static List<Path> listMarkdownFiles(Path vault, Path base) throws IOException {
        Set<String> ignored = new HashSet<>(ToolKit.cfgStrList(config, "ignoredDirs", List.of(".git", ".obsidian", ".trash")));
        List<Path> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(base)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                if (!p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md")) continue;
                Path rel = vault.relativize(p);
                boolean skip = false;
                for (Path part : rel) {
                    String s = part.toString();
                    if (s.startsWith(".") || ignored.contains(s)) { skip = true; break; }
                }
                if (!skip && p.toRealPath().normalize().startsWith(vault)) out.add(p);
            }
        }
        out.sort(Comparator.comparing(p -> relUnix(vault, p)));
        return out;
    }

    static String dailyNotePath() {
        String folder = normalizeFolderInput(ToolKit.cfgStr(config, "dailyFolder", null, "Daily"));
        String fmt = ToolKit.cfgStr(config, "dailyDateFormat", null, "yyyy-MM-dd");
        String name = LocalDate.now().format(DateTimeFormatter.ofPattern(fmt)) + ".md";
        return folder.isEmpty() ? name : folder + "/" + name;
    }

    // ── Markdown / YAML helpers ───────────────────────────────────────────────

    record NoteMeta(Map<String, Object> frontmatter, List<String> tags, String body) {}

    static NoteMeta parseMeta(String text) {
        Map<String, Object> fm = new LinkedHashMap<>();
        Set<String> tags = new LinkedHashSet<>();
        String body = text;
        String[] lines = text.split("\\R", -1);
        if (lines.length >= 3 && "---".equals(lines[0].strip())) {
            int end = -1;
            for (int i = 1; i < lines.length; i++) {
                if ("---".equals(lines[i].strip())) { end = i; break; }
            }
            if (end > 0) {
                String listKey = null;
                List<String> curList = null;
                for (int i = 1; i < end; i++) {
                    String line = lines[i];
                    if (listKey != null && line.stripLeading().startsWith("- ")) {
                        curList.add(unquote(line.stripLeading().substring(2).strip()));
                        continue;
                    }
                    listKey = null;
                    curList = null;
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String k = line.substring(0, colon).strip();
                    String v = line.substring(colon + 1).strip();
                    if (v.isEmpty()) {
                        listKey = k;
                        curList = new ArrayList<>();
                        fm.put(k, curList);
                    } else if (v.startsWith("[") && v.endsWith("]")) {
                        List<String> items = new ArrayList<>();
                        for (String part : v.substring(1, v.length() - 1).split(",")) {
                            String clean = unquote(part.strip());
                            if (!clean.isEmpty()) items.add(clean);
                        }
                        fm.put(k, items);
                    } else {
                        fm.put(k, unquote(v));
                    }
                }
                body = String.join("\n", Arrays.copyOfRange(lines, end + 1, lines.length)).replaceFirst("^\\n+", "");
            }
        }
        Object fmTags = fm.get("tags");
        if (fmTags instanceof List<?> l) l.forEach(t -> addTag(tags, String.valueOf(t)));
        else if (fmTags instanceof String s) {
            for (String p : s.split("[,\\s]+")) addTag(tags, p);
        }
        Matcher m = INLINE_TAG.matcher(body);
        while (m.find()) addTag(tags, m.group(1));
        return new NoteMeta(fm, List.copyOf(tags), body);
    }

    static List<String> extractLinks(String text) {
        Set<String> links = new LinkedHashSet<>();
        Matcher m = WIKILINK.matcher(text);
        while (m.find()) links.add(m.group(1).strip());
        return List.copyOf(links);
    }

    static String prependFrontmatter(JsonNode fmNode, String content) {
        if (!fmNode.isObject() || fmNode.isEmpty()) return content;
        StringBuilder sb = new StringBuilder("---\n");
        fmNode.fields().forEachRemaining(e -> {
            sb.append(e.getKey()).append(": ");
            JsonNode v = e.getValue();
            if (v.isArray()) {
                List<String> vals = new ArrayList<>();
                v.forEach(item -> vals.add(yamlScalar(item.asText(""))));
                sb.append("[").append(String.join(", ", vals)).append("]");
            } else if (v.isBoolean() || v.isNumber()) {
                sb.append(v.asText());
            } else {
                sb.append(yamlScalar(v.asText("")));
            }
            sb.append("\n");
        });
        sb.append("---\n\n").append(content);
        return sb.toString();
    }

    static String yamlScalar(String s) {
        if (s.matches("[A-Za-z0-9_./-]+")) return s;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static void addTag(Set<String> tags, String raw) {
        String t = normalizeTag(raw);
        if (!t.isEmpty()) tags.add(t);
    }

    static String normalizeTag(String raw) {
        if (raw == null) return "";
        String t = raw.strip();
        while (t.startsWith("#")) t = t.substring(1);
        return t.toLowerCase(Locale.ROOT);
    }

    static String unquote(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    static String titleOf(Path note, NoteMeta meta) {
        Object t = meta.frontmatter().get("title");
        if (t != null && !String.valueOf(t).isBlank()) return String.valueOf(t);
        return stripExt(note.getFileName().toString());
    }

    static String stripExt(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".md") ? name.substring(0, name.length() - 3) : name;
    }

    static String relUnix(Path vault, Path p) {
        return vault.relativize(p).toString().replace('\\', '/');
    }
}
