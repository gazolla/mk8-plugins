///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS com.sun.mail:jakarta.mail:2.0.1
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Workspace.java

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.activation.DataHandler;
import jakarta.activation.FileDataSource;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * EmailSenderTool — sends one email over SMTP (Gmail by default), with an optional attachment.
 *
 * Capability: tool.email.send {to, subject, body, attachment?}
 *   (the former Portuguese names emaildestino / titulo / msg / anexo are still accepted)
 *
 * Safety: exactly one recipient; the attachment must be a file inside workspace/ (no other file of
 * the machine can be mailed out); the sender address and its app password come from the vault
 * (EMAIL_SMTP_USERNAME, EMAIL_SMTP_PASSWORD), so no personal address lives in plugin.json. Both are
 * read from the vault on every send (a corrected secret counts at once); a sender that is not one
 * bare address is refused naming the secret, never showing its value; a failed send is logged.
 */
public class EmailSenderTool {

    static final String EVT_TRIGGER = "capability.tool.email.send";
    static final String SOURCE_ID   = "email-sender-tool";
    static final String CONNECT_TIMEOUT_MS = "20000";
    static final String TIMEOUT_MS  = "120000";
    static PluginConfig config;

    public static void main(String[] args) throws Exception {
        PqTls.enable();
        KernelEvent.initLogging();
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, EmailSenderTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!EVT_TRIGGER.equals(event.type())) return;

