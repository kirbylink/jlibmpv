package io.github.kirbylink.mpv;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import io.github.kirbylink.mpv.locator.ClasspathNativeLocator;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;

/**
 * In-process libmpv player: owns the mpv handle, its options and commands, the
 * event loop, and the OpenGL render context that is created inside the
 * owning GL thread's callbacks (see the {@code MpvRenderPanel} in the
 * {@code jlibmpv-swing} module).
 *
 * <p>Video is routed through the libmpv render API ({@code vo=libmpv}) instead
 * of a standalone mpv window, so no external mpv binary is required. Seeking is
 * frame-accurate ({@link MpvFrameAccurateFlags}) and audio is played by mpv's
 * own audio output (WASAPI / PipeWire) independently of the video output.</p>
 *
 * <p>Threading model:</p>
 * <ul>
 *   <li>transport commands ({@link #seek(double)} etc.) are thread-safe and
 *       may be called from the EDT or any worker thread;</li>
 *   <li>the event loop runs on a dedicated daemon thread
 *       ({@code mpv_wait_event} must never run on the GL thread);</li>
 *   <li>the render context is created, used, and freed exclusively inside the
 *       JOGL callbacks of the swing module's render panel (its owning GL thread).</li>
 *   <li>time/duration/framerate changes are delivered on the EDT.</li>
 * </ul>
 *
 * <p>Teardown: the native mpv handle and the OpenGL render context are released
 * together, inside the JOGL {@code dispose()} callback (see {@link #onGlDispose()}),
 * on the GL thread that owns the render context. Freeing them from any other thread
 * corrupts the GL state, so the event loop is signalled to stop first, joined, and
 * only then are the render context and the handle destroyed. {@link #close()} merely
 * marks the player for teardown and waits for that GL-thread teardown to finish; if
 * no GL canvas was ever created (e.g. the dialog is torn down before the canvas was
 * realized) it performs the teardown itself on the caller thread. This keeps the
 * ordering race-free: the very act of disposing the panel completes the teardown.</p>
 */
@Slf4j
public class MpvPlayer implements AutoCloseable {

  private static final int TEN_FRAMES = 10;
  private static final double DEFAULT_FRAMERATE = 25.0;
  private static final double EVENT_TIMEOUT_SECONDS = 0.1;
  // render.h param types
  private static final int PARAM_API_TYPE = 1;
  private static final int PARAM_OPENGL_INIT_PARAMS = 2;
  private static final int PARAM_OPENGL_FBO = 3;
  private static final int PARAM_FLIP_Y = 4;
  private static final int PARAM_BLOCK_FOR_TARGET_TIME = 12;
  private static final String API_TYPE_OPENGL = "opengl";
  private static final int GL_RGBA8 = 0x8058;

  /**
   * Callback for playback position updates, delivered on the EDT.
   */
  public interface TimeListener {
    /**
     * Invoked whenever the playback position changes.
     *
     * @param seconds the current position in the media, in seconds
     */
    void onTimeChanged(double seconds);
  }

  /**
   * Callback for media duration updates, delivered on the EDT.
   */
  public interface DurationListener {
    /**
     * Invoked whenever the media duration becomes known or changes.
     *
     * @param seconds the total duration of the media, in seconds
     */
    void onDurationChanged(double seconds);
  }

  /**
   * Callback for video framerate updates, delivered on the EDT.
   */
  public interface FramerateListener {
    /**
     * Invoked whenever the video framerate becomes known or changes.
     *
     * @param framesPerSecond the video framerate in frames per second
     */
    void onFramerateChanged(double framesPerSecond);
  }

  private final Libmpv mpv;
  private final List<TimeListener> timeListeners = new CopyOnWriteArrayList<>();
  private final List<DurationListener> durationListeners = new CopyOnWriteArrayList<>();
  private final List<FramerateListener> framerateListeners = new CopyOnWriteArrayList<>();

  private final Object glResolver;
  // Strong reference: keeps the native callback alive for the player's lifetime.
  private final GetProcAddress procAddr;
  private final Memory procAddrMarker = new Memory(1);

