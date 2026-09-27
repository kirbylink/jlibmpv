package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for the static loader helpers of {@link Libmpv}. The actual
 * {@code Native.load} success path needs a real libmpv binary and is therefore
 * exercised by the integration layer, not here.
 */
class LibmpvTest {

  @Test
  void shouldThrow_whenLibmpvIsNotFoundAtGivenPath() {
    assertThatThrownBy(() -> Libmpv.load("/definitely/not/a/real/libmpv.so"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("libmpv not found at")
        .hasMessageContaining("/definitely/not/a/real/libmpv.so");
  }

  @Test
  void shouldNotThrow_whenNumericLocaleIsForcedToC() {
    // setlocale() is best-effort: it must never crash the player, so the
    // call is only asserted to complete.
    assertThatNoException().isThrownBy(Libmpv::setNumericLocaleC);
  }
}