        try {
            JsonNode input = KernelEvent.MAPPER.readTree(event.payload()).path("input");
            JsonNode cfg = config.raw().path("config");

            InternetAddress to = recipient(field(input, "to", "emaildestino"));
            String subject = sanitizeHeader(field(input, "subject", "titulo"));
            String body = field(input, "body", "msg");
            String attachment = field(input, "attachment", "anexo");
            Path file = attachment.isBlank() ? null : attachmentPath(KernelEvent.MAPPER.readTree(event.payload()), attachment);

            String username = SecretClient.resolve("EMAIL_SMTP_USERNAME", event.sessionId());     // her own account
            String rawPassword = SecretClient.resolve("EMAIL_SMTP_PASSWORD", event.sessionId());
            if (username == null || username.isBlank() || rawPassword == null || rawPassword.isBlank())
                throw new IllegalStateException("secret " + (username == null || username.isBlank()
                        ? "EMAIL_SMTP_USERNAME" : "EMAIL_SMTP_PASSWORD")
                        + " is not set: provide the sender address and its SMTP app password via the vault");
            String host = cfg.path("mail.smtp.host").asText("smtp.gmail.com");
            InternetAddress from = sender(username);
            String password = password(rawPassword, host);

            Properties props = smtpProperties(host, cfg.path("mail.smtp.port").asText("587"));

            Session session = Session.getInstance(props, new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(from.getAddress(), password);
                }
            });

            MimeMessage message = new MimeMessage(session);
            message.setFrom(from);
            message.setRecipient(Message.RecipientType.TO, to);
            message.setSubject(subject, "UTF-8");

            if (file == null) {
                message.setText(body, "UTF-8");
            } else {
                MimeMultipart multipart = new MimeMultipart();
                MimeBodyPart text = new MimeBodyPart();
                text.setText(body, "UTF-8");
                multipart.addBodyPart(text);
                MimeBodyPart part = new MimeBodyPart();
                part.setDataHandler(new DataHandler(new FileDataSource(file.toFile())));
                part.setFileName(sanitizeHeader(file.getFileName().toString()));
                multipart.addBodyPart(part);
                message.setContent(multipart);
            }

            Transport.send(message);
            reply(event, "capability.result", Map.of("result", "Email sent to " + to.getAddress()
                    + (file == null ? "" : " with attachment " + file.getFileName())), out);

        } catch (AuthenticationFailedException e) {
            fail(event, "the SMTP server refused the login (" + firstLine(e.getMessage()) + "). For Gmail, "
                    + "EMAIL_SMTP_PASSWORD must be an app password (Google account → Security → 2-Step "
                    + "Verification → App passwords), not the account password; set it again via the vault", out);
        } catch (Exception e) {
            if (e instanceof MessagingException && isSmtpReadTimeout(e)) {
                String reason = "Email delivery unconfirmed: timed out waiting for an SMTP response. "
                        + "A large attachment or a slow server response may have contributed. "
                        + "If this happened after DATA, the server may already have accepted the message. "
                        + "Check delivery status before retrying.";
                System.out.println("[EMAIL-SENDER-TOOL] " + reason);
                reply(event, "capability.error", Map.of("reason", reason), out);
            } else {
                fail(event, describeError(e), out);
            }
        }
    }

    static String describeError(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        Throwable cause = e.getCause();
        if (cause != null && cause != e) {
            String detail = cause.getClass().getSimpleName() + (cause.getMessage() != null ? ": " + firstLine(cause.getMessage()) : "");
            if (!msg.contains(detail)) return msg + " (" + detail + ")";
        }
        return msg;
    }

    static boolean isSmtpReadTimeout(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        // MessagingException.getCause() exposes its next exception.
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException
                    && "Read timed out".equalsIgnoreCase(firstLine(cause.getMessage()))) {
                return true;
            }
        }
        return false;
    }

    /** Logs why (never a secret's value: messages name the secret, not what it holds) and replies. */
    static void fail(KernelEvent event, String why, OutputStream out) throws Exception {
        System.out.println("[EMAIL-SENDER-TOOL] email not sent: " + why);
        reply(event, "capability.error", Map.of("reason", "email not sent: " + why), out);
    }

    /**
     * The sender from EMAIL_SMTP_USERNAME: one valid address, nothing else. The error names the
     * secret and what is wrong with it, never its value, so the owner knows what to set again.
     */
    static InternetAddress sender(String username) {
        String u = username.strip();
        try {
            InternetAddress[] all = InternetAddress.parse(u, true);
            if (all.length != 1 || !u.equals(all[0].getAddress())) throw new AddressException("not a single bare address");
            all[0].validate();
            return all[0];
        } catch (AddressException e) {
            throw new IllegalStateException("secret EMAIL_SMTP_USERNAME is not a valid email address (" + e.getMessage()
                    + (u.chars().anyMatch(c -> c <= ' ') ? "; it contains a space or a hidden character" : "")
                    + "): set it again via the vault with only the sender address, e.g. name@gmail.com"
                    + " — the app password is a separate secret, EMAIL_SMTP_PASSWORD");
        }
    }

    /** The password as typed; for Gmail, without the spaces Google shows app passwords with. */
    static String password(String raw, String host) {
        String p = raw.strip();
        return host.equalsIgnoreCase("smtp.gmail.com") ? p.replaceAll("\\s+", "") : p;
    }

    static String firstLine(String s) { return s == null ? "" : s.lines().findFirst().orElse("").strip(); }

    /** The value of {@code name}, or of its former Portuguese name. */
    static String field(JsonNode input, String name, String legacy) {
        return input.path(name).asText(input.path(legacy).asText("")).strip();
    }

    /** Exactly one, syntactically valid address. */
    static InternetAddress recipient(String to) throws AddressException {
        if (to.isBlank()) throw new IllegalArgumentException("'to' is required");
        InternetAddress[] all = InternetAddress.parse(to, true);
        if (all.length != 1) throw new IllegalArgumentException("exactly one recipient is allowed, got " + all.length);
        all[0].validate();
        return all[0];
    }

    static Properties smtpProperties(String host, String port) {
        Properties props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.starttls.required", "true");
        props.put("mail.smtp.ssl.checkserveridentity", "true");
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", port);
        props.put("mail.smtp.connectiontimeout", CONNECT_TIMEOUT_MS);
        props.put("mail.smtp.timeout", TIMEOUT_MS);
        props.put("mail.smtp.writetimeout", TIMEOUT_MS);
        return props;
    }

    static String sanitizeHeader(String value) {
        return SafePath.stripControlChars(value, false);
    }

    /** An existing regular file inside workspace/ ("workspace/" prefix optional). */
    static Path attachmentPath(String attachment) throws java.io.IOException { return attachmentPath(null, attachment); }

    /** The same, in the area of the request with {@code payload} ("<area>:file" for another of its areas). */
    static Path attachmentPath(JsonNode payload, String attachment) throws java.io.IOException {
        Workspace.Where w = Workspace.locate(payload, attachment);
        String rel = w.path().replace('\\', '/');
        if (rel.startsWith("workspace/")) rel = rel.substring("workspace/".length());
        Path p = SafePath.resolveWithin(w.root(), rel);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("attachment not found in workspace/: " + attachment);
        return p;
    }

    static void reply(KernelEvent event, String type, Map<String, ?> body, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(body),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
    }
}