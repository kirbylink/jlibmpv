package io.github.kirbylink.mpv.locator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link HttpFetcher} against the JVM's local {@link HttpServer},
 * so no external network is required.
 */
class HttpFetcherTest {

  private HttpServer server;
  private String base;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void shouldReturnBody_whenResponseIsOk() throws Exception {
    byte[] body = "libmpv-bytes".getBytes(StandardCharsets.UTF_8);

    assertThat(new HttpFetcher().fetch(serve("/ok", 200, body))).containsExactly(body);
  }

  @Test
  void shouldReturnBodyAsString_whenFetchTextIsCalled() throws Exception {
    String body = "abcdef  some-asset.so";

    assertThat(new HttpFetcher().fetchText(serve("/text", 200, body.getBytes(StandardCharsets.UTF_8))))
        .isEqualTo(body);
  }

  @Test
  void shouldThrow_whenResponseIsNotFound() throws Exception {
    assertThatThrownBy(() -> new HttpFetcher().fetch(serve("/missing", 404, new byte[0])))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("HTTP 404");
  }

  @Test
  void shouldThrow_whenServerIsUnreachable() {
    assertThatThrownBy(() -> new HttpFetcher().fetch("http://127.0.0.1:1/unreachable"))
        .isInstanceOf(IOException.class);
  }

  @Test
  void shouldThrow_whenResponseExceedsMaxBytes() throws Exception {
    byte[] oversized = new byte[1024];
    // 1 KiB body against a 100-byte cap: the fetch must fail before the
    // (large) response is buffered in full.
    String url = serve("/large", 200, oversized);

    assertThatThrownBy(() -> new HttpFetcher(100).fetch(url))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("exceeds the maximum of 100 bytes");
  }

  private String serve(String path, int status, byte[] body) {
    try {
      if (server == null) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
      }
      server.createContext(path, exchange -> {
        exchange.sendResponseHeaders(status, body.length);
        if (body.length > 0) {
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        }
      });
      server.start();
      return base + path;
    } catch (IOException e) {
      throw new IllegalStateException("Failed to start local test server", e);
    }
  }
}