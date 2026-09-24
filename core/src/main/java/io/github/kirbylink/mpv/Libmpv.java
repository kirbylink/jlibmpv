package io.github.kirbylink.mpv;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.PointerByReference;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin JNA binding over the subset of the libmpv C API (client.h + render.h)
 * required to embed an mpv player in-process: handle lifecycle, options,
 * commands, property observation, the event loop, and the OpenGL render
 * context.
 *
 * <p>Mirrors the pattern of the official mpv-examples/libmpv/java/MPV.java
 * binding, extended with the render context API from render.h.</p>
 */
public interface Libmpv extends com.sun.jna.Library {

  Logger LOG = LoggerFactory.getLogger(Libmpv.class);

  // MPV_FORMAT_*
  int MPV_FORMAT_NONE = 0;
  int MPV_FORMAT_STRING = 1;
  int MPV_FORMAT_FLAG = 3;
  int MPV_FORMAT_INT64 = 4;
  int MPV_FORMAT_DOUBLE = 5;

  // mpv_event_id
  int MPV_EVENT_NONE = 0;
  int MPV_EVENT_SHUTDOWN = 1;
  int MPV_EVENT_LOG_MESSAGE = 2;
  int MPV_EVENT_FILE_LOADED = 8;
  int MPV_EVENT_IDLE = 11;
  int MPV_EVENT_PROPERTY_CHANGE = 22;

  // render.h: mpv_render_param_type
  int MPV_RENDER_PARAM_API_TYPE = 1;
  // render.h: MPV_RENDER_PARAM_ADVANCED_CONTROL = 10. Required for
  // mpv_render_context_update() to actually report new frames.
  int MPV_RENDER_PARAM_ADVANCED_CONTROL = 10;
  int MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME = 12;
  int MPV_RENDER_PARAM_SW_SIZE = 17;
  int MPV_RENDER_PARAM_SW_FORMAT = 18;
  int MPV_RENDER_PARAM_SW_STRIDE = 19;
  int MPV_RENDER_PARAM_SW_POINTER = 20;

  // render.h: mpv_render_update_flag
  long MPV_RENDER_UPDATE_FRAME = 1L << 0;

  // ---------------------------------------------------------------------
  // Structures
  // ---------------------------------------------------------------------

  class mpv_event extends Structure {
    public int event_id;
    public int error;
    public long reply_userdata;
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("event_id", "error", "reply_userdata", "data");
    }
  }

  class mpv_event_property extends Structure {
    public Pointer name;
    public int format;
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("name", "format", "data");
    }
  }

  class mpv_render_param extends Structure {
    public int type;
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("type", "data");
    }
  }

  // Mirrors mpv_event_log_message for API 131077 (mpv 0.41): { prefix, level,
  // text, log_level }. Note: newer/older mpv versions may add a leading
  // `double time` field; keep this in sync with the bundled libmpv's client.h.
  class mpv_event_log_message extends Structure {
    public Pointer prefix;
    public Pointer level;
    public Pointer text;
    public int log_level;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("prefix", "level", "text", "log_level");
    }
  }

  // ---------------------------------------------------------------------
  // client.h
  // ---------------------------------------------------------------------

  int mpv_client_api_version();

  Pointer mpv_create();

  int mpv_initialize(Pointer ctx);

  void mpv_terminate_destroy(Pointer ctx);

  int mpv_set_option_string(Pointer ctx, String name, String value);

  int mpv_command(Pointer ctx, String[] args);

  int mpv_command_string(Pointer ctx, String args);

  int mpv_get_property(Pointer ctx, String name, int format, Pointer data);

  String mpv_get_property_string(Pointer ctx, String name);

  void mpv_free(Pointer data);

  int mpv_observe_property(Pointer ctx, long reply_userdata, String name, int format);

  int mpv_unobserve_property(Pointer ctx, long registered_reply_userdata);

  Pointer mpv_wait_event(Pointer ctx, double timeout);

  // client.h: deliver LOG_MESSAGE events (prefix/level/text) at >= min_level.
  // min_level is a string like "v" (verbose), "info", "warn", "error"; null = off.
  int mpv_request_log_messages(Pointer ctx, String min_level);

  // ---------------------------------------------------------------------
  // render.h
  // ---------------------------------------------------------------------

  // params is a NULL-terminated array of mpv_render_param, passed as a raw
  // pointer (a packed Memory block). JNA 5 rejects separately-allocated
  // Structure[] for this, so the caller builds the array itself in contiguous
  // native memory.
  int mpv_render_context_create(PointerByReference res, Pointer mpv, Pointer params);

  long mpv_render_context_update(Pointer ctx);

  int mpv_render_context_render(Pointer ctx, Pointer params);

  void mpv_render_context_free(Pointer ctx);

  // ---------------------------------------------------------------------
  // Loader
  // ---------------------------------------------------------------------

  /**
   * Loads libmpv from the given absolute path (or via the OS default loader if
   * the path is null or empty). Must be called before any other method.
   *
   * @param absolutePath absolute path to the libmpv shared library, or null/empty for the OS default lookup
   * @return the loaded binding
   * @throws IllegalStateException if a path was given but the file does not exist
   */
  static Libmpv load(String absolutePath) {
    if (absolutePath == null || absolutePath.isEmpty()) {
      return Native.load("mpv", Libmpv.class);
    }
    File f = new File(absolutePath);
    if (!f.exists()) {
      throw new IllegalStateException("libmpv not found at: " + f.getAbsolutePath());
    }
    return Native.load(f.getAbsolutePath(), Libmpv.class);
  }

  /** C runtime: setlocale() returns the previous locale string (char*), NULL on failure. */
  interface Libc extends com.sun.jna.Library {
    String setlocale(int category, String locale);
  }

  /**
   * Forces LC_NUMERIC to the "C" locale. libmpv parses doubles with the C
   * locale, so LC_NUMERIC must be "C" before any mpv handle is created. On a
   * German system the default numeric locale uses a comma decimal separator,
   * which would make mpv mis-parse numbers.
   *
   * <p>The LC_NUMERIC constant and the C runtime library differ per
   * platform:</p>
   * <ul>
   *   <li>Windows/MSVC: LC_NUMERIC = 2, setlocale() in msvcrt.dll</li>
   *   <li>POSIX (Linux): LC_NUMERIC = 1, setlocale() in libc ("c")</li>
   * </ul>
   *
   * <p>Best effort: if setlocale() cannot be reached we warn and continue
   * rather than crash. glibc adopts the environment locale at process start
   * (so on a German Linux box this call is required); the Windows C runtime
   * starts in "C" and the JVM does not switch it to the system locale, so on
   * Windows the numeric locale is usually already correct and this call is a
   * no-op safety net.</p>
   */
  static void setNumericLocaleC() {
    String os = System.getProperty("os.name", "").toLowerCase();
    int lcNumeric = os.contains("win") ? 2 : 1;
    String crtLib = os.contains("win") ? "msvcrt" : "c";
    try {
      Libc libc = Native.load(crtLib, Libc.class);
      String prev = libc.setlocale(lcNumeric, "C");
      if (prev == null) {
        LOG.warn("setlocale(LC_NUMERIC, \"C\") returned null; continuing");
      }
    } catch (Throwable t) {
      LOG.warn("Could not force LC_NUMERIC=C via {} ({}); continuing", crtLib, t);
    }
  }
}