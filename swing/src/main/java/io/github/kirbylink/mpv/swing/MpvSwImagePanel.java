package io.github.kirbylink.mpv.swing;

import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.Color;
import java.awt.Graphics;
import java.awt.image.BufferedImage;
import javax.swing.JPanel;
import javax.swing.Timer;

/**
 * Swing panel that displays the frames of a player using the software render
 * API ({@link io.github.kirbylink.mpv.MpvConfig.RenderApi#SOFTWARE}).
 *
 * <p>Software rendering is push-based: the player's own render thread decodes
 * paced frames into a CPU pixel buffer and exposes them via
 * {@link MpvPlayer#getSwFrame()}. This panel therefore needs no canvas and no
 * GL thread; a lightweight {@link Timer} simply asks the player for the latest
 * frame and repaints at ~60 fps. This is the Java2D counterpart of
 * {@link MpvRenderPanel} and works without any GPU support.</p>
 *
 * <p>Typical usage: create the player with the software render API, call
 * {@link MpvPlayer#initialize()} and {@link MpvPlayer#loadFile(String)}, then
 * add this panel to a visible container and call {@link #start()}.</p>
 */
public class MpvSwImagePanel extends JPanel {

  private static final int REFRESH_MS = 16;

  private final transient MpvPlayer player;
  private Timer refreshTimer;

  /**
   * Creates an image panel for the given software-rendering player.
   *
   * @param player the in-process mpv player configured with the software render API
   */
  public MpvSwImagePanel(MpvPlayer player) {
    this.player = player;
  }

  /**
   * Starts the refresh timer. Idempotent.
   */
  public void start() {
    if (refreshTimer != null) {
      return;
    }
    refreshTimer = new Timer(REFRESH_MS, e -> paintLatestFrame());
    refreshTimer.start();
  }

  /**
   * Stops the refresh timer. Idempotent.
   */
  public void stop() {
    if (refreshTimer != null) {
      refreshTimer.stop();
      refreshTimer = null;
    }
  }

  private void paintLatestFrame() {
    if (player.getSwFrame() != null) {
      repaint();
    }
  }

  @Override
  protected void paintComponent(Graphics g) {
    super.paintComponent(g);
    BufferedImage img = player.getSwFrame();
    int w = getWidth();
    int h = getHeight();
    g.setColor(Color.BLACK);
    g.fillRect(0, 0, w, h);
    if (img == null) {
      return;
    }
    // center-fit
    double sx = Math.min((double) w / img.getWidth(), (double) h / img.getHeight());
    int vw = Math.max(1, (int) (img.getWidth() * sx));
    int vh = Math.max(1, (int) (img.getHeight() * sx));
    int x = (w - vw) / 2;
    int y = (h - vh) / 2;
    g.drawImage(img, x, y, vw, vh, null);
  }
}