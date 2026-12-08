package com.rahul.videoeditor; // <-- अपना appId/package name यहाँ रखें (MainActivity वाला ही)

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Saves the exported video straight into the Android Gallery:
 *   Movies/Rahul Video Editor   (MediaStore, shows in Gallery / Google Photos)
 * Nothing is written to Downloads.
 *
 * JS side streams the file in chunks:  begin -> append (many) -> finish   (or abort)
 * Android 10+ (API 29+): no storage permission needed.
 * Android 9 and below: WRITE_EXTERNAL_STORAGE is requested automatically.
 */
@CapacitorPlugin(
    name = "GallerySaver",
    permissions = {
        @Permission(alias = "storage", strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE })
    }
)
public class GallerySaverPlugin extends Plugin {

    private static final String ALBUM = "Rahul Video Editor";

    private static class Session {
        OutputStream os;
        Uri uri;      // Android 10+
        File file;    // Android 9 and below
        String name;
        String mime;
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ begin
    @PluginMethod
    public void begin(PluginCall call) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && getPermissionState("storage") != PermissionState.GRANTED) {
            requestPermissionForAlias("storage", call, "storagePermsCallback");
            return;
        }
        startSession(call);
    }

    @PermissionCallback
    private void storagePermsCallback(PluginCall call) {
        if (getPermissionState("storage") == PermissionState.GRANTED) {
            startSession(call);
        } else {
            call.reject("Storage permission denied. Allow it to save videos to the gallery.");
        }
    }

    @SuppressWarnings("deprecation")
    private void startSession(PluginCall call) {
        String name = call.getString("fileName", "RahulVideo_" + System.currentTimeMillis() + ".mp4");
        String mime = call.getString("mimeType", "video/mp4");
        try {
            Session s = new Session();
            s.name = name;
            s.mime = mime;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = getContext().getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Video.Media.MIME_TYPE, mime);
                v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + ALBUM);
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
                s.uri = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (s.uri == null) throw new IOException("MediaStore insert failed");
                OutputStream raw = cr.openOutputStream(s.uri);
                if (raw == null) throw new IOException("Cannot open gallery output stream");
                s.os = new BufferedOutputStream(raw, 1 << 16);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), ALBUM);
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create folder " + dir);
                s.file = new File(dir, name);
                s.os = new BufferedOutputStream(new FileOutputStream(s.file), 1 << 16);
            }

            String id = UUID.randomUUID().toString();
            sessions.put(id, s);
            JSObject r = new JSObject();
            r.put("id", id);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("Cannot start gallery save: " + e.getMessage(), e);
        }
    }

    // ----------------------------------------------------------------- append
    @PluginMethod
    public void append(PluginCall call) {
        String id = call.getString("id");
        String data = call.getString("data");
        Session s = id == null ? null : sessions.get(id);
        if (s == null || data == null) {
            call.reject("Invalid save session");
            return;
        }
        try {
            s.os.write(Base64.decode(data, Base64.DEFAULT));
            call.resolve();
        } catch (Exception e) {
            discard(sessions.remove(id));
            call.reject("Write failed: " + e.getMessage(), e);
        }
    }

    // ----------------------------------------------------------------- finish
    @PluginMethod
    public void finish(PluginCall call) {
        String id = call.getString("id");
        Session s = id == null ? null : sessions.remove(id);
        if (s == null) {
            call.reject("Invalid save session");
            return;
        }
        try {
            s.os.flush();
            s.os.close();
            JSObject r = new JSObject();
            if (s.uri != null) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContext().getContentResolver().update(s.uri, v, null, null);
                r.put("uri", s.uri.toString());
            } else if (s.file != null) {
                MediaScannerConnection.scanFile(getContext(),
                        new String[] { s.file.getAbsolutePath() }, new String[] { s.mime }, null);
                r.put("uri", Uri.fromFile(s.file).toString());
            }
            r.put("name", s.name);
            r.put("album", ALBUM);
            call.resolve(r);
        } catch (Exception e) {
            discard(s);
            call.reject("Could not finish gallery save: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ abort
    @PluginMethod
    public void abort(PluginCall call) {
        String id = call.getString("id");
        if (id != null) discard(sessions.remove(id));
        call.resolve();
    }

    // ------------------------------------------------------------- keepAwake
    @PluginMethod
    public void keepAwake(PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("enabled", true));
        getActivity().runOnUiThread(() -> {
            if (on) getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
        call.resolve();
    }

    // ---------------------------------------------------------------- helpers
    /** closes the stream and removes the half-written entry from the gallery */
    private void discard(Session s) {
        if (s == null) return;
        try { if (s.os != null) s.os.close(); } catch (Exception ignored) { }
        try {
            if (s.uri != null) getContext().getContentResolver().delete(s.uri, null, null);
            if (s.file != null) s.file.delete();
        } catch (Exception ignored) { }
    }

    @Override
    protected void handleOnDestroy() {
        for (Session s : sessions.values()) discard(s);
        sessions.clear();
        super.handleOnDestroy();
    }
}
