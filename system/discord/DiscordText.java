// Part of the Discord channel plugin — no JBang header (included via //SOURCES by DiscordPlugin).
//
// Everything about how text looks on Discord, as pure functions (tested in tests/DiscordTests.java):
// Markdown tables wrapped as code (Discord renders no tables), messages split at 2000 chars without
// breaking a code block, the animated status line, notice colors, and the plugin's own phrases in
// the owner's language (pt or en).

import java.util.*;

final class DiscordText {

    private DiscordText() {}

    static final int MAX_CONTENT = 2000;

    /** Braille spinner: one frame per edit of the status line. */
    static final String[] SPINNER = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};

    /** Discord's blurple, and the colors of a notice by its leading icon. */
    static final int BLURPLE = 0x5865F2, GREEN = 0x57F287, YELLOW = 0xFEE75C, RED = 0xED4245, ORANGE = 0xF0B232, BLUE = 0x3498DB;

    // ── Markdown → Discord ────────────────────────────────────────────────────

    /** An answer as Discord shows it best: tables (which Discord does not render) kept aligned in a code block. */
    static String forDiscord(String markdown) {
        if (markdown == null) return "";
        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (l.stripLeading().startsWith("```")) inFence = !inFence;
            if (!inFence && isTableRow(l) && i + 1 < lines.length && isTableRule(lines[i + 1])) {
                List<String> table = new ArrayList<>();
                while (i < lines.length && isTableRow(lines[i])) table.add(lines[i++]);
                i--;
                out.append("```\n").append(alignTable(table)).append("```\n");
                continue;
            }
            out.append(l);
            if (i < lines.length - 1) out.append('\n');
        }
        return out.toString();
    }

    static boolean isTableRow(String l) { String s = l.strip(); return s.startsWith("|") && s.length() > 1; }

    static boolean isTableRule(String l) { return l.strip().matches("\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?"); }

    /** The table's cells padded to a common width (the rule line becomes dashes). */
    static String alignTable(List<String> rows) {
        List<List<String>> cells = new ArrayList<>();
        int cols = 0;
        for (String r : rows) {
            String s = r.strip();
            if (s.startsWith("|")) s = s.substring(1);
            if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
            List<String> c = new ArrayList<>();
            for (String x : s.split("\\|", -1)) c.add(x.strip().replace("**", ""));
            cols = Math.max(cols, c.size());
            cells.add(c);
        }
        int[] w = new int[cols];
        for (int r = 0; r < cells.size(); r++) {
            if (r == 1 && isTableRule(rows.get(1))) continue;
            for (int c = 0; c < cells.get(r).size(); c++) w[c] = Math.max(w[c], cells.get(r).get(c).length());
        }
        StringBuilder out = new StringBuilder();
        for (int r = 0; r < cells.size(); r++) {
            boolean rule = r == 1 && isTableRule(rows.get(1));
            for (int c = 0; c < cols; c++) {
                String v = c < cells.get(r).size() ? cells.get(r).get(c) : "";
                out.append(c == 0 ? "" : " │ ").append(rule ? "─".repeat(w[c]) : v + " ".repeat(w[c] - v.length()));
            }
            out.append('\n');
        }
        return out.toString();
    }

    /**
     * Splits a message into parts of at most {@code max} chars, at a line (else a space) break; a
     * code block cut in two is closed at the end of one part and reopened, same language, in the next.
     */
    static List<String> split(String text, int max) {
        List<String> parts = new ArrayList<>();
        if (text == null || text.isBlank()) return parts;
        String rest = text.strip();
        String reopen = "";                                   // "```lang\n" when a part starts inside a block
        while (!rest.isEmpty()) {
            String body = reopen + rest;
            if (body.length() <= max) { parts.add(body); break; }
            int room = max - 4;                               // keep room for a closing "\n```"
            int cut = body.lastIndexOf('\n', room);
            if (cut < room / 2) cut = body.lastIndexOf(' ', room);
            if (cut <= reopen.length()) cut = room;
            String part = body.substring(0, cut);
            String fence = openFence(part);
            if (fence != null) { part = part.stripTrailing() + "\n```"; reopen = fence + "\n"; }
            else reopen = "";
            parts.add(part.stripTrailing());
            rest = body.substring(cut).strip();
            if (rest.isEmpty()) break;
        }
        return parts;
    }

    /** The opening line ("```java") of a code block left open at the end of {@code text}, or null. */
    static String openFence(String text) {
        String open = null;
        for (String l : text.split("\n")) {
            String s = l.strip();
            if (s.startsWith("```")) open = open == null ? s : null;
        }
        return open;
    }

    // ── Animation ─────────────────────────────────────────────────────────────

    /** The status line while a request runs: spinner frame, the agent's status, elapsed time. */
    static String statusLine(String status, long elapsedMs, int frame) {
        String s = status == null || status.isBlank() ? "" : status.strip();
        if (s.startsWith("⏳")) s = s.substring(s.offsetByCodePoints(0, 1)).strip();
        if (s.isEmpty()) s = phrase("thinking");
        long sec = elapsedMs / 1000;
        String time = sec < 60 ? sec + "s" : (sec / 60) + "m" + String.format("%02d", sec % 60) + "s";
        return SPINNER[Math.floorMod(frame, SPINNER.length)] + " *" + s + "*\n-# " + time;
    }

    /** A three-step progress bar (onboarding card): ▰▰▱ */
    static String bar(int done, int total) {
        return "▰".repeat(Math.max(0, Math.min(done, total))) + "▱".repeat(Math.max(0, total - done));
    }

    /** A notice's color from its leading icon. */
    static int colorOf(String text) {
        String t = text == null ? "" : text.stripLeading();
        if (t.startsWith("⚠") || t.startsWith("🟠")) return ORANGE;
        if (t.startsWith("❌") || t.startsWith("🛑") || t.startsWith("🔴")) return RED;
        if (t.startsWith("✅") || t.startsWith("🎉") || t.startsWith("🟢")) return GREEN;
        if (t.startsWith("🔔") || t.startsWith("⏰") || t.startsWith("📌")) return YELLOW;
        if (t.startsWith("📧") || t.startsWith("📬") || t.startsWith("💬")) return BLUE;
        return BLURPLE;
    }

    /** Removes the bot's mention ("<@123>" or "<@!123>") from a message addressed to it. */
    static String withoutMention(String content, String botId) {
        if (content == null) return "";
        return content.replaceAll("<@!?" + java.util.regex.Pattern.quote(botId) + ">", " ").strip();
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }

    // ── The plugin's own phrases (the assistant answers in the user's language by itself) ──────

    static volatile String language = Locale.getDefault().getLanguage().equals("pt") ? "pt" : "en";

    static final Map<String, String[]> PHRASES = Map.ofEntries(
        Map.entry("thinking",      new String[]{"Pensando…", "Thinking…"}),
        Map.entry("stranger",      new String[]{"👋 Oi! Eu sou o assistente pessoal de outra pessoa e só converso com o meu dono.",
                                                "👋 Hi! I am someone's personal assistant and only talk to my owner."}),
        Map.entry("paired",        new String[]{"Conta vinculada", "Account linked"}),
        Map.entry("connecting",    new String[]{"Conectando ao Kiwi…", "Connecting to Kiwi…"}),
        Map.entry("ready",         new String[]{"Tudo pronto! Pode falar comigo aqui. 🎉", "All set! Talk to me here. 🎉"}),
        Map.entry("welcome",       new String[]{"Bem-vindo ao Kiwi no Discord", "Welcome to Kiwi on Discord"}),
        Map.entry("tips",          new String[]{"• Mande mensagens aqui na DM — ou me mencione num canal do servidor\n• `/ask` funciona em qualquer canal onde eu esteja\n• Arquivos, imagens e áudios também valem\n• `/reset` começa uma conversa nova",
                                                "• Send messages here in DM — or mention me in a server channel\n• `/ask` works in any channel I am in\n• Files, images and voice messages work too\n• `/reset` starts a new conversation"}),
        Map.entry("badCode",       new String[]{"❌ Código inválido ou vencido. Peça um novo ao Kiwi (\"conectar o Discord\").",
                                                "❌ Invalid or expired code. Ask Kiwi for a new one (\"connect Discord\")."}),
        Map.entry("locked",        new String[]{"🔒 Muitas tentativas erradas: o código foi cancelado. Peça um novo ao Kiwi.",
                                                "🔒 Too many wrong attempts: the code was cancelled. Ask Kiwi for a new one."}),
        Map.entry("notAllowed",    new String[]{"🔒 Só o dono deste Kiwi pode usar isto.", "🔒 Only this Kiwi's owner can use this."}),
        Map.entry("secretButton",  new String[]{"Digitar com segurança", "Type it securely"}),
        Map.entry("secretTitle",   new String[]{"Segredo para o cofre do Kiwi", "Secret for Kiwi's vault"}),
        Map.entry("secretSaved",   new String[]{"🔐 Guardado no cofre — não apareceu no chat.", "🔐 Stored in the vault — it never showed in the chat."}),
        Map.entry("secretDm",      new String[]{"⚠️ Não consigo apagar mensagens numa DM: apague você a mensagem com o segredo. Da próxima vez use o botão 🔐.",
                                                "⚠️ I cannot delete messages in a DM: please delete the message with the secret. Next time use the 🔐 button."}),
        Map.entry("newSession",    new String[]{"🔄 Conversa nova", "🔄 New conversation"}),
        Map.entry("asked",         new String[]{"💬", "💬"}),
        Map.entry("tooBig",        new String[]{"📎 %s é grande demais para o Discord (%d MB). Está em `%s`.",
                                                "📎 %s is too large for Discord (%d MB). It is at `%s`."}),
        Map.entry("files",         new String[]{"[Arquivos que enviei, salvos no workspace: %s]", "[Files I sent, saved in the workspace: %s]"}),
        Map.entry("helpTitle",     new String[]{"Kiwi no Discord", "Kiwi on Discord"})
    );

    static String phrase(String key) {
        String[] p = PHRASES.get(key);
        if (p == null) return key;
        return "pt".equals(language) ? p[0] : p[1];
    }
}
