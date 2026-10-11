package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Locates {@code libmpv} from a {@code mpv-natives} GitHub release.
 *
 * <p>The self-contained shared libraries are published as single-file release
 * assets (statically linked: one {@code .so} on Linux, one {@code .dll} on
 * Windows, one universal {@code .dylib} on macOS) together with a
 * {@code checksums.txt} holding their SHA-256 hashes. This locator downloads
 * the asset for the current platform into a per-user cache directory,
 * verifies its checksum, and points the loader at the cached file.</p>
 *
 * <p>The released assets are built from mpv on its LGPL-2.1-or-later path
 * ({@code -Dgpl=false}, FFmpeg without {@code --enable-gpl}), so the fetched
 * {@code libmpv} may be embedded into any application without the GPL's
 * copyleft obligations. Which license a {@code libmpv} carries depends on the
 * build; this locator always serves the LGPL variant.</p>
 *
 * <p>Cache layout: {@code ~/.jlibmpv/natives-remote/<version>/<asset>}. A
 * cached file is reused as-is without re-downloading or re-verifying; the
 * checksum is checked exactly once, when the file is first downloaded.</p>
 *
 * <p>This locator is opt-in: it is <em>not</em> part of the default locator
 * chain, so {@code MpvPlayer.create()} never triggers a download. Pass it
 * explicitly:</p>
 *
 * <pre>{@code
 * MpvPlayer player = MpvPlayer.create(new RemoteNativeLocator());
 * }</pre>
 *
 * <p>Failures (network errors, HTTP errors, a missing checksum entry, or a
 * checksum mismatch) are reported as {@link IllegalStateException} rather than
 * an empty result, so an opted-in caller is never silently served a different
 * (older, possibly incompatible) system library by the next locator in the
 * chain. A platform for which the release ships no asset reports an empty
 * result so the chain can fall through.</p>
 *
 * <p>Concurrent calls to {@link #locate()} from several threads (for example
 * several {@code MpvPlayer}s starting in parallel) are synchronized on a
 * process-wide lock keyed by the resolved cache path, so the asset is
 * downloaded exactly once even when many locators share the same cache
 * directory. A call whose download fails leaves no cache file behind, so a
 * later call retries instead of being stuck on a poisoned entry. This is a
 * single-process guarantee; separate JVM processes writing the same cache
 * directory are not coordinated here.</p>
 *
 * <p>As of the current release only x86_64/amd64 assets exist: Linux and
 * Windows provide a 64-bit asset only, so ARM64 (and 32-bit) builds report an
 * empty result and must obtain {@code libmpv} through another locator in the
 * chain; macOS ships a universal binary and therefore works on both Intel and
 * Apple Silicon.</p>
 *
 * <p>All file-system and network access goes through the {@link CacheStore}
 * and {@link Fetcher} seams; the production implementations
 * ({@link FilesCacheStore}, {@link HttpFetcher}) are thin and deliberately
 * untested here — the HTTP download is treated as a given, exactly like a
 * system library resolved from the platform path.</p>
 */
public final class RemoteNativeLocator implements MpvLibraryLocator {

  /**
   * The mpv version pinned by this build of the library, matching the JNA
   * structure layout (API 131077). Kept in sync manually when the bindings
   * are re-synced to a new mpv version.
   */
  public static final String DEFAULT_VERSION = "0.41.0";

  private static final String BASE_URL = "https://github.com/kirbylink/mpv-natives/releases/download/";
  private static final String CHECKSUMS_FILE = "checksums.txt";

  /**
   * Process-wide registry of the per-cache-path download locks. Shared across
   * all locator instances so that several locators pointing at the same cache
   * directory (the default {@code ~/.jlibmpv/natives-remote/}) serialize their
   * downloads. Entries are immutable lock objects, so the map never grows in a
   * way that causes contention; one entry per distinct cache path is created
   * on first use and kept for the lifetime of the process.
   */
  private static final ConcurrentMap<Path, Object> CACHE_LOCKS = new ConcurrentHashMap<>();

  private final String version;
  private final CacheStore store;
  private final Fetcher fetcher;
  private final String os;
  private final String arch;

  /**
   * Creates a locator for the pinned mpv version and the current platform,
   * downloading from the {@code mpv-natives} release into the default cache
   * directory under {@code ~/.jlibmpv/natives-remote/}.
   */
  public RemoteNativeLocator() {
    this(DEFAULT_VERSION);
  }

  /**
   * Creates a locator for an explicit mpv version and the current platform.
   *
   * @param version the mpv version (release tag without the leading {@code v}),
   *     must not be null or blank
   * @throws IllegalArgumentException if {@code version} is null or blank
   */
  public RemoteNativeLocator(String version) {
    this(version, FilesCacheStore.of(defaultCacheDir()), new HttpFetcher(), ClasspathNativeLocator.osKey(),
        ClasspathNativeLocator.archKey());
  }

