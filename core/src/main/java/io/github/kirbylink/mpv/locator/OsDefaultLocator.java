package io.github.kirbylink.mpv.locator;

import java.util.Optional;

/**
 * Fallback locator that resolves {@code libmpv} via the platform default library
 * search path.
 *
 * <p>It reports the plain JNA library name {@code "mpv"}, which {@code
 * com.sun.jna.Native#load(String, Class)} expands to the OS-specific shared object
 * ({@code libmpv.so} on Linux, {@code libmpv.dylib} on macOS, {@code libmpv-2.dll}
 * on Windows). This is the last locator in the default chain: when nothing more
 * specific yields a path, the platform library path ({@code LD_LIBRARY_PATH},
 * {@code DYLD_LIBRARY_PATH}, or {@code PATH}) is consulted.</p>
 */
public final class OsDefaultLocator implements MpvLibraryLocator {

  /** The plain JNA library name used for the platform default lookup. */
  public static final String LIBRARY_NAME = "mpv";

  /**
   * {@inheritDoc}
   *
   * <p>Always reports {@link #LIBRARY_NAME} and therefore never returns an empty
   * {@link Optional}. If the platform has no loadable {@code libmpv}, the failure
   * surfaces later as a library load error rather than as an empty result here.</p>
   */
  @Override
  public Optional<String> locate() {
    return Optional.of(LIBRARY_NAME);
  }
}