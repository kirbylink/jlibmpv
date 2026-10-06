package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * {@link CacheStore} backed by the local filesystem. This is the only class
 * in the locator package that talks to the OS file system; everything around
 * it is testable with a mocked {@link CacheStore}.
 */
final class FilesCacheStore implements CacheStore {

  private final Path root;

  private FilesCacheStore(Path root) {
    this.root = root;
  }

  /**
   * Creates a store rooted at the given directory.
   *
   * @param root the cache root directory
   * @return a file-system backed store
   */
  static FilesCacheStore of(Path root) {
    return new FilesCacheStore(root);
  }

  @Override
  public Path root() {
    return root;
  }

  @Override
  public boolean isCached(Path file) {
    return Files.isRegularFile(file);
  }

  @Override
  public void ensureDirectory(Path dir) throws IOException {
    Files.createDirectories(dir);
    applyOwnerOnlyPermissions(dir);
  }

  @Override
  public void write(Path file, byte[] bytes) throws IOException {
    Files.write(file, bytes);
  }

  @Override
  public byte[] readAll(Path file) throws IOException {
    return Files.readAllBytes(file);
  }

  @Override
  public void commit(Path part, Path target) throws IOException {
    try {
      Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  @Override
  public void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException ignored) {
      // a leftover partial download is best-effort cleaned up; the cache file itself is untouched
    }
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
}