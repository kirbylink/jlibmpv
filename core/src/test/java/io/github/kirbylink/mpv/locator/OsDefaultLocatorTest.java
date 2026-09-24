package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link OsDefaultLocator}.
 */
class OsDefaultLocatorTest {

  @Test
  void shouldReturnPlatformDefaultLibraryName() {
    assertThat(new OsDefaultLocator().locate()).contains(OsDefaultLocator.LIBRARY_NAME);
  }
}