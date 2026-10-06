package io.github.kirbylink.mpv.locator;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * {@link RemoteNativeLocator.Fetcher} backed by a plain
 * {@link HttpURLConnection}: follows redirects, enforces connect and read
 * timeouts, and treats any non-200 response as an error.
 */
final class HttpFetcher implements RemoteNativeLocator.Fetcher {

  static final int CONNECT_TIMEOUT_MS = 10_000;
  static final int READ_TIMEOUT_MS = 30_000;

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
      return connection.getInputStream().readAllBytes();
    } finally {
      connection.disconnect();
    }
  }

  @Override
  public String fetchText(String url) throws IOException {
    return new String(fetch(url), StandardCharsets.UTF_8);
  }
}