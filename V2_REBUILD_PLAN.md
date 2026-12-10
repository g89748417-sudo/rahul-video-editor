# Rahul Video Editor 2.0 — Rebuild Plan

## Safety and preservation
- Keep `main` unchanged as the current fallback.
- Develop 2.0 on `v2-rebuild-planning`.
- Do not replace the existing editor until feature parity and export validation pass.
- Preserve the current project-draft database and implement explicit schema migrations.

## Existing feature inventory (from current `index.html`)
- Dark editor workspace with preview canvas, transport controls, tool strip, bottom tool panel, timeline, and fullscreen preview.
- Multiple video clips, clip selection, splitting/deleting, clip ordering and batch handling.
- Two music tracks, audio controls, clip volume, and timeline placement.
- Image overlays with positioning and timing controls.
- Clip speed controls, crop/presentation modes, undo/redo, and timeline zoom/playhead.
- IndexedDB project drafts with autosave, media-asset storage, restore, copy, and delete.
- Android gallery saving and native export bridge, with a browser MediaRecorder fallback.

This is a source-code inventory, not a claim that every feature is currently bug-free.

## Target architecture
1. **UI layer:** retain the current dashboard/editor visual language and interaction model; separate screens and tool panels from editing logic.
2. **Project model:** typed, versioned project/timeline data with stable asset IDs, explicit source in/out points, timeline positions, transforms, audio gain, and speed curves.
3. **Media layer:** centralized import, metadata probing, staged-file validation, thumbnail/preview lifecycle, and deterministic resource cleanup.
4. **Preview renderer:** preview-only playback path; it must not be used as the export clock.
5. **Export engine:** native, offline Media3 Transformer pipeline as the primary Android export path. Build a composition from normalized clip timing and explicit audio/video tracks; standardize audio format, validate effect ordering, and ensure all sequences terminate consistently. Avoid relying on real-time screen recording for production export.
6. **Storage layer:** preserve IndexedDB drafts and media blobs with migrations, recovery checks, and safe cleanup.
7. **Diagnostics:** structured export job IDs, stage progress, source/output timestamps, format metadata, and actionable errors.

## Required editing capabilities
- Multiple video clips on a primary timeline.
- Two music/audio tracks and clip-volume controls.
- Image overlays with fit, fill/cover, stretch, placement, and visible time range.
- Per-clip trim, split, reorder, speed, and crop/aspect controls.
- Undo/redo, zoom, playhead seeking, fullscreen preview.
- Autosaved named projects and draft restoration.
- Export to Android gallery.

## Export validation gates
- One video clip, no effects.
- Multiple clips with cuts.
- Trimmed clips at non-zero source positions.
- Constant and variable speed clips.
- Overlay enabled/disabled and all overlay sizing modes.
- Music at timeline zero and at a later start position.
- 44.1 kHz and 48 kHz audio sources; mono and stereo inputs.
- Mixed video/audio/overlay timeline and long-duration export.
- Background interruption, cancel, low-storage, and missing-source handling.

For each test, verify output duration, decodability, monotonic timestamps, audio/video continuity, expected dimensions/frame rate, and successful gallery write. A successful Gradle build alone is not export validation.

## Implementation sequence
1. Complete source and build-workflow inventory; identify every native plugin and CI entry point.
2. Write regression tests around the project model and export composition builder.
3. Refactor the export pipeline behind a stable interface while retaining the old path as a temporary fallback.
4. Implement and validate the native offline export path in small increments.
5. Reconnect the existing UI to the new engine without changing user-facing controls unnecessarily.
6. Run CI, inspect APK artifact, then perform real-device export tests before promoting the branch.

## Build and native-export findings
- The Android project is generated in CI by `npx cap add android`; the native Java plugins are copied from repository-root source files.
- The native offline Media3 Transformer implementation already exists in `Media3ExportPlugin.java`; 2.0 should stabilize/refactor it rather than assume there is no native exporter.
- The editor UI includes both a native timeline-export bridge and a real-time MediaRecorder fallback. The fallback cannot be treated as equivalent to a deterministic offline export path.
- CI runs Python source-level regression checks, then builds a debug APK. Those tests explicitly do not render media, so they cannot prove export playback correctness.
- The current workflow is `.github/workflows/build-apk.yml`; it runs on manual dispatch, pushes to `main`, and PRs targeting `main`.

## Current status
- Planning branch created from `main`.
- UI, project-draft, native-export, and CI entry points inventoried.
- No application code has been changed yet.
- No APK has been built or claimed as tested.
