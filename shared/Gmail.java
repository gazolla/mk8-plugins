// Shared helper — included via //SOURCES by the Kiwi plugins that use the owner's Gmail
// (tools/gmail, system/gmail-watch). No JBang header (not an entry point). Depends on
// KernelEvent, SecretClient, jakarta.mail + gimap and jsoup (the including plugin's //DEPS).
//
// What both need, written once: the account from the vault, an IMAP connection with Gmail's
// extensions, the special-use folders by attribute (localized names), the readable text of a
// message, and "was this written by a person?".
//DEPS com.sun.mail:jakarta.mail:2.0.1
//DEPS com.sun.mail:gimap:2.0.1
//DEPS org.jsoup:jsoup:1.17.2
//SOURCES SecretClient.java

import com.sun.mail.imap.IMAPFolder;
import jakarta.mail.*;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jsoup.Jsoup;

public final class Gmail {

    /** The vault keys: the same pair as the email-sender tool, so one app password serves all. */
    public static final String KEY_USER = "EMAIL_SMTP_USERNAME", KEY_PASS = "EMAIL_SMTP_PASSWORD";

    private Gmail() {}

    public record Account(String address, String password) {}

    /** The account from the vault, read on every call (a corrected secret counts at once). */
    public static Account account() { return account(null); }

    /**
     * The account of the conversation {@code sessionId} (null: none — the owner's, as before): the
     * vault gives the asking person's own address and app password, never another person's.
     */
    public static Account account(String sessionId) {
        String user = SecretClient.resolve(KEY_USER, sessionId), pass = SecretClient.resolve(KEY_PASS, sessionId);
        if (user == null || user.isBlank())
            throw new IllegalStateException("secret " + KEY_USER + " is not set: ask the owner for their Gmail address (vault)");
        if (pass == null || pass.isBlank())
            throw new IllegalStateException("secret " + KEY_PASS + " is not set: ask the owner for a Google app password "
                    + "(myaccount.google.com/apppasswords) — stored in the vault, never in chat");
        return new Account(address(user), pass.replaceAll("\\s+", ""));
    }

    /** One bare address (hidden characters dropped); the error names the secret, never its value. */
    public static String address(String raw) {
        String u = raw.strip().replaceAll("[\\p{Cf}\\p{Cc}]", "");
        try {
            InternetAddress[] all = InternetAddress.parse(u, true);
            if (all.length != 1 || !u.equals(all[0].getAddress())) throw new AddressException("not a single bare address");
            all[0].validate();
            return u;
        } catch (AddressException e) {
            throw new IllegalStateException("secret " + KEY_USER + " is not a valid email address (" + e.getMessage()
                    + "): set it again via the vault with only the address, e.g. name@gmail.com");
        }
    }

    /** A connected IMAP store with Gmail's extensions; reads never mark messages as read (BODY.PEEK). */
    public static Store connect(Account a) throws MessagingException { return connect(a, 60_000); }

    /** The same, with the read timeout given: an IDLE waits on a read, so a watcher needs longer than its refresh. */
    public static Store connect(Account a, long readTimeoutMs) throws MessagingException {
        Properties p = new Properties();
        p.put("mail.store.protocol", "gimaps");
        p.put("mail.gimaps.connectiontimeout", "20000");
        p.put("mail.gimaps.timeout", String.valueOf(readTimeoutMs));
        p.put("mail.gimaps.peek", "true");
        p.put("mail.gimaps.ssl.checkserveridentity", "true");
        Store st = Session.getInstance(p).getStore("gimaps");
        st.connect("imap.gmail.com", 993, a.address(), a.password());
        return st;
    }

    /** The special-use attributes Kiwi uses, and the name shown for each. */
    public static final Map<String, String> SPECIAL = Map.of("\\All", "all", "\\Drafts", "drafts", "\\Sent", "sent",
            "\\Junk", "spam", "\\Trash", "trash", "\\Flagged", "starred", "\\Important", "important");

    /** attribute → real folder name ("[Gmail]/Lixeira" in a Portuguese account). */
    public static Map<String, String> specialFolders(Store st) throws MessagingException {
        Map<String, String> found = new HashMap<>();
        for (Folder f : st.getDefaultFolder().list("*"))
            if (f instanceof IMAPFolder imf)
                for (String attr : imf.getAttributes()) if (SPECIAL.containsKey(attr)) found.put(attr, f.getFullName());
        return Map.copyOf(found);
    }

