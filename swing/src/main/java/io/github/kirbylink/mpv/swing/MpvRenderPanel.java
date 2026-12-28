package io.github.kirbylink.mpv.swing;

import com.jogamp.opengl.GL;
import com.jogamp.opengl.GLAutoDrawable;
import com.jogamp.opengl.GLCapabilities;
import com.jogamp.opengl.GLEventListener;
import com.jogamp.opengl.GLException;
import com.jogamp.opengl.GL3;
import com.jogamp.opengl.GLProfile;
import com.jogamp.opengl.awt.GLCanvas;
import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.BorderLayout;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.swing.JPanel;
import javax.swing.Timer;
import lombok.extern.slf4j.Slf4j;

/**
 * Swing panel that hosts the JOGL {@link GLCanvas} the in-process libmpv
 * player renders into. The panel owns the canvas and its redraw timer; all
 * interactions with the player's OpenGL render context are delegated to
 * {@link MpvPlayer}, which keeps the native handle and the render context.
 *
 * <p>The canvas is a {@code double-buffered, RGB} GL canvas. The mpv render
 * context is created inside the {@code init} callback, used inside
 * {@code display()}, and released inside {@code dispose()} -- always on the
 * owning GL thread, as required by the render API. Redraws are driven by a
 * {@link Timer} at ~60 fps; each {@code display()} call paces itself against
 * the video's target display time via mpv's render API.</p>
 *
 * <p>The canvas requests an OpenGL <b>core</b> profile (4.x, falling back to
 * 3.x), not JOGL's default profile. libmpv needs a 3.0+ context, and on
 * macOS the default (compatibility) profile negotiates a legacy 2.1 context
 * regardless of the GPU's capability. When the context JOGL can actually
 * provide is still older than 3.0 (e.g. a virtual machine without 3D
 * acceleration), the panel logs a clear, actionable warning instead of
 * rendering a black window silently.</p>
 *
 * <p>On Windows the JVM must be started with
 * {@code --add-opens java.desktop/sun.awt=ALL-UNNAMED}. JOGL 2.x reflects into
 * the JDK-internal {@code sun.awt.*} classes to map WGL pixel formats onto AWT
 * GraphicsConfigurations, and since JDK 9 that package is encapsulated; without
 * the flag the render context fails to create with
 * {@code GLException: Unable to determine GraphicsConfiguration}. Linux (X11)
 * needs no such flag.</p>
 *
 * <p>Typical usage: call {@link MpvPlayer#initialize()} and
 * {@link MpvPlayer#loadFile(String)} (on the EDT or a worker thread), add this
 * panel to a visible container, and call {@link #start()} on the EDT. The canvas
 * is only created by {@link #start()}, so a panel that is added to a container
 * but never started shows nothing. The GL {@code init()} callback fires as soon
 * as the canvas is realized, and the deferred loadfile is issued there. When the
 * panel is removed from its container, {@link #stop()} is invoked automatically.</p>
 *
 * <p>A panel whose startup has failed is not reusable: the failure flag is never
 * reset, so calling {@link #stop()} and {@link #start()} again on the same
 * instance does not recover it. Create a new panel to retry.</p>
 */
@Slf4j
public class MpvRenderPanel extends JPanel {

  private static final int REDRAW_MS = 16;
  // libmpv's render API needs an OpenGL 3.0+ core context to build its
  // rectangle textures; anything older renders no video. See onGlInit().
  private static final int MPV_MIN_GL_MAJOR = 3;

