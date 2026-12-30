package dev.carlive;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;

public final class EmbeddedBridgeProvider extends ContentProvider {
    static final String AUTHORITY = "dev.carlive.embedded";
    static final String METHOD_INSTALL = "install";
    static final String EXTRA_BINDER = "binder";
    static final String EXTRA_ACK = "ack";
    static final String EXTRA_OK = "ok";
    static final String EXTRA_PROTOCOL = "protocol";
    private static final int SHELL_UID = 2000;

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_INSTALL.equals(method)) return null;
        int caller = Binder.getCallingUid();
        int owner = Process.myUid();
        if (caller != owner && caller != 0 && caller != SHELL_UID) {
            throw new SecurityException("只接受行屏应用、ADB shell 或 root 安装副屏服务");
        }
        IBinder binder = extras == null ? null : extras.getBinder(EXTRA_BINDER);
        int protocol = extras == null ? 0 : extras.getInt(EXTRA_PROTOCOL, 0);
        Bundle reply = new Bundle();
        if (!EmbeddedBridge.install(binder, protocol)) {
            reply.putBoolean(EXTRA_OK, false);
            return reply;
        }
        reply.putBoolean(EXTRA_OK, true);
        reply.putBinder(EXTRA_ACK, EmbeddedBridge.ack());
        return reply;
    }

    @Override public Bundle call(String authority, String method, String arg, Bundle extras) {
        return call(method, arg, extras);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
