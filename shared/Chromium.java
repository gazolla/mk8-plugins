import com.microsoft.playwright.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Chromium — the headless browser that tools drive through Playwright (render, browser).
 *
 * It is the Edge or Chrome already installed (Playwright downloads nothing), tried in that order,
 * or the channel name / executable path in MK8_BROWSER (MK8_RENDER_BROWSER, its former name, is
 * still read). One browser per plugin process, started on first use and closed at exit.
 *
 * Playwright must be used from the thread that created it, and a plugin handles each event on a
 * new virtual thread: so every use goes through call(), which runs the work on one dedicated
 * thread — one page at a time.
 */
public final class Chromium {

    private Chromium() {}

    /** No browser could be started (none installed, or MK8_BROWSER is wrong). */
    public static final class Unavailable extends IllegalStateException {
        Unavailable(String message) { super(message); }
    }

    /** Work done with the browser, on the browser's thread. */
    public interface Work<T> { T run(Browser browser) throws Exception; }

    static final ExecutorService THREAD = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chromium");
        t.setDaemon(true);
        return t;
    });
    static Playwright playwright;
    static Browser browser;

    /** Result of checking whether a headless Chromium browser can launch on this machine. */
    public record ProbeResult(boolean ok, String channel, String version, String error) {}

    static volatile String activeChannel;

    /** Runs work with the browser (started, or restarted if it crashed, on demand). */
    public static <T> T call(Work<T> work) throws Exception {
        try {
            return THREAD.submit(() -> work.run(get())).get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Tests launching a headless browser and closes it cleanly afterwards. */
    public static ProbeResult probe() {
        try {
            String ver = call(Browser::version);
            String ch = activeChannel != null ? activeChannel : "chromium";
            close();
            return new ProbeResult(true, ch, ver, null);
        } catch (Exception e) {
            close();
            return new ProbeResult(false, null, null, e.getMessage());
        }
    }

    /** Closes the browser and its driver; the next call() starts a new one. */
    public static void close() {
        try { THREAD.submit(Chromium::shut).get(15, TimeUnit.SECONDS); }
        catch (Exception ignored) {}
    }

    /** Closes the browser when the plugin process ends. */
    public static void closeAtExit() {
        Runtime.getRuntime().addShutdownHook(new Thread(Chromium::close));
    }

    static Browser get() {
        if (browser != null && browser.isConnected()) return browser;
        shut();
        playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        try {
            browser = launch(playwright, true);
            return browser;
        } catch (Unavailable none) {
            shut();
            throw none;
        }
    }

    /**
     * Starts the installed browser with {@code pw}: Edge, Chrome, Playwright's Chromium, or the one
     * MK8_BROWSER names — headless, or (false) in a window the owner sees and uses (a sign-in).
     * Call it from the thread that created {@code pw}.
     */
    public static Browser launch(Playwright pw, boolean headless) {
        String configured = Optional.ofNullable(System.getenv("MK8_BROWSER"))
                .or(() -> Optional.ofNullable(System.getenv("MK8_RENDER_BROWSER"))).orElse("").strip();
        List<String> tries = configured.isEmpty()
                ? List.of("msedge", "chrome", "chromium", "")
                : List.of(configured);
        List<String> failures = new ArrayList<>();
        for (String t : tries) {
            String label = t.isEmpty() ? "playwright-chromium" : t;
            try {
                var opts = new BrowserType.LaunchOptions().setHeadless(headless);
                if (!t.isEmpty()) {
                    if (t.contains("/") || t.contains("\\")) opts.setExecutablePath(Path.of(t));
                    else opts.setChannel(t);
                }
                Browser b = pw.chromium().launch(opts);
                if (headless) activeChannel = label;
                System.out.println("[CHROMIUM] browser: " + label + " " + b.version() + (headless ? "" : " (window)"));
                return b;
            } catch (PlaywrightException e) {
                failures.add(label + ": " + e.getMessage().lines().findFirst().orElse(""));
            }
        }
        throw new Unavailable("no browser: install Microsoft Edge or Google Chrome, "
                + "or set MK8_BROWSER to a Chromium executable (" + String.join("; ", failures) + ")");
    }

    static void shut() {
        try { if (playwright != null) playwright.close(); } catch (Exception ignored) {}
        playwright = null;
        browser = null;
        activeChannel = null;
    }
}
