// Shared helper for ConsolePlugin — included via //SOURCES MarkdownAnsi.java.
// No JBang header (not an entry point).

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MarkdownAnsi — lightweight Markdown-to-ANSI renderer adapted to terminal width and ConsoleTheme.
 * Formats headings, lists, blockquotes, framed fenced code blocks, aligned tables, inline emphasis,
 * inline code spans, and clickable OSC 8 links.
 */
final class MarkdownAnsi {

    private static final Pattern LINK_PAT   = Pattern.compile("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)");
    private static final Pattern CODE_PAT   = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD_PAT   = Pattern.compile("\\*\\*([^*]+)\\*\\*");
    private static final Pattern ITALIC_PAT = Pattern.compile("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)");

    private MarkdownAnsi() {}

    static String render(String md, ConsoleTheme theme, int termWidth) {
        if (md == null || md.isBlank()) return "";
        String cleanMd = ConsoleTheme.sanitize(md, true);
        String[] lines = cleanMd.replace("\r\n", "\n").split("\n", -1);
        List<String> out = new ArrayList<>();

        boolean inCode = false;
        String codeLang = "";
        List<String> codeLines = new ArrayList<>();

        int i = 0;
        while (i < lines.length) {
            String raw = lines[i];
            String trimmed = raw.stripLeading();

            if (trimmed.startsWith("```")) {
                if (!inCode) {
                    inCode = true;
                    codeLang = trimmed.substring(3).trim();
                    codeLines.clear();
                } else {
                    inCode = false;
                    out.add(renderCodeBlock(codeLang, codeLines, theme, termWidth));
                }
                i++;
                continue;
            }

            if (inCode) {
                codeLines.add(raw);
                i++;
                continue;
            }

            // Markdown table block
            if (isTableRow(trimmed) && i + 1 < lines.length && isTableSeparator(lines[i + 1].trim())) {
                List<String> headers = splitTableRow(trimmed);
                List<List<String>> rows = new ArrayList<>();
                i += 2;
                while (i < lines.length && isTableRow(lines[i].stripLeading())) {
                    List<String> cells = splitTableRow(lines[i].stripLeading());
                    List<String> styled = new ArrayList<>(cells.size());
                    for (String c : cells) styled.add(formatInline(c, theme));
                    rows.add(styled);
                    i++;
                }
                out.add(theme.table(headers, rows, termWidth));
                continue;
            }

            if (trimmed.startsWith("### ")) {
                out.add(theme.accent(theme.bold("▪ " + trimmed.substring(4))));
            } else if (trimmed.startsWith("## ")) {
                out.add(theme.accent(theme.bold(trimmed.substring(3))));
            } else if (trimmed.startsWith("# ")) {
                out.add(theme.agent(theme.bold(trimmed.substring(2))));
            } else if (trimmed.matches("^[-*_]{3,}\\s*$")) {
                out.add(theme.muted("─".repeat(Math.max(20, Math.min(60, termWidth - 8)))));
            } else if (trimmed.startsWith("> ")) {
                out.add(theme.accent("│ ") + theme.italic(formatInline(trimmed.substring(2), theme)));
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                int indent = raw.length() - trimmed.length();
                out.add(" ".repeat(Math.min(indent, 6)) + theme.ok("• ") + formatInline(trimmed.substring(2), theme));
            } else {
                out.add(formatInline(raw, theme));
            }
            i++;
        }

        if (inCode && !codeLines.isEmpty()) {
            out.add(renderCodeBlock(codeLang, codeLines, theme, termWidth));
        }
        return String.join("\n", out);
    }

    private static String renderCodeBlock(String lang, List<String> lines, ConsoleTheme theme, int termWidth) {
        String title = (lang == null || lang.isBlank()) ? "code" : lang;
        List<String> styled = new ArrayList<>(lines.size());
        for (String l : lines) styled.add(theme.fg(ConsoleTheme.Tone.CODE, l));
        if (styled.isEmpty()) styled.add("");
        return theme.box(title, styled, termWidth);
    }

    static String formatInline(String s, ConsoleTheme theme) {
        if (s == null || s.isEmpty()) return "";
        // Stash inline code spans so emphasis regexes don't mangle characters inside code
        List<String> tokens = new ArrayList<>();
        Matcher cm = CODE_PAT.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (cm.find()) {
            int id = tokens.size();
            tokens.add(theme.code(cm.group(1)));
            cm.appendReplacement(sb, Matcher.quoteReplacement("\u0000" + id + "\u0000"));
        }
        cm.appendTail(sb);
        String res = sb.toString();

        Matcher lm = LINK_PAT.matcher(res);
        StringBuffer lsb = new StringBuffer();
        while (lm.find()) {
            String linkStr = theme.link(lm.group(1), lm.group(2));
            lm.appendReplacement(lsb, Matcher.quoteReplacement(linkStr));
        }
        lm.appendTail(lsb);
        res = lsb.toString();

        Matcher bm = BOLD_PAT.matcher(res);
        StringBuffer bsb = new StringBuffer();
        while (bm.find()) {
            bm.appendReplacement(bsb, Matcher.quoteReplacement(theme.bold(bm.group(1))));
        }
        bm.appendTail(bsb);
        res = bsb.toString();

        Matcher im = ITALIC_PAT.matcher(res);
        StringBuffer isb = new StringBuffer();
        while (im.find()) {
            im.appendReplacement(isb, Matcher.quoteReplacement(theme.italic(im.group(1))));
        }
        im.appendTail(isb);
        res = isb.toString();

        for (int i = 0; i < tokens.size(); i++) {
            res = res.replace("\u0000" + i + "\u0000", tokens.get(i));
        }
        return res;
    }

    private static boolean isTableRow(String s) {
        return s.startsWith("|") && s.indexOf('|', 1) > 0;
    }

    private static boolean isTableSeparator(String s) {
        return s.matches("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?$");
    }

    private static List<String> splitTableRow(String row) {
        String inner = row.trim();
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        String[] parts = inner.split("\\|", -1);
        List<String> list = new ArrayList<>(parts.length);
        for (String p : parts) list.add(p.trim());
        return list;
    }
}
