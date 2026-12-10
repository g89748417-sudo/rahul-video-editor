package com.rahul.videoeditor;

import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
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
import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.OverlaySettings;
import androidx.media3.common.audio.GainProcessor;
import androidx.media3.common.audio.SpeedProvider;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.Composition;
import androidx.media3.effect.BitmapOverlay;
import androidx.media3.effect.DebugTraceUtil;
import androidx.media3.effect.Crop;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.TextureOverlay;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.StaticOverlaySettings;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native Media3 timeline exporter. Renders ordered trimmed clips and up to two
 * independent music tracks, applies per-track gain, and publishes MP4 output to Gallery.
 */
@CapacitorPlugin(name = "Media3Export")
public class Media3ExportPlugin extends Plugin {
    private static final String ALBUM = "Rahul Video Editor";
    private static final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private static final class Job {
        Transformer transformer;
        File output;
        volatile String state = "running";
        volatile String error = "";
        volatile String galleryUri = "";
        volatile int progress = 0;
        final List<File> inputs = new ArrayList<>();
        final List<Bitmap> overlayBitmaps = new ArrayList<>();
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
            File allowed = new File(getContext().getFilesDir(), "rahul-export-assets").getCanonicalFile();
            if (!source.getPath().startsWith(allowed.getPath() + File.separator) || !source.isFile()) {
                call.reject("Source must be a staged media file");
                return;
            }
            if (!source.canRead() || source.length() <= 0L) {
                call.reject("Staged source is empty or unreadable. Re-add the media and retry.");
                return;
            }
            try (FileInputStream probe = new FileInputStream(source)) {
                if (probe.read() < 0) {
                    call.reject("Staged source could not be read. Re-add the media and retry.");
                    return;
                }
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
                // Always transcode trimmed clips instead of relying on trim/transmux optimization.
                .experimentalSetTrimOptimizationEnabled(false)
                // Start the output on a video frame, avoiding audio-leading timestamps.
                .setEnsureFileStartsOnVideoFrameEnabled(true)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition composition, ExportResult result) {
                        try {
                            job.galleryUri = publishToGallery(getContext(), job.output).toString();
                            job.state = "completed";
                            job.progress = 100;
                            ExportForegroundService.stop(getContext());
                        } catch (Exception e) {
                            job.state = "error";
                            job.error = "Gallery save failed: " + e.getMessage();
                            android.util.Log.e("RahulVideoExporter", "job_gallery_publish_failed " + job.error, e);
                            deletePartialOutput(job);
                            ExportForegroundService.stop(getContext());
                        }
                    }

                    @Override
                    public void onError(Composition composition, ExportResult result, ExportException exception) {
                        job.state = "error";
                        job.error = exception.getMessage() == null ? "Media3 export failed" : exception.getMessage();
                        deletePartialOutput(job);
                        ExportForegroundService.stop(getContext());
                    }
                })
                .build();

            String id = UUID.randomUUID().toString();
            jobs.put(id, job);
            ExportForegroundService.start(getContext());
            job.transformer.start(edited, job.output.getAbsolutePath());
            JSObject result = new JSObject();
            result.put("id", id);
            result.put("state", job.state);
            call.resolve(result);
        } catch (Exception e) {
            ExportForegroundService.stop(getContext());
            call.reject("Could not start native export: " + e.getMessage(), e);
        }
    }

    /**
     * Native multi-clip timeline export. Clips are concatenated in order with
     * source trims, clip volume and two independent music sequences.
     */
    @PluginMethod
    @OptIn(markerClass = UnstableApi.class)
    public void startTimeline(PluginCall call) {
        try {
            // Capture Media3's internal pipeline events so muxer timeouts identify the stalled stage.
            DebugTraceUtil.enableTracing = true;
            DebugTraceUtil.reset();
            JSONArray clips = call.getData().getJSONArray("clips");
            if (clips == null || clips.length() == 0) {
                call.reject("Timeline has no video clips");
                return;
            }
            if (clips.length() > 200) {
                call.reject("Timeline is too large for this export stage");
                return;
            }

            File allowed = new File(getContext().getFilesDir(), "rahul-export-assets").getCanonicalFile();
            List<EditedMediaItem> items = new ArrayList<>();
            Job job = new Job();
            // Video clips define the project endpoint; music must not extend it.
            long videoDurationMs = 0L;

            for (int i = 0; i < clips.length(); i++) {
                JSONObject clip = clips.getJSONObject(i);
                String path = clip.optString("path", "");
                if (path.isEmpty()) throw new IllegalArgumentException("Clip " + (i + 1) + " has no staged source");
                File source = new File(path).getCanonicalFile();
                boolean insideStaging = source.getPath().startsWith(allowed.getPath() + File.separator);
                if (!insideStaging) {
                    throw new IllegalArgumentException("Clip " + (i + 1) + " staged source is outside the app staging folder. Re-add the media and retry.");
                }
                if (!source.exists() || !source.isFile()) {
                    throw new IllegalArgumentException("Clip " + (i + 1) + " staged file does not exist: " + source.getName());
                }
                if (!source.canRead()) {
                    throw new IllegalArgumentException("Clip " + (i + 1) + " staged file is not readable: " + source.getName());
                }
                long stagedBytes = source.length();
                android.util.Log.i("RahulVideoExporter", "clip_validate index=" + (i + 1) + " bytes=" + stagedBytes);
                if (stagedBytes <= 0L) {
                    throw new IllegalArgumentException("Clip " + (i + 1) + " staged file is empty: " + source.getName());
                }
                try (FileInputStream probe = new FileInputStream(source)) {
                    if (probe.read() < 0) throw new IOException("Clip " + (i + 1) + " staged file could not be read: " + source.getName());
                }

                long startMs = Math.max(0L, clip.optLong("startMs", 0L));
                long endMs = clip.optLong("endMs", -1L);
                long outputDurationMs = Math.max(0L, clip.optLong("durationMs", endMs > startMs ? endMs - startMs : 0L));
                long clipTimelineStartMs = videoDurationMs;
                if (outputDurationMs <= 0L) throw new IllegalArgumentException("Clip " + (i + 1) + " has an invalid output duration");
                videoDurationMs += outputDurationMs;
                android.util.Log.i("RahulVideoExporter", "clip_timing index=" + (i + 1) + " timelineStartMs=" + clipTimelineStartMs + " sourceStartMs=" + startMs + " sourceEndMs=" + endMs + " outputDurationMs=" + outputDurationMs + " speed=" + (clip.optJSONObject("speed") == null ? "default" : clip.optJSONObject("speed").toString()));
                MediaItem.Builder itemBuilder = new MediaItem.Builder().setUri(Uri.fromFile(source));
                if (endMs > startMs) {
                    itemBuilder.setClippingConfiguration(
                        new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(startMs)
                            .setEndPositionMs(endMs)
                            .build());
                }
                int clipVolumePercent = clip.optInt("volume", 100);
                float clipGain = Math.max(0, Math.min(100, clipVolumePercent)) / 100f;
                List<Effect> videoEffects = buildVideoEffects(source, clip, allowed, job);
                EditedMediaItem.Builder editedBuilder = new EditedMediaItem.Builder(itemBuilder.build())
                    .setEffects(new Effects(Collections.singletonList(createGainProcessor(clipGain)), videoEffects));
                JSONObject speed = clip.optJSONObject("speed");
                if (speed != null) editedBuilder.setSpeed(createSpeedProvider(speed, startMs));
                items.add(editedBuilder.build());
                if (!job.inputs.contains(source)) job.inputs.add(source);
            }

if (videoDurationMs <= 0L) throw new IllegalArgumentException("Could not determine the video timeline duration");

            List<EditedMediaItemSequence> sequences = new ArrayList<>();
            sequences.add(EditedMediaItemSequence.withAudioAndVideoFrom(items));

            // Every music clip gets its own audio-only sequence. Composition mixes
            // these sequences, so clips may overlap on either music lane without loss.
            JSONArray audioTracks = call.getData().optJSONArray("audioTracks");
            JSONArray trackVolumes = call.getData().optJSONArray("trackVolumes");
            if (audioTracks != null) {
                for (int trackIndex = 0; trackIndex < Math.min(2, audioTracks.length()); trackIndex++) {
                    JSONArray audioClips = audioTracks.optJSONArray(trackIndex);
                    if (audioClips == null) continue;
                    int volumePercent = trackVolumes == null ? 100 : trackVolumes.optInt(trackIndex, 100);
                    final float gain = Math.max(0, Math.min(100, volumePercent)) / 100f;
                    for (int audioIndex = 0; audioIndex < audioClips.length(); audioIndex++) {
                        JSONObject audio = audioClips.getJSONObject(audioIndex);
                        String audioPath = audio.optString("path", "");
                        if (audioPath.isEmpty()) throw new IllegalArgumentException("Music clip has no staged source");
                        File audioSource = new File(audioPath).getCanonicalFile();
                        if (!audioSource.getPath().startsWith(allowed.getPath() + File.separator) || !audioSource.isFile() || !audioSource.canRead() || audioSource.length() <= 0L) {
                            throw new IllegalArgumentException("Music source is missing, empty, or unreadable");
                        }
                        long timelineStartMs = Math.max(0L, audio.optLong("timelineStartMs", 0L));
                        long sourceStartMs = Math.max(0L, audio.optLong("sourceStartMs", 0L));
                        long sourceEndMs = audio.optLong("sourceEndMs", -1L);
                        if (sourceEndMs <= sourceStartMs) throw new IllegalArgumentException("Music clip has an invalid trim range");
                        if (timelineStartMs >= videoDurationMs) continue;
                        long clippedAudioMs = Math.min(sourceEndMs - sourceStartMs, videoDurationMs - timelineStartMs);
                        if (clippedAudioMs <= 0L) continue;
                        long effectiveSourceEndMs = sourceStartMs + clippedAudioMs;
                        android.util.Log.i("RahulVideoExporter", "audio_sequence track=" + trackIndex + " clip=" + audioIndex + " timelineStartMs=" + timelineStartMs + " sourceStartMs=" + sourceStartMs + " sourceEndMs=" + effectiveSourceEndMs + " durationMs=" + clippedAudioMs + " gain=" + gain);
                        MediaItem audioItem = new MediaItem.Builder()
                            .setUri(Uri.fromFile(audioSource))
                            .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(sourceStartMs).setEndPositionMs(effectiveSourceEndMs).build())
                            .build();
                        GainProcessor.GainProvider provider = new GainProcessor.GainProvider() {
                            @Override public float getGainFactorAtSamplePosition(long samplePosition, int sampleRate) {
                                return gain;
                            }
                            @Override public long isUnityUntil(long samplePosition, int sampleRate) {
                                return gain >= 0.9999f ? C.TIME_END_OF_SOURCE : C.TIME_UNSET;
                            }
                        };
                        Effects effects = new Effects(Collections.singletonList(new GainProcessor(provider)), Collections.emptyList());
                        EditedMediaItem audioEditedItem = new EditedMediaItem.Builder(audioItem).setEffects(effects).build();
                        EditedMediaItemSequence.Builder audioSequence =
                            new EditedMediaItemSequence.Builder(Collections.singleton(C.TRACK_TYPE_AUDIO));
                        if (timelineStartMs > 0L) audioSequence.addGap(timelineStartMs * 1000L);
                        audioSequence.addItem(audioEditedItem);
                        sequences.add(audioSequence.build());
                        if (!job.inputs.contains(audioSource)) job.inputs.add(audioSource);
                    }
                }
            }
            Composition composition = new Composition.Builder(sequences).build();
            long stagedAssetBytes = 0L;
            for (File input : job.inputs) stagedAssetBytes += input.length();
            android.util.Log.i("RahulVideoExporter", "request_validated clips=" + items.size() + " audioSequences=" + (sequences.size() - 1) + " uniqueAssets=" + job.inputs.size() + " assetBytes=" + stagedAssetBytes + " durationMs=" + videoDurationMs + " output=1280x720 videoMime=" + MimeTypes.VIDEO_H264 + " audioMime=" + MimeTypes.AUDIO_AAC);

            File outDir = new File(getContext().getCacheDir(), "rahul-export-output");
            if (!outDir.exists() && !outDir.mkdirs()) throw new IllegalStateException("Cannot create export folder");
            job.output = new File(outDir, "timeline_" + UUID.randomUUID() + ".mp4");
            job.transformer = new Transformer.Builder(getContext())
                // Always transcode trimmed clips instead of relying on trim/transmux optimization.
                .experimentalSetTrimOptimizationEnabled(false)
                // Start the output on a video frame, avoiding audio-leading timestamps.
                .setEnsureFileStartsOnVideoFrameEnabled(true)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition completedComposition, ExportResult result) {
                        try {
                            long completedOutputBytes = job.output == null ? 0L : job.output.length();
                            job.galleryUri = publishToGallery(getContext(), job.output).toString();
                            job.state = "completed";
                            job.progress = 100;
                            android.util.Log.i("RahulVideoExporter", "job_completed outputBytes=" + completedOutputBytes + " galleryUri=" + job.galleryUri);
                        } catch (Exception e) {
                            job.state = "error";
                            job.error = "Gallery save failed: " + e.getMessage();
                            deletePartialOutput(job);
                        } finally {
                            cleanupInputs(job);
                            ExportForegroundService.stop(getContext());
                        }
                    }

                    @Override
                    public void onError(Composition failedComposition, ExportResult result, ExportException exception) {
                        job.state = "error";
                        android.util.Log.e("RahulVideoExporter", "job_failed inputs=" + job.inputs.size() + " outputBytes=" + (job.output == null ? 0L : job.output.length()));
                        StringBuilder diagnostic = new StringBuilder();
                        diagnostic.append("Media3 export failed");
                        diagnostic.append(" | errorCode=").append(exception.errorCode);
                        diagnostic.append(" | errorName=").append(ExportException.getErrorCodeName(exception.errorCode));
                        diagnostic.append(" | message=").append(exception.getMessage());
                        Throwable cause = exception.getCause();
                        if (cause != null) {
                            diagnostic.append(" | cause=").append(cause.getClass().getName())
                                .append(": ").append(cause.getMessage());
                        }
                        String traceSummary = DebugTraceUtil.generateTraceSummary();
                        if (traceSummary != null && !traceSummary.isEmpty()) {
                            diagnostic.append(" | trace=").append(traceSummary);
                            android.util.Log.e("RahulVideoExporter", "Media3 trace: " + traceSummary);
                        }
                        job.error = diagnostic.toString();
                        android.util.Log.e("RahulVideoExporter", diagnostic.toString(), exception);
                        deletePartialOutput(job);
                        cleanupInputs(job);
                        ExportForegroundService.stop(getContext());
                    }
                })
                .build();

            String id = UUID.randomUUID().toString();
            jobs.put(id, job);
            android.util.Log.i("RahulVideoExporter", "job_started id=" + id + " inputAssets=" + job.inputs.size() + " outputPath=" + job.output.getName());
            ExportForegroundService.start(getContext());
            job.transformer.start(composition, job.output.getAbsolutePath());
            JSObject result = new JSObject();
            result.put("id", id);
            result.put("state", job.state);
            result.put("clipCount", items.size());
            call.resolve(result);
        } catch (Exception e) {
            ExportForegroundService.stop(getContext());
            call.reject("Could not start timeline export: " + e.getMessage(), e);
        }
    }

    private static List<Effect> buildVideoEffects(File source, JSONObject clip, File allowed, Job job) throws Exception {
        List<Effect> effects = new ArrayList<>();
        JSONObject crop = clip.optJSONObject("crop");
        float zoom = crop == null ? 1f : clamp((float) crop.optDouble("zoom", 1.0), 1f, 4f);
        float x = crop == null ? 0.5f : clamp((float) crop.optDouble("x", 0.5), 0f, 1f);
        float y = crop == null ? 0.5f : clamp((float) crop.optDouble("y", 0.5), 0f, 1f);
        String mode = crop == null ? "fit" : crop.optString("mode", "fit");

        int width = 1280;
        int height = 720;
        int sourceWidth = 0;
        int sourceHeight = 0;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(source.getAbsolutePath());
            sourceWidth = parseMetadataInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            sourceHeight = parseMetadataInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = parseMetadataInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (rotation == 90 || rotation == 270) {
                int swap = sourceWidth; sourceWidth = sourceHeight; sourceHeight = swap;
            }
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
        if (sourceWidth > 0 && sourceHeight > 0) {
            float baseScale = "fill".equals(mode)
                ? Math.max(width / (float) sourceWidth, height / (float) sourceHeight)
                : Math.min(width / (float) sourceWidth, height / (float) sourceHeight);
            float visibleX = Math.min(1f, width / (sourceWidth * baseScale * zoom));
            float visibleY = Math.min(1f, height / (sourceHeight * baseScale * zoom));
            if (visibleX < 0.999f || visibleY < 0.999f) {
                float left = -1f + 2f * (1f - visibleX) * x;
                float right = left + 2f * visibleX;
                float top = 1f - 2f * (1f - visibleY) * y;
                float bottom = top - 2f * visibleY;
                effects.add(new Crop(left, right, bottom, top));
            }
        }
        effects.add(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT));

        JSONArray overlays = clip.optJSONArray("overlays");
        if (overlays != null && overlays.length() > 0) {
            List<TextureOverlay> bitmapOverlays = new ArrayList<>();
            for (int i = 0; i < overlays.length(); i++) {
                JSONObject overlay = overlays.getJSONObject(i);
                String path = overlay.optString("path", "");
                if (path.isEmpty()) throw new IllegalArgumentException("Image overlay has no staged source");
                File imageFile = new File(path).getCanonicalFile();
                if (!imageFile.getPath().startsWith(allowed.getPath() + File.separator) || !imageFile.isFile()) {
                    throw new IllegalArgumentException("Image overlay source is not staged");
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(imageFile.getAbsolutePath(), bounds);
                int sample = 1;
                while (Math.max(bounds.outWidth / sample, bounds.outHeight / sample) > 2048) sample *= 2;
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sample;
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap bitmap = BitmapFactory.decodeFile(imageFile.getAbsolutePath(), options);
                if (bitmap == null) throw new IllegalArgumentException("Could not decode image overlay");
                job.overlayBitmaps.add(bitmap);
                if (!job.inputs.contains(imageFile)) job.inputs.add(imageFile);

                final long showStartUs = Math.max(0L, overlay.optLong("startMs", 0L)) * 1000L;
                final long showEndUs = Math.max(0L, overlay.optLong("endMs", 0L) * 1000L);
                if (showEndUs <= showStartUs) {
                    bitmap.recycle();
                    job.overlayBitmaps.remove(bitmap);
                    continue;
                }
                final String overlayMode = overlay.optString("mode", "custom");
                final boolean frameMode = "fit".equals(overlayMode) || "fill".equals(overlayMode) || "stretch".equals(overlayMode);
                final float anchorX = frameMode ? 0f : 2f * clamp((float) overlay.optDouble("x", 0.5), 0f, 1f) - 1f;
                final float anchorY = frameMode ? 0f : 1f - 2f * clamp((float) overlay.optDouble("y", 0.5), 0f, 1f);
                final float imageAspect = bitmap.getWidth() / (float) bitmap.getHeight();
                final float frameAspect = 1280f / 720f;
                final float overlayWidth;
                final float overlayHeight;
                if ("stretch".equals(overlayMode)) {
                    overlayWidth = 1f;
                    overlayHeight = 1f;
                } else if ("fit".equals(overlayMode)) {
                    if (imageAspect >= frameAspect) {
                        overlayWidth = 1f;
                        overlayHeight = frameAspect / imageAspect;
                    } else {
                        overlayHeight = 1f;
                        overlayWidth = imageAspect / frameAspect;
                    }
                } else if ("fill".equals(overlayMode)) {
                    if (imageAspect >= frameAspect) {
                        overlayHeight = 1f;
                        overlayWidth = imageAspect / frameAspect;
                    } else {
                        overlayWidth = 1f;
                        overlayHeight = frameAspect / imageAspect;
                    }
                } else {
                    overlayWidth = clamp((float) overlay.optDouble("width", 0.3), 0.01f, 1f);
                    float naturalHeight = overlayWidth / imageAspect * frameAspect;
                    overlayHeight = clamp((float) overlay.optDouble("height", naturalHeight), 0.01f, 1f);
                }
                final StaticOverlaySettings visibleSettings = new StaticOverlaySettings.Builder()
                    .setOverlayFrameAnchor(0f, 0f)
                    .setBackgroundFrameAnchor(anchorX, anchorY)
                    .setScale(overlayWidth, overlayHeight)
                    .build();
                final StaticOverlaySettings hiddenSettings = new StaticOverlaySettings.Builder()
                    .setAlphaScale(0f).build();
                bitmapOverlays.add(new BitmapOverlay() {
                    @Override public Bitmap getBitmap(long presentationTimeUs) { return bitmap; }
                    @Override public OverlaySettings getOverlaySettings(long presentationTimeUs) {
                        return presentationTimeUs >= showStartUs && presentationTimeUs < showEndUs
                            ? visibleSettings : hiddenSettings;
                    }
                });
            }
            if (!bitmapOverlays.isEmpty()) effects.add(new OverlayEffect(bitmapOverlays));
        }
        return effects;
    }

    private static int parseMetadataInt(String value) {
        try { return value == null ? 0 : Integer.parseInt(value); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static GainProcessor createGainProcessor(float gain) {
        GainProcessor.GainProvider provider = new GainProcessor.GainProvider() {
            @Override public float getGainFactorAtSamplePosition(long samplePosition, int sampleRate) { return gain; }
            @Override public long isUnityUntil(long samplePosition, int sampleRate) {
                return gain >= 0.9999f ? C.TIME_END_OF_SOURCE : C.TIME_UNSET;
            }
        };
        return new GainProcessor(provider);
    }

    private static SpeedProvider createSpeedProvider(JSONObject speed, long sourceStartMs) {
        final String mode = speed.optString("mode", "c");
        final float constant = Math.max(0.0625f, Math.min(16f, (float) speed.optDouble("c", 1.0)));
        final float s0 = Math.max(0.0625f, Math.min(16f, (float) speed.optDouble("s0", 1.0)));
        final float target = Math.max(0.0625f, Math.min(16f, (float) speed.optDouble("t", 1.0)));
        final float s1 = Math.max(0.0625f, Math.min(16f, (float) speed.optDouble("s1", 1.0)));
        final double a = speed.optDouble("a", 0.0);
        final double b = speed.optDouble("b", 0.0);
        final double startSeconds = sourceStartMs / 1000.0;
        return new SpeedProvider() {
            private float smooth(float x) {
                x = Math.max(0.0f, Math.min(1.0f, x));
                return x * x * (3.0f - 2.0f * x);
            }
            @Override public float getSpeed(long timeUs) {
                if ("c".equals(mode)) return constant;
                double sourceSeconds = startSeconds + Math.max(0L, timeUs) / 1000000.0;
                if (sourceSeconds <= a) return s0;
                if (sourceSeconds >= b || b <= a) return s1;
                double middle = (a + b) / 2.0;
                if (sourceSeconds < middle) {
                    float f = smooth((float) ((sourceSeconds - a) / (middle - a)));
                    return s0 + (target - s0) * f;
                }
                float f = smooth((float) ((sourceSeconds - middle) / (b - middle)));
                return target + (s1 - target) * f;
            }
            @Override public long getNextSpeedChangeTimeUs(long timeUs) {
                if ("c".equals(mode) || b <= a || startSeconds + Math.max(0L, timeUs) / 1000000.0 >= b) {
                    return C.TIME_UNSET;
                }
                return timeUs + 33333L;
            }
        };
    }

    private static Effects audioGainEffects(float gain) {
        return new Effects(Collections.singletonList(createGainProcessor(gain)), Collections.emptyList());
    }

    private static void deletePartialOutput(Job job) {
        if (job != null && job.output != null && job.output.exists()) {
            //noinspection ResultOfMethodCallIgnored
            job.output.delete();
        }
    }

    private static void cleanupInputs(Job job) {
        for (Bitmap bitmap : job.overlayBitmaps) {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
        }
        job.overlayBitmaps.clear();
        // Inputs are persistent staged assets shared by the editor and may be
        // referenced by later exports. Never delete them when an export job ends.
        // Staged-asset lifecycle/eviction must be handled by the staging manager,
        // not by an individual export job.
        job.inputs.clear();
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
            android.util.Log.w("RahulVideoExporter", "job_cancelled id=" + id + " progress=" + job.progress);
            job.transformer.cancel();
            job.state = "cancelled";
            cleanupInputs(job);
            ExportForegroundService.stop(getContext());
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
