///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.microsoft.playwright:playwright:1.65.2
//SOURCES ../../helpers/ChromiumSetup.java
//SOURCES ../../helpers/Chromium.java

/** The browser tool's setup step (plugin.json "setup", id "chromium"): a browser it can drive — see ChromiumSetup. */
public class BrowserSetup {
    public static void main(String[] args) { ChromiumSetup.main(args); }
}
