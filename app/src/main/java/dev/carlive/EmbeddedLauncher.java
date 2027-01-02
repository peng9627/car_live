package dev.carlive;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

final class EmbeddedLauncher {
    private EmbeddedLauncher() { }

    static void start(AdbKey key, int port, BooleanSupplier cancelled, IntConsumer progress)
            throws Exception {
        BooleanSupplier done = () -> cancelled.getAsBoolean() || PanelConnection.embeddedAvailable();
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (done.getAsBoolean()) return;
            progress.accept(attempt);
            try (AdbClient adb = new AdbClient("127.0.0.1", port, key)) {
                adb.connect();
                if (done.getAsBoolean()) return;
                adb.shellCommand(shellCommand(), null);
            } catch (Exception failure) {
                if (done.getAsBoolean()) return;
                if (attempt == 3) throw failure;
                Thread.sleep(700L);
                continue;
            }
            if (awaitService(done)) return;
        }
        throw new IOException("副屏服务进程已启动，但没有连接到行屏应用");
    }

    static boolean awaitService(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) return false;
            Thread.sleep(250L);
        }
        return true;
    }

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