  private final AtomicBoolean initialized = new AtomicBoolean(false);
  private final AtomicBoolean running = new AtomicBoolean(false);
  // Whether the player starts paused (ManualCut) or auto-plays (preview). Set before
  // initialize(); defaults to paused so nothing plays until the user asks.
  private boolean startPaused = true;
  private Pointer handle;
  private Pointer renderCtx;
  private volatile boolean renderCtxReady = false;
  private volatile String pendingFile;
  private final Object pendingFileLock = new Object();
  private Thread eventThread;
  private volatile double cachedTime = -1;
  private volatile double cachedDuration = -1;
  private volatile double cachedFramerate = -1;
  /**
   * Countdown signalled by {@link #onGlDispose()} once the mpv OpenGL render
   * context has been freed on the owning GL thread. {@link #close()} waits on it
   * before destroying the mpv handle, because destroying the handle while the
   * render context is still attached crashes. If no render context was ever
   * created the wait is skipped.
   */
  private final CountDownLatch renderCtxTeardownDone = new CountDownLatch(1);

  private final ExecutorService stopExecutor = Executors.newSingleThreadExecutor(r -> {
    Thread thread = new Thread(r, "mpv-stop");
    thread.setDaemon(true);
    return thread;
  });

  /**
   * JNA callback: mpv's {@code void* (*)(void* ctx, const char* name)} used to
   * resolve GL function pointers for the render context.
   */
  interface GetProcAddress extends com.sun.jna.Callback {
    Pointer getProcAddress(Pointer ctx, String name);
  }

  interface LibGl extends com.sun.jna.Library {
    Pointer glXGetProcAddressARB(String name);
  }

  interface LibGlWin extends com.sun.jna.Library {
    Pointer wglGetProcAddress(String name);
  }

  /**
   * JNA Structure mirroring mpv_opengl_init_params (render_gl.h):
   * {@code void *(*get_proc_address)(void *ctx, const char *name); void *get_proc_address_ctx;}
   */
  public static final class OpenGLInitParams extends com.sun.jna.Structure {
    /** The mpv GL proc-address resolver callback. */
    public GetProcAddress get_proc_address;
    /** Opaque context passed to {@link #get_proc_address}. */
    public Pointer get_proc_address_ctx;

    @Override
    protected List<String> getFieldOrder() {
      return List.of("get_proc_address", "get_proc_address_ctx");
    }
  }

  /** JNA Structure mirroring mpv_opengl_fbo (render_gl.h): 4 x int. */
  public static final class OpenGLFbo extends com.sun.jna.Structure {
    /** The framebuffer object to render into ({@code 0} = default framebuffer). */
    public int fbo;
    /** Framebuffer width in pixels. */
    public int w;
    /** Framebuffer height in pixels. */
    public int h;
    /** The GL internal format of the color attachment (e.g. {@code GL_RGBA8}). */
    public int internal_format;

    @Override
    protected List<String> getFieldOrder() {
      return List.of("fbo", "w", "h", "internal_format");
    }
  }

  /**
   * Creates a player backed by the given libmpv binding.
   *
   * @param mpv the loaded libmpv binding
   */
  public MpvPlayer(Libmpv mpv) {
    this.mpv = mpv;
    this.glResolver = createGlResolver();
    this.procAddr = (ctx, name) -> resolveProc(name);
  }

  /**
   * Controls whether the player starts paused (ManualCut) or auto-plays (preview).
   * Must be called before {@link #initialize()}.
   *
   * @param paused {@code true} to start paused (the default), {@code false} to auto-play
   */
  public void setStartPaused(boolean paused) {
    this.startPaused = paused;
  }

  /**
   * Loads libmpv using the default locator chain: the system property
   * {@code mpv.libmpv.path} (developer override), then a libmpv bundled on the
   * classpath (see {@link ClasspathNativeLocator}), then the OS default library
   * lookup.
   *
   * @return a ready-to-initialize player
   */
  public static MpvPlayer create() {
    return create(defaultLocatorChain(null));
  }

  /**
   * Loads libmpv using the default locator chain, with an explicit path taking
   * precedence over the classpath resource. Precedence: the system property
   * {@code mpv.libmpv.path} (developer override), then the explicit {@code path}
   * argument (typically the configured libmpv path), then a libmpv bundled on the
   * classpath, then the OS default lookup.
   *
   * @param path absolute path to the libmpv shared library, or null/empty to skip it
   * @return a ready-to-initialize player
   */
  public static MpvPlayer create(String path) {
    return create(defaultLocatorChain(path));
  }

