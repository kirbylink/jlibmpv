package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.Set;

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
 * <p>Cache layout: {@code ~/.jlibmpv/natives-remote/<version>/<asset>}. A
 * cached file is reused as-is without re-downloading or re-verifying; the
 * checksum is checked exactly once, when the file is first downloaded. On
 * POSIX systems the cache directory is created with owner-only permissions.</p>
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
  private static final int CONNECT_TIMEOUT_MS = 10_000;
  private static final int READ_TIMEOUT_MS = 30_000;

  private final String version;
  private final Path cacheDir;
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
    this(version, defaultCacheDir(), RemoteNativeLocator::httpFetch, ClasspathNativeLocator.osKey(),
        ClasspathNativeLocator.archKey());
  }

  /**
   * Creates a locator with an explicit cache directory, fetcher and platform.
   * Test seam: the platform keys must be values as produced by
   * {@link ClasspathNativeLocator#osKey()} and {@link ClasspathNativeLocator#archKey()}.
   */
  RemoteNativeLocator(String version, Path cacheDir, Fetcher fetcher, String os, String arch) {
    if (version == null || version.isBlank()) {
      throw new IllegalArgumentException("version must not be null or blank");
    }
    this.version = version;
    this.cacheDir = cacheDir;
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
    Path cached = cacheDir.resolve(version).resolve(asset);
    if (Files.isRegularFile(cached)) {
      return Optional.of(cached.toString());
    }
    return Optional.of(downloadAndVerify(asset));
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
   * Downloads the asset, verifies its SHA-256 against the release's
   * {@code checksums.txt}, and atomically moves it into the cache directory.
   *
   * @param asset the release asset file name
   * @return the cached file
   * @throws IllegalStateException if the download or checksum fails
   */
  private String downloadAndVerify(String asset) {
    Path dir = cacheDir.resolve(version);
    Path target = dir.resolve(asset);
    Path part = dir.resolve(asset + ".part");
    try {
      Files.createDirectories(dir);
      applyOwnerOnlyPermissions(dir);
      fetcher.fetch(url(asset), part);
      String expected = expectedChecksum(asset);
      String actual = sha256Hex(part);
      if (!expected.equalsIgnoreCase(actual)) {
        throw new IllegalStateException("SHA-256 mismatch for " + asset
            + ": expected " + expected + ", got " + actual);
      }
      moveAtomically(part, target);
      return target.toString();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to download libmpv " + asset + " from " + url(asset), e);
    } finally {
      deleteQuietly(part);
    }
  }

  /**
   * Reads the release's {@code checksums.txt} and returns the SHA-256 entry
   * for the given asset.
   *
   * @param asset the release asset file name
   * @return the expected SHA-256 hash (lowercase hex)
   * @throws IllegalStateException if the file cannot be read or holds no entry
   *     for the asset
   */
  private String expectedChecksum(String asset) {
    try {
      return checksumFor(fetcher.fetchText(url(CHECKSUMS_FILE)), asset);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to download checksums.txt for " + url(CHECKSUMS_FILE), e);
    }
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

  private String url(String fileName) {
    return BASE_URL + version + "/" + fileName;
  }

  /**
   * Downloads a URL into a target file, overwriting any existing content.
   *
   * @param url the file URL
   * @param target the target file
   * @throws IOException if the request fails or the transfer is incomplete
   */
  private static void httpFetch(String url, Path target) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
    connection.setReadTimeout(READ_TIMEOUT_MS);
    connection.setInstanceFollowRedirects(true);
    try {
      int code = connection.getResponseCode();
      if (code != HttpURLConnection.HTTP_OK) {
        throw new IOException("HTTP " + code + " for " + url);
      }
      try (InputStream in = connection.getInputStream()) {
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      connection.disconnect();
    }
  }

  /**
   * Computes the SHA-256 hash of a file as lowercase hex.
   *
   * @param file the file to hash
   * @return the SHA-256 hash
   * @throws IOException if the file cannot be read
   */
  static String sha256Hex(Path file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream in = Files.newInputStream(file)) {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) >= 0) {
          digest.update(buffer, 0, read);
        }
      }
      StringBuilder hex = new StringBuilder(64);
      for (byte b : digest.digest()) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable on this JVM", e);
    }
  }

  private void moveAtomically(Path part, Path target) throws IOException {
    try {
      Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // the partial download is best-effort cleaned up; the cache file itself is untouched
    }
  }

  private static Path defaultCacheDir() {
    return Path.of(System.getProperty("user.home"), ".jlibmpv", "natives-remote");
  }

  private static void applyOwnerOnlyPermissions(Path dir) {
    try {
      Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rwx------");
      Files.setPosixFilePermissions(dir, perms);
    } catch (UnsupportedOperationException ignored) {
      // non-POSIX filesystem: user.home is already private to this user
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to apply owner-only permissions to " + dir, e);
    }
  }

  /**
   * Abstraction over the HTTP download so tests can substitute file-based or
   * failing transfers without touching the network.
   */
  interface Fetcher {

    /**
     * Downloads a URL into a target file, overwriting any existing content.
     *
     * @param url the file URL
     * @param target the target file
     * @throws IOException if the request fails or the transfer is incomplete
     */
    void fetch(String url, Path target) throws IOException;

    /**
     * Downloads a URL and returns its full content as a string.
     *
     * @param url the file URL
     * @return the file content
     * @throws IOException if the request fails or the transfer is incomplete
     */
    default String fetchText(String url) throws IOException {
      Path temp = Files.createTempFile("jlibmpv-checksums", ".txt");
      temp.toFile().deleteOnExit();
      fetch(url, temp);
      return Files.readString(temp);
    }
  }
}