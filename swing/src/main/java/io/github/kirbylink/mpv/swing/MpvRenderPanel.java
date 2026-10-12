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
import java.nio.IntBuffer;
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
 * {@code display()}, and released inside {@code dispose()} — always on the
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
 * {@link MpvPlayer#loadFile(String)} on the EDT (or a worker thread), then add
 * this panel to a visible container. The GL {@code init()} callback fires as
 * soon as the canvas is realized, and the deferred loadfile is issued there.</p>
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
  // Offscreen FBO mpv renders into; display() blits it into the window.
  // Native objects are only touched on the GL thread (see ensureOffscreenFbo).
  private int offscreenFbo = 0;
  private int offscreenTexture = 0;
  private int offscreenWidth = 0;
  private int offscreenHeight = 0;
  private boolean fboAllocationFailed = false;
  // Set on the GL thread once a startup failure has been reported. The
  // redraw timer can still fire display() until the handler (which may stop
  // the application) actually runs; this flag keeps those late frames from
  // calling into GL with an under-featured context (which would throw).
  private volatile boolean startupFailed = false;
  // Policy to apply when the video pipeline could not be started. Deliberately
  // a library-neutral seam: the panel only reports the failure, and the
  // application decides what to do (show a dialog, fall back to software
  // rendering, or — for a standalone process — exit). No handler means
  // "log and stay up", because a library must never terminate its host app.
  // Transient like the player: a serialization round trip would not restore a
  // meaningful handler, so it is not part of the panel's persistent state.
  private transient StartupFailureHandler startupFailureHandler;

  /**
   * Creates a render panel for the given player. The panel is a container
   * (BorderLayout) that will hold the GL canvas.
   *
   * @param player the in-process mpv player whose render context this panel will host
   */
  public MpvRenderPanel(MpvPlayer player) {
    this.player = player;
    setLayout(new BorderLayout());
  }

  /**
   * Creates the GL canvas and starts the redraw timer. Called lazily from the
   * EDT; creating the canvas before the player is initialized is fine — the
   * mpv render context is created in the GL {@code init()} callback, which
   * happens after the canvas is realized.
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
   * — this class deliberately decides nothing about shutting the application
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
   * thread — freeing the render context from any other thread corrupts the GL
   * state.
   *
   * @param drawable the canvas whose context is about to be destroyed
   */
  void glDispose(GLAutoDrawable drawable) {
    releaseOffscreenFbo(drawable.getGL());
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
    if (player.isRenderCtxReady()) {
      player.onGlDisplay(offscreenFbo, w, h);
    }
    // Present: copy the rendered frame into the window. Only the color
    // buffer is blitted — the window's default framebuffer may have no
    // depth/stencil attachments, which a depth-inclusive blit would
    // reject.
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
   * Selects the OpenGL profile the canvas is created with: the highest
   * available <b>core</b> profile (4.x, then 3.x). libmpv's render API needs a
   * 3.0+ context, and requesting a core profile is what makes macOS expose its
   * real (3.x/4.x) capability — the JOGL default (compatibility) profile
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