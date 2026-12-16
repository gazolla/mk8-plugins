// Shared helper for ConsolePlugin — included via //SOURCES ConsoleTheme.java.
// No JBang header (not an entry point). Depends on org.aesh:aesh:3.19.3.

import org.aesh.terminal.Connection;
import org.aesh.terminal.TerminalFeatures;
import org.aesh.terminal.detect.TerminalTheme;
import org.aesh.terminal.utils.ColorDepth;

import java.util.*;
import java.util.regex.Pattern;

/**
 * ConsoleTheme — adaptive ANSI palette, OSC 8 hyperlinks, and layout helpers for Kiwi Console.
 * Respects NO_COLOR, ColorDepth, and live LIGHT/DARK terminal theme detection.
 */
final class ConsoleTheme {

    enum ThemeMode { AUTO, DARK, LIGHT }

    enum Tone { ACCENT, OK, WARN, ERR, AGENT, TOOL, MUTED, CODE }

    private static final String RESET = "\u001b[0m";
    private static final Pattern ANSI_ESC = Pattern.compile("\u001b\\[[0-9;]*[A-Za-z]|\u001b\\]8;;[^\u0007]*\u0007");

    volatile ThemeMode mode = ThemeMode.AUTO;
    volatile TerminalTheme detected = TerminalTheme.DARK;
    volatile boolean colorEnabled = true;
    volatile boolean trueColor = false;
    volatile boolean hyperlinks = false;

    void configure(Connection conn) {
        String noColor = System.getenv("NO_COLOR");
        boolean disabled = noColor != null && !noColor.isBlank();
        if (conn == null || !conn.supportsAnsi() || disabled) {
            colorEnabled = false;
            trueColor = false;
            hyperlinks = false;
            return;
        }
        colorEnabled = true;
        try {
            TerminalFeatures tf = conn.terminal();
            ColorDepth depth = tf.colorDepth();
            trueColor = depth != null && depth.supportsTrueColor();
            colorEnabled = depth == null || depth.supportsColor();
            hyperlinks = tf.supportsHyperlinks();
        } catch (Throwable ignored) {
            String ct = System.getenv("COLORTERM");
            trueColor = "truecolor".equalsIgnoreCase(ct) || "24bit".equalsIgnoreCase(ct);
        }
    }

    void probeThemeAsync(Connection conn) {
        if (conn == null || !colorEnabled) return;
        try {
            TerminalFeatures tf = conn.terminal();
            TerminalTheme probed = tf.queryThemeMode(150);
            if (probed != null && probed != TerminalTheme.UNKNOWN) {
                detected = probed;
            }
            tf.enableThemeChangeNotification(t -> {
                if (t != null && t != TerminalTheme.UNKNOWN) detected = t;
            });
        } catch (Throwable ignored) {}
    }

    boolean isDark() {
        return switch (mode) {
            case DARK -> true;
            case LIGHT -> false;
            case AUTO -> detected != TerminalTheme.LIGHT;
        };
    }

    String fg(Tone tone, String text) {
        if (!colorEnabled || text == null || text.isEmpty()) return text == null ? "" : text;
        return fgSeq(tone) + text + RESET;
    }

    String fgSeq(Tone tone) {
        if (!colorEnabled) return "";
        boolean dark = isDark();
        if (trueColor) {
            return switch (tone) {
                case ACCENT -> dark ? "\u001b[38;2;96;165;250m"  : "\u001b[38;2;37;99;235m";
                case OK     -> dark ? "\u001b[38;2;52;211;153m"  : "\u001b[38;2;5;150;105m";
                case WARN   -> dark ? "\u001b[38;2;251;191;36m"  : "\u001b[38;2;217;119;6m";
                case ERR    -> dark ? "\u001b[38;2;248;113;113m" : "\u001b[38;2;220;38;38m";
                case AGENT  -> dark ? "\u001b[38;2;167;139;250m" : "\u001b[38;2;124;58;237m";
                case TOOL   -> dark ? "\u001b[38;2;56;189;248m"  : "\u001b[38;2;2;132;199m";
                case MUTED  -> dark ? "\u001b[38;2;148;163;184m" : "\u001b[38;2;100;116;139m";
                case CODE   -> dark ? "\u001b[38;2;226;232;240m" : "\u001b[38;2;30;41;59m";
            };
        }
        return switch (tone) {
            case ACCENT -> "\u001b[94m";
            case OK     -> dark ? "\u001b[92m" : "\u001b[32m";
            case WARN   -> dark ? "\u001b[93m" : "\u001b[33m";
            case ERR    -> dark ? "\u001b[91m" : "\u001b[31m";
            case AGENT  -> dark ? "\u001b[95m" : "\u001b[35m";
            case TOOL   -> dark ? "\u001b[96m" : "\u001b[36m";
            case MUTED  -> dark ? "\u001b[90m" : "\u001b[37m";
            case CODE   -> dark ? "\u001b[97m" : "\u001b[30m";
        };
    }

