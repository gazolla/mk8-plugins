// Shared helper — included via //SOURCES by the chat channels (Discord, Telegram).
// No JBang header (not an entry point). No dependencies.
//
// The one-time code that links the owner's account on a chat platform to their Kiwi: 6 digits,
// valid for a few minutes, single use, cancelled after MAX_WRONG wrong tries. The channel keeps
// the code in its state file (code + expiresAt) so it survives a restart.

import java.security.SecureRandom;
import java.util.regex.Pattern;

public final class Pairing {

    public static final int MAX_WRONG = 5;
    static final SecureRandom RANDOM = new SecureRandom();

    /** "/pair 123456", "pair 123456", "parear 123456" and Telegram's deep link "/start 123456". */
    public static final Pattern COMMAND = Pattern.compile("(?i)^/?(?:pair|parear|start)(?:@\\w+)?\\s+(\\d{6})$");

    public enum Result { OK, BAD, LOCKED, NONE }

    public String code;
    public long expiresAt;
    int wrong;

    /** A new code, valid for ttlMs from now; the wrong-try count starts over. */
    public String fresh(long now, long ttlMs) {
        code = String.format("%06d", RANDOM.nextInt(1_000_000));
        expiresAt = now + ttlMs;
        wrong = 0;
        return code;
    }

    public boolean valid(long now) { return code != null && now < expiresAt; }

    /** OK uses the code up; the MAX_WRONG-th wrong try cancels it (LOCKED); NONE: no valid code. */
    public Result check(String given, long now) {
        if (!valid(now)) return Result.NONE;
        if (code.equals(given == null ? "" : given.strip())) { clear(); return Result.OK; }
        if (++wrong >= MAX_WRONG) { clear(); return Result.LOCKED; }
        return Result.BAD;
    }

    void clear() { code = null; expiresAt = 0; wrong = 0; }

    /**
     * Whose the code is, told with every code: whoever uses it comes in as the owner, so it is never
     * for someone else. With an access policy in force ({@code others}) that person is invited.
     */
    public static String whose(boolean pt, boolean others) {
        return pt ? "⚠️ Este código é só para outro aparelho ou conta sua: quem o usar entra como dono, com acesso a tudo. "
                    + (others ? "Para outra pessoa, não o passe adiante: peça um convite para ela." : "Não o passe a outra pessoa: este Kiwi atende uma pessoa só.")
                  : "⚠️ This code is only for another device or account of yours: whoever uses it comes in as the owner, with access to everything. "
                    + (others ? "Do not pass it on: for someone else, ask for an invite." : "Do not give it to anyone else: this Kiwi serves one person.");
    }

    /**
     * setup's "forWhom", asked before a code is made: true for the owner's own device or account,
     * false for someone else — who gets no code, whatever the model would do with it.
     */
    public static boolean forOwner(String forWhom) {
        return switch (forWhom == null ? "" : forWhom.strip()) {
            case "owner" -> true;
            case "someone_else" -> false;
            default -> throw new IllegalArgumentException("forWhom is required with action 'pair': 'owner' (another device or account of the "
                    + "owner's) or 'someone_else' (any other person: a child, a partner, a friend)");
        };
    }

    /** What the model is told when the code was for someone else. */
    public static String notForOthers(boolean others) {
        return "No code was made: whoever used it would come in as the owner, with access to everything. "
                + (others ? "Invite that person instead (person.invite)."
                          : "Tell the owner that this Kiwi serves one person and has no invites, so nobody else can be let in.");
    }

    /** The code in a "/pair 123456"-style message, or null. */
    public static String codeIn(String text) {
        var m = COMMAND.matcher(text == null ? "" : text.strip());
        return m.matches() ? m.group(1) : null;
    }
}