  /**
   * Creates a locator with an explicit cache store, fetcher and platform.
   * Test seam.
   */
  RemoteNativeLocator(String version, CacheStore store, Fetcher fetcher, String os, String arch) {
    if (version == null || version.isBlank()) {
      throw new IllegalArgumentException("version must not be null or blank");
    }
    this.version = version;
    this.store = store;
    this.fetcher = fetcher;
    this.os = os;
    this.arch = arch;
  }

  @Override
  public Optional<String> locate() {
    String asset = assetNameFor(os, arch, version);
    if (asset == null) {
      return Optional.empty();
    }
    Path target = store.root().resolve(version).resolve(asset);
    if (store.isCached(target)) {
      return Optional.of(target.toString());
    }
    synchronized (cacheLock(target)) {
      if (store.isCached(target)) {
        return Optional.of(target.toString());
      }
      return Optional.of(downloadAndVerify(asset, target));
    }
  }

  /**
   * Returns the process-wide lock guarding the download of a cache file.
   *
   * @param target the final cache file the lock guards
   * @return a stable lock object for the given cache path
   */
  private static Object cacheLock(Path target) {
    return CACHE_LOCKS.computeIfAbsent(target, key -> new Object());
  }

  /**
   * Maps a platform to the release asset that provides its self-contained
   * shared library.
   *
   * @param os the normalized OS key as returned by {@link ClasspathNativeLocator#osKey()}
   * @param arch the normalized architecture key as returned by {@link ClasspathNativeLocator#archKey()}
   * @param version the mpv version the asset name is built from
   * @return the asset file name, or null if the release ships no asset for the
   *     platform
   */
  static String assetNameFor(String os, String arch, String version) {
    return switch (os) {
      case "linux" -> arch.equals("amd64") ? "mpv-natives-linux-x86_64-" + version + ".so" : null;
      case "windows" -> arch.equals("amd64") ? "mpv-natives-windows-x86_64-" + version + ".dll" : null;
      case "macos" -> "mpv-natives-macos-universal-" + version + ".dylib";
      default -> null;
    };
  }

  /**
   * Extracts the SHA-256 entry for a file name from {@code sha256sum} output.
   *
   * @param checksumsText the full {@code checksums.txt} content
   * @param fileName the asset file name
   * @return the expected SHA-256 hash (lowercase hex)
   * @throws IllegalStateException if no entry matches the file name
   */
  static String checksumFor(String checksumsText, String fileName) {
    for (String line : checksumsText.lines().toList()) {
      int sep = line.indexOf("  ");
      if (sep < 0) {
        continue;
      }
      if (line.substring(sep + 2).trim().equals(fileName)) {
        return line.substring(0, sep).trim().toLowerCase();
      }
    }
    throw new IllegalStateException("No checksum entry for " + fileName + " in checksums.txt");
  }

  /**
   * Computes the SHA-256 hash of a byte array as lowercase hex.
   *
   * @param bytes the bytes to hash
   * @return the SHA-256 hash
   * @throws IllegalStateException if the JVM has no SHA-256 implementation
   */
  static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      StringBuilder hex = new StringBuilder(64);
      for (byte b : digest.digest(bytes)) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable on this JVM", e);
    }
  }

  private String downloadAndVerify(String asset, Path target) {
    Path part = target.resolveSibling(asset + ".part");
    try {
      store.ensureDirectory(target.getParent());
      String expected = expectedChecksum(asset);
      store.write(part, fetcher.fetch(url(asset)));
      String actual = sha256Hex(store.readAll(part));
      if (!expected.equalsIgnoreCase(actual)) {
        throw new IllegalStateException("SHA-256 mismatch for " + asset
            + ": expected " + expected + ", got " + actual);
      }
      store.commit(part, target);
      return target.toString();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to download libmpv " + asset + " from " + url(asset), e);
    } finally {
      store.deleteQuietly(part);
    }
  }

  private String expectedChecksum(String asset) {
    try {
      return checksumFor(fetcher.fetchText(url(CHECKSUMS_FILE)), asset);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to download checksums.txt for " + url(CHECKSUMS_FILE), e);
    }
  }

  private String url(String fileName) {
    return BASE_URL + version + "/" + fileName;
  }

  private static Path defaultCacheDir() {
    return Path.of(System.getProperty("user.home"), ".jlibmpv", "natives-remote");
  }

  /**
   * Abstraction over the HTTP transfer so tests can substitute canned or
   * failing downloads without touching the network.
   */
  interface Fetcher {

    /**
     * Downloads a URL and returns its full content.
     *
     * @param url the file URL
     * @return the file content
     * @throws IOException if the request fails or the transfer is incomplete
     */
    byte[] fetch(String url) throws IOException;

    /**
     * Downloads a URL and returns its full content as a string.
     *
     * @param url the file URL
     * @return the file content
     * @throws IOException if the request fails or the transfer is incomplete
     */
    String fetchText(String url) throws IOException;
  }
}