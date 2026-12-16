// Shared helper for TelegramPlugin — included via //SOURCES TelegramRichText.java.
// No JBang header (not an entry point). Zero external dependencies.

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TelegramRichText — converts standard Markdown + Kiwi notices into safe, balanced Telegram Bot API
 * HTML (8.3+), supporting bold, italic, underline, strikethrough, spoilers, inline code & syntax
 * blocks, collapsible/expandable blockquotes, aligned preformatted tables, safe hyperlinks, and
 * animated custom emojis (&lt;tg-emoji&gt;).
 */
final class TelegramRichText {

    private static final Pattern FENCE_OPEN      = Pattern.compile("^```([A-Za-z0-9_+#.-]{0,32})\\s*$");
    private static final Pattern HR_PAT          = Pattern.compile("^\\s*[-*_]{3,}\\s*$");
    private static final Pattern HEADING_PAT     = Pattern.compile("^(#{1,4})\\s+(.+)$");
    private static final Pattern BULLET_PAT      = Pattern.compile("^(\\s*)[-*+]\\s+(.+)$");
    private static final Pattern INLINE_TG_HTML  = Pattern.compile("<tg-emoji\\s+emoji-id=[\"'](\\d{5,30})[\"']\\s*>([^<\\n]{1,16})</tg-emoji>");
    private static final Pattern INLINE_TG_MD    = Pattern.compile("\\[([^\\[\\]\\n]{1,16})\\]\\(tg-emoji:(\\d{5,30})\\)|:tg\\((\\d{5,30})\\|([^)\\n]{1,16})\\):");
    private static final Pattern CODE_INLINE     = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern LINK_MD         = Pattern.compile("\\[([^\\]\\n]+)\\]\\(([^)\\s]+)\\)");
    private static final Pattern BOLD_ITALIC_PAT = Pattern.compile("\\*\\*\\*([^*\\n]+?)\\*\\*\\*");
    private static final Pattern BOLD_AST_PAT    = Pattern.compile("\\*\\*([^*\\n]+?)\\*\\*");
    private static final Pattern BOLD_UND_PAT    = Pattern.compile("(?<![\\p{L}\\p{N}_])__([^_\\n]+?)__(?![\\p{L}\\p{N}_])");
    private static final Pattern STRIKE_PAT      = Pattern.compile("~~([^~\\n]+?)~~");
    private static final Pattern UNDERLINE_PAT   = Pattern.compile("\\+\\+([^+\\n]+?)\\+\\+");
    private static final Pattern SPOILER_PAT     = Pattern.compile("\\|\\|([^|\\n]+?)\\|\\|");
    private static final Pattern ITALIC_AST_PAT  = Pattern.compile("(?<!\\*)\\*([^*\\n]+?)\\*(?!\\*)");
    private static final Pattern ITALIC_UND_PAT  = Pattern.compile("(?<![\\p{L}\\p{N}_])_([^_\\n]+?)_(?![\\p{L}\\p{N}_])");
    private static final Pattern TABLE_SEP       = Pattern.compile("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?$");

    private TelegramRichText() {}

    static String toHtml(String markdown) {
        return toHtml(markdown, Map.of());
    }

    static String toHtml(String markdown, Map<String, String> customEmojis) {
        if (markdown == null || markdown.isBlank()) return "";
        String normalized = markdown.replace("\u0000", "")
                .replace("\r\n", "\n")
                .replace('\r', '\n');

        List<String> blockTokens = new ArrayList<>();
        String[] lines = normalized.split("\n", -1);
        List<String> outLines = new ArrayList<>();

        int i = 0;
        while (i < lines.length) {
            String raw = lines[i];
            String trimmed = raw.stripLeading();

            // 1. Fenced code block ```lang
            Matcher fm = FENCE_OPEN.matcher(trimmed);
            if (fm.matches()) {
                String lang = fm.group(1);
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].stripLeading().startsWith("```")) {
                    if (!code.isEmpty()) code.append('\n');
                    code.append(lines[i]);
                    i++;
                }
                if (i < lines.length && lines[i].stripLeading().startsWith("```")) i++;
                String html = (lang == null || lang.isBlank())
                        ? "<pre>" + escapeHtml(code.toString()) + "</pre>"
                        : "<pre><code class=\"language-" + escapeAttr(lang) + "\">" + escapeHtml(code.toString()) + "</code></pre>";
                outLines.add(stash(blockTokens, html));
                continue;
            }

