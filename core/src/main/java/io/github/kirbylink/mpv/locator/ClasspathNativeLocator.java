package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Locates {@code libmpv} bundled on the classpath, JOGL-style.
 *
 * <p>Native artifacts are packaged as separate classifier jars (e.g.
 * {@code jlibmpv-0.1.0-natives-linux-amd64.jar}) that place the shared library
 * under {@code /natives/<os>/<arch>}/. Depending on the matching classifier makes
 * the resource visible on the application classpath; this locator extracts it to
 * a temporary file (shared libraries cannot be {@code dlopen}ed directly from a
 * jar) and points the loader at that file.</p>
 *
 * <p>Extraction happens inside a private per-user directory
 * ({@code ~/.jlibmpv/natives}) rather than the public system temp
 * directory, so that no other local user can observe or tamper with the
 * shared library before it is loaded. On POSIX systems the directory is
 * created with owner-only permissions. Extracted files are registered for
 * deletion on JVM shutdown.</p>
 *
 * <p>When no bundled resource is present on the classpath, this locator
 * reports an empty result so the next locator in the chain is consulted.</p>
 */
public final class ClasspathNativeLocator implements MpvLibraryLocator {

  private static final String ARCH_AMD64 = "amd64";
  private static final String ARCH_X86_64 = "x86_64";
  private static final String ARCH_AARCH64 = "aarch64";
  private static final String DIR_WINDOWS = "windows";
  private static final String DIR_MACOS = "macos";
  private static final String DIR_MACOSX = "macosx";

  /**
   * Process-wide memo of already-extracted native libraries, keyed by the
   * classpath resource name they were extracted from. Each resource is extracted
   * to a temp file exactly once per JVM: {@code MpvPlayer.create()} rebuilds a
   * fresh locator chain (and thus a fresh {@link ClasspathNativeLocator}) on
   * every call, and without this memo each call would leave a new temp file
   * behind (all {@code deleteOnExit}-registered, so the accumulation is bounded
   * by JVM lifetime but still unbounded within a long-running process).
   */
  private static final Map<String, Path> EXTRACTED = new ConcurrentHashMap<>();

  /**
   * Creates a locator for the native library bundled for the current OS and
   * architecture.
   *
   * @return a locator that resolves the classpath resource matching this platform
   */
  public static ClasspathNativeLocator forCurrentPlatform() {
    return forPlatform(osKey(), archKey());
  }

  /**
   * Creates a locator for the given platform, decoupled from the host
   * properties. Test seam for {@link #forCurrentPlatform()}.
   *
   * <p>The candidate directories are tried in order, so a per-architecture
   * resource always wins. On macOS the list additionally ends with two
   * architecture-agnostic directories ({@code macos} and {@code macosx}): a
   * {@code .dylib} is the only native format among the supported targets that
   * can be a universal binary carrying several architectures in one file, so a
   * single {@code natives/macos/libmpv.dylib} may serve both Intel and Apple
   * Silicon without duplication. Linux and Windows have no such single-file
   * multi-arch format and therefore only use per-architecture directories.</p>
   *
   * @param os the normalized OS key as returned by {@link #osKey()}
   * @param arch the normalized architecture key as returned by {@link #archKey()}
   * @return a locator that resolves the classpath resource for that platform
   */
  public static ClasspathNativeLocator forPlatform(String os, String arch) {
    String gnuArch = arch.equals(ARCH_AMD64) ? ARCH_X86_64 : ARCH_AARCH64;
    List<String> dirs = new ArrayList<>();
    switch (os) {
      case "linux" -> {
        dirs.add("linux/" + arch);
        dirs.add("linux/" + gnuArch);
      }
      case DIR_WINDOWS -> {
        dirs.add(DIR_WINDOWS + "/" + arch);
        dirs.add(DIR_WINDOWS + "/" + gnuArch);
      }
      default -> {
        dirs.add(DIR_MACOS + "/" + arch);
        dirs.add(DIR_MACOS + "/" + gnuArch);
        dirs.add(DIR_MACOSX + "/" + arch);
        dirs.add(DIR_MACOSX + "/" + gnuArch);
        // Universal dylib fallback: one file serving both architectures.
        dirs.add(DIR_MACOS);
        dirs.add(DIR_MACOSX);
      }
    }
    return new ClasspathNativeLocator(dirs, fileNameFor(os));
  }

