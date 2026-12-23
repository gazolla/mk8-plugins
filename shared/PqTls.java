// Shared file — included via //SOURCES by the core programs that reach the internet. No JBang header.
// The same file lives in mk8-plugins (shared/) and mk8-enterprise (shared/): change the three together.
//DEPS org.bouncycastle:bctls-jdk18on:1.87

import java.net.http.HttpClient;
import java.security.Security;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * PqTls — post-quantum HTTPS. Java 26 has the algorithm (ML-KEM) but does not offer it in TLS; with
 * Bouncy Castle's TLS in front, a connection offers the hybrid group X25519MLKEM768 and a server that
 * does not know it gets the usual X25519. Certificates are checked as always. Java 27 does this by
 * itself: nothing is changed there.
 *
 *   PqTls.http()     an HttpClient.Builder with it on (also for a static field, which runs before main)
 *   PqTls.enable()   the same for the libraries that make their own connections (mail, OkHttp, JDBC):
 *                    call it before the first connection
 *
 * On by default; MK8_PQ_TLS=off goes back to Java's own TLS.
 */
final class PqTls {

    static final String SWITCH = "MK8_PQ_TLS";
    /** Bouncy Castle logs every rule of java.security it words differently, and every refused handshake (the exception says it). */
    private static final Logger LOG = Logger.getLogger("org.bouncycastle.jsse");
    private static final boolean ON = install(System.getenv(SWITCH));

    private PqTls() {}

    /** True when Bouncy Castle's TLS is in front; the first call puts it there. */
    static boolean enable() { return ON; }

    static HttpClient.Builder http() {
        enable();
        return HttpClient.newBuilder();
    }

    private static boolean install(String wanted) {
        String w = wanted == null ? "" : wanted.strip();
        if (w.equalsIgnoreCase("off")) return false;
        if (!w.isEmpty() && !w.equalsIgnoreCase("on"))
            System.err.println("[TLS] " + SWITCH + "=" + w + " is not \"on\" or \"off\": post-quantum HTTPS stays on");
        if (Runtime.version().feature() >= 27) return false;
        LOG.setLevel(Level.SEVERE);
        try {
            Security.insertProviderAt(new org.bouncycastle.jsse.provider.BouncyCastleJsseProvider(
                    new org.bouncycastle.jce.provider.BouncyCastleProvider()), 1);
            return true;
        } catch (RuntimeException | LinkageError e) {
            System.err.println("[TLS] post-quantum HTTPS is not available, using Java's own TLS: " + e);
            return false;
        }
    }
}
