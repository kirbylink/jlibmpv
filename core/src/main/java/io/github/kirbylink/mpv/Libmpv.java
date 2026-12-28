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

  /**
   * The client API version this binding's struct layouts are built against
   * (mpv 0.41). Kept as a compile-time constant, not a tunable property: the
   * field order/size of the structs below is ABI-locked to this version, so a
   * different runtime version would corrupt memory rather than fail cleanly.
   */
  int EXPECTED_API_VERSION = 131077;

  /** client.h: mpv error code for an option that does not exist. */
  int MPV_ERROR_OPTION_NOT_FOUND = -5;

  /** MPV_FORMAT_NONE: no value (void/absent). */
  int MPV_FORMAT_NONE = 0;

  /** MPV_FORMAT_STRING: NUL-terminated string (char*). */
  int MPV_FORMAT_STRING = 1;

  /** MPV_FORMAT_FLAG: boolean flag stored as an int (0 or 1). */
  int MPV_FORMAT_FLAG = 3;

  /** MPV_FORMAT_INT64: 64-bit signed integer. */
  int MPV_FORMAT_INT64 = 4;

  /** MPV_FORMAT_DOUBLE: 64-bit floating-point number. */
  int MPV_FORMAT_DOUBLE = 5;

  /** mpv_event_id: no event; returned by mpv_wait_event() on timeout. */
  int MPV_EVENT_NONE = 0;

  /** mpv_event_id: the player is shutting down. */
  int MPV_EVENT_SHUTDOWN = 1;

  /** mpv_event_id: a log message arrived (payload: mpv_event_log_message). */
  int MPV_EVENT_LOG_MESSAGE = 2;

  /** mpv_event_id: the current file was loaded successfully. */
  int MPV_EVENT_FILE_LOADED = 8;

  /** mpv_event_id: playback ended and the player went idle. */
  int MPV_EVENT_IDLE = 11;

  /**
   * mpv_event_id: an observed property changed (payload:
   * mpv_event_property).
   */
  int MPV_EVENT_PROPERTY_CHANGE = 22;

  /** render.h: mpv_render_param_type selecting the API type string parameter. */
  int MPV_RENDER_PARAM_API_TYPE = 1;

  /** render.h: OpenGL init parameters for mpv_render_context_create(). */
  int MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2;

  /** render.h: FBO bind/unbind parameters for mpv_render_context_render(). */
  int MPV_RENDER_PARAM_OPENGL_FBO = 3;

  /** render.h: flip the rendered image vertically. */
  int MPV_RENDER_PARAM_FLIP_Y = 4;

  /**
   * render.h: MPV_RENDER_PARAM_ADVANCED_CONTROL = 10. Required for
   * mpv_render_context_update() to actually report new frames.
   */
  int MPV_RENDER_PARAM_ADVANCED_CONTROL = 10;

  /** render.h: block rendering until the frame's target presentation time. */
  int MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME = 12;

  /** render.h: software rendering target frame size in pixels (two int32). */
  int MPV_RENDER_PARAM_SW_SIZE = 17;

  /** render.h: software rendering pixel format (mpv_render_sw_format). */
  int MPV_RENDER_PARAM_SW_FORMAT = 18;

  /** render.h: software rendering row pitch in bytes (int32). */
  int MPV_RENDER_PARAM_SW_STRIDE = 19;

  /** render.h: software rendering pixel buffer pointer (void*). */
  int MPV_RENDER_PARAM_SW_POINTER = 20;

  /** render.h: mpv_render_update_flag - a new video frame is available. */
  long MPV_RENDER_UPDATE_FRAME = 1L << 0;

  // ---------------------------------------------------------------------
  // Structures
  // ---------------------------------------------------------------------

  /** Mirrors the C struct mpv_event (client.h): one event from mpv_wait_event(). */
  class mpv_event extends Structure {
    /** The event identifier (one of the MPV_EVENT_* constants). */
    public int event_id;

    /** For MPV_EVENT_SHUTDOWN: the mpv error code, 0 if none. */
    public int error;

    /**
     * User data passed to mpv_observe_property(); identifies which observed
     * property changed on MPV_EVENT_PROPERTY_CHANGE.
     */
    public long reply_userdata;

    /**
     * Pointer to the event payload (e.g. mpv_event_log_message or
     * mpv_event_property); its layout depends on event_id.
     */
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("event_id", "error", "reply_userdata", "data");
    }
  }

  /**
   * Mirrors the C struct mpv_event_property (client.h): payload of
   * MPV_EVENT_PROPERTY_CHANGE events.
   */
  class mpv_event_property extends Structure {
    /** The changed property name (char*). */
    public Pointer name;

    /** The property's mpv format (one of the MPV_FORMAT_* constants). */
    public int format;

    /** Pointer to the new value; interpretation depends on format. */
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("name", "format", "data");
    }
  }

  /** Mirrors the C struct mpv_render_param (render.h): one render-API parameter. */
  class mpv_render_param extends Structure {
    /** The parameter type (one of the MPV_RENDER_PARAM_* constants). */
    public int type;

    /** Pointer to the parameter value; its layout depends on type. */
    public Pointer data;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("type", "data");
    }
  }

  /**
   * Mirrors mpv_event_log_message for API 131077 (mpv 0.41): { prefix, level,
   * text, log_level }. Note: newer/older mpv versions may add a leading
   * `double time` field; keep this in sync with the bundled libmpv's client.h.
   */
  class mpv_event_log_message extends Structure {
    /** Log module prefix (char*). */
    public Pointer prefix;

    /** Log level as a string, e.g. "info" or "warn" (char*). */
    public Pointer level;

    /** The log message text (char*). */
    public Pointer text;

    /** The log level as a numeric mpv log level. */
    public int log_level;

    @Override
    protected List<String> getFieldOrder() {
      return Arrays.asList("prefix", "level", "text", "log_level");
    }
  }

  // ---------------------------------------------------------------------
  // client.h
  // ---------------------------------------------------------------------

  /**
   * Returns the client API version of the loaded libmpv. Compare it against
   * {@link #EXPECTED_API_VERSION}: the struct layouts below are ABI-locked to
   * that version.
   *
   * @return the mpv client API version number
   */
  int mpv_client_api_version();

  /**
   * Creates a new, uninitialized mpv instance.
   *
   * @return an opaque mpv handle, or null on failure
   */
  Pointer mpv_create();

  /**
   * Initializes the mpv instance after all options have been set. An instance
   * that is created but never initialized stays idle and plays nothing.
   *
   * @param ctx the mpv handle
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_initialize(Pointer ctx);

  /**
   * Destroys the mpv instance and frees all its resources.
   *
   * @param ctx the mpv handle
   */
  void mpv_terminate_destroy(Pointer ctx);

  /**
   * Sets a string option on the mpv instance.
   *
   * @param ctx the mpv handle
   * @param name the option name, e.g. "vo"
   * @param value the option value
   * @return 0 on success, {@link #MPV_ERROR_OPTION_NOT_FOUND} for an unknown
   *     option, another negative error code otherwise
   */
  int mpv_set_option_string(Pointer ctx, String name, String value);

  /**
   * Runs an mpv command with its arguments.
   *
   * @param ctx the mpv handle
   * @param args the command and its arguments, e.g. {"loadfile", path}
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_command(Pointer ctx, String[] args);

  /**
   * Runs an mpv command given as a single string, parsed mpv-style.
   *
   * @param ctx the mpv handle
   * @param args the full command line, e.g. "loadfile path"
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_command_string(Pointer ctx, String args);

  /**
   * Reads a property into the given buffer.
   *
   * @param ctx the mpv handle
   * @param name the property name, e.g. "duration"
   * @param format the expected MPV_FORMAT_* of the property
   * @param data pointer to a buffer large enough for the value
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_get_property(Pointer ctx, String name, int format, Pointer data);

  /**
   * Reads a string property. The returned string is allocated by libmpv and
   * must be released with {@link #mpv_free(Pointer)}.
   *
   * @param ctx the mpv handle
   * @param name the property name
   * @return the property value, or null if the property is not a string or
   *     does not exist
   */
  String mpv_get_property_string(Pointer ctx, String name);

  /**
   * Frees memory allocated by libmpv, e.g. strings returned by
   * {@link #mpv_get_property_string(Pointer, String)}.
   *
   * @param data the pointer to free; null is ignored
   */
  void mpv_free(Pointer data);

  /**
   * Registers interest in a property. Changes are delivered as
   * MPV_EVENT_PROPERTY_CHANGE events carrying reply_userdata.
   *
   * @param ctx the mpv handle
   * @param reply_userdata arbitrary value identifying this observation in the
   *     event's reply_userdata field
   * @param name the property name to observe
   * @param format the MPV_FORMAT_* of the property
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_observe_property(Pointer ctx, long reply_userdata, String name, int format);

  /**
   * Removes a previously registered property observation.
   *
   * @param ctx the mpv handle
   * @param registered_reply_userdata the reply_userdata of the observation
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_unobserve_property(Pointer ctx, long registered_reply_userdata);

  /**
   * Waits for the next event. The returned pointer is only valid until the
   * next call to this method.
   *
   * @param ctx the mpv handle
   * @param timeout maximum seconds to wait; 0 returns immediately
   * @return the next mpv_event, or an event with MPV_EVENT_NONE on timeout
   */
  Pointer mpv_wait_event(Pointer ctx, double timeout);

  /**
   * Requests log messages: delivers LOG_MESSAGE events (prefix/level/text) at
   * or above min_level.
   *
   * @param ctx the mpv handle
   * @param min_level minimum level as a string like "v" (verbose), "info",
   *     "warn", "error"; null disables log events
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_request_log_messages(Pointer ctx, String min_level);

  // ---------------------------------------------------------------------
  // render.h
  // ---------------------------------------------------------------------

  /**
   * Creates a render context for the mpv instance.
   *
   * <p>params is a NULL-terminated array of mpv_render_param, passed as a raw
   * pointer (a packed Memory block). JNA 5 rejects separately-allocated
   * Structure[] for this, so the caller builds the array itself in contiguous
   * native memory.</p>
   *
   * @param res out-parameter receiving the new render context handle
   * @param mpv the mpv handle
   * @param params NULL-terminated array of mpv_render_param in native memory
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_render_context_create(PointerByReference res, Pointer mpv, Pointer params);

  /**
   * Reports what the render context can do now. Requires
   * MPV_RENDER_PARAM_ADVANCED_CONTROL at context creation.
   *
   * @param ctx the render context handle
   * @return a bitmask of mpv_render_update_flag values (e.g.
   *     {@link #MPV_RENDER_UPDATE_FRAME}); 0 means nothing new
   */
  long mpv_render_context_update(Pointer ctx);

  /**
   * Renders the current frame using the given parameters (FBO binding, flip,
   * software target, ...).
   *
   * @param ctx the render context handle
   * @param params NULL-terminated array of mpv_render_param in native memory,
   *     or null for default parameters
   * @return 0 on success, a negative mpv error code otherwise
   */
  int mpv_render_context_render(Pointer ctx, Pointer params);

  /**
   * Frees the render context. The mpv instance itself must be destroyed
   * separately with {@link #mpv_terminate_destroy(Pointer)}.
   *
   * @param ctx the render context handle
   */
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
    /**
     * Sets the locale for the given category and returns the previous locale
     * string, or null on failure.
     *
     * @param category the locale category constant, e.g. LC_NUMERIC
     * @param locale the locale name, e.g. "C"
     * @return the previous locale string, or null on failure
     */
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
  @SuppressWarnings("java:S1181") // JNA throws UnsatisfiedLinkError (an Error), not an Exception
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