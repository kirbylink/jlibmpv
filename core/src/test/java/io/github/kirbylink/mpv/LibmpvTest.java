package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the static loader helpers of {@link Libmpv}. The actual
 * {@code Native.load} success path needs a real libmpv binary and is therefore
 * exercised by the integration layer, not here.
 */
class LibmpvTest {

  @Test
  void shouldThrow_whenLibmpvIsNotFoundAtGivenPath() {
    String rawPath = "/definitely/not/a/real/libmpv.so";
    // the exception message echoes File.getAbsolutePath(), which normalizes the
    // path per platform (backslashes and a drive prefix on Windows)
    String expectedPath = new File(rawPath).getAbsolutePath();
    assertThatThrownBy(() -> Libmpv.load(rawPath))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("libmpv not found at")
        .hasMessageContaining(expectedPath);
  }

  @Test
  void shouldNotThrow_whenNumericLocaleIsForcedToC() {
    // setlocale() is best-effort: it must never crash the player, so the
    // call is only asserted to complete.
    assertThatNoException().isThrownBy(Libmpv::setNumericLocaleC);
  }
}