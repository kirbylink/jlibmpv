package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Abstraction over the on-disk native library cache so that the locator's
 * orchestration (download order, checksum verification, cache hit handling)
 * can be tested without any real filesystem interaction. The production
 * implementation is {@link FilesCacheStore}.
 */
interface CacheStore {

  /**
   * Returns the root directory of the cache.
   *
   * @return the cache root directory
   */
  Path root();

  /**
   * Checks whether a cached file is present and usable.
   *
   * @param file the candidate cache file
   * @return true if the file exists and is a regular file
   */
  boolean isCached(Path file);

  /**
   * Creates the directory a cache file is written into, with owner-only
   * permissions on POSIX systems.
   *
   * @param dir the directory to create
   * @throws IOException if the directory cannot be created
   */
  void ensureDirectory(Path dir) throws IOException;

  /**
   * Writes bytes to a file, replacing any existing file with the same name.
   *
   * @param file the target file
   * @param bytes the content to write
   * @throws IOException if the write fails
   */
  void write(Path file, byte[] bytes) throws IOException;

  /**
   * Reads the full content of a file.
   *
   * @param file the file to read
   * @return the file content
   * @throws IOException if the file cannot be read
   */
  byte[] readAll(Path file) throws IOException;

  /**
   * Moves a partially downloaded file to its final cache location,
   * atomically where the filesystem supports it, replacing any existing file.
   *
   * @param part the partially downloaded file
   * @param target the final cache file
   * @throws IOException if the move fails
   */
  void commit(Path part, Path target) throws IOException;

  /**
   * Deletes a file, ignoring the absence or failure to delete it.
   *
   * @param file the file to delete (a partial download)
   */
  void deleteQuietly(Path file);
}