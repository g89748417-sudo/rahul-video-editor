# Rahul Video Editor 2.0 — Export Pipeline Audit

## Current Android export flow

1. The editor's Save button calls `exportVideo()`.
2. On a native Capacitor build, it selects `exportNativeTimeline()`; the browser MediaRecorder path is not selected.
3. JavaScript gathers each unique video, audio, and image asset referenced by the project.
4. Each Blob is sent to `MediaAssetStore` through sequential 1 MiB Base64 chunks (`begin → append* → finish`). The native plugin writes each file under the app-private `files/rahul-export-assets` directory and returns its path and byte count.
5. JavaScript builds the native request:
   - video clips are sent in timeline order with source trim, precomputed output duration, clip volume, speed curve, crop, and overlapping image overlays;
   - each of the two music lanes is sent with timeline start and source trim;
   - track volume is sent separately.
6. `Media3ExportPlugin.startTimeline()` validates staged files, builds a video sequence plus audio-only music sequences, then starts Media3 Transformer.
7. Transformer writes a temporary MP4 in cache. On success, the native plugin copies it into Android MediaStore under `Movies/Rahul Video Editor`; on error it deletes the partial output.
8. JavaScript polls job status and deletes temporary staged source copies only after a terminal state.

## Confirmed observations

- Android uses native Media3 Transformer, not preview recording, for this timeline export path.
- The browser fallback records the preview in real time and is a separate implementation.
- All media assets are restaged for each export. The JS bridge transfers them serially, one Base64 chunk at a time.
- The UI's preparation message reports asset count, not bytes or per-file transfer progress.
- The native plugin creates one audio-only composition sequence per music clip, not one sequence per music lane.
- The video endpoint is computed in JavaScript and passed as each clip's `durationMs`; native audio is clipped to this endpoint.
- The native exporter applies a fixed 1280×720 output presentation and H.264/AAC output.
- Current Python CI tests inspect source-code invariants only. They do not invoke Media3, decode an exported file, or validate playback on a device.
- The workflow's push trigger names only `main`; a push to the planning branch will not automatically run that push workflow. A PR targeting `main` or manual dispatch is needed.

## Risks to validate before changing code

1. **Muxer timeout root cause is not yet proven.** The reported 7002 error means Media3 stopped receiving output samples; source inspection alone cannot identify whether the stalled sequence is video, clip audio, or a music sequence.
2. **Speed-duration agreement.** JavaScript integrates the speed curve to calculate clip duration; native Media3 uses a separate speed provider with periodic change notifications. Compare actual rendered timestamps and duration for constant and ramped speed clips.
3. **Audio composition.** Validate short/long music clips, offsets, overlapping music clips, clips ending exactly at the video endpoint, silent source videos, and mono/stereo sample-rate combinations.
4. **Overlay memory and timing.** Each clip builds its own overlay effects and decodes bitmaps. Test overlays spanning cuts and large images, and measure memory during multi-clip exports.
5. **Staging latency and storage.** Measure bytes, copy duration, and free-space failures. Repeatedly copying every asset can make preparation slow; any cache/reuse optimization must preserve source integrity and safe cleanup.
6. **Job lifecycle.** Test cancel during staging, cancel during rendering, activity background/foreground, plugin/activity destruction, and cleanup after native errors. Do not delete staged files while Transformer may still be reading them.

## Implemented diagnostic instrumentation

The planning branch now logs structured Android Logcat events under the tag `RahulVideoExporter`:

- Per-video-clip source byte size, source trim, calculated timeline start, output duration, and speed configuration.
- Per-music-clip lane, timeline offset, source trim, effective duration, and gain.
- Validated request totals: clip count, audio sequence count, unique staged input count, total staged bytes, timeline duration, and H.264/AAC 1280×720 output profile.
- Job start, completion (including output byte size), failure context, and cancellation progress.
- Existing Media3 error code/name, cause, and internal trace remain included on render failures.

The native request now rejects any video clip whose calculated output duration is zero or negative instead of silently building a zero-duration segment.

New source-level regression checks cover these diagnostics and the duration guard. These checks verify source invariants only; they do not establish that Android compilation or real media rendering succeeds. No APK build or physical-device export test has been run for these changes.

## Next implementation task
Add deterministic, testable export-request validation and diagnostics before attempting a risky exporter rewrite. Record a job's asset count/bytes, clip timing, speed parameters, audio sequence timing, output profile, and lifecycle transitions. Then use real-device export samples to isolate the 7002 timeout.
