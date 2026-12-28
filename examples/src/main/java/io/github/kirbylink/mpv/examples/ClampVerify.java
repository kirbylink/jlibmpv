package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvConfig;
import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.swing.JFrame;
import javax.swing.WindowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-test (diagnostic) of the jlibmpv OpenGL render pipeline. This is not a
 * reference example like {@link QuickStart} or {@link InteractivePlayer} but a
 * one-shot health check: run it to answer "does the GL pipeline render
 * correctly on this machine".
 *
 * <p>Renders a ramp of eight vertical full-height luma bands through the normal
 * OpenGL path, captures one frame <em>in-process</em> from the panel's offscreen
 * framebuffer (no screen capture, no timing race), compares each band's
 * brightness against the source, and writes the captured frame to a PNG for
 * review. It exits by itself with a machine-readable code.</p>
 *
 * <p>With no image argument a standard band ramp is generated in memory
 * (720x576, luma 0/16/64/128/192/235/255/80), so the check runs with a single
 * command and no fixture file. Passing an image instead verifies that specific
 * file. The point is to answer "does the GL pipeline render correctly on this
 * machine" (not black, not clamped, not scrambled) in one shot -- e.g. for a
 * fresh setup, a "video looks wrong" report, or a regression check.</p>
 *
 * <p>Usage:</p>
 * <pre>{@code
 *   ClampVerify [--evidence out.png] [<test-image>]
 * }</pre>
 *
 * <p>Exit codes: 0 = no clamp (bright bands rendered bright), 1 = clamp
 * reproduced, 2 = usage / setup error, 3 = no frame rendered in time.</p>
 */
public final class ClampVerify {

  private static final Logger log = LoggerFactory.getLogger(ClampVerify.class);
  private static final int CAPTURE_TIMEOUT_S = 30;
  // After the first frame, wait this long so the captured frame is the decoded
  // image, not an initial cleared/black frame while mpv settles.
  private static final int SETTLE_MS = 400;
  private static final int BANDS = 8;
  // The luma of each of the eight generated bands. The values straddle the
  // classic clamp threshold (everything >= 128 is the region a broken GL path
  // folds down); 80 is a sub-threshold control.
  private static final int[] BAND_LUMA = {0, 16, 64, 128, 192, 235, 255, 80};
  private static final int GENERATED_W = 720;
  private static final int GENERATED_H = 576;
  // A bright source band (luma >= 128) that renders at least this many luma
  // steps darker is counted as clamped. Generous against dither/scaling noise.
  private static final int CLAMP_DELTA = 24;

  private ClampVerify() {
  }

  /**
   * Runs the clamp verification. With no image argument a standard band ramp is
   * generated and verified; with an image argument that file is verified.
   *
   * @param args optionally {@code --evidence <out.png>} (where to write the
   *     captured frame; default {@code <base>-clamped.png}) and a test image
   *     path (default: a generated ramp)
   */
  public static void main(String[] args) {
    ParsedArgs parsed = parseArgs(args);
    Source source;
    try {
      source = resolveSource(parsed.image());
    } catch (IOException e) {
      log.error("Clamp verification failed: {}", e.getMessage(), e);
      System.exit(2);
      return;
    }
    try {
      int code = run(source.toLoad(), source.expected(), defaultEvidence(parsed, source));
      if (source.toCleanup() != null) {
        Files.deleteIfExists(source.toCleanup());
      }
      System.exit(code);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error("Clamp verification interrupted", e);
      System.exit(2);
    } catch (IOException e) {
      log.error("Clamp verification failed: {}", e.getMessage(), e);
      System.exit(2);
    }
  }

  /**
   * The resolved command line: an optional {@code --evidence} file and an
   * optional test image.
   */
  private record ParsedArgs(File evidence, File image) {}

  /**
   * The source to verify: the decoded image, the file the player loads, and --
   * for a generated ramp -- the temporary file to delete afterwards.
   */
  private record Source(BufferedImage expected, File toLoad, Path toCleanup) {}

  /**
   * Parses the command line. {@code --evidence <out.png>} is optional; the
   * first remaining argument is the test image (optional).
   *
   * @param args the raw arguments
   * @return the parsed evidence file and image
   */
  private static ParsedArgs parseArgs(String[] args) {
    File evidence = null;
    File image = null;
    int i = 0;
    while (i < args.length) {
      if ("--evidence".equals(args[i])) {
        if (i + 1 >= args.length) {
          usage();
        }
        evidence = new File(args[i + 1]);
        i += 2;
      } else if (image == null) {
        image = new File(args[i]);
        i++;
      } else {
        i++;
      }
    }
    return new ParsedArgs(evidence, image);
  }

