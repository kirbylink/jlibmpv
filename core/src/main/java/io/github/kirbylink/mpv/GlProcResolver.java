package io.github.kirbylink.mpv;

import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;

/**
 * Resolves OpenGL entry points (proc addresses) for the libmpv render
 * context.
 *
 * <p>The platform resolver ({@code glXGetProcAddressARB} on X11/Linux,
 * {@code wglGetProcAddress} on Windows) is preferred; entry points it reports
 * as missing, as well as the macOS case where no dedicated resolver exists,
 * fall back to a plain symbol lookup in the platform GL library. On macOS that
 * library is the {@code OpenGL.framework} (there is no {@code libGL} there). A
 * symbol that resolves nowhere yields {@code null}, which mpv treats as
 * "feature not available".</p>
 */
@Slf4j
public final class GlProcResolver {

  /** Windows GL shared library (opengl32.dll). */
  private static final String LIB_OPENGL32 = "opengl32";

  /** X11/Linux GL shared library. */
  private static final String LIB_GL = "GL";

  /**
   * macOS OpenGL framework. macOS has no {@code libGL}; the OpenGL entry points
   * live in the {@code OpenGL.framework}, which JNA resolves from the bare name
   * {@code "OpenGL"}.
   */
  private static final String LIB_OPENGL_FRAMEWORK = "OpenGL";

  /**
   * Platform abstraction over the GL proc-address functions so both
   * implementations can be passed to the same fallback logic.
   */
  public interface ProcLookup extends Function<String, Pointer> {
  }

  /** X11/Linux: {@code glXGetProcAddressARB} from libGL. */
  interface LibGl extends com.sun.jna.Library {
    Pointer glXGetProcAddressARB(String name);
  }

  /** Windows: {@code wglGetProcAddress} from opengl32. */
  interface LibGlWin extends com.sun.jna.Library {
    Pointer wglGetProcAddress(String name);
  }

  private final ProcLookup lookup;
  private final String glLibrary;

  /**
   * Creates a resolver for the given proc lookup and fallback GL library
   * name.
   *
   * @param lookup the platform proc-address lookup (resolved entry points win)
   * @param glLibrary the GL shared library used for the plain symbol fallback
   */
  public GlProcResolver(ProcLookup lookup, String glLibrary) {
    this.lookup = lookup;
    this.glLibrary = glLibrary;
  }

  /**
   * Creates the resolver for the current platform.
   *
   * @return the platform resolver
   */
  public static GlProcResolver forCurrentPlatform() {
    return resolverFor(System.getProperty("os.name"));
  }

  /**
   * Creates the GL proc resolver for the given {@code os.name}. The platform
   * GL library differs per OS: opengl32 on Windows, the OpenGL framework on
   * macOS, and libGL (with its {@code glXGetProcAddressARB} resolver) on
   * X11/Linux. The macOS and Windows entry points are plain exported symbols,
   * so their lookup is a no-op and the plain symbol fallback does the work.
   *
   * <p>When the platform resolver library cannot be loaded (e.g. libGL missing
   * on a headless Linux) the resolver degrades to a plain symbol lookup in the
   * platform GL library rather than failing.</p>
   *
   * @param osName the value of the {@code os.name} system property (any case)
   * @return the resolver matching the given operating system
   */
  @SuppressWarnings("java:S1181") // JNA raises UnsatisfiedLinkError (an Error) when libGL is absent
  static GlProcResolver resolverFor(String osName) {
    String os = osName == null ? "" : osName.toLowerCase();
    String fallbackLib = fallbackGlLibrary(os);
    try {
      if (os.contains("win")) {
        LibGlWin libGlWin = Native.load(LIB_OPENGL32, LibGlWin.class);
        return new GlProcResolver(libGlWin::wglGetProcAddress, LIB_OPENGL32);
      }
      if (os.contains("mac")) {
        // Cocoa: no dedicated resolver; the plain symbol lookup in the
        // OpenGL.framework is the resolver.
        return new GlProcResolver(name -> null, LIB_OPENGL_FRAMEWORK);
      }
      LibGl libGl = Native.load(LIB_GL, LibGl.class);
      return new GlProcResolver(libGl::glXGetProcAddressARB, LIB_GL);
    } catch (Throwable t) {
      log.warn("Failed to load GL proc resolver: {}", t);
      return new GlProcResolver(name -> null, fallbackLib);
    }
  }

  /**
   * The GL library a plain symbol lookup falls back to for the given
   * {@code os.name}: opengl32 on Windows, the OpenGL framework on macOS, and
   * libGL elsewhere.
   *
   * @param os the lower-cased {@code os.name} (or an empty string)
   * @return the GL library name for the given operating system
   */
  private static String fallbackGlLibrary(String os) {
    if (os.contains("win")) {
      return LIB_OPENGL32;
    }
    if (os.contains("mac")) {
      return LIB_OPENGL_FRAMEWORK;
    }
    return LIB_GL;
  }

  /**
   * Resolves the given OpenGL symbol to a proc address.
   *
   * @param name the OpenGL entry point name (e.g. {@code glViewport})
   * @return the proc address, or {@code null} if the symbol could not be resolved
   */
  @SuppressWarnings("java:S1181")
  public Pointer resolve(String name) {
    Pointer p = lookup.apply(name);
    if (p != null) {
      return p;
    }
    // JNA throws UnsatisfiedLinkError (an Error, not an Exception) when the
    // symbol is absent, so catch Throwable to treat a missing entry point as
    // "unresolved" rather than letting it escape into mpv's callback.
    try {
      return NativeLibrary.getInstance(glLibrary).getFunction(name);
    } catch (Throwable t) {
      return null;
    }
  }
}