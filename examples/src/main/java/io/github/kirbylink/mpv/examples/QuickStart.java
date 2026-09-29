package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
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
 * <p>Usage:</p>
 * <pre>{@code
 *   # on a machine with libmpv installed (e.g. `apt install libmpv1`)
 *   java -cp ... io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
 *
 *   # or point at an explicit library location
 *   java -Dmpv.libmpv.path=/path/to/libmpv.so \
 *        -cp ... io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
 * }</pre>
 */
public final class QuickStart {

  private static final Logger log = LoggerFactory.getLogger(QuickStart.class);

  private QuickStart() {
  }

  /**
   * Launches the player in a Swing window for the file given as argument.
   *
   * @param args first argument is the path of the media file to play
   */
  public static void main(String[] args) {
    if (args.length < 1) {
      log.error("usage: QuickStart <media-file>");
      System.exit(2);
      return;
    }
    String mediaFile = args[0];
    SwingUtilities.invokeLater(() -> launch(mediaFile));
  }

  private static void launch(String mediaFile) {
    List<MpvLibraryLocator> locators =
        List.of(new SystemPropertyLocator(), new OsDefaultLocator());
    MpvPlayer player = MpvPlayer.create(locators);
    player.initialize();
    player.loadFile(mediaFile);
    player.addTimeListener(
        seconds -> log.info("time: {}s", Math.round(seconds * 100) / 100.0));

    MpvRenderPanel panel = new MpvRenderPanel(player);
    panel.start();

    JFrame frame = new JFrame("jlibmpv quick start");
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