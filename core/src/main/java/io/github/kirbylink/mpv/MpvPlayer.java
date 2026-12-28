package io.github.kirbylink.mpv;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import io.github.kirbylink.mpv.jna.GetProcAddress;
import io.github.kirbylink.mpv.jna.OpenGLFbo;
import io.github.kirbylink.mpv.jna.OpenGLInitParams;
import io.github.kirbylink.mpv.locator.ClasspathNativeLocator;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
 *   <li>with the OpenGL render API the render context is created, used, and freed
 *       exclusively inside the JOGL callbacks of the swing module's render panel
 *       (its owning GL thread);</li>
 *   <li>with the software render API ({@link MpvConfig.RenderApi#SOFTWARE}) the
 *       render context is owned by the player: a dedicated render thread renders
 *       paced frames into a CPU pixel buffer after {@link #initialize()} and is
 *       torn down by {@link #close()};</li>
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
 * ordering race-free: the very act of disposing the panel completes the teardown.
 * If the render context is still attached when {@link #close()} gives up waiting
 * (the render panel was not stopped first), the handle is deliberately not
 * destroyed: doing so would leave the GL thread to free a render context that
 * references a dead handle. The destruction is then deferred to
 * {@link #onGlDispose()}, which destroys the handle on the GL thread directly
 * after the render context is freed.</p>
 */
@Slf4j
public class MpvPlayer implements AutoCloseable {

  private static final int TEN_FRAMES = 10;
  private static final double DEFAULT_FRAMERATE = 25.0;
  private static final double EVENT_TIMEOUT_SECONDS = 0.1;
  // render.h param types live in Libmpv.MPV_RENDER_PARAM_* (render.h mirror)
  private static final String API_TYPE_OPENGL = "opengl";
  private static final String API_TYPE_SW = "sw";
  private static final String SW_FORMAT_BGR0 = "bgr0";
  private static final int GL_RGBA8 = 0x8058;
  // software render target (fixed size for the lifetime of the player)
  private static final int DEFAULT_SW_WIDTH = 1280;
  private static final int DEFAULT_SW_HEIGHT = 720;
  // Extra guard interval for the SW render loop: BLOCK_FOR_TARGET_TIME paces
  // playback, this only prevents a busy loop while mpv is idle (no frame due).
  private static final long SW_RENDER_INTERVAL_MS = 16;
  // observed / set mpv properties
  private static final String PROP_TIME_POS = "time-pos";
  private static final String PROP_DURATION = "duration";
  private static final String PROP_PAUSE = "pause";
  // Native video frame size (aliases of video-params/w and video-params/h).
  // Read by getVideoSize() so the GL render panel can render 1:1 into a
  // native-sized framebuffer and take over the scaling itself (see MpvRenderPanel).
  private static final String PROP_VIDEO_WIDTH = "width";
  private static final String PROP_VIDEO_HEIGHT = "height";
  // Aspect-corrected display size (aliases of video-out-params/dw and
  // video-out-params/dh): the frame size after aspect scaling. For anamorphic
  // content (e.g. 720x576 16:9 with SAR 16:15) this is wider than the native
  // frame size; for square-pixel content it equals it. Read by
  // getDisplaySize() so the GL render panel can fit the frame the way mpv's
  // own internal fit does (see MpvRenderPanel).
  private static final String PROP_DISPLAY_WIDTH = "dwidth";
  private static final String PROP_DISPLAY_HEIGHT = "dheight";
  // seek option values
  private static final String SEEK_EXACT = "exact";
  private static final String SEEK_RELATIVE = "relative";
  // log message format for mpv's own log messages
  private static final String LOG_MPV = "[mpv] {}";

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
  private final MpvConfig.RenderApi renderApi;
  private final List<TimeListener> timeListeners = new CopyOnWriteArrayList<>();
  private final List<DurationListener> durationListeners = new CopyOnWriteArrayList<>();
  private final List<FramerateListener> framerateListeners = new CopyOnWriteArrayList<>();

  /**
   * GL proc-address resolver handed to mpv's render context. Kept as a strong
   * field reference for the whole player lifetime: JNA callbacks are roots only
   * while reachable, and mpv may invoke it from native code at any point after
   * {@link #onGlInit()} until teardown. Letting it be collected would turn a
   * later resolution into a dangling native call.
   */
  private final GetProcAddress procAddr;

  /**
   * Opaque {@code get_proc_address_ctx} value passed alongside {@link #procAddr}.
   * Retained for the same reason: it is a live native pointer that must stay
   * valid as long as the callback it identifies can fire.
   */
  private final Memory procAddrMarker = new Memory(1);

  private final AtomicBoolean initialized = new AtomicBoolean(false);
  private final AtomicBoolean running = new AtomicBoolean(false);
  /**
   * Countdown signalled by the event thread after its first {@code mpv_wait_event}
   * call. {@link #initialize()} waits on it so the loop is guaranteed to be
   * pumping events before initialization completes.
   */
  private final CountDownLatch eventLoopStarted = new CountDownLatch(1);
  // Whether the player starts paused (ManualCut) or auto-plays (preview). Set before
  // initialize(); defaults to paused so nothing plays until the user asks. volatile
  // because the setter is not synchronized while initialize() (synchronized) reads
  // it, so the two calls may happen on different threads.
  private volatile boolean startPaused = true;
  // Options added via setOption() before initialize(), applied to the mpv
  // handle during initialize() right after the built-in base options. A
  // LinkedHashMap keeps the caller's ordering visible, which matters when
  // several options interact. Written by setOption() and read by initialize(),
  // both synchronized on this, so the entries are visible across threads.
  private final Map<String, String> pendingOptions = new LinkedHashMap<>();
  private Pointer handle;
  private Pointer renderCtx;
  private volatile boolean renderCtxReady = false;
  // Software rendering state (only used when renderApi == SOFTWARE). Written by
  // setSwTargetSize() (synchronized, like initialize()) before the render thread
  // is started, and read by the render thread only -- the monitor hand-off plus
  // the Thread.start() happens-before edge make the values visible there.
  private int swWidth;
  private int swHeight;
  private int swStride;
  // The render thread reads it on every frame while close() releases it from
  // the caller thread, so the reference is shared across threads and kept in
  // an AtomicReference (matching swFrame/swFramesRendered below).
  private final AtomicReference<Memory> swPixelBuffer = new AtomicReference<>();
  private SwFrameConverter swConverter;
  private final AtomicReference<BufferedImage> swFrame = new AtomicReference<>();
  private final AtomicLong swFramesRendered = new AtomicLong();
  private volatile int swLastRenderRc = 0;
  private Thread swRenderThread;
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
  /**
   * Set when {@link #close()} times out waiting for the GL thread to release
   * the render context and keeps the handle alive; {@link #onGlDispose()} then
   * destroys the handle itself. Only the two methods that may destroy the
   * handle read and write it, and the destroy itself is guarded by
   * {@link #handleLock}.
   */
  private volatile boolean handleDestructionDeferred = false;
  // Separate lock for destroying the mpv handle: close() holds the class
  // monitor while waiting for the GL teardown, so the destroy must not need
  // that monitor (onGlDispose() runs on the GL thread, which may be blocked
  // behind close() for up to the wait timeout).
  private final Object handleLock = new Object();

  /**
   * Background executor that runs {@link #close()} for {@link #closeAsync()}
   * callers, so the EDT is never blocked by the teardown. Eagerly created
   * (one daemon thread per player) and shut down in {@link #close()}; the
   * package-private visibility is a test seam so the teardown can be asserted.
   */
  final ExecutorService stopExecutor = Executors.newSingleThreadExecutor(r -> {
    Thread thread = new Thread(r, "mpv-stop");
    thread.setDaemon(true);
    return thread;
  });

  /**
   * Creates a player backed by the given libmpv binding, resolving OpenGL
   * entry points on the current platform.
   *
   * <p>The player is not initialized yet: call {@link #initialize()} before
   * loading a file or rendering, as with the {@link #create()} variants.</p>
   *
   * @param mpv the loaded libmpv binding
   */
  public MpvPlayer(Libmpv mpv) {
    this(mpv, new MpvConfig(), GlProcResolver.forCurrentPlatform());
  }

  /**
   * Creates a player backed by the given libmpv binding, configured with the
   * given config (e.g. the software render API).
   *
   * <p>The player is not initialized yet: call {@link #initialize()} before
   * loading a file or rendering.</p>
   *
   * @param mpv the loaded libmpv binding
   * @param config the player configuration
   */
  public MpvPlayer(Libmpv mpv, MpvConfig config) {
    this(mpv, config, GlProcResolver.forCurrentPlatform());
  }

  /**
   * Creates a player with an explicit GL proc resolver. Package-private test
   * seam for {@link #MpvPlayer(Libmpv)}.
   *
   * @param mpv the loaded libmpv binding
   * @param glResolver the OpenGL entry point resolver
   */
  MpvPlayer(Libmpv mpv, GlProcResolver glResolver) {
    this(mpv, new MpvConfig(), glResolver);
  }

  MpvPlayer(Libmpv mpv, MpvConfig config, GlProcResolver glResolver) {
    this.mpv = mpv;
    this.renderApi = config.getRenderApi();
    this.procAddr = (ctx, name) -> glResolver.resolve(name);
    if (renderApi == MpvConfig.RenderApi.SOFTWARE) {
      applySwTargetSize(DEFAULT_SW_WIDTH, DEFAULT_SW_HEIGHT);
    }
  }

  private void applySwTargetSize(int width, int height) {
    this.swWidth = width;
    this.swHeight = height;
    this.swStride = ((swWidth * 4 + 63) / 64) * 64;
    this.swConverter = new SwFrameConverter(swWidth, swHeight, swStride);
  }

  /**
   * Controls whether the player starts paused (ManualCut) or auto-plays (preview).
   * Must be called before {@link #initialize()}; the flag is read only during
   * initialization, so a later call has no effect.
   *
   * @param paused {@code true} to start paused (the default), {@code false} to auto-play
   */
  public void setStartPaused(boolean paused) {
    this.startPaused = paused;
  }

  /**
   * Adds a libmpv option that is applied during {@link #initialize()}.
   *
   * <p>libmpv only accepts option changes between creating the handle and
   * calling {@code mpv_initialize} (which this player does inside
   * {@link #initialize()}), so this method stores the option and
   * {@link #initialize()} passes it to the handle right after the built-in
   * base options. A later call with the same name overrides the earlier one;
   * ordering is preserved for different names. A call after
   * {@link #initialize()} throws because the window for options is closed by
   * then.</p>
   *
   * <p>The option name is validated by the loaded library at apply time: an
   * option the library rejects is logged as a warning and does not prevent
   * initialization, mirroring the built-in base options.</p>
   *
   * @param name  the mpv option name, e.g. {@code "volume"}
   * @param value the option value, e.g. {@code "80"}
   * @throws IllegalStateException if the player is already initialized
   */
  public synchronized void setOption(String name, String value) {
    if (initialized.get()) {
      throw new IllegalStateException("MpvPlayer is already initialized");
    }
    pendingOptions.put(name, value);
  }

  /**
   * Loads libmpv using the default locator chain: the system property
   * {@code mpv.libmpv.path} (developer override), then a libmpv bundled on the
   * classpath (see {@link ClasspathNativeLocator}), then the OS default library
   * lookup.
   *
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator in the chain resolves a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create() {
    return create(defaultLocatorChain(null));
  }

  /**
   * Loads libmpv using the default locator chain and the given configuration
   * (e.g. selecting the software render API).
   *
   * @param config the player configuration
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator in the chain resolves a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create(MpvConfig config) {
    return create(defaultLocatorChain(null), config);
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
   * @throws IllegalArgumentException if no locator in the chain resolves a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create(String path) {
    return create(defaultLocatorChain(path));
  }

  /**
   * Loads libmpv using the default locator chain, with an explicit path taking
   * precedence over the classpath resource, and the given configuration.
   *
   * @param path absolute path to the libmpv shared library, or null/empty to skip it
   * @param config the player configuration
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator in the chain resolves a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create(String path, MpvConfig config) {
    return create(defaultLocatorChain(path), config);
  }

  /**
   * Loads libmpv by consulting the given locators in order and using the first
   * one that reports a load key.
   *
   * @param locators the ordered locator chain; must not be empty
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator reports a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create(List<MpvLibraryLocator> locators) {
    String key = resolveLoadKey(locators);
    return new MpvPlayer(Libmpv.load(key));
  }

  /**
   * Loads libmpv by consulting the given locators in order and using the first
   * one that reports a load key, with the given configuration.
   *
   * @param locators the ordered locator chain; must not be empty
   * @param config the player configuration
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if no locator reports a load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
   */
  public static MpvPlayer create(List<MpvLibraryLocator> locators, MpvConfig config) {
    String key = resolveLoadKey(locators);
    return new MpvPlayer(Libmpv.load(key), config);
  }

  /**
   * Loads libmpv by consulting a single locator.
   *
   * @param locator the locator to consult
   * @return a ready-to-initialize player
   * @throws IllegalArgumentException if the locator reports no load key
   * @throws IllegalStateException if the resolved location is missing or the library cannot be loaded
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
  // param packing: 16 bytes/element (int type + padding + pointer),
  // NULL-terminated
  // ------------------------------------------------------------------

  private Memory packParams(int[] types, Pointer[] data) {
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
      applyStartupOptions();
      int rc = mpv.mpv_initialize(handle);
      if (rc != 0) {
        throw new IllegalStateException("mpv_initialize() failed: " + rc);
      }
      mpv.mpv_observe_property(handle, 0, PROP_TIME_POS, Libmpv.MPV_FORMAT_DOUBLE);
      mpv.mpv_observe_property(handle, 0, PROP_DURATION, Libmpv.MPV_FORMAT_DOUBLE);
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
    try {
      eventLoopStarted.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (renderApi == MpvConfig.RenderApi.SOFTWARE) {
      try {
        startSoftwareRendering();
      } catch (RuntimeException e) {
        // The event loop is already running and the mpv handle alive; abort
        // the whole initialization like the earlier failure path does.
        running.set(false);
        try {
          eventThread.join(1000);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        }
        mpv.mpv_terminate_destroy(handle);
        handle = null;
        initialized.set(false);
        throw e;
      }
    }
    int apiVersion = mpv.mpv_client_api_version();
    String apiWarning = apiVersionWarning(apiVersion);
    if (apiWarning != null) {
      log.warn(apiWarning);
    } else {
      log.debug("MpvPlayer initialized (libmpv api version {})", apiVersion);
    }
  }

  /**
   * Builds the warning message for a libmpv client API version that differs from
   * the one this binding's struct layouts are built against.
   *
   * <p>Mismatched versions are only logged, not treated as fatal: the binding is
   * ABI-locked to {@link Libmpv#EXPECTED_API_VERSION}, but a newer libmpv that
   * happened to keep the same struct layout can still work, so we warn instead
   * of refusing to start.</p>
   *
   * @param actual the version reported by the loaded libmpv
   * @return a warning message, or {@code null} when the version matches
   */
  static String apiVersionWarning(int actual) {
    if (actual == Libmpv.EXPECTED_API_VERSION) {
      return null;
    }
    return "Loaded libmpv client API version " + actual
        + " does not match the " + Libmpv.EXPECTED_API_VERSION
        + " this binding was built against; the native struct layout may be "
        + "incompatible and behavior is not guaranteed.";
  }

  /**
   * Builds the warning message for a libmpv option that was rejected at
   * set-time.
   *
   * <p>A rejected option (a non-zero return from {@code mpv_set_option_string})
   * is only logged, not treated as fatal: the player keeps running with its
   * remaining configuration, so a silent misconfiguration is surfaced as a
   * warning instead.</p>
   *
   * @param name the option name
   * @param rc the value returned by {@code mpv_set_option_string}
   * @return a warning message, or {@code null} when the option was accepted
   */
  static String rejectedOptionWarning(String name, int rc) {
    if (rc == 0) {
      return null;
    }
    return "libmpv rejected option '" + name + "' (mpv_set_option_string returned "
        + rc + ")";
  }

  /**
   * Applies every option the player configures on the mpv handle before
   * {@code mpv_initialize} runs: the built-in base options, the frame-accurate
   * flags, and any options the caller added via {@link #setOption}. Order
   * matters for last-write-wins: caller options come last, so they can
   * override a base option of the same name.
   */
  private void applyStartupOptions() {
    applyBaseOptions();
    for (String flag : MpvFrameAccurateFlags.flags()) {
      applyFlag(flag);
    }
    for (Map.Entry<String, String> option : pendingOptions.entrySet()) {
      applyOption(option.getKey(), option.getValue());
    }
  }

  /**
   * Applies the options the in-process player always needs. Video is routed to
   * the libmpv render API (instead of a standalone mpv window), the UI is
   * stripped, and the file is kept open at the end of playback.
   */
  private void applyBaseOptions() {
    applyOption("config", "no");
    applyOption("input-default-bindings", "no");
    applyOption("input-vo-keyboard", "no");
    applyOption("osc", "no");
    applyOption("keep-open", "yes");
    applyOption("term-osd-bar", "no");
    // Start paused (ManualCut) or auto-playing (preview), decided by the caller.
    applyOption(PROP_PAUSE, startPaused ? "yes" : "no");
    // Route mpv's video output to OUR render context instead of a standalone
    // video output. Without this mpv picks its own VO and opens its own
    // window. Must be set before mpv_initialize() (it is an init-time option).
    applyOption("vo", "libmpv");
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
    applyOption(name, value);
  }

  /**
   * Sets a libmpv option, logging (but not aborting) when the loaded library
   * rejects it.
   *
   * <p>Rejecting an option is never fatal: a single rejected option must not
   * take the whole player down, but a misconfiguration must not go by silently
   * either, so the player would otherwise run on a configuration the caller
   * asked for. The log level distinguishes the two rejection causes:
   * {@code MPV_ERROR_OPTION_NOT_FOUND} means the option is unknown to this
   * particular libmpv build (for example {@code osc} in a Lua-less build),
   * which is expected for an optional base option and only logged at debug
   * level. Any other rejection (an invalid value, an option error) indicates a
   * real misconfiguration and is logged at warn level.</p>
   *
   * @param name the option name
   * @param value the option value
   */
  private void applyOption(String name, String value) {
    int rc = mpv.mpv_set_option_string(handle, name, value);
    String warning = rejectedOptionWarning(name, rc);
    if (warning != null) {
      if (rc == Libmpv.MPV_ERROR_OPTION_NOT_FOUND) {
        log.debug(warning);
      } else {
        log.warn(warning);
      }
    }
  }

  /**
   * Loads a video file for playback. May be called before the OpenGL render
   * context exists: the load is then deferred until the render context is
   * created inside the GL {@code init()} callback (mpv starts decoding and
   * playing audio as soon as the render context exists).
   *
   * <p>The path may also point to an MPV EDL file ({@code .edl} /
   * {@code -edl.json}): mpv parses EDL natively and plays the listed sections
   * back-to-back, so no extra API is needed to play an EDL. Use the
   * {@code jlibmpv-edl} module to derive the corresponding timeline
   * (segment) geometry for a UI.</p>
   *
   * @param filePath absolute path of the file (or EDL) to load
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
   * <p>Normally this is the single place the native handle is destroyed: in the
   * GL-backed flow the render panel's {@code stop()} removes the canvas, whose
   * {@code dispose()} callback calls {@link #onGlDispose()}, after which the
   * caller invokes this method. The exception is a caller that closes the player
   * without stopping the render panel: after the wait times out the handle is
   * intentionally kept alive, because destroying it would leave the GL thread to
   * free a render context that references a dead handle (use-after-free). The
   * destruction is then deferred to {@link #onGlDispose()}, which destroys the
   * handle on the GL thread directly after the render context is freed.</p>
   */
  @Override
  public synchronized void close() {
    try {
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
      if (renderApi == MpvConfig.RenderApi.SOFTWARE) {
        stopSoftwareRendering();
      }
      boolean releasedInTime = false;
      if (renderCtxReady) {
        // The render context is still owned by the GL thread; wait for it to be
        // freed before destroying the handle that the render context references.
        // An interrupted wait counts as "not released": the context may still
        // be attached, so the safe path is to defer, not to destroy.
        try {
          releasedInTime = renderCtxTeardownDone.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      synchronized (handleLock) {
        if (renderCtxReady && !releasedInTime) {
          // The render context is still attached to the handle (the wait timed
          // out or was interrupted); destroying the handle now would leave the
          // GL thread to free a render context that references a dead handle.
          // Defer the destruction to onGlDispose(), which runs on the owning GL
          // thread directly after the free. The renderCtxReady re-check under
          // the lock also covers the race in which the GL thread frees the
          // context between the wait and this point: in that case the deferred
          // flag is still false when onGlDispose() looks at it, so the destroy
          // is taken here instead.
          handleDestructionDeferred = true;
          log.warn(
              "MpvPlayer.close(): render context not released in time; the render"
                  + " panel was not stopped first. The mpv handle is destroyed by"
                  + " onGlDispose() once the GL thread releases the render context.");
          return;
        }
        destroyHandle();
      }
    } finally {
      // Release the stop executor on every path (including the handle==null
      // early return and the failure paths) so a closed player does not keep a
      // worker thread alive for the rest of the JVM. shutdown() is idempotent,
      // so repeated close()/closeAsync() calls stay safe.
      stopExecutor.shutdown();
    }
  }

  /**
   * Runs {@link #close()} on a background thread so the caller (typically the
   * EDT during dialog close) is never blocked by the teardown.
   *
   * <p>If the stop executor has already been shut down (the player was closed
   * and this is a later, redundant call) the teardown runs synchronously
   * instead, which is a no-op because {@link #close()} is idempotent.</p>
   */
  public void closeAsync() {
    try {
      stopExecutor.submit(this::close);
    } catch (RejectedExecutionException e) {
      close();
    }
  }

  private void requireInitialized() {
    if (!initialized.get() || handle == null) {
      throw new IllegalStateException("MpvPlayer is not initialized");
    }
  }

  // ------------------------------------------------------------------
  // listeners
  // ------------------------------------------------------------------

  /**
   * Registers a listener that is notified on every playback-time update.
   *
   * <p>Thread-safe: may be called from any thread, before or after
   * {@link #initialize()}. Callbacks are always delivered on the event
   * dispatch thread.</p>
   *
   * @param listener the listener to register
   */
  public void addTimeListener(TimeListener listener) {
    timeListeners.add(listener);
  }

  /**
   * Removes a previously registered time listener. A no-op if the listener is
   * not registered. Thread-safe.
   *
   * @param listener the listener to remove
   */
  public void removeTimeListener(TimeListener listener) {
    timeListeners.remove(listener);
  }

  /**
   * Registers a listener that is notified when the media duration becomes known
   * or changes.
   *
   * <p>Thread-safe: may be called from any thread, before or after
   * {@link #initialize()}. Callbacks are always delivered on the event
   * dispatch thread.</p>
   *
   * @param listener the listener to register
   */
  public void addDurationListener(DurationListener listener) {
    durationListeners.add(listener);
  }

  /**
   * Removes a previously registered duration listener. A no-op if the listener
   * is not registered. Thread-safe.
   *
   * @param listener the listener to remove
   */
  public void removeDurationListener(DurationListener listener) {
    durationListeners.remove(listener);
  }

  /**
   * Registers a listener that is notified when the reported video framerate
   * changes.
   *
   * <p>Thread-safe: may be called from any thread, before or after
   * {@link #initialize()}. Callbacks are always delivered on the event
   * dispatch thread.</p>
   *
   * @param listener the listener to register
   */
  public void addFramerateListener(FramerateListener listener) {
    framerateListeners.add(listener);
  }

  /**
   * Removes a previously registered framerate listener. A no-op if the listener
   * is not registered. Thread-safe.
   *
   * @param listener the listener to remove
   */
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

  /**
   * Checks whether a JNA pointer field is a NULL native pointer. A {@code null}
   * Java field is a missing value, but a present field holding the address 0 is
   * a NULL native pointer: reading a C string through it dereferences address 0
   * and crashes the JVM, so it must be treated as "no value" and skipped.
   *
   * @param ptr the JNA pointer read from an event structure, or null
   * @return true if the pointer is absent or points at the NULL address
   */
  private static boolean isNullPtr(Pointer ptr) {
    return ptr == null || Pointer.nativeValue(ptr) == 0L;
  }

  /**
   * Decodes a NUL-terminated C string from a native pointer as UTF-8. libmpv's
   * client API hands back UTF-8 strings (log message text, property names, ...);
   * JNA's {@code getString} defaults to the platform encoding, which mangles
   * non-ASCII text (e.g. the "⚫" track glyph) on systems like Windows where the
   * code page is not UTF-8.
   *
   * @param ptr the pointer to a NUL-terminated C string
   * @return the decoded string, or the empty string for a NULL pointer
   */
  static String decodeString(Pointer ptr) {
    return isNullPtr(ptr) ? "" : ptr.getString(0, StandardCharsets.UTF_8.name());
  }

  private void eventLoop() {
    boolean firstIteration = true;
    while (running.get()) {
      Pointer evPtr = mpv.mpv_wait_event(handle, EVENT_TIMEOUT_SECONDS);
      if (firstIteration) {
        firstIteration = false;
        eventLoopStarted.countDown();
      }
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
    String level = isNullPtr(msg.level) ? "?" : decodeString(msg.level);
    String text = decodeString(msg.text);
    switch (level) {
      case "error" -> log.error(LOG_MPV, text);
      case "warn" -> log.warn(LOG_MPV, text);
      case "info" -> log.info(LOG_MPV, text);
      default -> log.debug("[mpv/{}] {}", level, text);
    }
  }

  private void handlePropertyChange(Libmpv.mpv_event ev) {
    Libmpv.mpv_event_property prop =
        com.sun.jna.Structure.newInstance(Libmpv.mpv_event_property.class, ev.data);
    prop.read();
    if (isNullPtr(prop.name) || isNullPtr(prop.data) || prop.format != Libmpv.MPV_FORMAT_DOUBLE) {
      return;
    }
    String name = decodeString(prop.name);
    double value = prop.data.getDouble(0);
    switch (name) {
      case PROP_TIME_POS -> {
        if (value >= 0) {
          cachedTime = value;
          notifyTimeListeners(value);
        }
      }
      case PROP_DURATION -> {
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

  /**
   * Starts or resumes playback.
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void play() {
    command("set_property", PROP_PAUSE, "no");
  }

  /**
   * Pauses playback.
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void pause() {
    command("set_property", PROP_PAUSE, "yes");
  }

  /**
   * Toggles between playing and paused.
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void togglePlay() {
    command("cycle", PROP_PAUSE);
  }

  /**
   * Seeks to an absolute position.
   *
   * <p>{@code seconds} is the target position from the start of the media in
   * seconds (frame-exact), not a delta. Fire-and-forget and thread-safe.
   * Silently ignored if no file is loaded or the player has been closed.</p>
   *
   * @param seconds the absolute target position in seconds
   */
  public void seek(double seconds) {
    command("seek", formatNumber(seconds), "absolute", SEEK_EXACT);
  }

  /**
   * Seeks by a relative amount from the current position.
   *
   * <p>{@code seconds} is a delta that may be negative (backward). The seek is
   * frame-exact. Fire-and-forget and thread-safe. Silently ignored if no file is
   * loaded or the player has been closed.</p>
   *
   * @param seconds the relative offset in seconds (negative to seek backward)
   */
  public void seekRelative(double seconds) {
    command("seek", formatNumber(seconds), SEEK_RELATIVE, SEEK_EXACT);
  }

  /**
   * The current playback position.
   *
   * <p>Thread-safe: reads the property under the player monitor, so this may be
   * called from any thread, including the GL render thread.</p>
   *
   * @return the position in seconds, or {@code -1.0} until a position is known
   *     (i.e. before a file is loaded or until the first update arrives)
   */
  public double getCurrentTime() {
    if (cachedTime >= 0) {
      return cachedTime;
    }
    synchronized (this) {
      if (handle != null) {
        try (Memory v = new Memory(8)) {
          if (mpv.mpv_get_property(handle, PROP_TIME_POS, Libmpv.MPV_FORMAT_DOUBLE, v) == 0) {
            cachedTime = v.getDouble(0);
          }
        }
      }
    }
    return cachedTime;
  }

  /**
   * The duration of the loaded media.
   *
   * <p>Thread-safe: reads the property under the player monitor, so this may be
   * called from any thread, including the GL render thread.</p>
   *
   * @return the duration in seconds, or {@code -1.0} until the duration is known
   *     (e.g. before a file is loaded or until mpv reports it)
   */
  public double getDuration() {
    if (cachedDuration >= 0) {
      return cachedDuration;
    }
    synchronized (this) {
      if (handle != null) {
        try (Memory v = new Memory(8)) {
          if (mpv.mpv_get_property(handle, PROP_DURATION, Libmpv.MPV_FORMAT_DOUBLE, v) == 0) {
            cachedDuration = v.getDouble(0);
          }
        }
      }
    }
    return cachedDuration;
  }

  /**
   * The native (decoded) video frame size in pixels, as reported by the
   * {@code width} and {@code height} mpv properties (aliases of
   * {@code video-params/w} and {@code video-params/h}).
   *
   * <p>Both components are {@code 0} until a video track has been decoded, and
   * stay {@code 0} for media without a video stream. The value tracks the
   * current track, so it updates when the video reconfigures (e.g. a track
   * switch or a resolution change in live/variable-resolution media).</p>
   *
   * <p>Thread-safe: the underlying properties are read under the player
   * monitor, so this may be called from the GL render thread that drives
   * {@link #onGlDisplay(int, int, int)}.</p>
   *
   * @return the current native frame size, or {@link VideoSize#empty()} until it is known
   */
  public VideoSize getVideoSize() {
    return readSize(PROP_VIDEO_WIDTH, PROP_VIDEO_HEIGHT);
  }

  /**
   * The aspect-corrected display size of the current video frame in pixels, as
   * reported by the {@code dwidth} and {@code dheight} mpv properties (aliases
   * of {@code video-out-params/dw} and {@code video-out-params/dh}).
   *
   * <p>This is the size mpv's own internal fit uses: it equals the native
   * frame size for square-pixel content, but differs for anamorphic content
   * (e.g. a 720x576 16:9 recording reports 720x576 native and 1024x576 as its
   * display size). A render panel that scales the frame itself should fit
   * against this size, not {@link #getVideoSize()}, to reproduce mpv's own
   * letterboxing/pillarboxing.</p>
   *
   * <p>Both components are {@code 0} until a video track has been decoded, and
   * stay {@code 0} for media without a video stream. Thread-safe like
   * {@link #getVideoSize()}.</p>
   *
   * @return the current aspect-corrected display size, or {@link VideoSize#empty()} until it is known
   */
  public VideoSize getDisplaySize() {
    return readSize(PROP_DISPLAY_WIDTH, PROP_DISPLAY_HEIGHT);
  }

  /**
   * Reads a frame size from two integer mpv properties.
   *
   * @param widthProperty the property carrying the width
   * @param heightProperty the property carrying the height
   * @return the size, with any unreadable component reported as {@code 0}
   */
  private VideoSize readSize(String widthProperty, String heightProperty) {
    return new VideoSize(queryIntProperty(widthProperty), queryIntProperty(heightProperty));
  }

  /**
   * Reads an integer property from the mpv handle, returning {@code 0} when the
   * handle is absent, the property is unavailable, or its value is not a
   * positive integer. Runs under the player monitor for the same reason
   * {@link #getCurrentTime()} and {@link #getDuration()} do.
   *
   * @param name the mpv property name
   * @return the property value as an int, or {@code 0} when it cannot be read
   */
  private int queryIntProperty(String name) {
    synchronized (this) {
      if (handle == null) {
        return 0;
      }
      try (Memory v = new Memory(8)) {
        if (mpv.mpv_get_property(handle, name, Libmpv.MPV_FORMAT_INT64, v) == 0) {
          long value = v.getLong(0);
          return value > 0 ? (int) value : 0;
        }
      }
    }
    return 0;
  }

  /**
   * A video frame size in pixels. {@code (0, 0)} means "not (yet) known" --
   * for example before a video track has been decoded, or for audio-only media.
   *
   * @param width the frame width in pixels (0 if unknown)
   * @param height the frame height in pixels (0 if unknown)
   */
  public record VideoSize(int width, int height) {
    /**
     * A size that is not (yet) known.
     *
     * @return the empty (0, 0) size
     */
    public static VideoSize empty() {
      return new VideoSize(0, 0);
    }

    /**
     * Whether both components are positive, i.e. the size of a decodable video
     * frame is actually known.
     *
     * @return {@code true} if width and height are both greater than zero
     */
    public boolean valid() {
      return width > 0 && height > 0;
    }
  }

  /**
   * Steps forward by one frame (most useful while paused).
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void frameStep() {
    command("frame_step");
  }

  /**
   * Steps backward by one frame (most useful while paused).
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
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

  /**
   * Seeks forward to the next keyframe (a small relative seek in keyframe mode).
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void seekKeyframeForward() {
    command("seek", formatNumber(0.1), SEEK_RELATIVE, "keyframes");
  }

  /**
   * Seeks backward to the previous keyframe (a small relative seek in keyframe
   * mode).
   *
   * <p>Fire-and-forget and thread-safe. Silently ignored if no file is loaded or
   * the player has been closed.</p>
   */
  public void seekKeyframeBackward() {
    command("seek", formatNumber(-0.1), SEEK_RELATIVE, "keyframes");
  }

  /**
   * Seeks forward by the given amount.
   *
   * <p>Despite the {@code seekKeyframe...} name, this is a plain frame-exact
   * forward seek by {@code seconds} -- it does not snap to a keyframe. Use
   * {@link #seekKeyframeForward()} to keyframe-step. Fire-and-forget and
   * thread-safe. Silently ignored if no file is loaded or the player has been
   * closed.</p>
   *
   * @param seconds the amount to seek forward, in seconds
   */
  public void seekKeyframeForward(double seconds) {
    seek(getCurrentTime() + seconds);
  }

  /**
   * Seeks backward by the given amount.
   *
   * <p>Despite the {@code seekKeyframe...} name, this is a plain frame-exact
   * backward seek by {@code seconds} -- it does not snap to a keyframe. Use
   * {@link #seekKeyframeBackward()} to keyframe-step. Fire-and-forget and
   * thread-safe. Silently ignored if no file is loaded or the player has been
   * closed.</p>
   *
   * @param seconds the amount to seek backward, in seconds
   */
  public void seekKeyframeBackward(double seconds) {
    command("seek", formatNumber(getCurrentTime() - seconds), "absolute-backward", SEEK_EXACT);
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
  // software render context (only when renderApi == SOFTWARE)
  // ------------------------------------------------------------------

  /**
   * Sets the software render target size. Only relevant for the software
   * render API; must be called before {@link #initialize()}, which is
   * enforced: a call after initialization throws
   * {@link IllegalStateException}. Synchronized like {@link #initialize()}, so
   * the values written here are guaranteed visible to the software render
   * thread that {@code initialize()} starts afterwards.
   *
   * @param width the target width in pixels
   * @param height the target height in pixels
   * @throws IllegalStateException if the player is already initialized
   */
  public synchronized void setSwTargetSize(int width, int height) {
    if (initialized.get()) {
      throw new IllegalStateException("SW target size can only be set before initialization");
    }
    applySwTargetSize(width, height);
  }

  private void startSoftwareRendering() {
    createSoftwareRenderContext();
    // The buffer is allocated only once the render context exists: a failed
    // context creation must not leave a native buffer behind.
    swPixelBuffer.set(new Memory((long) swStride * swHeight));
    swRenderThread = new Thread(this::swRenderLoop, "mpv-sw-render");
    swRenderThread.setDaemon(true);
    swRenderThread.start();
  }

  private void createSoftwareRenderContext() {
    try (Memory apiType = new Memory(3);
        Memory createParams =
            packParams(new int[] {Libmpv.MPV_RENDER_PARAM_API_TYPE}, new Pointer[] {apiType})) {
      apiType.setString(0, API_TYPE_SW);

      PointerByReference res = new PointerByReference();
      int crc = mpv.mpv_render_context_create(res, handle, createParams);
      if (crc != 0) {
        throw new IllegalStateException("mpv_render_context_create(sw) failed: " + crc);
      }
      renderCtx = res.getValue();
      renderCtxReady = true;
      log.debug("mpv software render context created ({}x{})", swWidth, swHeight);
    }

    String file;
    synchronized (pendingFileLock) {
      file = pendingFile;
    }
    if (file != null) {
      issueLoadFile(file);
    }
  }

  private void swRenderLoop() {
    while (running.get()) {
      swRenderFrame();
      try {
        // BLOCK_FOR_TARGET_TIME paces playback to the video's frame rate; the
        // sleep only guards against a busy loop while mpv is idle (no frame
        // due yet, e.g. before a file is loaded or while paused).
        Thread.sleep(SW_RENDER_INTERVAL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void swRenderFrame() {
    // The buffer is guaranteed non-null on every frame: it is allocated before
    // the render thread starts and only released after the thread has been
    // joined (see stopSoftwareRendering), so a frame can never observe the
    // null state.
    Memory pixelBuffer = swPixelBuffer.get();
    try (Memory sizeBuf = new Memory(8);
        Memory fmtBuf = new Memory(5);
        Memory strideBuf = new Memory(8);
        Memory blockBuf = new Memory(4);
        Memory params = packParams(
            new int[] {
              Libmpv.MPV_RENDER_PARAM_SW_SIZE,
              Libmpv.MPV_RENDER_PARAM_SW_FORMAT,
              Libmpv.MPV_RENDER_PARAM_SW_STRIDE,
              Libmpv.MPV_RENDER_PARAM_SW_POINTER,
              Libmpv.MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME},
            new Pointer[] {sizeBuf, fmtBuf, strideBuf, pixelBuffer, blockBuf})) {
      sizeBuf.setInt(0, swWidth);
      sizeBuf.setInt(4, swHeight);
      fmtBuf.setString(0, SW_FORMAT_BGR0);
      strideBuf.setLong(0, swStride);
      blockBuf.setInt(0, 1);

      int rc = mpv.mpv_render_context_render(renderCtx, params);
      swLastRenderRc = rc;
      if (rc == 0) {
        swFrame.set(swConverter.convert(pixelBuffer));
        swFramesRendered.incrementAndGet();
      }
    }
  }

  /**
   * Returns the most recently software-rendered frame, or {@code null} until
   * the first frame has been rendered.
   *
   * <p>The returned image is shared: the player reuses and updates it in place
   * on every rendered frame, so consumers must not keep a reference across a
   * repaint or copy the pixels if they need a stable snapshot.</p>
   *
   * @return the current software-render frame, or null before the first frame
   */
  public BufferedImage getSwFrame() {
    return swFrame.get();
  }

  /**
   * Returns how many frames the software render loop has rendered so far.
   *
   * @return the number of successfully rendered frames
   */
  public long getSwFramesRendered() {
    return swFramesRendered.get();
  }

  /**
   * Returns the return code of the last software render call.
   *
   * @return the last {@code mpv_render_context_render} return code
   */
  int getSwLastRenderRc() {
    return swLastRenderRc;
  }

  /**
   * Stops the software render thread and releases the software render context
   * on the calling thread. Must only run after the event loop has stopped;
   * the render thread is joined before the context is freed so no render call
   * can race the free.
   */
  private void stopSoftwareRendering() {
    if (swRenderThread != null) {
      swRenderThread.interrupt();
      try {
        swRenderThread.join(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      swRenderThread = null;
    }
    Memory pixelBuffer = swPixelBuffer.getAndSet(null);
    if (pixelBuffer != null) {
      // The render thread is joined above, so no render call can still touch
      // the buffer: closing it releases the native memory deterministically.
      pixelBuffer.close();
    }
    if (renderCtx != null) {
      mpv.mpv_render_context_free(renderCtx);
      renderCtx = null;
      renderCtxReady = false;
      renderCtxTeardownDone.countDown();
      log.debug("mpv software render context released");
    }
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
    OpenGLInitParams init = new OpenGLInitParams();
    init.get_proc_address = procAddr;
    init.get_proc_address_ctx = procAddrMarker;
    init.write();

    try (Memory apiType = new Memory(9);
        Memory createParams = packParams(
            new int[] {Libmpv.MPV_RENDER_PARAM_API_TYPE, Libmpv.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS},
            new Pointer[] {apiType, init.getPointer()})) {
      apiType.setString(0, API_TYPE_OPENGL);

      PointerByReference res = new PointerByReference();
      int crc = mpv.mpv_render_context_create(res, handle, createParams);
      if (crc != 0) {
        throw new IllegalStateException("mpv_render_context_create(opengl) failed: " + crc);
      }
      renderCtx = res.getValue();
      renderCtxReady = true;
      log.debug("mpv OpenGL render context created");
    }

    String file;
    synchronized (pendingFileLock) {
      file = pendingFile;
    }
    if (file != null) {
      issueLoadFile(file);
    }
  }

  /**
   * Renders one frame into the given framebuffer. Must be called from the JOGL
   * {@code display()} callback of the render panel.
   *
   * <p>The caller chooses the target framebuffer; pass {@code 0} to render into
   * the current default framebuffer or the id of an offscreen framebuffer.
   * Rendering into an offscreen framebuffer avoids drawing into the window's
   * default framebuffer, which some platforms (notably macOS) reject for the
   * window backbuffer with {@code GL_INVALID_FRAMEBUFFER_OPERATION}.</p>
   *
   * @param fboId the framebuffer object to render into ({@code 0} = default)
   * @param width current canvas width in pixels
   * @param height current canvas height in pixels
   */
  public void onGlDisplay(int fboId, int width, int height) {
    if (renderCtx == null || !renderCtxReady) {
      return;
    }
    OpenGLFbo fbo = new OpenGLFbo();
    fbo.fbo = fboId;
    fbo.w = width;
    fbo.h = height;
    fbo.internal_format = GL_RGBA8;
    fbo.write();

    // The JOGL window's default framebuffer has a top-left origin, so mpv must
    // flip the image vertically to present it right-side up.
    try (Memory flipY = new Memory(4);
        Memory block = new Memory(4);
        Memory params = packParams(
            new int[] {Libmpv.MPV_RENDER_PARAM_OPENGL_FBO, Libmpv.MPV_RENDER_PARAM_FLIP_Y,
            Libmpv.MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME},
            new Pointer[] {fbo.getPointer(), flipY, block})) {
      flipY.setInt(0, 1);
      block.setInt(0, 1);

      int rc = mpv.mpv_render_context_render(renderCtx, params);
      if (rc != 0) {
        log.trace("mpv_render_context_render returned {}", rc);
      }
    }
  }

  /**
   * Releases the mpv OpenGL render context. Must be called from the JOGL
   * {@code dispose()} callback of the render panel, where the GL
   * context that owns the render context is still current.
   *
   * <p>If {@link #close()} already timed out waiting for this release (the
   * render panel was stopped only after the player was closed), it also
   * destroys the mpv handle here -- on this GL thread, directly after the
   * render context that references it is gone -- instead of leaving a dead
   * handle behind.</p>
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
    synchronized (handleLock) {
      if (handleDestructionDeferred) {
        // close() ran first, timed out waiting for this free, and kept the
        // handle alive: destroy it now, on the GL thread, directly after the
        // render context that references it is gone. The check and the destroy
        // are under the same lock as the decision in close(), so the deferred
        // handle is destroyed by exactly one of the two.
        destroyHandle();
      }
    }
  }

  /**
   * Destroys the mpv handle and marks the player as uninitialized. Runs under
   * {@link #handleLock}, which {@link #close()} and {@link #onGlDispose()}
   * both hold while deciding who destroys, so a double destroy is impossible
   * and the null check only absorbs redundant calls.
   */
  private void destroyHandle() {
    if (handle == null) {
      return;
    }
    mpv.mpv_terminate_destroy(handle);
    handle = null;
    initialized.set(false);
  }

  /**
   * Returns whether the OpenGL render context has been created.
   *
   * @return true once {@link #onGlInit()} has run successfully
   */
  public boolean isRenderCtxReady() {
    return renderCtxReady;
  }

  // ------------------------------------------------------------------
  // package-private test seams
  // ------------------------------------------------------------------

  /**
   * Returns the cached playback position set by the event loop, or {@code -1}
   * until the first {@code time-pos} change.
   *
   * @return the cached position in seconds
   */
  double getCachedTime() {
    return cachedTime;
  }

  /**
   * Returns the cached media duration set by the event loop, or {@code -1}
   * until the first positive {@code duration} change.
   *
   * @return the cached duration in seconds
   */
  double getCachedDuration() {
    return cachedDuration;
  }

  /**
   * Returns the cached video framerate set by the event loop, or {@code -1}
   * until the first positive {@code framerate} change.
   *
   * @return the cached framerate
   */
  double getCachedFramerate() {
    return cachedFramerate;
  }

  /**
   * Returns whether the event loop is currently running.
   *
   * @return true until {@link #close()} or a SHUTDOWN event stops the loop
   */
  boolean isRunning() {
    return running.get();
  }

  /**
   * Returns the software pixel buffer the render thread writes into, or
   * {@code null} until software rendering has started and after it has been
   * stopped. Package-private test seam so the buffer lifecycle (allocation on
   * initialize, release on close) can be asserted without reaching into the
   * native memory.
   *
   * @return the current software pixel buffer, or null
   */
  Memory getSwPixelBuffer() {
    return swPixelBuffer.get();
  }
}