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

  /** Logger for this binding's internal diagnostics (not part of the user-facing API). */
  Logger LOG = LoggerFactory.getLogger(Libmpv.class);

  // The client API version this binding's struct layouts are built against
  // (mpv 0.41). Kept as a compile-time constant, not a tunable property: the
  // field order/size of the structs below is ABI-locked to this version, so a
  // different runtime version would corrupt memory rather than fail cleanly.
  int EXPECTED_API_VERSION = 131077;

  // client.h: mpv error codes
  int MPV_ERROR_OPTION_NOT_FOUND = -5;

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
  int MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2;
  int MPV_RENDER_PARAM_OPENGL_FBO = 3;
  int MPV_RENDER_PARAM_FLIP_Y = 4;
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
   * Loads libmpv from the given load key. A key containing a path separator is
   * treated as a path to a shared library file; a key without separators (for
   * example the plain name reported by {@code OsDefaultLocator}) is passed to
   * JNA, which expands it to the OS-specific library and resolves it via the
   * platform library search path. A null or empty key uses the OS default
   * lookup with the plain name {@code "mpv"}. Must be called before any other
   * method.
   *
   * @param loadKey path to the libmpv shared library or plain JNA library name, or null/empty for the OS default lookup
   * @return the loaded binding
   * @throws IllegalStateException if a path was given but the file does not exist
   */
  static Libmpv load(String loadKey) {
    if (loadKey == null || loadKey.isEmpty()) {
      return Native.load("mpv", Libmpv.class);
    }
    if (isPlainLibraryName(loadKey)) {
      return Native.load(loadKey, Libmpv.class);
    }
    File f = new File(loadKey);
    if (!f.exists()) {
      throw new IllegalStateException("libmpv not found at: " + f.getAbsolutePath());
    }
    return Native.load(f.getAbsolutePath(), Libmpv.class);
  }

  /**
   * Reports whether the load key is a plain JNA library name rather than a
   * path, based on the absence of any path separator.
   *
   * @param loadKey the load key to inspect
   * @return true if the key contains no path separator
   */
  private static boolean isPlainLibraryName(String loadKey) {
    return !loadKey.contains("/") && !loadKey.contains("\\");
  }

  /** C runtime: setlocale() returns the previous locale string (char*), NULL on failure. */
  interface Libc extends com.sun.jna.Library {
    String setlocale(int category, String locale);
  }

/** LC_NUMERIC category constant and the C runtime library that hosts setlocale(). */
  record LocaleSpec(int lcNumeric, String crtLib) {}

  /**
   * Resolves the {@link LocaleSpec} for the given os.name. The LC_NUMERIC
   * constant differs per platform: glibc numbers it 1, the BSD/Darwin and
   * MSVC CRTs number it 4 (LC_ALL=0, LC_COLLATE=1, LC_CTYPE=2,
   * LC_MONETARY=3, LC_NUMERIC=4, LC_TIME=5). Unknown operating systems
   * default to the glibc spec, since that is also what real Linux JVMs
   * report.
   *
   * @param osName the lower-cased value of the os.name system property
   * @return the LC_NUMERIC constant and the C runtime library name to load
   */
  static LocaleSpec localeSpecFor(String osName) {
    String os = osName == null ? "" : osName.toLowerCase();
    if (os.contains("win")) {
      return new LocaleSpec(4, "msvcrt");
    }
    if (os.contains("mac")) {
      // the macOS C library is libSystem; "c" (libc.dylib) does not exist there
      return new LocaleSpec(4, "libSystem.B.dylib");
    }
    return new LocaleSpec(1, "c");
  }

  /**
   * Forces LC_NUMERIC to the "C" locale. libmpv parses doubles with the C
   * locale and refuses to start otherwise: on a German system the default
   * numeric locale uses a comma decimal separator, which would make mpv
   * mis-parse numbers (and mpv_create() returns NULL if LC_NUMERIC is not
   * "C" or "C.UTF-8").
   *
   * <p>Best effort: if setlocale() cannot be reached we warn and continue
   * rather than crash. glibc and Darwin adopt the environment locale at
   * process start (so this call is required on a German Linux or macOS box);
   * the Windows C runtime starts in "C" and the JVM does not switch it to
   * the system locale, so on Windows this call is a no-op safety net.</p>
   */
  static void setNumericLocaleC() {
    LocaleSpec spec = localeSpecFor(System.getProperty("os.name"));
    try {
      Libc libc = Native.load(spec.crtLib(), Libc.class);
      String prev = libc.setlocale(spec.lcNumeric(), "C");
      if (prev == null) {
        LOG.warn("setlocale(LC_NUMERIC, \"C\") returned null; continuing");
      }
    } catch (Throwable t) {
      LOG.warn("Could not force LC_NUMERIC=C via {}; continuing", spec.crtLib(), t);
    }
  }
}