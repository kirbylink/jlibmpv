package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MpvFrameAccurateFlags}.
 */
class MpvFrameAccurateFlagsTest {

  @Test
  void shouldReturnFrameAccurateOptions() {
    List<String> flags = MpvFrameAccurateFlags.flags();

    assertThat(flags).containsExactly(
        "--hr-seek=yes",
        "--demuxer-lavf-o=fflags=+genpts",
        "--demuxer-max-bytes=150M",
        "--demuxer-readahead-secs=1",
        "--video-sync=audio");
  }
}