  private final transient MpvPlayer player;
  private GLCanvas canvas;
  private Timer redrawTimer;
  // Window-sized framebuffer holding the final (scaled, pillarboxed) frame.
  // display() blits it into the window; frame capture reads it. mpv is NOT
  // always rendered into it: when the video must be scaled, mpv renders 1:1
  // into videoFbo (native size) and this panel takes over the scale. Native
  // objects are only touched on the GL thread (see ensureOffscreenFbo).
  private int offscreenFbo = 0;
  private int offscreenTexture = 0;
  private int offscreenWidth = 0;
  private int offscreenHeight = 0;
  // Native video-sized framebuffer. When the video must be upscaled (or
  // downscaled) into the window, mpv renders into this framebuffer at its own
  // resolution (scale 1.0, where it is reliable) and this panel blits the
  // scaled result into offscreenFbo. Allocated on the GL thread only.
  private int videoFbo = 0;
  private int videoTexture = 0;
  private int videoWidth = 0;
  private int videoHeight = 0;
  private boolean fboAllocationFailed = false;

  // One-shot frame capture seam. When non-null, the next frame rendered into
  // the offscreen framebuffer is also read back into a BufferedImage and handed
  // to this consumer (on the GL thread), then the seam is cleared. Used to
  // verify what the pipeline actually renders (e.g. the GL-clamp repro) without
  // a screen capture. An AtomicReference (not a volatile field) so the request
  // is only ever claimed by one consumer (compare-and-set on the GL thread) and
  // the field stays serializable.
  private final AtomicReference<Consumer<BufferedImage>> frameCapture = new AtomicReference<>();
  // Set on the GL thread once a startup failure has been reported. The
  // redraw timer can still fire display() until the handler (which may stop
  // the application) actually runs; this flag keeps those late frames from
  // calling into GL with an under-featured context (which would throw).
  private volatile boolean startupFailed = false;
  // Policy to apply when the video pipeline could not be started. Deliberately
  // a library-neutral seam: the panel only reports the failure, and the
  // application decides what to do (show a dialog, fall back to software
  // rendering, or -- for a standalone process -- exit). No handler means
  // "log and stay up", because a library must never terminate its host app.
  // Transient like the player: a serialization round trip would not restore a
  // meaningful handler, so it is not part of the panel's persistent state.
  private transient StartupFailureHandler startupFailureHandler;

  /**
   * Creates a render panel for the given player. The panel is a container
   * (BorderLayout) that will hold the GL canvas, which is created lazily by
   * {@link #start()} -- nothing renders until the panel is started and realized.
   *
   * @param player the in-process mpv player whose render context this panel will host
   */
  public MpvRenderPanel(MpvPlayer player) {
    this.player = player;
    setLayout(new BorderLayout());
  }

  /**
   * Creates the GL canvas and starts the redraw timer. Idempotent: a second
   * call while the canvas exists is ignored. Must be called on the EDT; calling
   * it before the player is initialized is fine -- the mpv render context is
   * created in the GL {@code init()} callback, which happens after the canvas
   * is realized. A panel whose startup has already failed renders nothing even
   * if started again; create a new panel to retry.
   */
  public void start() {
    if (canvas != null) {
      return;
    }
    GLProfile profile = preferredProfile();
    GLCapabilities caps = new GLCapabilities(profile);
    canvas = new GLCanvas(caps);
    canvas.addGLEventListener(new GLEventListener() {
      @Override
      public void init(GLAutoDrawable drawable) {
        glInit(drawable);
      }

      @Override
      public void dispose(GLAutoDrawable drawable) {
        glDispose(drawable);
      }

      @Override
      public void display(GLAutoDrawable drawable) {
        glDisplay(drawable);
      }

      @Override
      public void reshape(GLAutoDrawable drawable, int x, int y, int w, int h) {
        // Nothing to do: glDisplay() re-creates the offscreen FBO on resize.
      }
    });
    add(canvas, BorderLayout.CENTER);
    redrawTimer = new Timer(REDRAW_MS, e -> canvas.display());
    redrawTimer.start();
  }

