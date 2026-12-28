package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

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

  @Test
  void shouldUseWglResolver_whenOsNameIsWindows() {
    try (MockedStatic<Native> mocked = mockStatic(Native.class)) {
      GlProcResolver.LibGlWin libGlWin = Mockito.mock(GlProcResolver.LibGlWin.class);
      when(libGlWin.wglGetProcAddress("glViewport")).thenReturn(new Memory(4));
      mocked.when(() -> Native.load(anyString(), any(Class.class))).thenReturn(libGlWin);

      GlProcResolver resolver = GlProcResolver.resolverFor("Windows 10");

      assertThat(resolver.resolve("glViewport")).isNotNull();
    }
  }

  @Test
  void shouldUseGlXResolver_whenOsNameIsLinux() {
    try (MockedStatic<Native> mocked = mockStatic(Native.class)) {
      GlProcResolver.LibGl libGl = Mockito.mock(GlProcResolver.LibGl.class);
      when(libGl.glXGetProcAddressARB("glViewport")).thenReturn(new Memory(4));
      mocked.when(() -> Native.load(anyString(), any(Class.class))).thenReturn(libGl);

      GlProcResolver resolver = GlProcResolver.resolverFor("Linux");

      assertThat(resolver.resolve("glViewport")).isNotNull();
    }
  }

  @Test
  void shouldFallBackToPlainLookup_whenPlatformResolverLibraryIsMissing() {
    try (MockedStatic<Native> nativeMocked = mockStatic(Native.class);
        MockedStatic<NativeLibrary> libraryMocked = mockStatic(NativeLibrary.class)) {
      nativeMocked.when(() -> Native.load(anyString(), any(Class.class)))
          .thenThrow(new UnsatisfiedLinkError("no GL lib"));
      libraryMocked.when(() -> NativeLibrary.getInstance(anyString()))
          .thenThrow(new UnsatisfiedLinkError("no GL lib"));

      GlProcResolver resolver = GlProcResolver.resolverFor("Linux");

      assertThat(resolver.resolve("glViewport")).isNull();
    }
  }

  @Test
  void shouldCreateResolver_whenOsNameIsNull() {
    // A null os.name is treated as an unknown (non-Windows, non-macOS) OS and
    // therefore takes the libGL path; either the library loads or the resolver
    // degrades to a plain lookup -- in both cases a resolver is produced.
    GlProcResolver resolver = GlProcResolver.resolverFor(null);

    assertThat(resolver).isNotNull();
  }
}