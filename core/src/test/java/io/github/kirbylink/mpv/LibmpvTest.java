package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.File;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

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
  void shouldHandPlainNamesToJna_whenKeyHasNoPathSeparator() {
    // a plain JNA library name (as reported by OsDefaultLocator) must bypass
    // the File existence check and be passed to Native.load, which resolves
    // it against the platform library search path. If that branch were
    // treated as a path, the failure would be an IllegalStateException
    // echoing the working directory instead of JNA's UnsatisfiedLinkError.
    Throwable thrown = catchThrowable(() -> Libmpv.load("mpv"));

    assertThat(thrown).isNotInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldNotThrow_whenNumericLocaleIsForcedToC() {
    // setlocale() is best-effort: it must never crash the player, so the
    // call is only asserted to complete.
    assertThatNoException().isThrownBy(Libmpv::setNumericLocaleC);
  }

  @ParameterizedTest
  @CsvSource({
    "Windows 11, 4, msvcrt",
    "Windows 10, 4, msvcrt",
    "Mac OS X, 4, libSystem.B.dylib",
    "Mac OS X Server, 4, libSystem.B.dylib",
    "Linux, 1, c",
    "LINUX, 1, c",
    "SunOS 5.11, 1, c",
    "unknown OS, 1, c"
  })
  void shouldResolveLocaleSpec_forKnownAndUnknownOperatingSystems(String osName, int lcNumeric, String crtLib) {
    Libmpv.LocaleSpec spec = Libmpv.localeSpecFor(osName);

    assertThat(spec.lcNumeric()).isEqualTo(lcNumeric);
    assertThat(spec.crtLib()).isEqualTo(crtLib);
  }

  @ParameterizedTest
  @NullAndEmptySource
  void shouldFallBackToGlibcSpec_whenOsNameIsNullOrBlank(String osName) {
    Libmpv.LocaleSpec spec = Libmpv.localeSpecFor(osName);

    assertThat(spec.lcNumeric()).isEqualTo(1);
    assertThat(spec.crtLib()).isEqualTo("c");
  }
}