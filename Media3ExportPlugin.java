package com.rahul.videoeditor;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import androidx.annotation.OptIn;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.Composition;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * First native Media3 proof-of-engine path. Accepts one staged source clip,
 * applies a trim, transcodes to MP4 and publishes the result to Movies/Rahul Video Editor.
 * The editor's multi-track timeline is intentionally not switched to this path yet.
 */
@CapacitorPlugin(name = "Media3Export")
public class Media3ExportPlugin extends Plugin {
    private static final String ALBUM = "Rahul Video Editor";
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private static final class Job {
        Transformer transformer;
        File output;
        volatile String state = "running";
        volatile String error = "";
        volatile String galleryUri = "";
        volatile int progress = 0;
    }

    @PluginMethod
    @OptIn(markerClass = UnstableApi.class)
    public void startSingleClip(PluginCall call) {
        String sourcePath = call.getString("path");
        if (sourcePath == null || sourcePath.trim().isEmpty()) {
            call.reject("Missing staged source path");
            return;
        }
        try {
            File source = new File(sourcePath).getCanonicalFile();
            File allowed = new File(getContext().getCacheDir(), "rahul-export-assets").getCanonicalFile();
            if (!source.getPath().startsWith(allowed.getPath() + File.separator) || !source.isFile()) {
                call.reject("Source must be a staged media file");
                return;
            }

            long startMs = Math.max(0L, call.getLong("startMs", 0L));
            long endMs = call.getLong("endMs", -1L);
            MediaItem.Builder itemBuilder = new MediaItem.Builder().setUri(Uri.fromFile(source));
            if (endMs > startMs) {
                itemBuilder.setClippingConfiguration(
                    new MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                        .setEndPositionMs(endMs)
                        .build());
            }
            EditedMediaItem edited = new EditedMediaItem.Builder(itemBuilder.build()).build();

            File outDir = new File(getContext().getCacheDir(), "rahul-export-output");
            if (!outDir.exists() && !outDir.mkdirs()) throw new IllegalStateException("Cannot create export folder");
            Job job = new Job();
            job.output = new File(outDir, "native_" + UUID.randomUUID() + ".mp4");
            job.transformer = new Transformer.Builder(getContext())
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition composition, ExportResult result) {
                        try {
                            job.galleryUri = publishToGallery(getContext(), job.output).toString();
                            job.state = "completed";
                            job.progress = 100;
                        } catch (Exception e) {
                            job.state = "error";
                            job.error = "Gallery save failed: " + e.getMessage();
                        }
                    }

                    @Override
                    public void onError(Composition composition, ExportResult result, ExportException exception) {
                        job.state = "error";
                        job.error = exception.getMessage() == null ? "Media3 export failed" : exception.getMessage();
                    }
                })
                .build();

            String id = UUID.randomUUID().toString();
            jobs.put(id, job);
            job.transformer.start(edited, job.output.getAbsolutePath());
            JSObject result = new JSObject();
            result.put("id", id);
            result.put("state", job.state);
            call.resolve(result);
        } catch (Exception e) {
            call.reject("Could not start native export: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    @OptIn(markerClass = UnstableApi.class)
    public void status(PluginCall call) {
        String id = call.getString("id");
        Job job = id == null ? null : jobs.get(id);
        if (job == null) {
            call.reject("Unknown export job");
            return;
        }
        if ("running".equals(job.state) && job.transformer != null) {
            ProgressHolder holder = new ProgressHolder();
            int state = job.transformer.getProgress(holder);
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) job.progress = holder.progress;
        }
        JSObject result = new JSObject();
        result.put("state", job.state);
        result.put("progress", job.progress);
        result.put("error", job.error);
        result.put("uri", job.galleryUri);
        call.resolve(result);
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        String id = call.getString("id");
        Job job = id == null ? null : jobs.get(id);
        if (job != null && "running".equals(job.state)) {
            job.transformer.cancel();
            job.state = "cancelled";
            if (job.output != null) job.output.delete();
        }
        call.resolve();
    }

    private static Uri publishToGallery(Context context, File file) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, "RahulVideo_" + System.currentTimeMillis() + ".mp4");
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + ALBUM);
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
        }
        Uri collection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        Uri uri = context.getContentResolver().insert(collection, values);
        if (uri == null) throw new IllegalStateException("Could not create Gallery entry");
        try (FileInputStream input = new FileInputStream(file);
             OutputStream output = context.getContentResolver().openOutputStream(uri)) {
            if (output == null) throw new IllegalStateException("Could not open Gallery output");
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
        } catch (Exception e) {
            context.getContentResolver().delete(uri, null, null);
            throw e;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Video.Media.IS_PENDING, 0);
            context.getContentResolver().update(uri, ready, null, null);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        return uri;
    }
}
