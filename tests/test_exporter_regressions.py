#!/usr/bin/env python3
"""Source-level regression checks for Rahul Video Editor's native exporter.

These checks do not render media. They guard critical exporter invariants in CI;
device/emulator playback tests are still required for end-to-end verification.
"""
from pathlib import Path
import unittest

SOURCE = Path("Media3ExportPlugin.java").read_text(encoding="utf-8")
STORE = Path("MediaAssetStorePlugin.java").read_text(encoding="utf-8")


class ExporterRegressionTests(unittest.TestCase):
    def test_timeline_rejects_empty_clip_list(self):
        self.assertIn('clips == null || clips.length() == 0', SOURCE)

    def test_timeline_has_clip_count_limit(self):
        self.assertIn('clips.length() > 200', SOURCE)

    def test_video_sources_are_confined_to_staging_directory(self):
        self.assertIn('getCanonicalFile()', SOURCE)
        self.assertIn('startsWith(allowed.getPath() + File.separator)', SOURCE)

    def test_video_sources_must_be_readable_and_nonempty(self):
        self.assertIn('!source.canRead()', SOURCE)
        self.assertIn('stagedBytes <= 0L', SOURCE)
        self.assertIn('new FileInputStream(source)', SOURCE)

    def test_video_duration_controls_timeline_endpoint(self):
        self.assertIn('videoDurationMs += outputDurationMs', SOURCE)
        self.assertIn('videoDurationMs <= 0L', SOURCE)

    def test_music_is_limited_to_two_tracks(self):
        self.assertIn('Math.min(2, audioTracks.length())', SOURCE)

    def test_music_is_trimmed_to_project_endpoint(self):
        self.assertIn('videoDurationMs - timelineStartMs', SOURCE)
        self.assertIn('setEndPositionMs(effectiveSourceEndMs)', SOURCE)

    def test_overlay_visibility_uses_presentation_time(self):
        self.assertIn('presentationTimeUs >= showStartUs && presentationTimeUs < showEndUs', SOURCE)

    def test_overlay_modes_include_fit_fill_and_stretch(self):
        self.assertIn('"fit".equals(overlayMode)', SOURCE)
        self.assertIn('"fill".equals(overlayMode)', SOURCE)
        self.assertIn('"stretch".equals(overlayMode)', SOURCE)

    def test_export_errors_delete_partial_output(self):
        self.assertIn('deletePartialOutput(job);', SOURCE)
        self.assertIn('cleanupInputs(job);', SOURCE)

    def test_cancel_marks_job_and_deletes_partial_output(self):
        self.assertIn('job.state = "cancelled";', SOURCE)
        self.assertIn('job.output.delete();', SOURCE)

    def test_success_marks_progress_complete(self):
        self.assertIn('job.state = "completed";', SOURCE)
        self.assertIn('job.progress = 100;', SOURCE)

    def test_staging_chunks_have_a_size_limit(self):
        self.assertIn('MAX_CHUNK_CHARS = 1400000', STORE)
        self.assertIn('data.length() > MAX_CHUNK_CHARS', STORE)

    def test_staging_finish_closes_and_validates_file(self):
        self.assertIn('session.stream.flush();', STORE)
        self.assertIn('session.stream.close();', STORE)
        self.assertIn('session.file.length() <= 0L', STORE)
        self.assertIn('session.file.canRead()', STORE)

    def test_staging_delete_is_confined_to_private_folder(self):
        self.assertIn('getCanonicalFile()', STORE)
        self.assertIn('canonicalRoot.getPath() + File.separator', STORE)

    def test_staging_abort_discards_partial_file(self):
        self.assertIn('sessions.remove(id)', STORE)
        self.assertIn('session.file.delete();', STORE)

    def test_staging_sessions_are_cleaned_on_plugin_destroy(self):
        self.assertIn('protected void handleOnDestroy()', STORE)
        self.assertIn('sessions.clear();', STORE)


    def test_single_clip_export_requires_staged_readable_file(self):
        self.assertIn('Source must be a staged media file', SOURCE)
        self.assertIn('Staged source is empty or unreadable', SOURCE)
        self.assertIn('Missing staged source path', SOURCE)

    def test_music_sources_are_confined_to_staging(self):
        self.assertIn('audioSource.getPath().startsWith(allowed.getPath() + File.separator)', SOURCE)
        self.assertIn('Music source is missing, empty, or unreadable', SOURCE)

    def test_music_trim_range_is_validated(self):
        self.assertIn('sourceEndMs <= sourceStartMs', SOURCE)
        self.assertIn('Music clip has an invalid trim range', SOURCE)

    def test_music_volume_is_clamped(self):
        self.assertIn('Math.max(0, Math.min(100, volumePercent)) / 100f', SOURCE)

    def test_clip_volume_is_clamped(self):
        self.assertIn('Math.max(0, Math.min(100, clipVolumePercent)) / 100f', SOURCE)

    def test_speed_values_are_bounded(self):
        self.assertIn('Math.min(16f', SOURCE)
        self.assertIn('Math.max(0.0625f', SOURCE)

    def test_speed_ramp_has_smooth_interpolation(self):
        self.assertIn('x * x * (3.0f - 2.0f * x)', SOURCE)
        self.assertIn('getNextSpeedChangeTimeUs', SOURCE)

    def test_overlay_bitmap_decode_is_checked(self):
        self.assertIn('if (bitmap == null) throw new IllegalArgumentException("Could not decode image overlay")', SOURCE)

    def test_overlay_bitmap_size_is_downsampled(self):
        self.assertIn('> 2048) sample *= 2', SOURCE)

    def test_gallery_failure_removes_incomplete_media_entry(self):
        self.assertIn('context.getContentResolver().delete(uri, null, null)', SOURCE)

    def test_gallery_output_is_marked_ready_after_copy(self):
        self.assertIn('MediaStore.Video.Media.IS_PENDING, 0', SOURCE)

    def test_cancel_only_affects_running_job(self):
        self.assertIn('job != null && "running".equals(job.state)', SOURCE)


    def test_export_logs_clip_timing_and_speed_parameters(self):
        self.assertIn('clip_timing index=', SOURCE)
        self.assertIn('sourceStartMs=', SOURCE)
        self.assertIn('outputDurationMs=', SOURCE)
        self.assertIn('speed=', SOURCE)

    def test_export_logs_audio_sequence_timing(self):
        self.assertIn('audio_sequence track=', SOURCE)
        self.assertIn('timelineStartMs=', SOURCE)
        self.assertIn('effectiveSourceEndMs', SOURCE)

    def test_export_logs_asset_count_bytes_and_output_profile(self):
        self.assertIn('request_validated clips=', SOURCE)
        self.assertIn('uniqueAssets=', SOURCE)
        self.assertIn('assetBytes=', SOURCE)
        self.assertIn('output=1280x720', SOURCE)
        self.assertIn('MimeTypes.VIDEO_H264', SOURCE)
        self.assertIn('MimeTypes.AUDIO_AAC', SOURCE)

    def test_export_logs_job_lifecycle(self):
        self.assertIn('job_started id=', SOURCE)
        self.assertIn('job_completed outputBytes=', SOURCE)
        self.assertIn('job_failed inputs=', SOURCE)
        self.assertIn('job_cancelled id=', SOURCE)

    def test_timeline_rejects_nonpositive_output_clip_duration(self):
        self.assertIn('outputDurationMs <= 0L', SOURCE)


if __name__ == "__main__":
    unittest.main(verbosity=2)
