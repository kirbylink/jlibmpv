package io.github.kirbylink.mpv.edl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses an MPV EDL file and derives the preview geometry that a concatenating player (such as
 * the in-process mpv preview) exposes on its timeline.
 *
 * <p>An MPV EDL lists the sections that should be played, one per line, as
 * {@code path,start,duration}. The player plays those sections back-to-back, so the preview's own
 * timeline is the <em>concatenation</em> of the sections: its total length is the sum of all section
 * durations, and every transition from one section to the next (i.e. every cut in the original
 * material) lands at the <em>cumulative</em> sum of the durations that precede it. Those cumulative
 * positions are what {@link #cutPositions()} returns — they are in the same (summed) time base the
 * player reports as its duration, so they can be drawn directly on the preview timeline.</p>
 */
public final class EdlSegments {

  /**
   * A single played section of an EDL, referenced on the <em>original</em> media timeline.
   *
   * @param start    the offset of the section within the original media, in seconds
   * @param duration the length of the section, in seconds
   */
  public record Segment(double start, double duration) {
  }

  private final List<Segment> segments;

  /**
   * Creates an instance from an ordered list of segments.
   *
   * @param segments the played sections, in the order the preview plays them
   */
  public EdlSegments(List<Segment> segments) {
    this.segments = List.copyOf(segments);
  }

  /**
   * Reads and parses an MPV EDL file.
   *
   * @param edlFile the EDL file to read
   * @return the parsed segments
   * @throws IOException if the file cannot be read
   */
  public static EdlSegments parse(Path edlFile) throws IOException {
    return fromLines(Files.readAllLines(edlFile));
  }

  /**
   * Parses MPV EDL lines. Blank lines and lines starting with {@code #} are skipped; the last two
   * comma-separated fields of each remaining line are taken as the section start and duration, so a
   * path containing commas does not break the mapping. Lines with fewer than three fields, that do
   * not parse as numbers, or whose duration is not positive are ignored.
   *
   * @param lines the raw EDL file lines
   * @return the parsed segments, in file order
   */
  public static EdlSegments fromLines(List<String> lines) {
    var result = new ArrayList<Segment>();
    for (var line : lines) {
      var trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      var parts = trimmed.split(",");
      // A section needs at least path,start,duration; fewer fields is malformed.
      if (parts.length < 3) {
        continue;
      }
      double duration;
      double start;
      try {
        duration = Double.parseDouble(parts[parts.length - 1]);
        start = Double.parseDouble(parts[parts.length - 2]);
      } catch (NumberFormatException e) {
        continue;
      }
      if (duration <= 0) {
        continue;
      }
      result.add(new Segment(start, duration));
    }
    return new EdlSegments(result);
  }

  /**
   * Returns the parsed sections in file order.
   *
   * @return an unmodifiable list of segments
   */
  public List<Segment> segments() {
    return segments;
  }

  /**
   * Returns the total length of the preview timeline, i.e. the sum of all section durations.
   *
   * @return the preview duration in seconds
   */
  public double totalDuration() {
    return segments.stream().mapToDouble(Segment::duration).sum();
  }

  /**
   * Returns the preview-timeline positions of the cuts, i.e. the boundaries between consecutive
   * sections (the cumulative sum of the durations that precede each boundary). The first and last
   * sections are excluded, so a two-section preview yields exactly one position.
   *
   * @return an unmodifiable list of cut positions in seconds, in ascending order
   */
  public List<Double> cutPositions() {
    var positions = new ArrayList<Double>();
    var cumulative = 0.0;
    for (var i = 0; i < segments.size() - 1; i++) {
      cumulative += segments.get(i).duration();
      positions.add(cumulative);
    }
    return List.copyOf(positions);
  }
}