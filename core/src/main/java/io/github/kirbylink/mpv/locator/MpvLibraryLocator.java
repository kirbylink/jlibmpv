package io.github.kirbylink.mpv.locator;

import java.util.Optional;

/**
 * Strategy that locates the native {@code libmpv} shared library to load.
 *
 * <p>The core module resolves the native library by consulting an ordered chain of
 * locators (see {@link io.github.kirbylink.mpv.MpvPlayer#create()}). Each locator is
 * asked in turn; the first one that reports a value wins. A locator that cannot locate
 * the library reports an empty result so the chain can fall through to the next one.</p>
 *
 * <p>The reported value is a JNA load key: either an absolute file path to the shared
 * library or a plain library name for the platform default lookup (e.g. {@code "mpv"}),
 * since both are accepted by {@code com.sun.jna.Native#load(String, Class)}.</p>
 *
 * <p>Implementations must be side-effect free apart from (optionally) extracting a
 * bundled classpath resource to a temporary file, and must be safe to call from any
 * thread.</p>
 */
public interface MpvLibraryLocator {

  /**
   * Attempts to locate the native library.
   *
   * @return a JNA load key (absolute path or plain library name) for the loadable native
   *     library, or empty if this locator cannot find it (in which case the next locator
   *     in the chain is consulted)
   */
  Optional<String> locate();
}