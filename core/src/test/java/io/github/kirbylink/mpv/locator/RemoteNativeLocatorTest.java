package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Unit tests for {@link RemoteNativeLocator}.
 */
class RemoteNativeLocatorTest {

  private static final String VERSION = "9.9.9";
  private static final String ASSET = "mpv-natives-linux-x86_64-9.9.9.so";
  private static final String BASE_URL = "https://github.com/kirbylink/mpv-natives/releases/download/9.9.9/";

  @TempDir
  Path cacheDir;

  private byte[] assetBytes;
  private String assetHash;
  private FakeFetcher fetcher;

  @BeforeEach
  void setUp() throws IOException {
    assetBytes = "libmpv-bytes".getBytes(StandardCharsets.UTF_8);
    assetHash = hashOf(assetBytes);
    fetcher = new FakeFetcher();
    fetcher.assets.put(BASE_URL + ASSET, assetBytes);
    fetcher.texts.put(BASE_URL + "checksums.txt", assetHash + "  " + ASSET + "\n");
  }

  @Test
  void shouldReturnCachedFile_whenAlreadyCached() throws IOException {
    Path cached = cacheDir.resolve(VERSION).resolve(ASSET);
    Files.createDirectories(cached.getParent());
    Files.write(cached, "existing".getBytes(StandardCharsets.UTF_8));

    String path = newLocator().locate().orElseThrow();

    assertThat(Path.of(path)).isEqualTo(cached);
    assertThat(Files.readString(cached)).isEqualTo("existing");
    assertThat(fetcher.calls).isEmpty();
  }

  @Test
  void shouldDownloadAndCache_whenNotCached() throws IOException {
    String path = newLocator().locate().orElseThrow();

    Path cached = cacheDir.resolve(VERSION).resolve(ASSET);
    assertThat(Path.of(path)).isEqualTo(cached);
    assertThat(Files.exists(cached)).isTrue();
    assertThat(Files.readAllBytes(cached)).isEqualTo(assetBytes);
    assertThat(cached.getParent().resolve(ASSET + ".part")).doesNotExist();
    assertThat(fetcher.calls).containsExactly(BASE_URL + ASSET, BASE_URL + "checksums.txt");
  }

  @Test
  void shouldHitCacheOnSecondCall_whenDownloadedOnce() {
    RemoteNativeLocator locator = newLocator();

    String first = locator.locate().orElseThrow();
    String second = locator.locate().orElseThrow();

    assertThat(second).isEqualTo(first);
    assertThat(fetcher.calls).containsExactly(BASE_URL + ASSET, BASE_URL + "checksums.txt");
  }

  @Test
  void shouldThrow_whenChecksumDoesNotMatch() {
    fetcher.texts.put(BASE_URL + "checksums.txt", "0".repeat(64) + "  " + ASSET + "\n");

    assertThatThrownBy(() -> newLocator().locate())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SHA-256 mismatch")
        .hasMessageContaining(ASSET);
    assertThat(cacheDir.resolve(VERSION).resolve(ASSET)).doesNotExist();
    assertThat(cacheDir.resolve(VERSION).resolve(ASSET + ".part")).doesNotExist();
  }

  @Test
  void shouldThrow_whenNoChecksumEntryForAsset() {
    fetcher.texts.put(BASE_URL + "checksums.txt", "0".repeat(64) + "  some-other-asset.so\n");

    assertThatThrownBy(() -> newLocator().locate())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No checksum entry for " + ASSET);
    assertThat(cacheDir.resolve(VERSION).resolve(ASSET)).doesNotExist();
  }

  @Test
  void shouldThrow_whenAssetDownloadFails() {
    fetcher.failWith = new IOException("network down");

    assertThatThrownBy(() -> newLocator().locate())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to download libmpv " + ASSET)
        .hasCauseInstanceOf(IOException.class);
    assertThat(cacheDir.resolve(VERSION).resolve(ASSET)).doesNotExist();
    assertThat(cacheDir.resolve(VERSION).resolve(ASSET + ".part")).doesNotExist();
  }