  /**
   * Resolves the source to verify: the given image if present, otherwise a
   * generated band ramp written to a temporary file.
   *
   * @param image the test image file, or null for the generated default
   * @return the resolved source
   * @throws IOException if the given image is missing or unreadable, or the
   *     temporary ramp cannot be written
   */
  private static Source resolveSource(File image) throws IOException {
    if (image != null) {
      BufferedImage expected = ImageIO.read(image);
      if (expected == null) {
        log.error("Test image not found or unreadable: {}", image.getAbsolutePath());
        System.exit(2);
        return null;
      }
      return new Source(expected, image, null);
    }
    BufferedImage expected = generateBands();
    Path dir = createPrivateRampDir();
    Path ramp = Files.createTempFile(dir, "clamp-selftest-", ".png");
    ImageIO.write(expected, "png", ramp.toFile());
    log.info(
        "Generated band ramp {}x{} at {}",
        expected.getWidth(), expected.getHeight(), ramp.toAbsolutePath());
    return new Source(expected, ramp.toFile(), ramp);
  }

  /**
   * Returns the private per-user directory the generated ramp is written into,
   * creating it (owner-only on POSIX) if necessary. A dedicated directory under
   * the user's home is used instead of the system-wide public temp directory so
   * the generated file is never exposed to other users (java:S5443).
   *
   * @return the private ramp directory
   * @throws IOException if the directory cannot be created
   */
  private static Path createPrivateRampDir() throws IOException {
    Path dir = Path.of(System.getProperty("user.home"), ".jlibmpv", "clamp-selftest");
    Files.createDirectories(dir);
    applyOwnerOnlyPermissions(dir);
    return dir;
  }

  /**
   * Locks a directory down to owner-only on POSIX so it is not readable or
   * writable by other users. On non-POSIX filesystems the user's home is
   * already private to the current user, so nothing further is required.
   *
   * @param dir the directory to lock down
   * @throws IOException if the permissions cannot be applied
   */
  private static void applyOwnerOnlyPermissions(Path dir) throws IOException {
    try {
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    } catch (UnsupportedOperationException ignored) {
      // non-POSIX filesystem: user.home is already private to this user
    }
  }

  /**
   * The evidence file to write: the explicit {@code --evidence} argument, or a
   * default name derived from the source.
   *
   * @param parsed the parsed command line
   * @param source the resolved source
   * @return the evidence file to write
   */
  private static File defaultEvidence(ParsedArgs parsed, Source source) {
    if (parsed.evidence() != null) {
      return parsed.evidence();
    }
    String base = source.toCleanup() == null
        ? source.toLoad().getName().replaceFirst("\\.[^.]+$", "")
        : "clamp-selftest";
    return new File(base + "-clamped.png");
  }

  private static void usage() {
    log.error("usage: ClampVerify [--evidence out.png] [<test-image>]");
    System.exit(2);
  }

  /**
   * Builds the standard eight-band luma ramp in memory, each band a single
   * full-height solid colour.
   *
   * @return the generated ramp image
   */
  private static BufferedImage generateBands() {
    int w = GENERATED_W;
    int h = GENERATED_H;
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    int bandW = w / BAND_LUMA.length;
    for (int b = 0; b < BAND_LUMA.length; b++) {
      int v = BAND_LUMA[b];
      int rgb = (v << 16) | (v << 8) | v;
      int x0 = b * bandW;
      int x1 = (b == BAND_LUMA.length - 1) ? w : (b + 1) * bandW;
      for (int x = x0; x < x1; x++) {
        for (int y = 0; y < h; y++) {
          img.setRGB(x, y, rgb);
        }
      }
    }
    return img;
  }