    // ── Content ─────────────────────────────────────────────────────────────────

    public static final class Content {
        final StringBuilder plain = new StringBuilder(), html = new StringBuilder();
        public final List<Part> attachments = new ArrayList<>();
        public String text = "";
    }

    /** The readable text of a message (its text/plain, else its HTML as text) and its attachments. */
    public static Content content(Part m) throws Exception {
        Content c = new Content();
        walk(m, c);
        c.text = (c.plain.toString().isBlank() ? htmlToText(c.html.toString()) : c.plain.toString()).strip();
        return c;
    }

    static void walk(Part p, Content c) throws Exception {
        boolean attached = Part.ATTACHMENT.equalsIgnoreCase(p.getDisposition())
                || (p.getFileName() != null && !p.isMimeType("multipart/*"));
        if (p.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) p.getContent();
            for (int i = 0; i < mp.getCount(); i++) walk(mp.getBodyPart(i), c);
        } else if (attached || p.isMimeType("message/rfc822")) {
            c.attachments.add(p);
        } else if (p.isMimeType("text/plain")) {
            c.plain.append(textOf(p)).append('\n');
        } else if (p.isMimeType("text/html")) {
            c.html.append(textOf(p)).append('\n');
        }
    }

    /** A text part as a String; an unknown charset is read as UTF-8 instead of failing the message. */
    static String textOf(Part p) throws Exception {
        try {
            Object o = p.getContent();
            if (o instanceof String s) return s;
        } catch (java.io.UnsupportedEncodingException ignored) { }
        try (InputStream is = p.getInputStream()) { return new String(is.readAllBytes(), StandardCharsets.UTF_8); }
    }

    /** HTML as readable text: blocks and line breaks kept, scripts, styles and markup dropped. */
    public static String htmlToText(String html) {
        if (html == null || html.isBlank()) return "";
        var doc = Jsoup.parse(html);
        doc.select("script,style,head,title").remove();
        // wholeText() already breaks lines at <br>; blocks and table rows need their own break, cells a space.
        doc.select("p,div,tr,li,h1,h2,h3,h4,h5,h6,blockquote").before("\\n");
        doc.select("td,th").before(" ");
        String text = doc.body() == null ? doc.text() : doc.body().wholeText();
        text = text.replace("\\n", "\n").replace(' ', ' ');
        return text.lines().map(l -> l.replaceAll("[ \\t]+", " ").strip())
                .collect(Collectors.joining("\n")).replaceAll("\n{3,}", "\n\n").strip();
    }

    /** The start of a body on one line, like Gmail's list: bare links dropped, cut at a word. */
    public static String snippet(String text) {
        String s = text.replaceAll("\\(?\\s*https?://\\S+\\s*\\)?", " ").replaceAll("\\s+", " ").strip();
        if (s.length() <= 180) return s;
        int sp = s.lastIndexOf(' ', 180);
        return s.substring(0, sp > 120 ? sp : 180) + "…";
    }

    // ── People ──────────────────────────────────────────────────────────────────

    public static final Pattern ROBOT = Pattern.compile("(?i)no-?reply|do-?not-?reply|notifications?@|mailer-daemon|bounce");

    /** Written by a person: not a mailing list (no List-Unsubscribe) and not a no-reply robot. */
    public static boolean fromPerson(String[] listUnsubscribe, String from) {
        return (listUnsubscribe == null || listUnsubscribe.length == 0) && !ROBOT.matcher(from == null ? "" : from).find();
    }

    public static boolean fromPerson(Message m) throws MessagingException {
        return fromPerson(m.getHeader("List-Unsubscribe"), addressList(m.getFrom()));
    }

    public static String addressList(Address[] all) {
        if (all == null) return "";
        return Arrays.stream(all).map(x -> x instanceof InternetAddress ia ? ia.toUnicodeString() : x.toString())
                .collect(Collectors.joining(", "));
    }

    /** Ids as Gmail shows them in links and the REST API (hex), from IMAP's decimal X-GM-MSGID. */
    public static String hex(long id) { return Long.toUnsignedString(id, 16); }
}
