package io.github.kirbylink.mpv.locator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * {@link RemoteNativeLocator.Fetcher} backed by a plain
 * {@link HttpURLConnection}: follows redirects, enforces connect and read
 * timeouts, and treats any non-200 response as an error.
 *
 * <p>Downloads are bounded by a maximum response size (a few hundred MiB is far
 * more than any {@code libmpv} asset or its {@code checksums.txt} ever needs).
 * Without the cap, {@code readAllBytes()} would grow to whatever a malicious or
 * broken server streamed, so a poisoned {@code mpv-natives} endpoint -- or a
 * misbehaving redirect target -- could exhaust process memory before the SHA-256
 * check ever runs. Responses above the cap fail the fetch.</p>
 */
final class HttpFetcher implements RemoteNativeLocator.Fetcher {

  static final int CONNECT_TIMEOUT_MS = 10_000;
  static final int READ_TIMEOUT_MS = 30_000;

  /** Default maximum response size in bytes (~256 MiB); see the class javadoc. */
  static final int DEFAULT_MAX_BYTES = 256 * 1024 * 1024;

  private final int maxBytes;

  /**
   * Creates a fetcher that applies the default maximum response size.
   */
  HttpFetcher() {
    this(DEFAULT_MAX_BYTES);
  }

  /**
   * Creates a fetcher that applies an explicit maximum response size. Test seam.
   *
   * @param maxBytes the maximum number of bytes a response may contain
   */
  HttpFetcher(int maxBytes) {
    this.maxBytes = maxBytes;
  }

  @Override
  public byte[] fetch(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
    connection.setReadTimeout(READ_TIMEOUT_MS);
    connection.setInstanceFollowRedirects(true);
    try {
      int code = connection.getResponseCode();
      if (code != HttpURLConnection.HTTP_OK) {
        throw new IOException("HTTP " + code + " for " + url);
      }
      return readBounded(connection.getInputStream(), url);
    } finally {
      connection.disconnect();
    }
  }

  @Override
  public String fetchText(String url) throws IOException {
    return new String(fetch(url), StandardCharsets.UTF_8);
  }

  /**
   * Reads the stream up to {@link #maxBytes} bytes and fails if it is longer.
   *
   * @param in the response stream
   * @param url the URL the stream belongs to (used only in the failure message)
   * @return the full response body
   * @throws IOException if the stream is unreadable or exceeds the cap
   */
  private byte[] readBounded(InputStream in, String url) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
      if (out.size() > maxBytes) {
        throw new IOException("Response from " + url
            + " exceeds the maximum of " + maxBytes + " bytes");
      }
    }
    return out.toByteArray();
  }
}