  /**
   * GL {@code init} callback: logs the negotiated context, warns when it is
   * too old for libmpv's render API, and hands over to the player. Runs on the
   * owning GL thread.
   *
   * @param drawable the canvas whose context has just been created
   */
  void glInit(GLAutoDrawable drawable) {
    // getGL() (not getGL2()) works across both compatibility and core
    // profiles; a core profile has no GL2 implementation.
    GL gl = drawable.getGL();
    String version = gl.glGetString(GL.GL_VERSION);
    String renderer = gl.glGetString(GL.GL_RENDERER);
    log.info("GL context: {} | {}", version, renderer);
    if (glMajorVersion(version) < MPV_MIN_GL_MAJOR) {
      log.error(
          "OpenGL too old for hardware video: negotiated {} ({}) but libmpv "
              + "needs OpenGL 3.0+; the video will remain a black window and"
              + " the player will shut down. If this is a virtual machine,"
              + " enable 3D acceleration / GPU passthrough. On a dual-GPU Mac,"
              + " select the dedicated GPU (System Preferences > Battery >"
              + " Options). For a machine without a capable GPU, relaunch with"
              + " --sw (software rendering).",
          version, renderer);
      gl.glClearColor(0f, 0f, 0f, 1f);
      failStartup();
      return;
    }
    try {
      gl.glClearColor(0f, 0f, 0f, 1f);
      player.onGlInit();
    } catch (RuntimeException e) {
      // The GL thread has no uncaught exception handler, so a thrown
      // exception would print a raw stack trace to stderr and leave the
      // player half initialized. Log it properly and report the startup
      // failure instead (the installed handler decides what to do next).
      log.error("Failed to start the video pipeline: {}", e.getMessage(), e);
      failStartup();
    }
  }

  /**
   * Marks the startup as failed and schedules the failure report, from the GL
   * thread. The flag is set synchronously so that the redraw timer, which keeps
   * firing until the (scheduled) report runs, never calls into GL with an
   * under-featured or missing context; the report itself runs on the EDT as in
   * {@link #onStartupFailure()}.
   */
  private void failStartup() {
    startupFailed = true;
    if (redrawTimer != null) {
      redrawTimer.stop();
    }
    onStartupFailure();
  }

  /**
   * Reports that the video pipeline could not be started, from the GL thread.
   * The report is scheduled on the event dispatch thread, where application-level
   * reaction is safe, and the failure is logged at warn level. What actually
   * happens next is delegated to the {@link #setStartupFailureHandler} handler
   * -- this class deliberately decides nothing about shutting the application
   * down, because as a library it must never terminate the JVM that hosts it.
   * With no handler installed, the failure is only logged and the (already
   * empty) window is left to the caller.
   */
  void onStartupFailure() {
    javax.swing.SwingUtilities.invokeLater(
        () -> {
          log.warn("The video pipeline could not be started");
          if (startupFailureHandler != null) {
            startupFailureHandler.onStartupFailed();
          }
        });
  }

  /**
   * Simulates a failed GL pipeline startup, exactly like {@link #glInit} does
   * when the negotiated context is too old or the render context cannot be
   * created. Public seam for tests of embedding applications, which can
   * neither create a too-old GL context nor reach {@code glInit} (GL callbacks
   * are GL-thread-only and creating a real GL context needs a GPU).
   */
  public void simulateStartupFailureForTests() {
    failStartup();
  }

  /**
   * Policy invoked on the EDT when the video pipeline could not be started,
   * for example because no OpenGL context new enough for libmpv could be
   * negotiated or the render-context creation threw.
   */
  @FunctionalInterface
  public interface StartupFailureHandler {
    /**
     * Called once, on the event dispatch thread, after the GL startup failed.
     */
    void onStartupFailed();
  }

  /**
   * Installs the policy for a GL pipeline that could not be started. A
   * standalone application typically logs and exits here; an application that
   * embeds the player (e.g. a preview dialog inside a larger GUI) shows a
   * message instead and stays up. Passing {@code null} restores the default:
   * the failure is logged and nothing else happens.
   *
   * <p>May be called at any time before the failure occurs; the handler runs
   * on the EDT when it fires.</p>
   *
   * @param handler the policy to apply, or {@code null} for "log only"
   */
  public void setStartupFailureHandler(StartupFailureHandler handler) {
    this.startupFailureHandler = handler;
  }