  @Test
  void shouldThrow_whenChecksumsDownloadFails() {
    fetcher.failTextWith = new IOException("network down");

    assertThatThrownBy(() -> newLocator().locate())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to download checksums.txt");
  }

  @Test
  void shouldReturnEmpty_whenPlatformHasNoAsset() {
    RemoteNativeLocator locator = new RemoteNativeLocator(VERSION, cacheDir, fetcher, "linux", "arm64");

    assertThat(locator.locate()).isEmpty();
    assertThat(fetcher.calls).isEmpty();
  }

  @Test
  void shouldReturnEmpty_whenUnknownOs() {
    RemoteNativeLocator locator = new RemoteNativeLocator(VERSION, cacheDir, fetcher, "beos", "amd64");

    assertThat(locator.locate()).isEmpty();
  }

  @Test
  void shouldThrow_whenVersionIsBlank() {
    assertThatThrownBy(() -> new RemoteNativeLocator(" ")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RemoteNativeLocator((String) null)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @CsvSource({
      "linux, amd64,  mpv-natives-linux-x86_64-1.0.0.so",
      "windows, amd64, mpv-natives-windows-x86_64-1.0.0.dll",
      "macos, arm64,   mpv-natives-macos-universal-1.0.0.dylib",
      "macos, amd64,   mpv-natives-macos-universal-1.0.0.dylib"
  })
  void shouldMapPlatformToAssetForSupportedPlatforms(String os, String arch, String expected) {
    assertThat(RemoteNativeLocator.assetNameFor(os, arch, "1.0.0")).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"linux, arm64", "windows, arm64", "beos, amd64"})
  void shouldMapPlatformToNoAssetForUnsupportedPlatforms(String os, String arch) {
    assertThat(RemoteNativeLocator.assetNameFor(os, arch, "1.0.0")).isNull();
  }

  @Test
  void shouldExtractChecksumFromSha256sumFormat() {
    String text = "ABCDEF0123  some-asset.so\nDEADBEEF  other.so\n";

    assertThat(RemoteNativeLocator.checksumFor(text, "some-asset.so")).isEqualTo("abcdef0123");
    assertThat(RemoteNativeLocator.checksumFor(text, "other.so")).isEqualTo("deadbeef");
  }

  @Test
  void shouldThrow_whenChecksumLookupFindsNoMatch() {
    assertThatThrownBy(() -> RemoteNativeLocator.checksumFor("abc  other.so\n", "missing.so"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No checksum entry for missing.so");
  }

  private RemoteNativeLocator newLocator() {
    return new RemoteNativeLocator(VERSION, cacheDir, fetcher, "linux", "amd64");
  }

  private static String hashOf(byte[] bytes) {
    try {
      Path temp = Files.createTempFile("hash", ".bin");
      Files.write(temp, bytes);
      String hash = RemoteNativeLocator.sha256Hex(temp);
      Files.deleteIfExists(temp);
      return hash;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Fetcher double that serves canned bytes and text and records every request.
   */
  private static final class FakeFetcher implements RemoteNativeLocator.Fetcher {

    final Map<String, byte[]> assets = new LinkedHashMap<>();
    final Map<String, String> texts = new LinkedHashMap<>();
    final List<String> calls = new ArrayList<>();
    IOException failWith;
    IOException failTextWith;

    @Override
    public void fetch(String url, Path target) throws IOException {
      calls.add(url);
      if (failWith != null) {
        throw failWith;
      }
      byte[] bytes = assets.get(url);
      if (bytes == null) {
        throw new IOException("no canned content for " + url);
      }
      Files.write(target, bytes);
    }

    @Override
    public String fetchText(String url) throws IOException {
      calls.add(url);
      if (failTextWith != null) {
        throw failTextWith;
      }
      String text = texts.get(url);
      if (text == null) {
        throw new IOException("no canned content for " + url);
      }
      return text;
    }
  }
}