            // 2. Markdown table -> aligned <pre> block
            if (isTableRow(trimmed) && i + 1 < lines.length && TABLE_SEP.matcher(lines[i + 1].trim()).matches()) {
                List<List<String>> rows = new ArrayList<>();
                rows.add(splitTableRow(trimmed));
                i += 2;
                while (i < lines.length && isTableRow(lines[i].stripLeading())) {
                    rows.add(splitTableRow(lines[i].stripLeading()));
                    i++;
                }
                outLines.add(stash(blockTokens, renderTablePre(rows)));
                continue;
            }

            // 3. Blockquotes (> ...), auto-expandable when >= 4 lines or >= 220 chars
            if (trimmed.startsWith(">")) {
                List<String> quoteLines = new ArrayList<>();
                int rawLen = 0;
                while (i < lines.length && lines[i].stripLeading().startsWith(">")) {
                    String q = lines[i].stripLeading().substring(1);
                    if (q.startsWith(" ")) q = q.substring(1);
                    rawLen += q.length();
                    if (q.stripLeading().matches("^[-*+]\\s+.*")) {
                        Matcher bm = BULLET_PAT.matcher(q);
                        if (bm.matches()) {
                            quoteLines.add(" ".repeat(Math.min(bm.group(1).length(), 4))
                                    + "• " + formatInline(bm.group(2), customEmojis));
                            i++;
                            continue;
                        }
                    }
                    quoteLines.add(formatInline(q, customEmojis));
                    i++;
                }
                boolean expandable = quoteLines.size() >= 4 || rawLen >= 220;
                String open = expandable ? "<blockquote expandable>" : "<blockquote>";
                outLines.add(stash(blockTokens, open + String.join("\n", quoteLines) + "</blockquote>"));
                continue;
            }

            // 4. Headings (# .. ####)
            Matcher hm = HEADING_PAT.matcher(trimmed);
            if (hm.matches()) {
                int level = hm.group(1).length();
                String inner = formatInline(hm.group(2).strip(), customEmojis);
                String formatted = switch (level) {
                    case 1 -> "<b><u>" + inner + "</u></b>";
                    case 2 -> "<b>" + inner + "</b>";
                    default -> "<b><i>" + inner + "</i></b>";
                };
                outLines.add(formatted);
                i++;
                continue;
            }

            // 5. Horizontal rule
            if (HR_PAT.matcher(trimmed).matches()) {
                outLines.add("────────────");
                i++;
                continue;
            }

            // 6. Bullet lists
            Matcher bm = BULLET_PAT.matcher(raw);
            if (bm.matches()) {
                String indent = " ".repeat(Math.min(bm.group(1).length(), 4));
                outLines.add(indent + "• " + formatInline(bm.group(2), customEmojis));
                i++;
                continue;
            }