  /**
   * Renders the image through the GL pipeline, captures one frame, measures it,
   * and writes the evidence file. Runs on the calling (main) thread and blocks
   * until the first frame is captured (or the timeout elapses).
   *
   * @param source the test image file to load into the player
   * @param expected the decoded test image, source of the band brightness
   * @param out where to write the captured frame
   * @return process exit code (0/1/3, see class JavaDoc)
   * @throws IOException if the evidence frame cannot be written
   * @throws InterruptedException if the wait for the first frame is interrupted
   */
  private static int run(
      File source, BufferedImage expected, File out)
      throws IOException, InterruptedException {
    List<MpvLibraryLocator> locators =
        List.of(new SystemPropertyLocator(), new OsDefaultLocator());
    MpvPlayer player = MpvPlayer.create(locators, new MpvConfig());
    player.setStartPaused(false);

    try {
      player.initialize();
      // A still image decodes to a single frame; keep-open (a base option)
      // holds it, so the frame stays stable in the framebuffer to capture.
      player.loadFile(source.getAbsolutePath());
    } catch (RuntimeException e) {
      log.error("Could not start the player: {}", e.getMessage(), e);
      player.close();
      return 3;
    }

    MpvRenderPanel panel = new MpvRenderPanel(player);
    // start() creates the GL canvas and the redraw timer; without it nothing is
    // ever rendered into the framebuffer to capture.
    panel.start();

    JFrame frame = new JFrame("jlibmpv clamp verify");
    frame.setUndecorated(true);
    frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
    frame.setSize(expected.getWidth(), expected.getHeight());
    frame.setLocationRelativeTo(null);
    frame.add(panel);

    try {
      frame.setVisible(true);
    } catch (RuntimeException e) {
      log.error("Could not open the video window: {}", e.getMessage());
      panel.stop();
      player.close();
      return 3;
    }

    // Give the decoder a moment so the captured frame is the decoded image, not
    // the initial cleared/black frame the pipeline shows while it settles.
    Thread.sleep(SETTLE_MS);
    AtomicReference<BufferedImage> captured = new AtomicReference<>();
    CountDownLatch latched = new CountDownLatch(1);
    panel.requestFrameCapture(img -> {
      captured.set(img);
      latched.countDown();
    });
    boolean gotFrame = latched.await(CAPTURE_TIMEOUT_S, TimeUnit.SECONDS);
    panel.stop();
    player.close();
    if (!gotFrame || captured.get() == null) {
      log.error("No frame was rendered within {}s -- nothing to measure", CAPTURE_TIMEOUT_S);
      return 3;
    }

    BufferedImage got = captured.get();
    writePng(got, out);
    return verdict(expected, got);
  }

  /**
   * Compares the average luma of each of the eight source bands against the
   * captured frame and decides whether the clamp is present.
   *
   * @param expected the source image
   * @param got the captured, rendered frame
   * @return 1 if any bright band rendered dark (clamp), 0 otherwise
   */
  private static int verdict(BufferedImage expected, BufferedImage got) {
    int expW = expected.getWidth();
    int expH = expected.getHeight();
    int gotW = got.getWidth();
    int gotH = got.getHeight();
    log.info(
        "Measured captured frame {}x{} against source {}x{}",
        gotW, gotH, expW, expH);
    int worstClamp = 0;
    for (int k = 0; k < BANDS; k++) {
      int expLuma = averageLuma(expected, (int) ((k + 0.5) / BANDS * expW), expH);
      int gotLuma = averageLuma(got, (int) ((k + 0.5) / BANDS * gotW), gotH);
      boolean clamped = expLuma >= 128 && gotLuma < expLuma - CLAMP_DELTA;
      log.info(
          "Band {}: expected luma {}, got {}, {}",
          k, expLuma, gotLuma, clamped ? "CLAMPED" : "ok");
      if (clamped) {
        worstClamp = Math.max(worstClamp, expLuma);
      }
    }
    if (worstClamp > 0) {
      log.error(
          "CLAMP REPRODUCED: bright source bands (luma up to {}) rendered dark", worstClamp);
      return 1;
    }
    log.info("NO CLAMP: every bright band rendered at its expected brightness");
    return 0;
  }

  /**
   * Averages the luma of a vertical strip at a given column, over the middle
   * third of the image height, ignoring up to a 2-px horizontal margin so a
   * small capture offset cannot pull the sample into a neighbouring band.
   *
   * @param img the image to sample
   * @param centerX the centre column to sample
   * @param height the image height
   * @return the average luma (0..255) of the strip
   */
  private static int averageLuma(BufferedImage img, int centerX, int height) {
    int y0 = height / 3;
    int y1 = (2 * height) / 3;
    int x0 = Math.max(0, centerX - 2);
    int x1 = Math.min(img.getWidth(), centerX + 3);
    long sum = 0;
    long n = 0;
    for (int y = y0; y < y1; y++) {
      for (int x = x0; x < x1; x++) {
        int rgb = img.getRGB(x, y);
        int luma = (((rgb >> 16) & 0xff) + ((rgb >> 8) & 0xff) + (rgb & 0xff)) / 3;
        sum += luma;
        n++;
      }
    }
    return n == 0 ? 0 : (int) (sum / n);
  }

  private static void writePng(BufferedImage img, File out) throws IOException {
    ImageIO.write(img, "png", out);
    log.info("Wrote captured frame to {}", out.getAbsolutePath());
  }
}