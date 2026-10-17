package io.github.kirbylink.mpv;

import java.util.List;

/**
 * Provides the MPV command-line options that make seeking frame-accurate.
 *
* <p>These options mirror the settings that users previously had to apply
   * manually in {@code mpv.conf}. They are shared by every MPV launch so that
   * all seeks are performed with identical frame accuracy:</p>
 *
 * <ul>
 *   <li>{@code --hr-seek=yes} – frame-accurate seeking instead of keyframe
 *       seeking, so EDL start/end boundaries and absolute seeks are honoured
 *       exactly.</li>
 *   <li>{@code --demuxer-lavf-o=fflags=+genpts} – forces FFmpeg's libavformat
 *       demuxer to generate timestamps from the packet data, fixing timestamp
 *       gaps in .avi / MPEG-2 container files.</li>
 *   <li>{@code --demuxer-max-bytes=150M} – normalises the demuxer buffer so
 *       long EDL ranges do not close prematurely.</li>
 *   <li>{@code --demuxer-readahead-secs=1} – keeps read-ahead minimal to
 *       reduce latency on seeks.</li>
 *   <li>{@code --video-sync=audio} – anchors video to audio timestamps for
 *       stable timing when the video has an audio track.</li>
 * </ul>
 */
public final class MpvFrameAccurateFlags {

  private MpvFrameAccurateFlags() {
    // utility class
  }

  /**
   * Returns the MPV command-line options that enable frame-accurate seeking.
   *
   * <p>The caller is responsible for prepending the player path and appending
   * the file/EDL to be played.</p>
   *
   * @return an unmodifiable list of MPV option strings
   */
  public static List<String> flags() {
    return List.of(
        "--hr-seek=yes",
        "--demuxer-lavf-o=fflags=+genpts",
        "--demuxer-max-bytes=150M",
        "--demuxer-readahead-secs=1",
        "--video-sync=audio");
  }
}