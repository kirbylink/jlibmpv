package io.github.kirbylink.mpv.swing;

import com.jogamp.opengl.GL;
import com.jogamp.opengl.GL2;
import com.jogamp.opengl.GLAutoDrawable;
import com.jogamp.opengl.GLCapabilities;
import com.jogamp.opengl.GLEventListener;
import com.jogamp.opengl.GLProfile;
import com.jogamp.opengl.awt.GLCanvas;
import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.BorderLayout;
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
 * <p>Typical usage: call {@link MpvPlayer#initialize()} and
 * {@link MpvPlayer#loadFile(String)} on the EDT (or a worker thread), then add
 * this panel to a visible container. The GL {@code init()} callback fires as
 * soon as the canvas is realized, and the deferred loadfile is issued there.</p>
 */
@Slf4j
public class MpvRenderPanel extends JPanel {

  private static final int REDRAW_MS = 16;

  private final transient MpvPlayer player;
  private GLCanvas canvas;
  private Timer redrawTimer;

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
    GLProfile profile = GLProfile.getDefault();
    GLCapabilities caps = new GLCapabilities(profile);
    canvas = new GLCanvas(caps);
    canvas.addGLEventListener(new GLEventListener() {
      @Override
      public void init(GLAutoDrawable drawable) {
        GL2 gl = drawable.getGL().getGL2();
        log.debug("GL context: {} | {}", gl.glGetString(GL.GL_VERSION),
            gl.glGetString(GL.GL_RENDERER));
        gl.glClearColor(0f, 0f, 0f, 1f);
        player.onGlInit();
      }

      @Override
      public void dispose(GLAutoDrawable drawable) {
        // Native teardown runs HERE, on the GL thread (the render context's
        // owner). Freeing the render context from any other thread corrupts
        // the GL state.
        player.onGlDispose();
      }

      @Override
      public void display(GLAutoDrawable drawable) {
        if (player.isRenderCtxReady()) {
          player.onGlDisplay(canvas.getWidth(), canvas.getHeight());
        }
      }

      @Override
      public void reshape(GLAutoDrawable drawable, int x, int y, int w, int h) {
        // Nothing to do: display() always reads the current canvas size.
      }
    });
    add(canvas, BorderLayout.CENTER);
    redrawTimer = new Timer(REDRAW_MS, e -> canvas.display());
    redrawTimer.start();
  }

  /**
   * Stops the redraw timer and removes the canvas. The GL {@code dispose()}
   * callback releases the mpv render context on the owning GL thread.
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
}