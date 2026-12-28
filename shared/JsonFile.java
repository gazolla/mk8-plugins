// Shared by the tools that write or read a .json a model wrote (//SOURCES ../../helpers/JsonFile.java). No JBang header.

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.Locale;

/**
 * JsonFile — a .json file holds one standard JSON value and nothing around it.
 *
 * What a model writes may carry more (the numbers it printed before a chart, a code fence). When one
 * whole JSON is there and the rest is plain text, only the JSON is kept, and the author is told what was
 * left out. Broken JSON, or more than one, has no single reading: it is never guessed, only told.
 */
final class JsonFile {

    /** What to write, and what to tell the author ({@code note}; empty: nothing changed, nothing wrong). */
    record Checked(String text, String note) {}

    private static final JsonMapper M = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int SHOWN = 60;

    private JsonFile() {}

    /** {@code text} as it should be written to the file {@code name}; only a .json is looked at. */
    static Checked check(String name, String text) {
        if (!name.toLowerCase(Locale.ROOT).endsWith(".json") || text.isBlank()) return new Checked(text, "");
        String problem = invalid(text);
        if (problem == null) return new Checked(text, "");
        int[] at = only(text);
        if (at == null) return new Checked(text, "It was written as it came, but it is not valid JSON: " + problem + ". Correct it and write it again.");
        return new Checked(text.substring(at[0], at[1]), "Only the JSON was written; the text outside it was left out: " + outside(text, at) + ".");
    }

    /** Why {@code text} is not one JSON value, for its author; empty when it is. */
    static String problem(String text) {
        String problem = invalid(text);
        int[] at = problem == null ? null : only(text);
        return problem == null ? "" : at == null ? problem : "there is text outside the JSON: " + outside(text, at);
    }

    /** Null when the whole text is one JSON value. */
    private static String invalid(String text) {
        try {
            return M.readTree(text).isMissingNode() ? "it is empty" : null;
        } catch (JsonProcessingException e) {
            int start = bracket(text, 0);
            if (start < 0) return "there is no JSON object or list in it";
            try {
                int end = end(text, start);
                return bracket(text, end) >= 0 && plain(text.substring(0, start)) ? after(text, end) : told(text, 0, e);
            } catch (JsonProcessingException inside) {               // the text before is not the problem: its own place is
                return told(text, start, inside);
            }
        }
    }

    private static String after(String text, int end) {
        try {
            end(text, bracket(text, end));
            return "there is more than one JSON in it";
        } catch (JsonProcessingException e) {
            return told(text, bracket(text, end), e);
        }
    }

    /** Where the only JSON is, when all around it is plain text; null otherwise. */
    private static int[] only(String text) {
        int start = bracket(text, 0);
        if (start < 0) return null;
        try {
            int end = end(text, start);
            return plain(text.substring(0, start)) && plain(text.substring(end)) ? new int[]{start, end} : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** No sign of JSON: a bracket or a quote outside may be a piece of a broken one. */
    private static boolean plain(String s) { return bracket(s, 0) < 0 && s.indexOf('"') < 0 && s.indexOf('}') < 0 && s.indexOf(']') < 0; }

    private static int bracket(String s, int from) {
        for (int i = from; i < s.length(); i++) if (s.charAt(i) == '{' || s.charAt(i) == '[') return i;
        return -1;
    }

    /** Where the object or list that starts at {@code start} ends. */
    private static int end(String text, int start) throws JsonProcessingException {
        try (JsonParser p = M.createParser(text.substring(start))) {
            p.nextToken();
            p.skipChildren();
            if (p.currentToken() == null) throw new JsonEOFException(p, null, "ends before it is closed");
            return start + (int) p.currentLocation().getCharOffset();
        } catch (JsonProcessingException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);               // a text in memory: does not happen
        }
    }

    private static String told(String text, int from, JsonProcessingException e) {
        int at = e.getLocation() == null ? from : (int) Math.clamp(from + e.getLocation().getCharOffset(), 0, text.length());
        if (e instanceof JsonEOFException || at >= text.stripTrailing().length()) return "it ends before it is closed";
        long line = text.substring(0, at).chars().filter(c -> c == '\n').count() + 1;
        return "line " + line + ", near «" + shown(text.substring(Math.max(0, at - SHOWN / 2), Math.min(text.length(), at + SHOWN / 4))) + "»: " + e.getOriginalMessage();
    }

    private static String outside(String text, int[] at) {
        String before = shown(text.substring(0, at[0])), after = shown(text.substring(at[1]));
        return "«" + before + (before.isEmpty() || after.isEmpty() ? "" : " … ") + after + "»";
    }

    private static String shown(String s) {
        String one = s.strip().replaceAll("\\s+", " ");
        return one.length() <= SHOWN ? one : one.substring(0, SHOWN) + "…";
    }
}
