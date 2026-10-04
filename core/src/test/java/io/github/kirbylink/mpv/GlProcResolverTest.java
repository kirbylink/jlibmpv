package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/**
 * Unit tests for {@link GlProcResolver} against a mocked proc lookup and a
 * static-mocked JNA {@link NativeLibrary}.
 */
class GlProcResolverTest {

  private NativeLibrary nativeLibrary;

  @BeforeEach
  void setUp() {
    nativeLibrary = org.mockito.Mockito.mock(NativeLibrary.class);
  }

  @Test
  void shouldReturnProcFromPlatformResolver_whenLookupResolvesSymbol() {
    Pointer expected = new Memory(4);
    var resolver = new GlProcResolver(name -> expected, "GL");

    assertThat(resolver.resolve("glViewport")).isSameAs(expected);
  }

  @Test
  void shouldFallBackToPlainSymbolLookup_whenPlatformResolverReturnsNull() {
    Pointer expected = new Memory(4);
    try (MockedStatic<NativeLibrary> mocked = mockStatic(NativeLibrary.class)) {
      mocked.when(() -> NativeLibrary.getInstance("GL")).thenReturn(nativeLibrary);
      when(nativeLibrary.getFunction("glViewport")).thenReturn(Function.getFunction(expected));
      var resolver = new GlProcResolver(name -> null, "GL");

      assertThat(resolver.resolve("glViewport")).isNotNull();
    }
  }

  @Test
  void shouldReturnNull_whenPlainSymbolLookupFails() {
    try (MockedStatic<NativeLibrary> mocked = mockStatic(NativeLibrary.class)) {
      mocked.when(() -> NativeLibrary.getInstance("GL")).thenReturn(nativeLibrary);
      when(nativeLibrary.getFunction("glViewport"))
          .thenThrow(new UnsatisfiedLinkError("no such symbol"));
      var resolver = new GlProcResolver(name -> null, "GL");

      assertThat(resolver.resolve("glViewport")).isNull();
    }
  }

  @Test
  void shouldReturnNull_whenNativeLibraryCannotBeLoaded() {
    try (MockedStatic<NativeLibrary> mocked = mockStatic(NativeLibrary.class)) {
      mocked.when(() -> NativeLibrary.getInstance(anyString()))
          .thenThrow(new UnsatisfiedLinkError("no GL lib"));
      var resolver = new GlProcResolver(name -> null, "does-not-exist");

      assertThat(resolver.resolve("glViewport")).isNull();
    }
  }

  @Test
  void shouldResolveMacOsSymbolsInTheOpenGLFramework_notInLibGl() {
    // macOS has no libGL; the entry points live in the OpenGL.framework. This
    // guards the bug where the resolver looked up the nonexistent "GL" library
    // and so resolved no symbols at all (mpv_render_context_create -> -18).
    Pointer expected = new Memory(4);
    try (MockedStatic<NativeLibrary> mocked = mockStatic(NativeLibrary.class)) {
      mocked.when(() -> NativeLibrary.getInstance("OpenGL")).thenReturn(nativeLibrary);
      when(nativeLibrary.getFunction("glViewport"))
          .thenReturn(Function.getFunction(expected));
      var resolver = GlProcResolver.resolverFor("Mac OS X");

      assertThat(resolver.resolve("glViewport")).isNotNull();
      // The buggy name must never be consulted on macOS.
      mocked.verify(() -> NativeLibrary.getInstance("GL"), never());
    }
  }

  @Test
  void shouldCreateResolver_whenForCurrentPlatform() {
    // On this (Linux) box libGL is present; on a machine without libGL the
    // resolver degrades to a null-lookup and the test still passes.
    GlProcResolver resolver = GlProcResolver.forCurrentPlatform();

    assertThat(resolver).isNotNull();
    assertThatNoException().isThrownBy(() -> resolver.resolve("definitely-not-a-gl-symbol"));
  }
}