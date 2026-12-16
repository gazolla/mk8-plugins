// GoogleOAuth — OAuth 2.0 for an installed app (Google "Desktop app" client), no library.
// No JBang header (not an entry point); included via //SOURCES. Depends on KernelEvent (Jackson).
//
// The owner's browser signs in to Google and is sent back to a loopback address this process
// listens on (http://127.0.0.1:<random port>/); the code is exchanged with PKCE (S256) for a
// refresh token, which the caller keeps in the vault. Google's device flow does not allow the
// Calendar scopes and the copy/paste (OOB) flow is gone, so this is the way. When the browser
// runs on another device (a phone), the last page cannot load: the address it shows carries the
// code, and the owner may paste it back (redeem(url)).

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

public final class GoogleOAuth {

    static volatile String AUTH_URL  = "https://accounts.google.com/o/oauth2/v2/auth";
    static volatile String TOKEN_URL = "https://oauth2.googleapis.com/token";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    static final SecureRandom RANDOM = new SecureRandom();

    /** Google refused the refresh token (revoked, expired, or a "Testing" app's 7-day limit). */
    public static final class Revoked extends Exception {
        public Revoked(String m) { super(m); }
    }

    /** One authorization in progress: the loopback listener, the PKCE verifier and the CSRF state. */
    public static final class Pending implements AutoCloseable {
        public final String url, state, verifier, redirectUri;
        final HttpServer server;
        final long expiresAt;

        Pending(String url, String state, String verifier, String redirectUri, HttpServer server, long expiresAt) {
            this.url = url; this.state = state; this.verifier = verifier; this.redirectUri = redirectUri;
            this.server = server; this.expiresAt = expiresAt;
        }

        public boolean expired() { return System.currentTimeMillis() > expiresAt; }

        @Override public void close() { if (server != null) server.stop(0); }
    }

    final String clientId, clientSecret, scope;

    public GoogleOAuth(String clientId, String clientSecret, String scope) {
        this.clientId = clientId; this.clientSecret = clientSecret; this.scope = scope;
    }

    /**
     * Starts an authorization: a listener on a free loopback port and the URL to open. When the
     * browser comes back with a code, it is exchanged and {@code onToken} receives the token
     * response (refresh_token, access_token, expires_in); the browser gets {@code donePage}.
     */
    public Pending start(long ttlMs, Consumer<JsonNode> onToken, Consumer<String> onError, String donePage) throws Exception {
        String verifier = random(48), state = random(16);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        String redirect = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        String url = AUTH_URL + "?" + form(Map.of(
                "client_id", clientId, "redirect_uri", redirect, "response_type", "code", "scope", scope,
                "access_type", "offline", "prompt", "consent", "state", state,
                "code_challenge", challenge(verifier), "code_challenge_method", "S256"));
        Pending p = new Pending(url, state, verifier, redirect, server, System.currentTimeMillis() + ttlMs);
        server.createContext("/", ex -> {
            String page;
            int status = 200;
            try {
                Map<String, String> q = query(ex.getRequestURI().getRawQuery());
                if (q.isEmpty()) { ex.sendResponseHeaders(204, -1); ex.close(); return; }   // favicon, probes
                onToken.accept(redeem(p, q));
                page = donePage;
            } catch (Exception e) {
                status = 400;
                page = "<h2>❌ " + escape(e.getMessage()) + "</h2>";
                onError.accept(e.getMessage());
            }
            byte[] b = ("<!doctype html><meta charset=utf-8><title>Kiwi</title>" + page).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return p;
    }

    /** The address the browser ended on (or just its query): checks the state, exchanges the code. */
    public JsonNode redeem(Pending p, String pastedUrl) throws Exception {
        String s = pastedUrl.strip();
        int i = s.indexOf('?');
        return redeem(p, query(i >= 0 ? s.substring(i + 1) : s));
    }

    JsonNode redeem(Pending p, Map<String, String> q) throws Exception {
        if (q.containsKey("error"))
            throw new IllegalStateException("Google answered '" + q.get("error") + "' (access was not allowed)");
        if (p == null || p.expired()) throw new IllegalStateException("this authorization expired — start it again");
        if (!p.state.equals(q.get("state"))) throw new IllegalStateException("the link does not belong to the authorization in progress (state mismatch)");
        String code = q.get("code");
        if (code == null || code.isBlank()) throw new IllegalStateException("no code in that address");
        JsonNode t = post(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", p.redirectUri,
                "client_id", clientId, "client_secret", clientSecret, "code_verifier", p.verifier));
        if (!t.hasNonNull("refresh_token"))
            throw new IllegalStateException("Google sent no refresh token — remove Kiwi's access at myaccount.google.com/permissions and connect again");
        return t;
    }

    /** A fresh access token from the refresh token: {access_token, expires_in}. */
    public JsonNode refresh(String refreshToken) throws Exception {
        try {
            return post(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken,
                    "client_id", clientId, "client_secret", clientSecret));
        } catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).contains("invalid_grant")) throw new Revoked(e.getMessage());
            throw e;
        }
    }

    JsonNode post(Map<String, String> fields) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(TOKEN_URL))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build(), HttpResponse.BodyHandlers.ofString());
        JsonNode j = KernelEvent.MAPPER.readTree(r.body().isBlank() ? "{}" : r.body());
        if (r.statusCode() / 100 != 2)
            throw new IllegalStateException("Google token endpoint " + r.statusCode() + ": " + j.path("error").asText("?")
                    + (j.hasNonNull("error_description") ? " (" + j.path("error_description").asText() + ")" : ""));
        return j;
    }

    // ── small pieces ─────────────────────────────────────────────────────────

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String challenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    static String form(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        new java.util.TreeMap<>(m).forEach((k, v) -> {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        return sb.toString();
    }

    static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    static String escape(String s) {
        return String.valueOf(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