  /**
   * GL {@code dispose} callback: releases the offscreen framebuffer and hands
   * over to the player, which frees its render context. Runs on the owning GL
   * thread -- freeing the render context from any other thread corrupts the GL
   * state.
   *
   * @param drawable the canvas whose context is about to be destroyed
   */
  void glDispose(GLAutoDrawable drawable) {
    releaseOffscreenFbo(drawable.getGL());
    releaseVideoFbo(drawable.getGL());
    player.onGlDispose();
  }

  /**
   * GL {@code display} callback: renders one frame. Skips when the context is
   * too old, the window is not sized yet, or FBO allocation failed; otherwise
   * renders via the player into the offscreen framebuffer and blits it into
   * the window. Runs on the owning GL thread.
   *
   * @param drawable the canvas being redrawn
   */
  void glDisplay(GLAutoDrawable drawable) {
    // A startup failure (too-old context or render-context creation error)
    // has been reported and the exit is being scheduled. The redraw timer can
    // still deliver one or two display() calls before the JVM terminates, and
    // JOGL's GL object advertises every GL interface regardless of the actual
    // context level, so calling into it (e.g. glGenFramebuffers) throws. Skip
    // before touching GL.
    if (startupFailed) {
      return;
    }
    // mpv needs a 3.0+ context; if JOGL could only provide an older
    // context there is nothing mpv can render into, so skip the frame.
    if (!(drawable.getGL() instanceof GL3)) {
      return;
    }
    GL3 gl = (GL3) drawable.getGL();
    if (fboAllocationFailed) {
      return;
    }
    int w = drawable.getSurfaceWidth();
    int h = drawable.getSurfaceHeight();
    if (w <= 0 || h <= 0) {
      return; // window not sized yet; nothing to render into
    }
    ensureOffscreenFbo(gl, w, h);
    if (offscreenFbo == 0) {
      return; // allocation failed; error already logged once
    }

    boolean rendered = renderFrame(gl, w, h);
    if (rendered) {
      maybeCaptureFrame(gl, w, h);
    }
    presentToWindow(gl, w, h);
  }