  /**
   * Loads libmpv by consulting the given locators in order and using the first
   * one that reports a load key.
   *
   * @param locators the ordered locator chain; must not be empty
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator reports a load key
   */
  public static MpvPlayer create(List<MpvLibraryLocator> locators) {
    String key = resolveLoadKey(locators);
    return new MpvPlayer(Libmpv.load(key));
  }

  /**
   * Loads libmpv by consulting a single locator.
   *
   * @param locator the locator to consult
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if the locator reports no load key
   */
  public static MpvPlayer create(MpvLibraryLocator locator) {
    return create(List.of(locator));
  }

  private static List<MpvLibraryLocator> defaultLocatorChain(String explicitPath) {
    List<MpvLibraryLocator> chain = new ArrayList<>();
    chain.add(new SystemPropertyLocator());
    if (explicitPath != null && !explicitPath.isBlank()) {
      chain.add(() -> Optional.of(explicitPath.trim()));
    }
    chain.add(ClasspathNativeLocator.forCurrentPlatform());
    chain.add(new OsDefaultLocator());
    return chain;
  }

  private static String resolveLoadKey(List<MpvLibraryLocator> locators) {
    for (MpvLibraryLocator locator : locators) {
      Optional<String> key = locator.locate();
      if (key.isPresent()) {
        return key.get();
      }
    }
    throw new IllegalArgumentException(
        "No libmpv load key found: none of " + locators.size() + " locator(s) resolved");
  }

  // ------------------------------------------------------------------
  // GL proc-address resolution
  // ------------------------------------------------------------------

  /**
   * Loads the platform GL proc-address function. X11/Linux uses
   * {@code glXGetProcAddressARB} from libGL, Windows uses
   * {@code wglGetProcAddress} from opengl32. On other platforms (e.g.
   * macOS/Cocoa) null is returned and {@link #resolveProc(String)} falls back
   * to a plain symbol lookup.
   *
   * @return the platform resolver, or null
   */
  private static Object createGlResolver() {
    String os = System.getProperty("os.name", "").toLowerCase();
    try {
      if (os.contains("win")) {
        return Native.load("opengl32", LibGlWin.class);
      }
      if (os.contains("mac")) {
        return null;
      }
      return Native.load("GL", LibGl.class);
    } catch (Throwable t) {
      log.warn("Failed to load GL proc resolver: {}", t);
      return null;
    }
  }

  private Pointer resolveProc(String name) {
    if (glResolver instanceof LibGl libGl) {
      Pointer p = libGl.glXGetProcAddressARB(name);
      if (p != null) {
        return p;
      }
    } else if (glResolver instanceof LibGlWin libGlWin) {
      Pointer p = libGlWin.wglGetProcAddress(name);
      if (p != null) {
        return p;
      }
    }
    // Fallback: plain symbol lookup in the platform GL lib. Covers core entry
    // points that the platform resolver returns NULL for, and the macOS case
    // where no dedicated resolver was loaded.
    String lib = System.getProperty("os.name", "").toLowerCase().contains("win")
        ? "opengl32" : "GL";
    // JNA throws UnsatisfiedLinkError (an Error, not an Exception) when the
    // symbol is absent, so catch Throwable to treat a missing entry point as
    // "unresolved" rather than letting it escape into mpv's callback.
    try {
      return NativeLibrary.getInstance(lib).getFunction(name);
    } catch (Throwable t) {
      return null;
    }
  }

  // ------------------------------------------------------------------
  // param packing: 16 bytes/element (int type + padding + pointer),
  // NULL-terminated
  // ------------------------------------------------------------------

  private Pointer packParams(int[] types, Pointer[] data) {
    int n = types.length;
    Memory m = new Memory((long) (n + 1) * 16);
    for (int i = 0; i < n; i++) {
      long off = (long) i * 16;
      m.setInt(off, types[i]);
      m.setPointer(off + 8, data[i]);
    }
    m.setInt((long) n * 16, 0);
    m.setPointer((long) n * 16 + 8, Pointer.NULL);
    return m;
  }

  // ------------------------------------------------------------------
  // lifecycle
  // ------------------------------------------------------------------

