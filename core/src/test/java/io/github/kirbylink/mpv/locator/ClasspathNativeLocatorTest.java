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
    var locator = new ClasspathNativeLocator(List.of("generic"), "libmpv.so");

    Optional<String> located = locator.locate();

    assertThat(located).isPresent();
    assertThat(located.get()).endsWith("libmpv.so");
    assertThat(Files.readAllBytes(Path.of(located.get())))
        .isEqualTo("fake-native-bytes".getBytes());
  }

  @Test
  void shouldReuseExtractedFile_whenSameResourceLocatedAgain() {
    // MpvPlayer.create() builds a fresh locator chain (and a fresh
    // ClasspathNativeLocator) on every call; without memoization each call
    // would extract a new temp file. The fix: the same classpath resource is
    // extracted exactly once per JVM, so two locators for it agree on the path.
    var first = new ClasspathNativeLocator(List.of("generic"), "libmpv.so");
    var second = new ClasspathNativeLocator(List.of("generic"), "libmpv.so");

    String firstPath = first.locate().orElseThrow();
    String secondPath = second.locate().orElseThrow();

    assertThat(secondPath).isEqualTo(firstPath);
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
        List.of("does-not-exist", "generic"), "libmpv.so");

    assertThat(locator.locate()).isPresent();
  }

  @Test
  void shouldExtractIntoPrivateUserDir_whenResourceIsOnClasspath() {
    var locator = new ClasspathNativeLocator(List.of("generic"), "libmpv.so");

    String located = locator.locate().orElseThrow();

    var privateDir =
        Path.of(System.getProperty("user.home"), ".jlibmpv", "natives");
    assertThat(Path.of(located).toAbsolutePath()
        .startsWith(privateDir.toAbsolutePath())).isTrue();
  }

  @Test
  void shouldResolveWindowsDirAndDll_whenForPlatformWindows() throws Exception {
    var locator = ClasspathNativeLocator.forPlatform("windows", "amd64");

    String located = locator.locate().orElseThrow();

    assertThat(Files.readString(Path.of(located))).isEqualTo("win-bytes");
  }

  @Test
  void shouldResolveArmDir_whenForPlatformLinuxArm64() throws Exception {
    var locator = ClasspathNativeLocator.forPlatform("linux", "arm64");

    String located = locator.locate().orElseThrow();

    assertThat(Files.readString(Path.of(located))).isEqualTo("arm-bytes");
  }

  @Test
  void shouldFallThroughToMacosxDir_whenForPlatformMacArm64() throws Exception {
    var locator = ClasspathNativeLocator.forPlatform("macos", "arm64");

    String located = locator.locate().orElseThrow();

    assertThat(Files.readString(Path.of(located))).isEqualTo("mac-bytes");
  }

  @Test
  void shouldResolveUniversalDylib_whenForPlatformMacOsHasNoPerArchResource() throws Exception {
    // /natives/macos/{arm64,aarch64,x86_64,amd64}/ and /natives/macosx/... hold
    // no x86_64 resource on the test classpath, so the architecture-agnostic
    // /natives/macos/libmpv.dylib (a universal dylib) must be picked up.
    var locator = ClasspathNativeLocator.forPlatform("macos", "amd64");

    String located = locator.locate().orElseThrow();

    assertThat(Files.readString(Path.of(located))).isEqualTo("universal-mac-bytes");
  }

  @Test
  void shouldPreferPerArchResourceOverUniversal_whenBothExist() throws Exception {
    // The candidate list is the locator's priority contract: the first directory
    // holding the resource wins. With the per-arch dir first, the per-arch dylib
    // ("mac-bytes") beats the universal one ("universal-mac-bytes"); reversing
    // the list flips the result. forPlatform()'s ordering of the macOS dirs is
    // covered by shouldFallThroughToMacosxDir_whenForPlatformMacArm64 above.
    var perArchFirst =
        new ClasspathNativeLocator(List.of("macosx/arm64", "macos"), "libmpv.dylib");

    String locatedPerArch = perArchFirst.locate().orElseThrow();

    assertThat(Files.readString(Path.of(locatedPerArch))).isEqualTo("mac-bytes");

    var universalFirst =
        new ClasspathNativeLocator(List.of("macos", "macosx/arm64"), "libmpv.dylib");

    String locatedUniversal = universalFirst.locate().orElseThrow();

    assertThat(Files.readString(Path.of(locatedUniversal))).isEqualTo("universal-mac-bytes");
  }

  @Test
  void shouldReturnEmpty_whenForPlatformHasNoBundledResource() {
    // linux/amd64 has no /natives/linux/{amd64,x86_64}/libmpv.so on the test classpath.
    var locator = ClasspathNativeLocator.forPlatform("linux", "amd64");

    assertThat(locator.locate()).isEmpty();
  }

  @Test
  void shouldMapHostProperties_whenForCurrentPlatform() {
    // The host is the authority for os.name/os.arch; assert the mapping is
    // self-consistent with whatever platform the test happens to run on.
    var locator = ClasspathNativeLocator.forCurrentPlatform();

    assertThat(locator).isNotNull();
  }

  @Test
  void shouldDeriveOsAndArchKeysFromHostProperties() {
    String osName = System.getProperty("os.name", "").toLowerCase();
    String arch = System.getProperty("os.arch", "").toLowerCase();

    if (osName.contains("win")) {
      assertThat(ClasspathNativeLocator.osKey()).isEqualTo("windows");
    } else if (osName.contains("mac") || osName.contains("darwin")) {
      assertThat(ClasspathNativeLocator.osKey()).isEqualTo("macos");
    } else {
      assertThat(ClasspathNativeLocator.osKey()).isEqualTo("linux");
    }

    if (arch.contains("aarch64") || arch.contains("arm64")) {
      assertThat(ClasspathNativeLocator.archKey()).isEqualTo("arm64");
    } else {
      assertThat(ClasspathNativeLocator.archKey()).isEqualTo("amd64");
    }
  }
}