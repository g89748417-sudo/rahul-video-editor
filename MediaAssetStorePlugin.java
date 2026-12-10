package com.rahul.videoeditor;

import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stages original browser media files in app-private cache for native export.
 * JavaScript streams Base64 chunks; no preview recording is involved.
 */
@CapacitorPlugin(name = "MediaAssetStore")
public class MediaAssetStorePlugin extends Plugin {
    private static final int MAX_CHUNK_CHARS = 1400000;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private static final class Session {
        final File file;
        final OutputStream stream;
        Session(File file, OutputStream stream) {
            this.file = file;
            this.stream = stream;
        }
    }

    @PluginMethod
    public void begin(PluginCall call) {
        String requested = call.getString("fileName", "media.bin");
        String safe = new File(requested == null ? "media.bin" : requested).getName()
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) safe = "media.bin";
        File dir = new File(getContext().getFilesDir(), "rahul-export-assets");
        if (!dir.exists() && !dir.mkdirs()) {
            call.reject("Cannot create media staging folder");
            return;
        }
        File file = new File(dir, UUID.randomUUID().toString() + "_" + safe);
        try {
            Session session = new Session(file,
                    new BufferedOutputStream(new FileOutputStream(file), 1 << 16));
            String id = UUID.randomUUID().toString();
            sessions.put(id, session);
            JSObject result = new JSObject();
            result.put("id", id);
            call.resolve(result);
        } catch (IOException e) {
            call.reject("Cannot stage media file: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void append(PluginCall call) {
        String id = call.getString("id");
        String data = call.getString("data");
        Session session = id == null ? null : sessions.get(id);
        if (session == null || data == null || data.length() > MAX_CHUNK_CHARS) {
            call.reject("Invalid media staging chunk");
            return;
        }
        try {
            session.stream.write(Base64.decode(data, Base64.DEFAULT));
            call.resolve();
        } catch (Exception e) {
            discard(id, session);
            call.reject("Could not write media chunk: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void finish(PluginCall call) {
        String id = call.getString("id");
        Session session = id == null ? null : sessions.remove(id);
        if (session == null) {
            call.reject("Invalid media staging session");
            return;
        }
        try {
            session.stream.flush();
            session.stream.close();
            if (!session.file.isFile() || session.file.length() <= 0L || !session.file.canRead()) {
                throw new IOException("Staged media file is missing, empty, or unreadable");
            }
            JSObject result = new JSObject();
            result.put("path", session.file.getAbsolutePath());
            result.put("uri", android.net.Uri.fromFile(session.file).toString());
            result.put("size", session.file.length());
            call.resolve(result);
        } catch (Exception e) {
            try { session.stream.close(); } catch (Exception ignored) { }
            //noinspection ResultOfMethodCallIgnored
            session.file.delete();
            call.reject("Could not finish media staging: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void abort(PluginCall call) {
        String id = call.getString("id");
        Session session = id == null ? null : sessions.remove(id);
        if (session != null) discard(id, session);
        call.resolve();
    }

    @PluginMethod
    public void delete(PluginCall call) {
        String path = call.getString("path");
        if (path == null) {
            call.reject("Missing staged file path");
            return;
        }
        File root = new File(getContext().getFilesDir(), "rahul-export-assets");
        try {
            File target = new File(path).getCanonicalFile();
            File canonicalRoot = root.getCanonicalFile();
            if (!target.getPath().startsWith(canonicalRoot.getPath() + File.separator)) {
                call.reject("Path is outside the media staging folder");
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            call.resolve();
        } catch (IOException e) {
            call.reject("Cannot delete staged media: " + e.getMessage(), e);
        }
    }

    private void discard(String id, Session session) {
        sessions.remove(id);
        try { session.stream.close(); } catch (Exception ignored) { }
        //noinspection ResultOfMethodCallIgnored
        session.file.delete();
    }

    @Override
    protected void handleOnDestroy() {
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            discard(entry.getKey(), entry.getValue());
        }
        sessions.clear();
        super.handleOnDestroy();
    }
}
