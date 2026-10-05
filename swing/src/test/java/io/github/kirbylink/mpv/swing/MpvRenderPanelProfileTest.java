package io.github.kirbylink.mpv.swing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.jogamp.opengl.GLProfile;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/**
 * Unit tests for the two pure seams of {@link MpvRenderPanel} that decide
 * which OpenGL profile the canvas is created with and whether the negotiated
 * context is new enough for libmpv. No display, JOGL native, or libmpv is
 * involved, so these run fast and headless.
 */
class MpvRenderPanelProfileTest {

  @Nested
  class GlMajorVersion {

    @ParameterizedTest
    @CsvSource({
      "4.1, 4",
      "3.3.0 Core Profile, 3",
      "2.1 ATI-4.14.4, 2",
      "4.6 NVIDIA-555, 4",
      "1.1 (Core Profile) GDI Generic, 1",
      "10.2, 10"
    })
    void shouldParseMajorVersion_whenVersionStringHasDigits(String version, int expected) {
      assertThat(MpvRenderPanel.glMajorVersion(version)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Core Profile", "ATI-4.14.4", "not a version"})
    void shouldReturnZero_whenMajorVersionIsNotNumeric(String version) {
      assertThat(MpvRenderPanel.glMajorVersion(version)).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    void shouldReturnZero_whenVersionIsNullOrEmpty(String version) {
      assertThat(MpvRenderPanel.glMajorVersion(version)).isZero();
    }
  }

  @Nested
  class PreferredProfile {

    @Test
    void shouldPreferCore4_whenCore4IsAvailable() {
      GLProfile core4 = mock(GLProfile.class);
      try (MockedStatic<GLProfile> mocked = mockStatic(GLProfile.class)) {
        mocked.when(() -> GLProfile.isAvailable(GLProfile.GL4)).thenReturn(true);
        mocked.when(() -> GLProfile.get(GLProfile.GL4)).thenReturn(core4);

        assertThat(MpvRenderPanel.preferredProfile()).isSameAs(core4);
      }
    }

    @Test
    void shouldFallBackToCore3_whenOnlyCore3IsAvailable() {
      GLProfile core3 = mock(GLProfile.class);
      try (MockedStatic<GLProfile> mocked = mockStatic(GLProfile.class)) {
        mocked.when(() -> GLProfile.isAvailable(GLProfile.GL4)).thenReturn(false);
        mocked.when(() -> GLProfile.isAvailable(GLProfile.GL3)).thenReturn(true);
        mocked.when(() -> GLProfile.get(GLProfile.GL3)).thenReturn(core3);

        assertThat(MpvRenderPanel.preferredProfile()).isSameAs(core3);
      }
    }

    @Test
    void shouldFallBackToDefault_whenNoCoreProfileIsAvailable() {
      GLProfile fallback = mock(GLProfile.class);
      try (MockedStatic<GLProfile> mocked = mockStatic(GLProfile.class)) {
        mocked.when(() -> GLProfile.isAvailable(GLProfile.GL4)).thenReturn(false);
        mocked.when(() -> GLProfile.isAvailable(GLProfile.GL3)).thenReturn(false);
        mocked.when(GLProfile::getDefault).thenReturn(fallback);

        assertThat(MpvRenderPanel.preferredProfile()).isSameAs(fallback);
      }
    }
  }
}