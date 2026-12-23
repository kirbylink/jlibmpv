package io.github.kirbylink.mpv.swing;

import static org.assertj.core.api.Assertions.assertThat;

import com.jogamp.opengl.GLException;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link GlStartupHint}. The Windows branch is exercised on any
 * platform via the injectable {@code os.name} supplier.
 */
class GlStartupHintTest {

  private static final String GC_MESSAGE = "Unable to determine GraphicsConfiguration";

  @Test
  void shouldMentionAddOpensAndSw_whenGraphicsConfigurationFailsOnWindows() {
    String hint = GlStartupHint.hintFor(new GLException(GC_MESSAGE), () -> "Windows 11");

    assertThat(hint)
        .contains("--add-opens java.desktop/sun.awt=ALL-UNNAMED")
        .contains("-jar")
        .contains("--sw");
  }

  @Test
  void shouldReturnEmptyHint_whenNotRunningOnWindows() {
    assertThat(GlStartupHint.hintFor(new GLException(GC_MESSAGE), () -> "Linux")).isEmpty();
  }

  @Test
  void shouldReturnEmptyHint_whenMessageDoesNotMatchKnownPattern() {
    assertThat(GlStartupHint.hintFor(new GLException("some other failure"), () -> "Windows 11"))
        .isEmpty();
  }

  @Test
  void shouldFindFingerprint_whenItIsCarriedByACause() {
    RuntimeException wrapper = new RuntimeException("wrapper", new GLException(GC_MESSAGE));

    String hint = GlStartupHint.hintFor(wrapper, () -> "Windows 11");

    assertThat(hint).contains("--add-opens");
  }

  @Test
  void shouldReturnEmptyHint_whenFailureIsNullOrHasNoMessage() {
    assertThat(GlStartupHint.hintFor(null, () -> "Windows 11")).isEmpty();
    assertThat(GlStartupHint.hintFor(new RuntimeException(), () -> "Windows 11")).isEmpty();
  }
}