  /**
   * Creates the mpv handle, applies the base options, initializes it, observes
   * the playback properties, and starts the event thread. Must be called once,
   * before {@link #loadFile(String)} and before the render panel's GL
   * {@code init()} callback fires.
   *
   * @throws IllegalStateException if the player is already initialized or mpv fails to start
   */
  public synchronized void initialize() {
    if (!initialized.compareAndSet(false, true)) {
      throw new IllegalStateException("MpvPlayer is already initialized");
    }
    Libmpv.setNumericLocaleC();
    handle = mpv.mpv_create();
    if (handle == null || handle.equals(Pointer.NULL)) {
      throw new IllegalStateException("mpv_create() failed");
    }
    try {
      applyBaseOptions();
      for (String flag : MpvFrameAccurateFlags.flags()) {
        applyFlag(flag);
      }
      int rc = mpv.mpv_initialize(handle);
      if (rc != 0) {
        throw new IllegalStateException("mpv_initialize() failed: " + rc);
      }
      mpv.mpv_observe_property(handle, 0, "time-pos", Libmpv.MPV_FORMAT_DOUBLE);
      mpv.mpv_observe_property(handle, 0, "duration", Libmpv.MPV_FORMAT_DOUBLE);
      mpv.mpv_observe_property(handle, 0, "framerate", Libmpv.MPV_FORMAT_DOUBLE);
      mpv.mpv_request_log_messages(handle, "info");
    } catch (RuntimeException e) {
      mpv.mpv_terminate_destroy(handle);
      handle = null;
      initialized.set(false);
      throw e;
    }
    running.set(true);
    eventThread = new Thread(this::eventLoop, "mpv-events");
    eventThread.setDaemon(true);
    eventThread.start();
    log.debug("MpvPlayer initialized (libmpv api version {})", mpv.mpv_client_api_version());
  }

  /**
   * Applies the options the in-process player always needs. Video is routed to
   * the libmpv render API (instead of a standalone mpv window), the UI is
   * stripped, and the file is kept open at the end of playback.
   */
  private void applyBaseOptions() {
    mpv.mpv_set_option_string(handle, "config", "no");
    mpv.mpv_set_option_string(handle, "input-default-bindings", "no");
    mpv.mpv_set_option_string(handle, "input-vo-keyboard", "no");
    mpv.mpv_set_option_string(handle, "osc", "no");
    mpv.mpv_set_option_string(handle, "keep-open", "yes");
    mpv.mpv_set_option_string(handle, "term-status", "no");
    mpv.mpv_set_option_string(handle, "term-osd-bar", "no");
    // Start paused (ManualCut) or auto-playing (preview), decided by the caller.
    mpv.mpv_set_option_string(handle, "pause", startPaused ? "yes" : "no");
    // Route mpv's video output to OUR render context instead of a standalone
    // video output. Without this mpv picks its own VO and opens its own
    // window. Must be set before mpv_initialize() (it is an init-time option).
    mpv.mpv_set_option_string(handle, "vo", "libmpv");
  }

  /**
   * Converts a CLI-style flag such as {@code --hr-seek=yes} (or
   * {@code --some-flag}) into an {@code mpv_set_option_string} call.
   *
   * @param flag the CLI-style flag
   */
  private void applyFlag(String flag) {
    String body = flag.startsWith("--") ? flag.substring(2) : flag;
    int eq = body.indexOf('=');
    String name = eq >= 0 ? body.substring(0, eq) : body;
    String value = eq >= 0 ? body.substring(eq + 1) : "yes";
    mpv.mpv_set_option_string(handle, name, value);
  }

  /**
   * Loads a video file for playback. May be called before the OpenGL render
   * context exists: the load is then deferred until the render context is
   * created inside the GL {@code init()} callback (mpv starts decoding and
   * playing audio as soon as the render context exists).
   *
   * @param filePath absolute path of the file to load
   * @throws IllegalStateException if the player is not initialized
   */
  public void loadFile(String filePath) {
    requireInitialized();
    synchronized (pendingFileLock) {
      pendingFile = filePath;
    }
    if (renderCtxReady) {
      issueLoadFile(filePath);
    }
  }

  private void issueLoadFile(String filePath) {
    int rc = mpv.mpv_command(handle, new String[] {"loadfile", filePath});
    if (rc != 0) {
      log.warn("mpv_command(loadfile) failed: {}", rc);
    } else {
      log.debug("mpv loadfile issued: {}", filePath);
    }
  }

