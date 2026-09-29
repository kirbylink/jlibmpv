package io.github.kirbylink.mpv.edl;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link EdlSegments}. The parser and the derived preview geometry are exercised
 * from plain line lists, so no display or file I/O is required.
 */
class EdlSegmentsTest {

  private static EdlSegments edlOf(String... lines) {
    return EdlSegments.fromLines(List.of(lines));
  }

  @Test
  void shouldParseSingleSection() {
    var segments = edlOf("# mpv EDL v0", "/v/video.mkv,55.0,5.0");

    assertThat(segments.segments()).hasSize(1);
    assertThat(segments.segments().get(0).start()).isEqualTo(55.0);
    assertThat(segments.segments().get(0).duration()).isEqualTo(5.0);
  }

  @Test
  void shouldSkipBlankAndCommentLines() {
    var segments = edlOf("# mpv EDL v0", "", "   ", "/v/a.mkv,0,10", "# trailing comment", "/v/b.mkv,20,10");

    assertThat(segments.segments()).hasSize(2);
  }

  @Test
  void shouldSkipSectionsWithNonPositiveDuration() {
    var segments = edlOf("/v/a.mkv,0,10", "/v/b.mkv,20,0", "/v/c.mkv,30,-5");

    assertThat(segments.segments()).hasSize(1);
  }

  @Test
  void shouldSkipLinesWithTooFewFields() {
    var segments = edlOf("justonefield", "/v/a.mkv,10");

    assertThat(segments.segments()).isEmpty();
  }

  @Test
  void shouldSumDurationsForTotalDuration() {
    var segments = edlOf("/v/a.mkv,0,10", "/v/b.mkv,20,5", "/v/c.mkv,40,15");

    assertThat(segments.totalDuration()).isEqualTo(30.0);
  }

  @Test
  void shouldDeriveCutPositionsAsCumulativeDurations() {
    // Three sections (10s, 5s, 15s) -> cuts after the 1st (at 10) and 2nd (at 15) section.
    var segments = edlOf("/v/a.mkv,0,10", "/v/b.mkv,20,5", "/v/c.mkv,40,15");

    var cuts = segments.cutPositions();
    assertThat(cuts).hasSize(2);
    assertThat(cuts.get(0)).isEqualTo(10.0);
    assertThat(cuts.get(1)).isEqualTo(15.0);
  }

  @Test
  void shouldUseOriginalStartTimes_notContiguousWhenGapsExist() {
    // Original media starts are 0, 100, 200 but the preview only plays 10s + 10s back-to-back,
    // so the single cut sits at 10 (sum of the first section), not at 100.
    var segments = edlOf("/v/a.mkv,0,10", "/v/b.mkv,100,10");

    assertThat(segments.cutPositions()).containsExactly(10.0);
    assertThat(segments.totalDuration()).isEqualTo(20.0);
  }

  @Test
  void shouldReturnNoCuts_whenSingleSection() {
    assertThat(edlOf("/v/a.mkv,0,10").cutPositions()).isEmpty();
  }

  @Test
  void shouldReturnNoCuts_whenNoSections() {
    assertThat(edlOf("# mpv EDL v0").cutPositions()).isEmpty();
    assertThat(edlOf("# mpv EDL v0").totalDuration()).isEqualTo(0.0);
  }

  @Test
  void shouldParseFloatDurations() {
    var segments = edlOf("/v/a.mkv,0.5,2.5", "/v/b.mkv,10.0,1.5");

    assertThat(segments.totalDuration()).isCloseTo(4.0, within(1e-9));
    assertThat(segments.cutPositions()).containsExactly(2.5);
  }

  @Test
  void shouldReturnImmutableCollections() {
    var segments = edlOf("/v/a.mkv,0,10", "/v/b.mkv,20,5");
    List<EdlSegments.Segment> segmentList = segments.segments();
    List<Double> cutList = segments.cutPositions();
    var sample = new EdlSegments.Segment(0, 1);

    assertThatThrownBy(() -> segmentList.add(sample))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> cutList.add(1.0))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}