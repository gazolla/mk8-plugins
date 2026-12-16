// Shared helper — the setup step of the tools that drive Chromium (browser, render), called by each
// one's own setup script (plugin.json "setup", id "chromium": the Onboard runs it once). No JBang header.
// Needs //SOURCES Chromium.java beside it and //DEPS com.microsoft.playwright in the calling script.

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * ChromiumSetup — is there a browser the tools can drive headless? (Chromium.probe: Edge, Chrome,
 * Chromium, or MK8_BROWSER). If not, offers to download Playwright's own Chromium.
 *
 *   --check   exit 0 with the browser found, 1 with why there is none (nothing installed)
 *   (none)    the same, and when there is none: install Playwright's Chromium now? (~150-300 MB)
 */
final class ChromiumSetup {

    private ChromiumSetup() {}

    static void main(String[] args) {
        boolean check = Arrays.asList(args).contains("--check");
        Chromium.ProbeResult probe = Chromium.probe();
        if (probe.ok()) { System.out.println(found(probe)); System.exit(0); }
        if (check) { System.out.println("no browser: install Edge or Chrome, set MK8_BROWSER, or run the onboarding to download one"); System.exit(1); }

        System.out.println("    No browser found (" + probe.error() + ")");
        if (!confirm("    Download Playwright's Chromium now (~150-300 MB)?")) {
            System.out.println("    Skipped — install Edge or Chrome, or set MK8_BROWSER, before using browser/render.");
            System.exit(0);
        }
        int code = install();
        Chromium.ProbeResult after = Chromium.probe();
        if (after.ok()) { System.out.println("    ✓ " + found(after)); System.exit(0); }
        System.out.println("    The download ended with code " + code + " and the browser still does not start: " + after.error());
        System.out.println("    On a Linux server without desktop libraries, run:");
        System.out.println("      java -cp \"" + System.getProperty("java.class.path") + "\" com.microsoft.playwright.CLI install-deps chromium");
        System.exit(1);
    }

    static String found(Chromium.ProbeResult p) { return "browser: " + p.channel() + " " + p.version(); }

    /** Playwright's own installer, in this JVM's classpath (where jbang put the Playwright jar). */
    static int install() {
        try {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            ProcessBuilder pb = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    "com.microsoft.playwright.CLI", "install", "chromium").redirectErrorStream(true);
            pb.environment().remove("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD");
            Process p = pb.start();
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) System.out.println("      " + line);
            }
            return p.waitFor();
        } catch (Exception e) {
            System.out.println("    Could not run Playwright's installer: " + e.getMessage());
            return 1;
        }
    }

    /** Asked at a console; from piped input, read unbuffered (what is left belongs to later steps). */
    static boolean confirm(String q) {
        Console c = System.console();
        String a;
        if (c != null) a = Objects.requireNonNullElse(c.readLine("%s [Y/n]: ", q), "");
        else {
            System.out.print(q + " [Y/n]: ");
            System.out.flush();
            var line = new ByteArrayOutputStream();
            try {
                InputStream in = new FileInputStream(FileDescriptor.in);
                for (int b; (b = in.read()) != -1 && b != '\n'; ) if (b != '\r') line.write(b);
            } catch (IOException e) { /* nothing more to read */ }
            a = line.toString(StandardCharsets.UTF_8);
        }
        a = a.strip().toLowerCase(Locale.ROOT);
        return a.isEmpty() || a.startsWith("y") || a.startsWith("s");
    }
}