  /**
   * Stops the event loop and destroys the mpv handle. The OpenGL render context
   * must already have been released (via {@link #onGlDispose()} on the owning GL
   * thread, which happens when the render panel is disposed): the mpv
   * handle may only be destroyed once the render context that references it is
   * gone. If the render context is still attached this method waits for the GL
   * thread to release it; if no render context was ever created it proceeds
   * immediately. Idempotent.
   *
   * <p>This is the single place the native handle is destroyed. In the normal
   * (GL-backed) flow the render panel's {@code stop()} removes the canvas, whose
   * {@code dispose()} callback calls {@link #onGlDispose()}, after which the caller
   * invokes this method.</p>
   */
  @Override
  public synchronized void close() {
    if (handle == null) {
      return;
    }
    running.set(false);
    if (eventThread != null) {
      try {
        eventThread.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (renderCtxReady) {
      // The render context is still owned by the GL thread; wait for it to be
      // freed before destroying the handle that the render context references.
      try {
        if (!renderCtxTeardownDone.await(2, TimeUnit.SECONDS)) {
          log.warn("MpvPlayer.close(): render context not released in time; destroying handle anyway");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    mpv.mpv_terminate_destroy(handle);
    handle = null;
    initialized.set(false);
  }

  /**
   * Runs {@link #close()} on a background thread so the caller (typically the
   * EDT during dialog close) is never blocked by the teardown.
   */
  public void closeAsync() {
    stopExecutor.submit(this::close);
  }

  private void requireInitialized() {
    if (!initialized.get() || handle == null) {
      throw new IllegalStateException("MpvPlayer is not initialized");
    }
  }

  // ------------------------------------------------------------------
  // listeners
  // ------------------------------------------------------------------

  public void addTimeListener(TimeListener listener) {
    timeListeners.add(listener);
  }

  public void removeTimeListener(TimeListener listener) {
    timeListeners.remove(listener);
  }

  public void addDurationListener(DurationListener listener) {
    durationListeners.add(listener);
  }

  public void removeDurationListener(DurationListener listener) {
    durationListeners.remove(listener);
  }

  public void addFramerateListener(FramerateListener listener) {
    framerateListeners.add(listener);
  }

  public void removeFramerateListener(FramerateListener listener) {
    framerateListeners.remove(listener);
  }

  private void notifyTimeListeners(double seconds) {
    for (TimeListener listener : timeListeners) {
      SwingUtilities.invokeLater(() -> listener.onTimeChanged(seconds));
    }
  }

  private void notifyDurationListeners(double seconds) {
    for (DurationListener listener : durationListeners) {
      SwingUtilities.invokeLater(() -> listener.onDurationChanged(seconds));
    }
  }

  private void notifyFramerateListeners(double framesPerSecond) {
    for (FramerateListener listener : framerateListeners) {
      SwingUtilities.invokeLater(() -> listener.onFramerateChanged(framesPerSecond));
    }
  }

  // ------------------------------------------------------------------
  // event loop (dedicated thread; mpv_wait_event must not run on the GL thread)
  // ------------------------------------------------------------------

  private void eventLoop() {
    while (running.get()) {
      Pointer evPtr = mpv.mpv_wait_event(handle, EVENT_TIMEOUT_SECONDS);
      if (evPtr == null) {
        continue;
      }
      try {
        Libmpv.mpv_event ev = com.sun.jna.Structure.newInstance(Libmpv.mpv_event.class, evPtr);
        ev.read();
        handleEvent(ev);
      } catch (Exception e) {
        log.warn("Error processing mpv event: {}", e.getMessage());
      }
    }
    log.debug("MpvPlayer event loop stopped");
  }

  private void handleEvent(Libmpv.mpv_event ev) {
    if (ev.event_id == Libmpv.MPV_EVENT_SHUTDOWN) {
      running.set(false);
      return;
    }
    if (ev.event_id == Libmpv.MPV_EVENT_LOG_MESSAGE && ev.data != null) {
      logMpvMessage(ev);
      return;
    }
    if (ev.event_id == Libmpv.MPV_EVENT_PROPERTY_CHANGE && ev.data != null) {
      handlePropertyChange(ev);
    }
  }

  private void logMpvMessage(Libmpv.mpv_event ev) {
    Libmpv.mpv_event_log_message msg =
        com.sun.jna.Structure.newInstance(Libmpv.mpv_event_log_message.class, ev.data);
    msg.read();
    String level = msg.level != null ? msg.level.getString(0) : "?";
    String text = msg.text != null ? msg.text.getString(0) : "";
    switch (level) {
      case "error" -> log.error("[mpv] {}", text);
      case "warn" -> log.warn("[mpv] {}", text);
      case "info" -> log.info("[mpv] {}", text);
      default -> log.debug("[mpv/{}] {}", level, text);
    }
  }

  private void handlePropertyChange(Libmpv.mpv_event ev) {
    Libmpv.mpv_event_property prop =
        com.sun.jna.Structure.newInstance(Libmpv.mpv_event_property.class, ev.data);
    prop.read();
    if (prop.name == null || prop.format != Libmpv.MPV_FORMAT_DOUBLE) {
      return;
    }
    String name = prop.name.getString(0);
    double value = prop.data.getDouble(0);
    switch (name) {
      case "time-pos" -> {
        if (value >= 0) {
          cachedTime = value;
          notifyTimeListeners(value);
        }
      }
      case "duration" -> {
        if (value > 0) {
          cachedDuration = value;
          notifyDurationListeners(value);
        }
      }
      case "framerate" -> {
        if (value > 0) {
          cachedFramerate = value;
          notifyFramerateListeners(value);
        }
      }
      default -> log.trace("Unobserved property change: {} = {}", name, value);
    }
  }

  // ------------------------------------------------------------------
  // transport (thread-safe; may be called from the EDT)
  // ------------------------------------------------------------------

  public void play() {
    command("set_property", "pause", "no");
  }

  public void pause() {
    command("set_property", "pause", "yes");
  }

  public void togglePlay() {
    command("cycle", "pause");
  }

  public void seek(double seconds) {
    command("seek", formatNumber(seconds), "absolute", "exact");
  }

  public void seekRelative(double seconds) {
    command("seek", formatNumber(seconds), "relative", "exact");
  }

  public double getCurrentTime() {
    if (cachedTime >= 0) {
      return cachedTime;
    }
    synchronized (this) {
      if (handle != null) {
        Memory v = new Memory(8);
        if (mpv.mpv_get_property(handle, "time-pos", Libmpv.MPV_FORMAT_DOUBLE, v) == 0) {
          cachedTime = v.getDouble(0);
        }
      }
    }
    return cachedTime;
  }

  public double getDuration() {
    if (cachedDuration >= 0) {
      return cachedDuration;
    }
    synchronized (this) {
      if (handle != null) {
        Memory v = new Memory(8);
        if (mpv.mpv_get_property(handle, "duration", Libmpv.MPV_FORMAT_DOUBLE, v) == 0) {
          cachedDuration = v.getDouble(0);
        }
      }
    }
    return cachedDuration;
  }

  public void frameStep() {
    command("frame_step");
  }

  public void frameBackStep() {
    command("frame_back_step");
  }

  /**
   * Seeks forward by 10 frames, using the video's real framerate reported by
   * mpv. Until mpv reports a framerate, {@link #DEFAULT_FRAMERATE} is used.
   */
  public void frameStepTen() {
    seekRelative(framesToSeconds(TEN_FRAMES));
  }

  /**
   * Seeks backward by 10 frames, using the video's real framerate reported by
   * mpv. Until mpv reports a framerate, {@link #DEFAULT_FRAMERATE} is used.
   */
  public void frameBackStepTen() {
    seekRelative(-framesToSeconds(TEN_FRAMES));
  }

  /**
   * Converts a frame count to seconds based on the currently cached framerate.
   *
   * @param frames the number of frames to convert
   * @return the corresponding duration in seconds
   */
  double framesToSeconds(int frames) {
    double framerate = cachedFramerate > 0 ? cachedFramerate : DEFAULT_FRAMERATE;
    return frames / framerate;
  }

  public void seekKeyframeForward() {
    command("seek", formatNumber(0.1), "relative", "keyframes");
  }

  public void seekKeyframeBackward() {
    command("seek", formatNumber(-0.1), "relative", "keyframes");
  }

  public void seekKeyframeForward(double seconds) {
    seek(getCurrentTime() + seconds);
  }

  public void seekKeyframeBackward(double seconds) {
    command("seek", formatNumber(getCurrentTime() - seconds), "absolute-backward", "exact");
  }

  /**
   * Sends a fire-and-forget command to the mpv handle. Commands issued before
   * initialization or after teardown are dropped.
   *
   * @param args the command name followed by its arguments
   */
  private void command(String... args) {
    if (handle == null || !running.get()) {
      return;
    }
    synchronized (this) {
      if (handle == null) {
        return;
      }
      int rc = mpv.mpv_command(handle, args);
      if (rc != 0) {
        log.warn("mpv_command({}) failed: {}", args[0], rc);
      }
    }
  }

  private static String formatNumber(double value) {
    return String.valueOf(value);
  }

  // ------------------------------------------------------------------
  // GL render context lifecycle (called from the owning GL thread only,
  // via MpvRenderPanel's JOGL callbacks)
  // ------------------------------------------------------------------

  /**
   * Creates the mpv OpenGL render context. Must be called from the JOGL
   * {@code init()} callback of the render panel, where the GL
   * context is current on the calling thread.
   *
   * @throws IllegalStateException if the render context cannot be created
   */
  public void onGlInit() {
    requireInitialized();
    Memory apiType = new Memory(9);
    apiType.setString(0, API_TYPE_OPENGL);

    OpenGLInitParams init = new OpenGLInitParams();
    init.get_proc_address = procAddr;
    init.get_proc_address_ctx = procAddrMarker;
    init.write();

    Pointer createParams = packParams(
        new int[] {PARAM_API_TYPE, PARAM_OPENGL_INIT_PARAMS},
        new Pointer[] {apiType, init.getPointer()});

    PointerByReference res = new PointerByReference();
    int crc = mpv.mpv_render_context_create(res, handle, createParams);
    if (crc != 0) {
      throw new IllegalStateException("mpv_render_context_create(opengl) failed: " + crc);
    }
    renderCtx = res.getValue();
    renderCtxReady = true;
    log.debug("mpv OpenGL render context created");

    String file;
    synchronized (pendingFileLock) {
      file = pendingFile;
    }
    if (file != null) {
      issueLoadFile(file);
    }
  }

  /**
   * Renders one frame into the current default framebuffer. Must be called
   * from the JOGL {@code display()} callback of the render panel.
   *
   * @param width current canvas width
   * @param height current canvas height
   */
  public void onGlDisplay(int width, int height) {
    if (renderCtx == null || !renderCtxReady) {
      return;
    }
    OpenGLFbo fbo = new OpenGLFbo();
    fbo.fbo = 0;
    fbo.w = width;
    fbo.h = height;
    fbo.internal_format = GL_RGBA8;
    fbo.write();

    Memory flipY = new Memory(4);
    // The JOGL window's default framebuffer has a top-left origin, so mpv must
    // flip the image vertically to present it right-side up.
    flipY.setInt(0, 1);
    Memory block = new Memory(4);
    block.setInt(0, 1);

    Pointer params = packParams(
        new int[] {PARAM_OPENGL_FBO, PARAM_FLIP_Y, PARAM_BLOCK_FOR_TARGET_TIME},
        new Pointer[] {fbo.getPointer(), flipY, block});

    int rc = mpv.mpv_render_context_render(renderCtx, params);
    if (rc != 0) {
      log.trace("mpv_render_context_render returned {}", rc);
    }
  }

  /**
   * Releases the mpv OpenGL render context. Must be called from the JOGL
   * {@code dispose()} callback of the render panel, where the GL
   * context that owns the render context is still current.
   */
  public void onGlDispose() {
    if (renderCtx != null) {
      mpv.mpv_render_context_free(renderCtx);
      renderCtx = null;
      renderCtxReady = false;
      renderCtxTeardownDone.countDown();
      log.debug("mpv OpenGL render context released");
    } else {
      // No render context was ever created, so {@link #close()} must not block
      // waiting for a GL thread that will never free anything.
      renderCtxTeardownDone.countDown();
    }
  }

  /**
   * Returns whether the OpenGL render context has been created.
   *
   * @return true once {@link #onGlInit()} has run successfully
   */
  public boolean isRenderCtxReady() {
    return renderCtxReady;
  }
}