    String bold(String text)   { return colorEnabled ? "\u001b[1m" + text + RESET : text; }
    String dim(String text)    { return colorEnabled ? "\u001b[2m" + text + RESET : text; }
    String italic(String text) { return colorEnabled ? "\u001b[3m" + text + RESET : text; }

    String accent(String s) { return fg(Tone.ACCENT, s); }
    String ok(String s)     { return fg(Tone.OK, s); }
    String warn(String s)   { return fg(Tone.WARN, s); }
    String err(String s)    { return fg(Tone.ERR, s); }
    String agent(String s)  { return fg(Tone.AGENT, s); }
    String tool(String s)   { return fg(Tone.TOOL, s); }
    String muted(String s)  { return fg(Tone.MUTED, s); }

    String code(String text) {
        if (!colorEnabled) return "`" + text + "`";
        String bg = isDark() ? "\u001b[48;2;30;41;59m" : "\u001b[48;2;226;232;240m";
        return (trueColor ? bg : "\u001b[7m") + fgSeq(Tone.CODE) + " " + text + " " + RESET;
    }

    String badge(Tone tone, String label) {
        if (!colorEnabled) return "[" + label + "]";
        return fg(tone, bold("[" + label + "]"));
    }

    String ghostOn()  { return colorEnabled ? (trueColor ? "\u001b[38;2;100;116;139m" : "\u001b[90m") : ""; }
    String ghostOff() { return colorEnabled ? RESET : ""; }

    String statusLineStyle(String text, int width) {
        // Æsh Readline computes status-line row count via String.length(), so wide/emoji glyphs
        // (e.g. ⏳, 2 terminal columns, length 1) or writing into the exact last column cause
        // auto-wrap and duplicate status lines on every spinner tick. Keep strictly single-width
        // glyphs and cap at width - 1 columns.
        int safeW = Math.max(20, width - 1);
        String clean = singleWidthOnly(text);
        String padded = padRightVisible(truncateVisible(clean, safeW), safeW);
        if (!colorEnabled) return padded;
        if (trueColor) {
            return (isDark() ? "\u001b[48;2;24;32;48m\u001b[38;2;203;213;225m"
                             : "\u001b[48;2;226;232;240m\u001b[38;2;30;41;59m")
                    + padded + RESET;
        }
        return "\u001b[7m" + padded + RESET;
    }

