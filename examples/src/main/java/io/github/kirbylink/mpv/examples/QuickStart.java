package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvConfig;
import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
import io.github.kirbylink.mpv.swing.MpvSwImagePanel;
import java.util.List;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal quick start for jlibmpv: loads a media file passed as the first
 * command line argument and plays it in a small Swing window.
 *
* <p>Usage (the {@code ...} in {@code -cp ...} stands for the classpath with the
 * jlibmpv jars and their dependencies, e.g. as resolved by
 * {@code mvn dependency:build-classpath}):</p>
 * <pre>{@code
 *   # on a machine with libmpv installed (e.g. `apt install libmpv1`)
 *   java -cp ... io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
 *
 *   # software rendering (no GPU required; uses the SW render API)
 *   java -cp ... io.github.kirbylink.mpv.examples.QuickStart --sw /path/to/video.mp4
 *
 *   # or point at an explicit library location
 *   java -Dmpv.libmpv.path=/path/to/libmpv.so \
 *        -cp ... io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
 * }</pre>
 *
 * <p>Alternatively, run straight from the jlibmpv checkout with Maven.
 * From the repository root, install the modules once (and again after
 * changing jlibmpv code), then run:</p>
 * <pre>{@code
 *   mvn -q install -DskipTests
 * }</pre>
 * <pre>{@code
 *   # on a machine with libmpv installed (e.g. `apt install libmpv1`)
 *   mvn -q exec:java -pl examples \
 *       -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
 *       -Dexec.args="/path/to/video.mp4"
 *
 *   # software rendering (no GPU required; uses the SW render API)
 *   mvn -q exec:java -pl examples \
 *       -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
 *       -Dexec.args="--sw /path/to/video.mp4"
 *
 *   # or point at an explicit library location
 *   mvn -q exec:java -pl examples \
 *       -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
 *       -Dexec.args="/path/to/video.mp4" \
 *       -Dmpv.libmpv.path=/path/to/libmpv.so
 * }</pre>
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
    player.initialize();
    player.loadFile(mediaFile);
    player.addTimeListener(
        seconds -> log.info("time: {}s", Math.round(seconds * 100) / 100.0));

    javax.swing.JPanel panel =
        software ? new MpvSwImagePanel(player) : new MpvRenderPanel(player);
    if (panel instanceof MpvSwImagePanel swPanel) {
      swPanel.start();
    } else if (panel instanceof MpvRenderPanel glPanel) {
      glPanel.start();
    }

    JFrame frame = new JFrame("jlibmpv quick start" + (software ? " (software)" : ""));
    frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    frame.add(panel);
    frame.setSize(960, 540);
    frame.setLocationRelativeTo(null);
    frame.setVisible(true);

    frame.addWindowListener(
        new java.awt.event.WindowAdapter() {
          @Override
          public void windowClosed(java.awt.event.WindowEvent e) {
            player.close();
            System.exit(0);
          }
        });
  }
}