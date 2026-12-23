package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Unit tests for {@link RemoteNativeLocator}. The cache store is mocked and
 * the fetcher serves canned bytes, so no filesystem or network access is
 * required. The production {@code FilesCacheStore} and {@code HttpFetcher}
 * are thin wrappers that are deliberately not unit-tested here.
 */
class RemoteNativeLocatorTest {

  private static final String VERSION = "9.9.9";
  private static final String ASSET = "mpv-natives-linux-x86_64-9.9.9.so";
  private static final String BASE_URL = "https://github.com/kirbylink/mpv-natives/releases/download/9.9.9/";

  private CacheStore store;
  private FakeFetcher fetcher;

  @BeforeEach
  void setUp() {
    store = mock(CacheStore.class);
    when(store.root()).thenReturn(Path.of("/cache"));
    fetcher = new FakeFetcher();
    fetcher.assets.put(BASE_URL + ASSET, "libmpv-bytes".getBytes(StandardCharsets.UTF_8));
    fetcher.texts.put(BASE_URL + "checksums.txt",
        RemoteNativeLocator.sha256Hex("libmpv-bytes".getBytes(StandardCharsets.UTF_8)) + "  " + ASSET + "\n");
  }

  @Test
  void shouldReturnCachedFile_whenAlreadyCached() throws Exception {
    Path cached = Path.of("/cache/9.9.9/" + ASSET);
    when(store.isCached(cached)).thenReturn(true);

    assertThat(locator().locate()).contains(cached.toString());

    assertThat(fetcher.calls).isEmpty();
    verify(store, never()).commit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void shouldDownloadVerifyAndCommit_whenNotCached() throws Exception {
    when(store.isCached(anyPath())).thenAnswer(inv -> false);
    when(store.readAll(anyPath())).thenReturn("libmpv-bytes".getBytes(StandardCharsets.UTF_8));

    assertThat(locator().locate()).contains(Path.of("/cache/9.9.9/" + ASSET).toString());

    Path part = Path.of("/cache/9.9.9/" + ASSET + ".part");
    assertThat(fetcher.calls).containsExactly(BASE_URL + "checksums.txt", BASE_URL + ASSET);
    verify(store).ensureDirectory(Path.of("/cache/9.9.9"));
    verify(store).write(part, "libmpv-bytes".getBytes(StandardCharsets.UTF_8));
    verify(store).commit(part, Path.of("/cache/9.9.9/" + ASSET));
    verify(store).deleteQuietly(part);
  }

  @Test
  void shouldHitCacheOnSecondCall_whenDownloadedOnce() throws Exception {
    // Emulate the real store: a file is cached only once it has been committed.
    AtomicBoolean cached = new AtomicBoolean(false);
    when(store.isCached(anyPath())).thenAnswer(inv -> cached.get());
    doAnswer(inv -> {
      cached.set(true);
      return null;
    }).when(store).commit(anyPath(), anyPath());
    when(store.readAll(anyPath())).thenReturn("libmpv-bytes".getBytes(StandardCharsets.UTF_8));

    String first = locator().locate().orElseThrow();
    String second = locator().locate().orElseThrow();

    assertThat(second).isEqualTo(first);
    assertThat(fetcher.calls).containsExactly(BASE_URL + "checksums.txt", BASE_URL + ASSET);
  }

  @Test
  void shouldDownloadAssetExactlyOnce_whenMultipleLocatorsResolveInParallel() throws Exception {
    Path target = Path.of("/cache/9.9.9/" + ASSET);
    // Emulate the real store: a file is "cached" only once it has been committed,
    // and count every fast-path cache query so the fetcher can hold a download
    // until both callers have already made their (possibly racy) fast-path
    // decision. That makes the race deterministic without any artificial wait.
    AtomicInteger isCachedCalls = new AtomicInteger();
    AtomicBoolean cached = new AtomicBoolean(false);
    when(store.isCached(anyPath())).thenAnswer(inv -> {
      isCachedCalls.incrementAndGet();
      return cached.get();
    });
    doAnswer(inv -> {
      cached.set(true);
      return null;
    }).when(store).commit(anyPath(), anyPath());
    when(store.readAll(anyPath())).thenReturn("libmpv-bytes".getBytes(StandardCharsets.UTF_8));

    GatedFetcher gated = new GatedFetcher(isCachedCalls);
    gated.assets.put(BASE_URL + ASSET, "libmpv-bytes".getBytes(StandardCharsets.UTF_8));
    gated.texts.put(BASE_URL + "checksums.txt",
        RemoteNativeLocator.sha256Hex("libmpv-bytes".getBytes(StandardCharsets.UTF_8)) + "  " + ASSET + "\n");

    // Two locators with their own fetchers, as two MpvPlayer instances would
    // have, but sharing the same cache store.
    RemoteNativeLocator first = new RemoteNativeLocator(VERSION, store, gated, "linux", "amd64");
    RemoteNativeLocator second = new RemoteNativeLocator(VERSION, store, gated, "linux", "amd64");

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Optional<String>> firstResult = executor.submit(first::locate);
      Future<Optional<String>> secondResult = executor.submit(second::locate);
      String firstPath = firstResult.get(10, TimeUnit.SECONDS).orElseThrow();
      String secondPath = secondResult.get(10, TimeUnit.SECONDS).orElseThrow();

      assertThat(firstPath).isEqualTo(target.toString());
      assertThat(secondPath).isEqualTo(target.toString());
      assertThat(gated.calls).containsExactly(BASE_URL + "checksums.txt", BASE_URL + ASSET);
      verify(store, times(1)).commit(anyPath(), anyPath());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void shouldThrowAndNotCommit_whenChecksumDoesNotMatch() throws Exception {
    fetcher.texts.put(BASE_URL + "checksums.txt", "0".repeat(64) + "  " + ASSET + "\n");
    when(store.isCached(anyPath())).thenAnswer(inv -> false);
    when(store.readAll(anyPath())).thenReturn("libmpv-bytes".getBytes(StandardCharsets.UTF_8));

    assertThatThrownBy(locator()::locate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SHA-256 mismatch for " + ASSET);

    verify(store, never()).commit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    verify(store).deleteQuietly(Path.of("/cache/9.9.9/" + ASSET + ".part"));
  }

  @Test
  void shouldThrow_whenNoChecksumEntryForAsset() throws Exception {
    fetcher.texts.put(BASE_URL + "checksums.txt", "0".repeat(64) + "  some-other-asset.so\n");
    when(store.isCached(anyPath())).thenAnswer(inv -> false);

    assertThatThrownBy(locator()::locate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No checksum entry for " + ASSET);

    verify(store, never()).commit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void shouldThrowAndDeletePart_whenAssetDownloadFails() throws Exception {
    fetcher.failWith = new IOException("network down");
    when(store.isCached(anyPath())).thenAnswer(inv -> false);

    assertThatThrownBy(locator()::locate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to download libmpv " + ASSET)
        .hasCauseInstanceOf(IOException.class);

    verify(store, never()).commit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    verify(store).deleteQuietly(Path.of("/cache/9.9.9/" + ASSET + ".part"));
  }

  @Test
  void shouldThrow_whenChecksumsDownloadFails() {
    fetcher.failTextWith = new IOException("network down");
    when(store.isCached(anyPath())).thenAnswer(inv -> false);

    assertThatThrownBy(locator()::locate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to download checksums.txt");
  }

  @Test
  void shouldReturnEmpty_whenPlatformHasNoAsset() throws Exception {
    RemoteNativeLocator locator = new RemoteNativeLocator(VERSION, store, fetcher, "linux", "arm64");

    assertThat(locator.locate()).isEmpty();

    assertThat(fetcher.calls).isEmpty();
    verifyNoInteractionsForCacheWrites(store);
  }

  @Test
  void shouldReturnEmpty_whenUnknownOs() {
    RemoteNativeLocator locator = new RemoteNativeLocator(VERSION, store, fetcher, "beos", "amd64");

    assertThat(locator.locate()).isEmpty();
  }

  @Test
  void shouldThrow_whenVersionIsBlank() {
    assertThatThrownBy(() -> new RemoteNativeLocator(" ")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RemoteNativeLocator((String) null)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldPinDefaultVersionToBindingsApi() {
    assertThat(RemoteNativeLocator.DEFAULT_VERSION).isEqualTo("0.41.0");
  }

  @Test
  void shouldConstructWithoutSideEffects_whenPublicConstructorsUsed() {
    assertThat(new RemoteNativeLocator()).isNotNull();
    assertThat(new RemoteNativeLocator("9.9.9")).isNotNull();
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
    String text = "ABCDEF0123  some-asset.so\nDEADBEEF  other.so\nno-separator-line\n";

    assertThat(RemoteNativeLocator.checksumFor(text, "some-asset.so")).isEqualTo("abcdef0123");
    assertThat(RemoteNativeLocator.checksumFor(text, "other.so")).isEqualTo("deadbeef");
  }

  @Test
  void shouldSkipMalformedLines_whenExtractingChecksum() {
    String text = "hash-without-separator\nABCDEF0123  wanted.so\n";

    assertThat(RemoteNativeLocator.checksumFor(text, "wanted.so")).isEqualTo("abcdef0123");
  }

  @Test
  void shouldThrow_whenChecksumLookupFindsNoMatch() {
    assertThatThrownBy(() -> RemoteNativeLocator.checksumFor("abc  other.so\n", "missing.so"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No checksum entry for missing.so");
  }

  @Test
  void shouldMatchKnownSha256Vectors() {
    assertThat(RemoteNativeLocator.sha256Hex(new byte[0]))
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    assertThat(RemoteNativeLocator.sha256Hex("abc".getBytes(StandardCharsets.US_ASCII)))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  private RemoteNativeLocator locator() {
    return new RemoteNativeLocator(VERSION, store, fetcher, "linux", "amd64");
  }

  private static Path anyPath() {
    return org.mockito.ArgumentMatchers.any(Path.class);
  }

  private static void verifyNoInteractionsForCacheWrites(CacheStore store) throws IOException {
    verify(store, never()).write(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    verify(store, never()).ensureDirectory(org.mockito.ArgumentMatchers.any());
  }

  /**
   * Fetcher double that serves canned bytes and text and records every request.
   */
  private static class FakeFetcher implements RemoteNativeLocator.Fetcher {

    final Map<String, byte[]> assets = new LinkedHashMap<>();
    final Map<String, String> texts = new LinkedHashMap<>();
    final List<String> calls = new ArrayList<>();
    IOException failWith;
    IOException failTextWith;

    @Override
    public byte[] fetch(String url) throws IOException {
      calls.add(url);
      if (failWith != null) {
        throw failWith;
      }
      byte[] bytes = assets.get(url);
      if (bytes == null) {
        throw new IOException("no canned content for " + url);
      }
      return bytes;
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

  /**
   * Fetcher that holds the binary download until at least two cache fast-path
   * queries have happened, forcing every locator to make its fast-path decision
   * before any download starts (deterministic without sleeps on the fixed code).
   */
  private static final class GatedFetcher extends FakeFetcher {

    private final AtomicInteger isCachedCalls;

    GatedFetcher(AtomicInteger isCachedCalls) {
      this.isCachedCalls = isCachedCalls;
    }

    @Override
    public byte[] fetch(String url) throws IOException {
      if (!url.endsWith(".txt")) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (isCachedCalls.get() < 2 && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        if (isCachedCalls.get() < 2) {
          throw new IOException("test gate timed out");
        }
      }
      return super.fetch(url);
    }
  }
}