            outLines.add(formatInline(raw, customEmojis));
            i++;
        }

        String joined = String.join("\n", outLines);
        return unstash(joined, blockTokens);
    }

    static String formatInline(String s, Map<String, String> customEmojis) {
        if (s == null || s.isEmpty()) return "";
        List<String> tokens = new ArrayList<>();
        String res = s;

        // 1. Protect explicit <tg-emoji emoji-id="...">emoji</tg-emoji>
        Matcher tgHtml = INLINE_TG_HTML.matcher(res);
        StringBuffer sb1 = new StringBuffer();
        while (tgHtml.find()) {
            String tag = "<tg-emoji emoji-id=\"" + tgHtml.group(1) + "\">" + escapeHtml(tgHtml.group(2)) + "</tg-emoji>";
            tgHtml.appendReplacement(sb1, Matcher.quoteReplacement(stash(tokens, tag)));
        }
        tgHtml.appendTail(sb1);
        res = sb1.toString();

        // 2. Support friendly Markdown / shortcode custom emoji syntax
        Matcher tgMd = INLINE_TG_MD.matcher(res);
        StringBuffer sb2 = new StringBuffer();
        while (tgMd.find()) {
            String id = tgMd.group(2) != null ? tgMd.group(2) : tgMd.group(3);
            String fb = tgMd.group(1) != null ? tgMd.group(1) : tgMd.group(4);
            String tag = "<tg-emoji emoji-id=\"" + id + "\">" + escapeHtml(fb) + "</tg-emoji>";
            tgMd.appendReplacement(sb2, Matcher.quoteReplacement(stash(tokens, tag)));
        }
        tgMd.appendTail(sb2);
        res = sb2.toString();

        // 3. Inline code spans
        Matcher cm = CODE_INLINE.matcher(res);
        StringBuffer sb3 = new StringBuffer();
        while (cm.find()) {
            String codeHtml = "<code>" + escapeHtml(cm.group(1)) + "</code>";
            cm.appendReplacement(sb3, Matcher.quoteReplacement(stash(tokens, codeHtml)));
        }
        cm.appendTail(sb3);
        res = sb3.toString();

        // 4. Markdown links [label](url) — allow http://, https://, tg:// only
        Matcher lm = LINK_MD.matcher(res);
        StringBuffer sb4 = new StringBuffer();
        while (lm.find()) {
            String label = lm.group(1);
            String url = lm.group(2).trim();
            if (isAllowedUrl(url)) {
                String aHtml = "<a href=\"" + escapeAttr(url) + "\">" + applyStyleTags(escapeHtml(label)) + "</a>";
                lm.appendReplacement(sb4, Matcher.quoteReplacement(stash(tokens, aHtml)));
            } else {
                String safeText = applyStyleTags(escapeHtml(label));
                lm.appendReplacement(sb4, Matcher.quoteReplacement(stash(tokens, safeText)));
            }
        }
        lm.appendTail(sb4);
        res = sb4.toString();

        // 5. Escape raw HTML chars on remaining prose, then apply inline emphasis styles
        res = escapeHtmlPreservePlaceholders(res);
        res = applyStyleTags(res);

        // 6. Optionally upgrade configured standard emojis outside protected tokens
        if (customEmojis != null && !customEmojis.isEmpty()) {
            for (var entry : customEmojis.entrySet()) {
                String emoji = entry.getKey();
                String id = entry.getValue();
                if (emoji != null && !emoji.isBlank() && id != null && id.matches("\\d{5,30}")) {
                    String tag = "<tg-emoji emoji-id=\"" + id + "\">" + escapeHtml(emoji) + "</tg-emoji>";
                    res = res.replace(escapeHtml(emoji), stash(tokens, tag));
                }
            }
        }

        return unstash(res, tokens);
    }

    private static String applyStyleTags(String escapedText) {
        String r = escapedText;
        r = BOLD_ITALIC_PAT.matcher(r).replaceAll("<b><i>$1</i></b>");
        r = BOLD_AST_PAT.matcher(r).replaceAll("<b>$1</b>");
        r = BOLD_UND_PAT.matcher(r).replaceAll("<b>$1</b>");
        r = STRIKE_PAT.matcher(r).replaceAll("<s>$1</s>");
        r = UNDERLINE_PAT.matcher(r).replaceAll("<u>$1</u>");
        r = SPOILER_PAT.matcher(r).replaceAll("<tg-spoiler>$1</tg-spoiler>");
        r = ITALIC_AST_PAT.matcher(r).replaceAll("<i>$1</i>");
        r = ITALIC_UND_PAT.matcher(r).replaceAll("<i>$1</i>");
        return r;
    }

    private static boolean isAllowedUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("tg://");
    }

    private static String renderTablePre(List<List<String>> rows) {
        int cols = rows.stream().mapToInt(List::size).max().orElse(0);
        int[] widths = new int[cols];
        for (List<String> row : rows) {
            for (int c = 0; c < row.size(); c++) {
                widths[c] = Math.min(28, Math.max(widths[c], row.get(c).length()));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            for (int c = 0; c < cols; c++) {
                if (c > 0) sb.append(" │ ");
                String cell = c < row.size() ? row.get(c) : "";
                if (cell.length() > widths[c] && widths[c] > 3) cell = cell.substring(0, widths[c] - 1) + "…";
                sb.append(cell).append(" ".repeat(Math.max(0, widths[c] - cell.length())));
            }
            if (r == 0 && rows.size() > 1) {
                sb.append('\n');
                for (int c = 0; c < cols; c++) {
                    if (c > 0) sb.append("─┼─");
                    sb.append("─".repeat(widths[c]));
                }
            }
            if (r + 1 < rows.size()) sb.append('\n');
        }
        return "<pre>" + escapeHtml(sb.toString()) + "</pre>";
    }

    /**
     * Splits Telegram HTML cleanly under {@code maxLen} without breaking tags/entities,
     * closing any still-open formatting tags at chunk end and reopening them on the next chunk.
     */
    static List<String> splitHtml(String html, int maxLen) {
        if (html == null || html.isBlank()) return List.of();
        if (html.length() <= maxLen) return List.of(html);

        List<String> chunks = new ArrayList<>();
        int pos = 0;
        int n = html.length();
        List<TagFrame> openTags = new ArrayList<>();

        while (pos < n) {
            String reopenPrefix = buildReopenPrefix(openTags);
            int budget = Math.max(200, maxLen - reopenPrefix.length() - 64);
            if (pos + budget >= n) {
                chunks.add(reopenPrefix + html.substring(pos));
                break;
            }

            int cut = chooseSafeCut(html, pos, Math.min(n, pos + budget));
            String slice = html.substring(pos, cut);

            List<TagFrame> endStack = new ArrayList<>(openTags);
            updateTagStack(slice, endStack);
            String closeSuffix = buildCloseSuffix(endStack);

            chunks.add(reopenPrefix + slice + closeSuffix);
            openTags = endStack;
            pos = cut;
            while (pos < n && (html.charAt(pos) == '\n' || html.charAt(pos) == ' ')) {
                if (!isInsidePre(openTags) || html.charAt(pos) == '\n') pos++;
                else break;
            }
        }
        return chunks;
    }

    private record TagFrame(String name, String fullOpen) {}

    private static int chooseSafeCut(String s, int start, int limit) {
        // Walk from start..limit tracking safe positions outside <...> and &...;
        int lastNewline = -1;
        int lastSpace = -1;
        int lastSafe = start;
        boolean inTag = false;
        boolean inEntity = false;

        for (int i = start; i < limit; i++) {
            char c = s.charAt(i);
            if (c == '<') { inTag = true; continue; }
            if (c == '>' && inTag) { inTag = false; lastSafe = i + 1; continue; }
            if (inTag) continue;
            if (c == '&') { inEntity = true; continue; }
            if (c == ';' && inEntity) { inEntity = false; lastSafe = i + 1; continue; }
            if (inEntity && (i - lastSafe > 10 || c == ' ' || c == '\n')) inEntity = false;
            if (!inEntity) {
                lastSafe = i + 1;
                if (c == '\n') lastNewline = i;
                else if (c == ' ') lastSpace = i;
            }
        }

        int minPreferred = start + (limit - start) / 2;
        if (lastNewline >= minPreferred) return lastNewline;
        if (lastSpace >= minPreferred) return lastSpace;
        return lastSafe > start ? lastSafe : limit;
    }

    private static void updateTagStack(String fragment, List<TagFrame> stack) {
        int i = 0;
        while (i < fragment.length()) {
            int open = fragment.indexOf('<', i);
            if (open < 0) break;
            int close = fragment.indexOf('>', open + 1);
            if (close < 0) break;
            String rawTag = fragment.substring(open, close + 1);
            String inner = fragment.substring(open + 1, close).trim();
            if (inner.startsWith("/")) {
                String name = inner.substring(1).trim().toLowerCase(Locale.ROOT);
                for (int j = stack.size() - 1; j >= 0; j--) {
                    if (stack.get(j).name().equals(name)) {
                        stack.subList(j, stack.size()).clear();
                        break;
                    }
                }
            } else if (!inner.endsWith("/")) {
                int sp = inner.indexOf(' ');
                String name = (sp > 0 ? inner.substring(0, sp) : inner).toLowerCase(Locale.ROOT);
                stack.add(new TagFrame(name, rawTag));
            }
            i = close + 1;
        }
    }

    private static String buildCloseSuffix(List<TagFrame> stack) {
        if (stack.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = stack.size() - 1; i >= 0; i--) {
            sb.append("</").append(stack.get(i).name()).append('>');
        }
        return sb.toString();
    }

    private static String buildReopenPrefix(List<TagFrame> stack) {
        if (stack.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (TagFrame tf : stack) sb.append(tf.fullOpen());
        return sb.toString();
    }

    private static boolean isInsidePre(List<TagFrame> stack) {
        for (TagFrame tf : stack) if ("pre".equals(tf.name())) return true;
        return false;
    }

    static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    static String escapeAttr(String s) {
        return escapeHtml(s).replace("\"", "&quot;");
    }

    private static String escapeHtmlPreservePlaceholders(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\u0000') {
                int end = s.indexOf('\u0000', i + 1);
                if (end > i) {
                    sb.append(s, i, end + 1);
                    i = end + 1;
                    continue;
                }
            }
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                default -> sb.append(c);
            }
            i++;
        }
        return sb.toString();
    }

    private static String stash(List<String> tokens, String html) {
        int id = tokens.size();
        tokens.add(html);
        return "\u0000" + id + "\u0000";
    }

    private static String unstash(String text, List<String> tokens) {
        String res = text;
        for (int i = tokens.size() - 1; i >= 0; i--) {
            res = res.replace("\u0000" + i + "\u0000", tokens.get(i));
        }
        return res;
    }

    private static boolean isTableRow(String s) {
        return s.startsWith("|") && s.indexOf('|', 1) > 0;
    }

    private static List<String> splitTableRow(String row) {
        String inner = row.trim();
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        String[] parts = inner.split("\\|", -1);
        List<String> cols = new ArrayList<>(parts.length);
        for (String p : parts) cols.add(p.trim());
        return cols;
    }
}
