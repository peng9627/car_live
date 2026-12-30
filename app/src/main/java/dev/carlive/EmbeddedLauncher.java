package dev.carlive;

final class EmbeddedLauncher {
    private EmbeddedLauncher() { }

    static String shellCommand() {
        return "pkill -x carlive_panels 2>/dev/null || killall carlive_panels 2>/dev/null; "
                + "sleep 0.2; "
                + "APK=$(pm path dev.carlive | sed -n 's/^package://p' | head -n 1); "
                + "CLASSPATH=\"$APK\" setsid /system/bin/app_process "
                + "-Djava.class.path=\"$APK\" /system/bin "
                + "--nice-name=carlive_panels dev.carlive.EmbeddedPaneMain "
                + "</dev/null >/dev/null 2>&1 & sleep 1";
    }

    static String command() {
        String escaped = shellCommand()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("$", "\\$")
                .replace("`", "\\`");
        return "adb shell \"" + escaped + "\"";
    }
}
