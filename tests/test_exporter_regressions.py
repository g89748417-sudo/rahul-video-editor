#!/usr/bin/env python3
"""Source-level regression checks for Rahul Video Editor's native exporter.

These checks do not render media. They guard critical exporter invariants in CI;
device/emulator playback tests are still required for end-to-end verification.
"""
from pathlib import Path
import unittest

SOURCE = Path("Media3ExportPlugin.java").read_text(encoding="utf-8")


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


if __name__ == "__main__":
    unittest.main(verbosity=2)
