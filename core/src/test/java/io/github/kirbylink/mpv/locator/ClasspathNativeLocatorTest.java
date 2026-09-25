package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ClasspathNativeLocator}.
 */
class ClasspathNativeLocatorTest {

  @Test
  void shouldExtractResourceToTempFile_whenResourceIsOnClasspath() throws Exception {
    var locator = new ClasspathNativeLocator(List.of("test"), "libmpv.so");

    Optional<String> located = locator.locate();

    assertThat(located).isPresent();
    assertThat(located.get()).endsWith("libmpv.so");
    assertThat(Files.readAllBytes(Path.of(located.get())))
        .isEqualTo("fake-native-bytes".getBytes());
  }

  @Test
  void shouldReturnEmpty_whenNoMatchingResourceExists() {
    var locator = new ClasspathNativeLocator(List.of("does-not-exist"), "libmpv.so");

    assertThat(locator.locate()).isEmpty();
  }

  @Test
  void shouldReturnEmpty_whenLocatorHasNoCandidates() {
    var locator = new ClasspathNativeLocator(List.of(), "libmpv.so");

    assertThat(locator.locate()).isEmpty();
  }

  @Test
  void shouldUseFirstMatchingDirectory_whenEarlierCandidatesMiss() {
    var locator = new ClasspathNativeLocator(
        List.of("does-not-exist", "test"), "libmpv.so");

    assertThat(locator.locate()).isPresent();
  }

  @Test
  void shouldExtractIntoPrivateUserDir_whenResourceIsOnClasspath() {
    var locator = new ClasspathNativeLocator(List.of("test"), "libmpv.so");

    String located = locator.locate().orElseThrow();

    var privateDir =
        Path.of(System.getProperty("user.home"), ".jlibmpv", "natives");
    assertThat(Path.of(located).toAbsolutePath()
        .startsWith(privateDir.toAbsolutePath())).isTrue();
  }
}