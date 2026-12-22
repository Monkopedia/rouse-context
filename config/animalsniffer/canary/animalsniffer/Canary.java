package animalsniffer;

/**
 * Positive control for `checkAndroidApi` (#969). Compiled into the module's
 * build directory and fed to Animal Sniffer next to the module's classes, never
 * into the module's own output, so it does not ship. `java.nio.file` is API 26,
 * so a sniffer that ran to completion always reports this class. A report
 * without it means the check failed and the plugin swallowed the error.
 */
final class Canary {
    private Canary() {
    }

    static Object aboveMinSdk() {
        return java.nio.file.Paths.get("canary");
    }
}
