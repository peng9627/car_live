package dev.carlive;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

public final class TransferTile extends TileService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean listening;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!listening) return;
            updateTile();
            main.postDelayed(this, 1000);
        }
    };

    private DriveService desktop() {
        DriveService service = DriveService.current;
        if (service == null || service.board == null || service.panels == null
                || !service.panels.ready()) return null;
        return service;
    }

    @Override public void onStartListening() {
        listening = true;
        main.removeCallbacks(refresh);
        updateTile();
        main.postDelayed(refresh, 1000);
    }

    @Override public void onStopListening() {
        listening = false;
        main.removeCallbacks(refresh);
        super.onStopListening();
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean ready = desktop() != null;
        tile.setState(ready ? Tile.STATE_INACTIVE : Tile.STATE_UNAVAILABLE);
        tile.setSubtitle(ready ? "当前应用" : "需开启独立副屏");
        tile.updateTile();
    }

    @Override public void onClick() {
        DriveService service = desktop();
        if (service == null || isLocked()) {
            Toast.makeText(this, "请解锁手机并开启独立副屏", Toast.LENGTH_SHORT).show();
            return;
        }
        Dashboard board = service.board;
        service.panels.visibleTask(task -> main.post(() -> {
            if (desktop() != service || service.board != board || isLocked()) return;
            if (task != null) {
                for (Catalog.Entry entry : service.catalog.items) {
                    if (task.endsWith(":" + entry.pkg())) {
                        board.move(task);
                        return;
                    }
                }
            }
            Toast.makeText(this, "没有唯一可移动的前台应用，请在行屏中选择任务", Toast.LENGTH_SHORT).show();
        }));
    }
}
