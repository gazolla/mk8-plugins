// Shared helper — what a text is about, by its words (the lessons of context, the skills of skill-library).
// No JBang header (not an entry point). Depends on nothing.

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Words are compared without accents or case, 4+ letters, one a prefix of the other ("grafico" ~ "graficos"). */
public final class Words {

    private Words() {}

    /** Words too common to say what a task or a lesson is about. */
    static final Set<String> COMMON = Set.of("para", "como", "com", "sobre", "quando", "isso", "esse", "essa",
            "este", "esta", "pelo", "pela", "mais", "porque", "fazer", "quero", "preciso", "favor", "with", "that",
            "this", "from", "when", "what", "then", "have", "please", "tool", "tools", "agent", "worked", "failed");

    /** Accents dropped, lower case, anything but letters and digits → "-". */
    static String slug(String s) {
        String n = java.text.Normalizer.normalize(s == null ? "" : s.strip(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        return n.replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }

    static boolean matches(String w, Set<String> task) {
        return task.stream().anyMatch(t -> t.startsWith(w) || w.startsWith(t));
    }

    static Set<String> of(String s) {
        Set<String> w = new HashSet<>();
        for (String t : slug(s).split("-")) if (t.length() >= 4 && !COMMON.contains(t)) w.add(t);
        return w;
    }
}
