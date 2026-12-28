package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvConfig;
import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.GlStartupHint;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
import io.github.kirbylink.mpv.swing.MpvSwImagePanel;
import java.awt.BorderLayout;
import java.util.List;
import javax.swing.AbstractAction;
import javax.swing.ActionMap;
import javax.swing.InputMap;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Interactive example for jlibmpv: plays a media file and maps the common
 * player operations (play/pause, seek, frame step) onto keyboard keys, so it
 * doubles as a living API reference.
 *
 * <p>Usage:</p>
 *
 * <pre>{@code
 * InteractivePlayer [--sw] /path/to/video.mp4
 * }</pre>
 *
 * <p>Keys (Windows-style key names):</p>
 *
 * <ul>
* <li>Space -- {@link MpvPlayer#togglePlay()}</li>
   *   <li>Left / Right -- {@link MpvPlayer#seekRelative(double)} by 10 s</li>
   *   <li>Up / Down -- {@link MpvPlayer#seekKeyframeBackward()} /
   *       {@link MpvPlayer#seekKeyframeForward()}</li>
   *   <li>, / . -- {@link MpvPlayer#frameBackStep()} / {@link MpvPlayer#frameStep()}
   *   <li>Q -- stop and exit ({@link MpvPlayer#close()})
   * </ul>
   *
   * <p>All keys are arrow, space and letter keys that sit on the same
   * physical keys of QWERTY, QWERTZ and AZERTY layouts, so the bindings
   * work without re-mapping on international keyboards. The frame-step
   * keys use {@code COMMA}/{@code PERIOD}, which are unshifted on both
   * layouts.</p>
 *
 * <p>The status bar at the bottom is fed by the player's
 * {@link MpvPlayer.TimeListener time}, {@link MpvPlayer.DurationListener
 * duration} and {@link MpvPlayer.FramerateListener framerate} listeners.</p>
 */
public final class InteractivePlayer {

  private static final Logger log = LoggerFactory.getLogger(InteractivePlayer.class);

  private InteractivePlayer() {
  }

  /**
   * Launches the interactive player for the file given as argument.
   *
   * @param args the media file path, optionally preceded by {@code --sw} to use
   *     the software render API (OpenGL is the default)
   */
  public static void main(String[] args) {
    boolean software = false;
    String mediaFile = null;
    for (String arg : args) {
      if ("--sw".equals(arg)) {
        software = true;
      } else if (mediaFile == null) {
        mediaFile = arg;
      }
    }
    if (mediaFile == null) {
      log.error("usage: InteractivePlayer [--sw] <media-file>");
      System.exit(2);
      return;
    }
    final boolean useSoftware = software;
    final String file = mediaFile;
    SwingUtilities.invokeLater(() -> launch(file, useSoftware));
  }

  private static void launch(String mediaFile, boolean software) {
    MpvConfig config = new MpvConfig();
    if (software) {
      config.renderApi(MpvConfig.RenderApi.SOFTWARE);
    }
    List<MpvLibraryLocator> locators =
        List.of(new SystemPropertyLocator(), new OsDefaultLocator());
    MpvPlayer player = MpvPlayer.create(locators, config);
    player.setStartPaused(false);
    player.initialize();
    player.loadFile(mediaFile);

    JPanel videoPanel =
        software ? new MpvSwImagePanel(player) : new MpvRenderPanel(player);
    if (videoPanel instanceof MpvSwImagePanel swPanel) {
      swPanel.start();
    } else if (videoPanel instanceof MpvRenderPanel glPanel) {
      // Standalone example: the player is the whole application, so a GL
      // pipeline that could not be started ends the process. An embedding
      // application would show a message instead and stay up.
      glPanel.setStartupFailureHandler(
          () -> {
            glPanel.stop();
            player.close();
            System.exit(1);
          });
      glPanel.start();
    }

    JLabel status = new JLabel(" ");
    status.setBorder(javax.swing.BorderFactory.createEmptyBorder(4, 8, 4, 8));
    double[] duration = {0.0};
    double[] fps = {0.0};
    player.addTimeListener(
        seconds ->
            status.setText(
                formatTime(seconds)
                    + (duration[0] > 0 ? " / " + formatTime(duration[0]) : "")
                    + (fps[0] > 0 ? "  |  " + String.format("%.1f fps", fps[0]) : "")));
    player.addDurationListener(seconds -> duration[0] = seconds);
    player.addFramerateListener(f -> fps[0] = f);

    JFrame frame =
        new JFrame("jlibmpv interactive player" + (software ? " (software)" : ""));
    frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    frame.setLayout(new BorderLayout());
    frame.add(videoPanel, BorderLayout.CENTER);
    frame.add(status, BorderLayout.SOUTH);
    frame.setSize(1024, 640);
    frame.setLocationRelativeTo(null);
    installKeyBindings(frame, player, videoPanel);
    try {
      frame.setVisible(true);
    } catch (RuntimeException e) {
      abortStartup(e, videoPanel, player);
      return;
    }

    frame.addWindowListener(
        new java.awt.event.WindowAdapter() {
          @Override
          public void windowClosed(java.awt.event.WindowEvent e) {
            stopAndExit(videoPanel, player);
          }
        });
  }

  /**
   * Reacts to the video window failing to open (typically an OpenGL
   * GraphicsConfiguration the JVM cannot create). Logs the failure plus a
   * platform-specific hint, stops the render panel, closes the player and exits
   * with a non-zero code instead of leaving a half-realized window.
   *
   * @param failure the exception thrown while showing the frame
   * @param panel the render panel to stop
   * @param player the player to close
   */
  private static void abortStartup(RuntimeException failure, JPanel panel, MpvPlayer player) {
    log.error("Could not open the video window: {}", failure.getMessage());
    String hint = GlStartupHint.hintFor(failure);
    if (!hint.isEmpty()) {
      log.error(hint);
    }
    stopPanel(panel);
    player.close();
    System.exit(1);
  }

  /**
   * Stops the render panel (releasing its GL render context on the owning
   * thread) and then closes the player, matching the ordering the README
   * prescribes, before exiting the JVM.
   *
   * @param panel the video panel to stop (software or OpenGL)
   * @param player the player to close
   */
  private static void stopAndExit(JPanel panel, MpvPlayer player) {
    stopPanel(panel);
    player.close();
    System.exit(0);
  }

  /**
   * Stops the render panel (software or OpenGL), whichever was created.
   *
   * @param panel the panel to stop, or null to be a no-op
   */
  private static void stopPanel(JPanel panel) {
    if (panel instanceof MpvSwImagePanel swPanel) {
      swPanel.stop();
    } else if (panel instanceof MpvRenderPanel glPanel) {
      glPanel.stop();
    }
  }

  private static void installKeyBindings(JFrame frame, MpvPlayer player, JPanel videoPanel) {
    // WHEN_IN_FOCUSED_WINDOW bindings are installed on the content pane; the
    // condition covers the whole window.
    JComponent root = (JComponent) frame.getContentPane();
    InputMap im = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
    ActionMap am = root.getActionMap();
    bind(im, am, "SPACE", "toggle", player::togglePlay);
    bind(im, am, "LEFT", "seek-back", () -> player.seekRelative(-10));
    bind(im, am, "RIGHT", "seek-forward", () -> player.seekRelative(10));
    bind(im, am, "UP", "keyframe-back", player::seekKeyframeBackward);
    bind(im, am, "DOWN", "keyframe-forward", player::seekKeyframeForward);
    bind(im, am, "COMMA", "frame-back", player::frameBackStep);
    bind(im, am, "PERIOD", "frame-forward", player::frameStep);
    bind(im, am, "Q", "quit", () -> stopAndExit(videoPanel, player));
  }

  private static void bind(InputMap im, ActionMap am, String key, String name, Runnable action) {
    im.put(KeyStroke.getKeyStroke(key), name);
    am.put(
        name,
        new AbstractAction() {
          @Override
          public void actionPerformed(java.awt.event.ActionEvent e) {
            action.run();
          }
        });
  }

  private static String formatTime(double seconds) {
    long s = (long) Math.max(0, seconds);
    return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
  }
}