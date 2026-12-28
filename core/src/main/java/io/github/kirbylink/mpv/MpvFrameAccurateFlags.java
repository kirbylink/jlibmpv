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
 *   <li>{@code --hr-seek=yes} - frame-accurate seeking instead of keyframe
 *       seeking, so EDL start/end boundaries and absolute seeks are honoured
 *       exactly.</li>
 *   <li>{@code --demuxer-max-bytes=150M} - normalises the demuxer buffer so
 *       long EDL ranges do not close prematurely.</li>
 *   <li>{@code --demuxer-readahead-secs=1} - keeps read-ahead minimal to
 *       reduce latency on seeks.</li>
 *   <li>{@code --video-sync=audio} - anchors video to audio timestamps for
 *       stable timing when the video has an audio track.</li>
 * </ul>
 *
 * <p>Deliberately <em>not</em> included is {@code --demuxer-lavf-o=fflags=+genpts}.
 * It used to be part of this list, but for H.264 streams with B-frames whose
 * packets carry DTS only, libavformat regenerates timestamps that can be off by
 * the reordering delay, so an exact seek landed a few frames past the requested
 * position. The AVI/MKV/MP4 demuxers deliver the container's own timestamps, so
 * the flag is not needed for well-formed files. Callers that must play a file
 * with broken timestamps can still add it through
 * {@link MpvPlayer#setOption(String, String)}.</p>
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
        "--demuxer-max-bytes=150M",
        "--demuxer-readahead-secs=1",
        "--video-sync=audio");
  }
}