    /** Strips wide/emoji/zero-width glyphs so Java char length matches terminal column width (1:1). */
    static String singleWidthOnly(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (isNonSingleWidth(cp)) continue;
            if (cp == ' ' && out.length() > 0 && out.charAt(out.length() - 1) == ' '
                    && out.length() >= 2 && out.charAt(out.length() - 2) == ' ') continue;
            out.appendCodePoint(cp);
        }
        return out.toString().replace("  |   ", "  |  ").replaceAll("(?<=\\p{InBraillePatterns}) {2,}", " ");
    }

    private static boolean isNonSingleWidth(int cp) {
        return cp > 0xFFFF
                || cp == 0x200D
                || (cp >= 0xFE00 && cp <= 0xFE0F)
                || (cp >= 0x2300 && cp <= 0x23FF)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2B00 && cp <= 0x2BFF)
                || (cp >= 0x1100 && cp <= 0x115F)
                || (cp >= 0x2E80 && cp <= 0xA4CF)
                || (cp >= 0xAC00 && cp <= 0xD7A3)
                || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0xFF00 && cp <= 0xFF60)
                || (cp >= 0xFFE0 && cp <= 0xFFE6);
    }

    String link(String label, String url) {
        String safeLabel = sanitize(label, false);
        String safeUrl = sanitize(url, false).trim();
        boolean allowedScheme = safeUrl.regionMatches(true, 0, "https://", 0, 8)
                || safeUrl.regionMatches(true, 0, "http://", 0, 7)
                || safeUrl.regionMatches(true, 0, "file://", 0, 7);
        if (hyperlinks && !safeUrl.isBlank() && allowedScheme) {
            return "\u001b]8;;" + safeUrl + "\u0007" + accent(safeLabel) + "\u001b]8;;\u0007";
        }
        return safeLabel.equals(safeUrl) || safeUrl.isBlank()
                ? accent(safeLabel)
                : accent(safeLabel) + muted(" (" + safeUrl + ")");
    }

    String box(String title, List<String> lines, int termWidth) {
        int maxInner = Math.max(36, Math.min(termWidth - 4, 110));
        int contentW = Math.min(maxInner, Math.max(visibleLength(title) + 2,
                lines.stream().mapToInt(ConsoleTheme::visibleLength).max().orElse(20)));
        StringBuilder sb = new StringBuilder();
        String head = title == null || title.isBlank()
                ? "─".repeat(contentW + 2)
                : "─ " + bold(title) + " " + "─".repeat(Math.max(1, contentW - visibleLength(title) - 1));
        sb.append(muted("╭")).append(head).append(muted("╮\n"));
        for (String line : lines) {
            String trimmed = truncateVisible(line, contentW);
            sb.append(muted("│ ")).append(padRightVisible(trimmed, contentW)).append(muted(" │\n"));
        }
        sb.append(muted("╰" + "─".repeat(contentW + 2) + "╯"));
        return sb.toString();
    }

    String table(List<String> headers, List<List<String>> rows, int termWidth) {
        int cols = headers.size();
        int[] widths = new int[cols];
        for (int c = 0; c < cols; c++) widths[c] = visibleLength(headers.get(c));
        for (List<String> r : rows) {
            for (int c = 0; c < Math.min(cols, r.size()); c++) {
                widths[c] = Math.max(widths[c], visibleLength(r.get(c)));
            }
        }
        int totalW = Arrays.stream(widths).sum() + (cols - 1) * 3;
        if (totalW > termWidth - 4 && cols > 1) {
            int excess = totalW - (termWidth - 4);
            widths[cols - 1] = Math.max(12, widths[cols - 1] - excess);
        }

        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < cols; c++) {
            if (c > 0) sb.append(muted(" │ "));
            sb.append(bold(padRightVisible(truncateVisible(headers.get(c), widths[c]), widths[c])));
        }
        sb.append('\n');
        for (int c = 0; c < cols; c++) {
            if (c > 0) sb.append(muted("─┼─"));
            sb.append(muted("─".repeat(widths[c])));
        }
        sb.append('\n');
        for (List<String> r : rows) {
            for (int c = 0; c < cols; c++) {
                if (c > 0) sb.append(muted(" │ "));
                String cell = c < r.size() ? r.get(c) : "";
                sb.append(padRightVisible(truncateVisible(cell, widths[c]), widths[c]));
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    static String sanitize(String s, boolean allowNewlines) {
        return SafePath.stripControlChars(s, allowNewlines);
    }

    static String stripAnsi(String s) {
        return s == null ? "" : ANSI_ESC.matcher(s).replaceAll("");
    }

    static int visibleLength(String s) {
        return stripAnsi(s).length();
    }

    static String padRightVisible(String s, int targetWidth) {
        int len = visibleLength(s);
        return len >= targetWidth ? s : s + " ".repeat(targetWidth - len);
    }

    static String truncateVisible(String s, int maxVisible) {
        if (s == null) return "";
        if (visibleLength(s) <= maxVisible) return s;
        StringBuilder out = new StringBuilder();
        int vis = 0, i = 0;
        while (i < s.length() && vis < Math.max(1, maxVisible - 1)) {
            char ch = s.charAt(i);
            if (ch == '\u001b') {
                int end = s.indexOf('m', i);
                if (end > i && s.charAt(i + 1) == '[') {
                    out.append(s, i, end + 1);
                    i = end + 1;
                    continue;
                }
                int bel = s.indexOf('\u0007', i);
                if (bel > i && s.charAt(i + 1) == ']') {
                    out.append(s, i, bel + 1);
                    i = bel + 1;
                    continue;
                }
            }
            out.append(ch);
            vis++;
            i++;
        }
        return out + "…" + (s.contains("\u001b[") ? RESET : "");
    }
}
