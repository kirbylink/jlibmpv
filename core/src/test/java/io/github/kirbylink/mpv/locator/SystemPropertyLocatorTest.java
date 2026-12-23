package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SystemPropertyLocator}.
 */
class SystemPropertyLocatorTest {

  @AfterEach
  void tearDown() {
    System.clearProperty(SystemPropertyLocator.PROPERTY_NAME);
  }

  @Test
  void shouldReturnTrimmedPath_whenPropertyIsSet() {
    System.setProperty(SystemPropertyLocator.PROPERTY_NAME, "  /opt/libmpv/libmpv.so  ");

    assertThat(new SystemPropertyLocator().locate()).contains("/opt/libmpv/libmpv.so");
  }

  @Test
  void shouldReturnEmpty_whenPropertyIsUnset() {
    assertThat(new SystemPropertyLocator().locate()).isEmpty();
  }

  @Test
  void shouldReturnEmpty_whenPropertyIsBlank() {
    System.setProperty(SystemPropertyLocator.PROPERTY_NAME, "   ");

    assertThat(new SystemPropertyLocator().locate()).isEmpty();
  }
}