  /**
   * Renders one frame into {@code offscreenFbo} and reports whether a frame was
   * actually rendered (so the caller only captures when there is content).
   *
   * <p>When the video needs to be scaled to fit the window (its native size
   * differs from the surface size), mpv renders 1:1 into a native-sized
   * framebuffer ({@link #videoFbo}) and this panel takes over the scale with a
   * {@code GL_LINEAR} blit into the centered fit region. Rendering at scale 1.0
   * avoids a driver bug (seen on some Mesa/SVGA3D GPUs) that corrupts an
   * upscaled frame rendered straight into the offscreen framebuffer; the blit
   * itself is unaffected by that bug. When no scaling is needed (no video yet,
   * or the video already matches the window) mpv renders straight into
   * {@code offscreenFbo}, exactly as before this fix.</p>
   *
   * <p>Both the window fit region and the blit source are computed from the
   * <em>aspect-corrected display size</em> ({@link MpvPlayer#getDisplaySize()},
   * e.g. 1024x576 for a 720x576 16:9 anamorphic frame), not from the native
   * size -- that reproduces mpv's own internal letterbox/pillarbox decision.
   * mpv already applies the pixel-aspect correction inside the native FBO,
   * fitting the (display-sized) frame into it and padding the rest with black
   * bars; so the actual image only occupies a sub-region of the FBO when the
   * display aspect differs from the native one. The blit therefore copies only
   * that content sub-region, not the whole FBO -- stretching the whole FBO would
   * scale those internal bars along with the frame and distort it (e.g. an
   * anamorphic 720x576 16:9 frame would come out 2.5:1). For square-pixel
   * content the display size equals the native size, the content sub-region is
   * the entire FBO, and the blit is unchanged.</p>
   *
   * @param gl the current GL context of the canvas
   * @param w the surface width in pixels
   * @param h the surface height in pixels
   * @return whether a frame was rendered into {@code offscreenFbo}
   */
  private boolean renderFrame(GL3 gl, int w, int h) {
    MpvPlayer.VideoSize video = player.getVideoSize();
    if (video == null || !video.valid() || (video.width() == w && video.height() == h)) {
      if (!player.isRenderCtxReady()) {
        return false;
      }
      player.onGlDisplay(offscreenFbo, w, h);
      return true;
    }
    if (!player.isRenderCtxReady()) {
      return false;
    }
    int vw = video.width();
    int vh = video.height();
    MpvPlayer.VideoSize display = player.getDisplaySize();
    if (display == null || !display.valid()) {
      display = video; // not available (e.g. no aspect metadata): fit by native size
    }
    ensureVideoFbo(gl, vw, vh);
    if (videoFbo == 0) {
      return false; // allocation failed; error already logged once
    }
    // Clear the window buffer first so the pillarbox/letterbox bars are black.
    gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, offscreenFbo);
    gl.glClear(GL.GL_COLOR_BUFFER_BIT);
    player.onGlDisplay(videoFbo, vw, vh);
    // mpv fits the (aspect-corrected) frame inside the native FBO, so for
    // anamorphic content only a sub-region of it holds the image (the rest is
    // letterbox/pillarbox padding). Copy that content region, not the whole FBO.
    FitRegion content = fitRegion(vw, vh, display.width(), display.height());
    FitRegion region = fitRegion(w, h, display.width(), display.height());
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, videoFbo);
    gl.glBindFramebuffer(GL.GL_DRAW_FRAMEBUFFER, offscreenFbo);
    gl.glBlitFramebuffer(
        content.x(), content.y(), content.x() + content.width(), content.y() + content.height(),
        region.x(), region.y(), region.x() + region.width(), region.y() + region.height(),
        GL.GL_COLOR_BUFFER_BIT, GL.GL_LINEAR);
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, 0);
    gl.glBindFramebuffer(GL.GL_DRAW_FRAMEBUFFER, 0);
    return true;
  }

  /**
   * Copies the final frame (already in {@code offscreenFbo}, scaled and
   * pillarboxed if needed) into the window's default framebuffer. Only the
   * color buffer is blitted -- the window's default framebuffer may have no
   * depth/stencil attachments, which a depth-inclusive blit would reject.
   *
   * @param gl the current GL context of the canvas
   * @param w the surface width in pixels
   * @param h the surface height in pixels
   */
  private void presentToWindow(GL3 gl, int w, int h) {
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, offscreenFbo);
    gl.glBindFramebuffer(GL.GL_DRAW_FRAMEBUFFER, 0);
    gl.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, 0);
    // The blit into the window's default framebuffer can leave a pending
    // GL error (e.g. on the first frame, before the window backbuffer is
    // fully allocated). mpv only drains its errors after its own texture
    // operations, so a blit error would surface there with a misleading
    // "after creating texture" log line; consume it here instead.
    if (gl.glGetError() != GL.GL_NO_ERROR) {
      log.debug("Drained a benign GL error after blitting into the window");
    }
  }

  /**
   * Computes the centered, aspect-preserving region of a {@code windowW x
   * windowH} surface into which a {@code videoW x videoH} frame is scaled
   * (leaving pillarbox/letterbox bars). This is the inverse of the blit source
   * in {@link #renderFrame(GL3, int, int)}.
   *
   * @param windowW the surface width in pixels
   * @param windowH the surface height in pixels
   * @param videoW the video frame width in pixels
   * @param videoH the video frame height in pixels
   * @return the fit region in surface coordinates
   */
  static FitRegion fitRegion(int windowW, int windowH, int videoW, int videoH) {
    double windowAspect = (double) windowW / windowH;
    double videoAspect = (double) videoW / videoH;
    int fitW;
    int fitH;
    if (windowAspect < videoAspect) {
      fitW = windowW;
      fitH = (int) Math.round(windowW / videoAspect);
    } else {
      fitH = windowH;
      fitW = (int) Math.round(windowH * videoAspect);
    }
    int x = (windowW - fitW) / 2;
    int y = (windowH - fitH) / 2;
    return new FitRegion(x, y, fitW, fitH);
  }

  /**
   * The centered, aspect-preserving region a frame is scaled into, in surface
   * (top-left origin) pixel coordinates.
   *
   * @param x the left edge of the region
   * @param y the top edge of the region
   * @param width the region width
   * @param height the region height
   */
  record FitRegion(int x, int y, int width, int height) {}

  /**
   * Requests a one-shot capture of the next frame this panel renders. When the
   * next frame is rendered into the offscreen framebuffer, its pixels are read
   * back into a {@link BufferedImage} and passed to {@code consumer} (on the
   * owning GL thread). The request fires exactly once; a second call before it
   * is consumed replaces the pending consumer. The image has its top-left
   * corner at (0, 0) in the image's own coordinate system -- i.e. it is the
   * *unflipped* framebuffer, the same way mpv fills it.
   *
   * <p>Intended for diagnostics (e.g. verifying that the pipeline actually
   * renders the expected content without a screen capture); not a general
   * recording facility.</p>
   *
   * @param consumer receives the captured frame, on the GL thread
   */
  public void requestFrameCapture(Consumer<BufferedImage> consumer) {
    this.frameCapture.set(consumer);
  }

  /**
   * Reads the just-rendered frame back from the offscreen framebuffer and hands
   * it to the pending capture consumer, if any. No-op when no capture was
   * requested. Runs on the GL thread, called from {@link #glDisplay(GLAutoDrawable)}
   * immediately after the mpv frame is rendered.
   *
   * @param gl the current GL context of the canvas
   * @param width the framebuffer width in pixels
   * @param height the framebuffer height in pixels
   */
  private void maybeCaptureFrame(GL3 gl, int width, int height) {
    // Claim the request atomically so only one render pass captures it.
    Consumer<BufferedImage> consumer = this.frameCapture.getAndSet(null);
    if (consumer == null) {
      return;
    }
    ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, offscreenFbo);
    gl.glReadPixels(0, 0, width, height, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixels);
    gl.glBindFramebuffer(GL.GL_READ_FRAMEBUFFER, 0);
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    for (int y = 0; y < height; y++) {
      int row = (height - 1 - y) * width; // flip Y so the image reads top-down
      for (int x = 0; x < width; x++) {
        int r = pixels.get(row * 4 + x * 4) & 0xff;
        int g = pixels.get(row * 4 + x * 4 + 1) & 0xff;
        int b = pixels.get(row * 4 + x * 4 + 2) & 0xff;
        image.setRGB(x, y, (r << 16) | (g << 8) | b);
      }
    }
    consumer.accept(image);
  }

  /**
   * Selects the OpenGL profile the canvas is created with: the highest
   * available <b>core</b> profile (4.x, then 3.x). libmpv's render API needs a
   * 3.0+ context, and requesting a core profile is what makes macOS expose its
   * real (3.x/4.x) capability -- the JOGL default (compatibility) profile
   * negotiates a legacy 2.1 context on macOS even on capable GPUs.
   *
   * <p>If neither core profile is available (e.g. a virtual machine whose
   * driver only provides a 2.x compatibility context) the method falls back to
   * JOGL's default profile, so a canvas can still be created; the resulting
   * {@code < 3.0} context is then reported by the {@code init} callback.</p>
   *
   * @return the profile to create the canvas with
   */
  static GLProfile preferredProfile() {
    for (String core : new String[] {GLProfile.GL4, GLProfile.GL3}) {
      if (GLProfile.isAvailable(core)) {
        return GLProfile.get(core);
      }
    }
    return GLProfile.getDefault();
  }

  /**
   * Creates (or resizes) the offscreen framebuffer mpv renders into. mpv is
   * not rendered directly into the window's default framebuffer (FBO 0): on
   * macOS a draw into the window backbuffer fails with
   * {@code GL_INVALID_FRAMEBUFFER_OPERATION} even though FBO 0 reports
   * {@code GL_FRAMEBUFFER_COMPLETE}, while drawing into a normal framebuffer
   * object works. The frame is blitted into the window in {@code display()}.
   *
   * <p>Called on the GL thread from {@code display()}.</p>
   *
   * @param gl the current GL context of the canvas
   * @param width the desired width in pixels
   * @param height the desired height in pixels
   */
  void ensureOffscreenFbo(GL gl, int width, int height) {
    if (offscreenFbo != 0 && width == offscreenWidth && height == offscreenHeight) {
      return;
    }
    releaseOffscreenFbo(gl);
    if (width <= 0 || height <= 0) {
      return;
    }

    IntBuffer fboIds = IntBuffer.allocate(1);
    IntBuffer texIds = IntBuffer.allocate(1);
    gl.glGenFramebuffers(1, fboIds);
    int fbo = fboIds.get(0);
    gl.glGenTextures(1, texIds);
    int texture = texIds.get(0);

    gl.glBindTexture(GL.GL_TEXTURE_2D, texture);
    gl.glTexImage2D(
        GL.GL_TEXTURE_2D, 0, GL.GL_RGBA8, width, height, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null);
    gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST);
    gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST);
    gl.glBindTexture(GL.GL_TEXTURE_2D, 0);

    gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbo);
    gl.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, texture, 0);
    int status = gl.glCheckFramebufferStatus(GL.GL_FRAMEBUFFER);
    gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, 0);
    if (status != GL.GL_FRAMEBUFFER_COMPLETE) {
      gl.glDeleteFramebuffers(1, new int[] {fbo}, 0);
      gl.glDeleteTextures(1, new int[] {texture}, 0);
      fboAllocationFailed = true;
      log.error(
          "Could not create the offscreen render framebuffer (status 0x{}); "
              + "video will not render. Fallback: relaunch with --sw (software"
              + " rendering).",
          Integer.toHexString(status));
      return;
    }

    offscreenFbo = fbo;
    offscreenTexture = texture;
    offscreenWidth = width;
    offscreenHeight = height;
  }

  /**
   * Deletes the offscreen framebuffer and its color texture, if any. Called on
   * the GL thread from {@code display()} (on resize) and {@code dispose()}.
   *
   * @param gl the current GL context of the canvas
   */
  private void releaseOffscreenFbo(GL gl) {
    if (offscreenTexture != 0) {
      gl.glDeleteTextures(1, new int[] {offscreenTexture}, 0);
      offscreenTexture = 0;
    }
    if (offscreenFbo != 0) {
      gl.glDeleteFramebuffers(1, new int[] {offscreenFbo}, 0);
      offscreenFbo = 0;
    }
    offscreenWidth = 0;
    offscreenHeight = 0;
  }

  /**
   * Creates (or resizes) the native video-sized framebuffer mpv renders 1:1
   * into when the frame must be scaled to fit the window. It is a normal
   * RGBA8 framebuffer object, created the same way as {@link #offscreenFbo};
   * only its size follows the video, not the window. It is allocated on demand
   * (when scaling is first needed) and released when the window is torn down.
   *
   * <p>Called on the GL thread from {@code display()}.</p>
   *
   * @param gl the current GL context of the canvas
   * @param width the video frame width in pixels
   * @param height the video frame height in pixels
   */
  void ensureVideoFbo(GL gl, int width, int height) {
    if (videoFbo != 0 && width == videoWidth && height == videoHeight) {
      return;
    }
    releaseVideoFbo(gl);
    if (width <= 0 || height <= 0) {
      return;
    }

    IntBuffer fboIds = IntBuffer.allocate(1);
    IntBuffer texIds = IntBuffer.allocate(1);
    gl.glGenFramebuffers(1, fboIds);
    int fbo = fboIds.get(0);
    gl.glGenTextures(1, texIds);
    int texture = texIds.get(0);

    gl.glBindTexture(GL.GL_TEXTURE_2D, texture);
    gl.glTexImage2D(
        GL.GL_TEXTURE_2D, 0, GL.GL_RGBA8, width, height, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null);
    gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST);
    gl.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST);
    gl.glBindTexture(GL.GL_TEXTURE_2D, 0);

    gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbo);
    gl.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, texture, 0);
    int status = gl.glCheckFramebufferStatus(GL.GL_FRAMEBUFFER);
    gl.glBindFramebuffer(GL.GL_FRAMEBUFFER, 0);
    if (status != GL.GL_FRAMEBUFFER_COMPLETE) {
      gl.glDeleteFramebuffers(1, new int[] {fbo}, 0);
      gl.glDeleteTextures(1, new int[] {texture}, 0);
      fboAllocationFailed = true;
      log.error(
          "Could not create the native video render framebuffer (status 0x{}); "
              + "video will not render. Fallback: relaunch with --sw (software"
              + " rendering).",
          Integer.toHexString(status));
      return;
    }

    videoFbo = fbo;
    videoTexture = texture;
    videoWidth = width;
    videoHeight = height;
  }

  /**
   * Deletes the native video-sized framebuffer and its color texture, if any.
   * Called on the GL thread from {@code display()} (when the video size
   * changes) and {@code dispose()}.
   *
   * @param gl the current GL context of the canvas
   */
  private void releaseVideoFbo(GL gl) {
    if (videoTexture != 0) {
      gl.glDeleteTextures(1, new int[] {videoTexture}, 0);
      videoTexture = 0;
    }
    if (videoFbo != 0) {
      gl.glDeleteFramebuffers(1, new int[] {videoFbo}, 0);
      videoFbo = 0;
    }
    videoWidth = 0;
    videoHeight = 0;
  }

  /**
   * Parses the major OpenGL version from a {@code GL_VERSION} string such as
   * {@code "2.1 ATI-4.14.4"}. A missing or unparseable value yields {@code 0}
   * so callers treat it as "too old".
   *
   * @param version the value of {@code GL_VERSION} (may be {@code null})
   * @return the major version, or {@code 0} if it cannot be determined
   */
  static int glMajorVersion(String version) {
    if (version == null) {
      return 0;
    }
    int dot = version.indexOf('.');
    int end = dot < 0 ? version.length() : dot;
    for (int i = 0; i < end; i++) {
      char c = version.charAt(i);
      if (c < '0' || c > '9') {
        return 0;
      }
    }
    try {
      return Integer.parseInt(version.substring(0, end));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /**
   * Stops the redraw timer and removes the canvas. The GL {@code dispose()}
   * callback releases the mpv render context on the owning GL thread.
   * Idempotent.
   *
   * <p>Call this before {@link MpvPlayer#close()} so the render context is
   * released while the mpv handle is still alive. It is also invoked
   * automatically when the panel is removed from a container (see
   * {@link #removeNotify()}).</p>
   */
  public void stop() {
    if (redrawTimer != null) {
      redrawTimer.stop();
      redrawTimer = null;
    }
    if (canvas != null) {
      remove(canvas);
      canvas = null;
    }
  }

  /**
   * Tears the panel down when it is removed from a container, so closing the
   * owning window (which removes the panel as part of the frame teardown)
   * releases the mpv render context on the GL thread before the caller
   * destroys the mpv handle in {@link MpvPlayer#close()}. Without this, an
   * application that closes the player without calling {@link #stop()} first
   * would leave the render context attached to a handle that gets destroyed
   * while the GL thread still references it.
   */
  @Override
  public void removeNotify() {
    super.removeNotify();
    stop();
  }
}