  /**
   * Creates a locator for a specific classpath resource. Primarily useful in
   * tests, where the host platform must not dictate the resource under test.
   *
   * @param resourceDirs the {@code /natives/}-relative directory candidates, in priority order
   * @param fileName the file name of the shared library inside those directories
   */
  public ClasspathNativeLocator(List<String> resourceDirs, String fileName) {
    this.resourceDirs = List.copyOf(resourceDirs);
    this.fileName = fileName;
  }

  private final List<String> resourceDirs;
  private final String fileName;

  /**
   * {@inheritDoc}
   *
   * <p>On a match, the bundled library is extracted to a per-user temp file and
   * that file path is returned; the extraction happens once per resource per JVM.
   * The reported path is therefore a real file system location, not a classpath
   * name.</p>
   *
   * @throws UncheckedIOException if the matched resource cannot be read or the
   *     temp file cannot be written
   */
  @Override
  public Optional<String> locate() {
    for (String dir : resourceDirs) {
      String resourceName = "/natives/" + dir + "/" + fileName;
      if (getClass().getResource(resourceName) == null) {
        continue;
      }
      return Optional.of(extract(resourceName).toString());
    }
    return Optional.empty();
  }

  /**
   * Extracts the native library behind the given classpath resource name to a
   * temp file, returning the already-extracted file if this name was handled
   * before in this JVM. Extraction is therefore exactly once per resource per
   * process (see {@link #EXTRACTED}). The name is a classpath resource
   * identifier (always {@code /}-separated), not a file-system path.
   *
   * @param resourceName the classpath resource name holding the shared library (leading slash included)
   * @return the extracted temp file
   * @throws UncheckedIOException if the resource cannot be read or written
   */
  private Path extract(String resourceName) {
    return EXTRACTED.computeIfAbsent(resourceName, this::doExtract);
  }

  private Path doExtract(String resourceName) {
    try (InputStream in = getClass().getResourceAsStream(resourceName)) {
      Path temp = Files.createTempFile(extractionDir(), "jlibmpv", "-" + fileName);
      temp.toFile().deleteOnExit();
      Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
      return temp;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to extract bundled libmpv from classpath: " + resourceName, e);
    }
  }

  /**
   * Returns the private per-user directory the bundled native library is
   * extracted into, creating it (owner-only on POSIX) if necessary.
   *
   * @return the extraction directory
   * @throws UncheckedIOException if the directory cannot be created
   */
  private static Path extractionDir() {
    Path dir = Path.of(System.getProperty("user.home"), ".jlibmpv", "natives");
    try {
      Files.createDirectories(dir);
      applyOwnerOnlyPermissions(dir);
      return dir;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to create native extraction dir: " + dir, e);
    }
  }

  private static void applyOwnerOnlyPermissions(Path dir) throws IOException {
    try {
      Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rwx------");
      Files.setPosixFilePermissions(dir, perms);
    } catch (UnsupportedOperationException ignored) {
      // non-POSIX filesystem: user.home is already private to this user
    }
  }

  /**
   * Maps the {@code os.name} system property to the normalized OS key.
   * Package-private test seam for {@link #forCurrentPlatform()}.
   *
   * @return "windows", "macos" or "linux"
   */
  static String osKey() {
    String os = System.getProperty("os.name", "").toLowerCase();
    if (os.contains("win")) {
      return DIR_WINDOWS;
    }
    if (os.contains("mac") || os.contains("darwin")) {
      return DIR_MACOS;
    }
    return "linux";
  }

  /**
   * Maps the {@code os.arch} system property to the normalized architecture
   * key. Package-private test seam for {@link #forCurrentPlatform()}.
   *
   * @return "arm64" or "amd64"
   */
  static String archKey() {
    String arch = System.getProperty("os.arch", "").toLowerCase();
    if (arch.contains(ARCH_AARCH64) || arch.contains("arm64")) {
      return "arm64";
    }
    return ARCH_AMD64;
  }

  private static String fileNameFor(String os) {
    return switch (os) {
      case DIR_WINDOWS -> "libmpv-2.dll";
      case DIR_MACOS -> "libmpv.dylib";
      default -> "libmpv.so";
    };
  }
}