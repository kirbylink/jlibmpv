package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link FilesCacheStore}. This is the only test in the
 * locator package that touches the real file system; JUnit removes the
 * temporary directory after each test.
 */
class FilesCacheStoreTest {

  private static final byte[] BYTES = "shared-library-bytes".getBytes(StandardCharsets.UTF_8);

  @TempDir
  Path tempDir;

  @Test
  void shouldReturnConfiguredRoot() {
    assertThat(FilesCacheStore.of(tempDir).root()).isEqualTo(tempDir);
  }

  @Test
  void shouldReportCacheState_whenFileDoesNotExist() {
    assertThat(FilesCacheStore.of(tempDir).isCached(tempDir.resolve("missing.so"))).isFalse();
  }

  @Test
  void shouldReportCacheState_whenFileExists() throws IOException {
    Files.write(tempDir.resolve("lib.so"), BYTES);

    assertThat(FilesCacheStore.of(tempDir).isCached(tempDir.resolve("lib.so"))).isTrue();
  }

  @Test
  void shouldCreateNestedDirectories_whenEnsureDirectoryIsCalled() throws IOException {
    Path dir = tempDir.resolve("v1.0.0").resolve("nested");

    FilesCacheStore.of(tempDir).ensureDirectory(dir);

    assertThat(Files.isDirectory(dir)).isTrue();
  }

  @Test
  void shouldSetOwnerOnlyPermissions_whenPosixFilesystemIsAvailable() throws IOException {
    Path dir = tempDir.resolve("private");
    if (Files.getFileAttributeView(tempDir, PosixFileAttributeView.class) != null) {
      FilesCacheStore.of(tempDir).ensureDirectory(dir);

      var permissions = Files.getPosixFilePermissions(dir);
      assertThat(permissions).contains(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.OWNER_EXECUTE);
      assertThat(permissions).doesNotContain(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.OTHERS_READ);
    }
  }

  @Test
  void shouldPropagateFailure_whenDirectoryCreationFails() throws IOException {
    Path blocked = tempDir.resolve("blocked");
    Files.write(blocked, BYTES);
    Path dir = blocked.resolve("nested");
    var store = FilesCacheStore.of(tempDir);

    Throwable error = catchThrowableOfType(() -> store.ensureDirectory(dir), IOException.class);

    assertThat(error).isNotNull();
  }

  @Test
  void shouldWriteBytes_whenWriteIsCalled() throws IOException {
    Path file = tempDir.resolve("lib.so");

    FilesCacheStore.of(tempDir).write(file, BYTES);

    assertThat(Files.readAllBytes(file)).containsExactly(BYTES);
  }

  @Test
  void shouldReplaceExistingContent_whenWriteIsCalledTwice() throws IOException {
    Path file = tempDir.resolve("lib.so");
    Files.write(file, "old".getBytes(StandardCharsets.UTF_8));
    var store = FilesCacheStore.of(tempDir);

    store.write(file, BYTES);

    assertThat(store.readAll(file)).containsExactly(BYTES);
  }

  @Test
  void shouldPropagateFailure_whenWriteTargetIsADirectory() throws IOException {
    Path dir = tempDir.resolve("dir");
    Files.createDirectory(dir);

    Throwable error = catchThrowableOfType(
        () -> FilesCacheStore.of(tempDir).write(dir, BYTES), IOException.class);

    assertThat(error).isNotNull();
  }

  @Test
  void shouldPropagateFailure_whenReadTargetIsMissing() throws IOException {
    Throwable error = catchThrowableOfType(
        () -> FilesCacheStore.of(tempDir).readAll(tempDir.resolve("missing.so")), IOException.class);

    assertThat(error).isInstanceOf(NoSuchFileException.class);
  }

  @Test
  void shouldMovePartToTarget_whenCommitIsCalled() throws IOException {
    Path part = tempDir.resolve("lib.so.part");
    Path target = tempDir.resolve("lib.so");
    Files.write(part, BYTES);

    FilesCacheStore.of(tempDir).commit(part, target);

    assertThat(Files.exists(part)).isFalse();
    assertThat(Files.readAllBytes(target)).containsExactly(BYTES);
  }

  @Test
  void shouldReplaceExistingTarget_whenCommitIsCalled() throws IOException {
    Path part = tempDir.resolve("lib.so.part");
    Path target = tempDir.resolve("lib.so");
    Files.write(part, BYTES);
    Files.write(target, "old".getBytes(StandardCharsets.UTF_8));

    FilesCacheStore.of(tempDir).commit(part, target);

    assertThat(Files.readAllBytes(target)).containsExactly(BYTES);
  }

  @Test
  void shouldPropagateFailure_whenCommitSourceIsMissing() {
    assertThatThrownBy(
        () -> FilesCacheStore.of(tempDir).commit(tempDir.resolve("missing.part"), tempDir.resolve("lib.so")))
        .isInstanceOf(NoSuchFileException.class);
  }

  @Test
  void shouldDeleteFile_whenDeleteQuietlyIsCalled() throws IOException {
    Path file = tempDir.resolve("lib.so.part");
    Files.write(file, BYTES);

    FilesCacheStore.of(tempDir).deleteQuietly(file);

    assertThat(Files.exists(file)).isFalse();
  }

  @Test
  void shouldNotFail_whenDeleteQuietlyIsCalledForMissingFile() {
    assertThatCode(() -> FilesCacheStore.of(tempDir).deleteQuietly(tempDir.resolve("missing.part")))
        .doesNotThrowAnyException();
  }
}