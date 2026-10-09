package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvConfig;
import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.GlStartupHint;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
import io.github.kirbylink.mpv.swing.MpvSwImagePanel;
import java.util.List;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal quick start for jlibmpv: loads a media file passed as the first
 * command line argument and plays it in a small Swing window.
 *
 * <p>Usage:</p>
 * <pre>{@code
 *   QuickStart [--sw] /path/to/video.mp4
 * }</pre>
 *
 * <p>The {@code --sw} flag selects the software render API (no GPU
 * required); the OpenGL path is the default. See
 * {@code examples/README.md} for the full startup guide (Maven and
 * {@code java -cp} variants, libmpv lookup, troubleshooting).</p>
 *
 */
public final class QuickStart {

  private static final Logger log = LoggerFactory.getLogger(QuickStart.class);

  private QuickStart() {
  }

  /**
   * Launches the player in a Swing window for the file given as argument.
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
      log.error("usage: QuickStart [--sw] <media-file>");
      System.exit(2);
      return;
    }
    final boolean useSoftware = software;
    final String file = mediaFile;
    SwingUtilities.invokeLater(() -> launch(file, useSoftware));
  }

  private static void launch(String mediaFile, boolean software) {
    List<MpvLibraryLocator> locators =
        List.of(new SystemPropertyLocator(), new OsDefaultLocator());
    MpvConfig config = new MpvConfig();
    if (software) {
      config.renderApi(MpvConfig.RenderApi.SOFTWARE);
    }
    MpvPlayer player = MpvPlayer.create(locators, config);
    player.setStartPaused(false);
    player.initialize();
    player.loadFile(mediaFile);
    player.addTimeListener(
        seconds -> log.info("time: {}s", Math.round(seconds * 100) / 100.0));

    JPanel panel = software ? new MpvSwImagePanel(player) : new MpvRenderPanel(player);
    if (panel instanceof MpvSwImagePanel swPanel) {
      swPanel.start();
    } else if (panel instanceof MpvRenderPanel glPanel) {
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

    JFrame frame = new JFrame("jlibmpv quick start" + (software ? " (software)" : ""));
    frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    frame.add(panel);
    frame.setSize(960, 540);
    frame.setLocationRelativeTo(null);
    try {
      frame.setVisible(true);
    } catch (RuntimeException e) {
      abortStartup(e, panel, player);
      return;
    }

    frame.addWindowListener(
        new java.awt.event.WindowAdapter() {
          @Override
          public void windowClosed(java.awt.event.WindowEvent e) {
            stopPanel(panel);
            player.close();
            System.exit(0);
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
}