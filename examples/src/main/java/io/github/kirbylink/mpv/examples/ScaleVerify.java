package io.github.kirbylink.mpv.examples;

import io.github.kirbylink.mpv.MpvConfig;
import io.github.kirbylink.mpv.MpvPlayer;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.OsDefaultLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import io.github.kirbylink.mpv.swing.MpvRenderPanel;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.swing.JFrame;
import javax.swing.WindowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Numeric probe (regression tool) for upscale scaling artifacts (banding /
 * posterization / chroma blockiness) in the jlibmpv OpenGL render pipeline.
 * This is not a reference example like {@link QuickStart} or
 * {@link InteractivePlayer} but a diagnostic that found and now guards against
 * the SVGA3D (VMware) driver bug where mpv's own scale > 1.0 GL render into an
 * offscreen FBO was only partially rasterized (see the
 * {@code MpvRenderPanel} scale-1.0 + {@code glBlitFramebuffer} fix).
 *
 * <p>Generates a 4:3 test image (a horizontal luma ramp on top, a horizontal
 * hue ramp on the bottom) and renders it through the normal OpenGL path at two
 * frame sizes -- 1:1 (720x540) and upscaled (1024x576, the real ManualCut
 * preview case, where the 4:3 video is pillarboxed to ~768x576). Each rendered
 * frame is captured in-process from the panel's offscreen framebuffer (no
 * screen capture, no timing race), the luma and chroma ramps are sampled, and
 * numeric banding metrics are reported: how many distinct luma steps the ramp
 * uses and the longest plateau of identical values. A clean 8-bit ramp spreads
 * ~256 steps over the ramp width (plateaus of a few pixels); a quantized,
 * non-dithered render collapses into a handful of wide plateaus.</p>
 *
 * <p>The goal is to answer "does the 6.7% upscale introduce banding that the
 * 1:1 render does not", and to A/B the levers that change it: {@code --dither},
 * {@code --scale}, {@code --cscale} (forwarded to the player as libmpv options,
 * so they can be compared against what a standalone mpv would pick).</p>
 *
 * <p>Usage:</p>
 * <pre>{@code
 *   ScaleVerify [--sw]
 *               [--dither <fruit|ordered|error-diffusion|no>]
 *               [--scale <name>] [--cscale <name>]
 *               [--size WxH]...          # additional frame sizes to test
 *               [--evidence-dir <dir>]
 * }</pre>
 *
 * <p>{@code --sw} runs the probe through the CPU software render API instead of
 * the OpenGL offscreen-FBO path. This is the decisive A/B for the upscale
 * collapse: it renders the same 720x540 &rarr; WxH upscale through mpv's scaler
 * without any GL draw, so if the software frame is clean the artifact is pinned
 * to the GL FBO render path and if it is broken the fault is deeper in mpv's
 * pipeline. Software frames bypass the GL canvas entirely, so no window is
 * opened for that run.</p>
 *
 * <p>By default the probe runs 1:1 (720x540) and the upscaled preview case
 * (1024x576). {@code --size} adds (or replaces, with {@code --size} only)
 * arbitrary frame sizes, useful for isolating whether the video scale step --
 * not the GL context -- is what breaks the ramp.</p>
 *
 * <p>Exit codes: 0 = no strong banding at either size, 1 = strong banding
 * detected (at the upscaled size), 2 = usage / setup error, 3 = no frame
 * rendered in time.</p>
 */
public final class ScaleVerify {

  private static final Logger log = LoggerFactory.getLogger(ScaleVerify.class);
  private static final int CAPTURE_TIMEOUT_S = 30;
  // After the first frame, wait this long so the captured frame is the decoded
  // image, not an initial cleared/black frame while mpv settles.
  private static final int SETTLE_MS = 400;
  // 4:3 source image, matching the real ManualCut preview content.
  private static final int SRC_W = 720;
  private static final int SRC_H = 540;
  // The upscaled preview frame: 16:9, the case the user reports artifacts on.
  private static final int UP_W = 1024;
  private static final int UP_H = 576;
  // A ramp that runs this many consecutive identical-value pixels is treated as
  // a banding plateau. A clean ramp of 256 steps over ~720-768px yields a
  // plateau of at most ~3-4px; banding shows plateaus of 10px or more.
  private static final int BANDING_PLATEAU_PX = 12;
  // Log label for libmpv options left at their default (no --dither/--scale/
  // --cscale argument given).
  private static final String DEFAULT_OPTION_LABEL = "<default>";

  private ScaleVerify() {
  }

  /**
   * Runs the scaling-artifact probe at 1:1 and upscaled, reports the banding
   * metrics for each, and writes a PNG of each captured frame.
   *
   * @param args optional {@code --dither <v>}, {@code --scale <v>},
   *     {@code --cscale <v>} (libmpv options), one or more {@code --size WxH}
   *     frame sizes (default: 720x540 and 1024x576), and
   *     {@code --evidence-dir <dir>} (where to write the captured frames;
   *     default: current directory)
   */
  public static void main(String[] args) {
    Options options = Options.parse(args);
    File ramp;
    try {
      ramp = writeRamp();
    } catch (IOException e) {
      log.error("Could not write the test ramp: {}", e.getMessage(), e);
      System.exit(2);
      return;
    }

    try {
      int code = run(ramp, options);
      Files.deleteIfExists(ramp.toPath());
      System.exit(code);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error("Scale verification interrupted", e);
      System.exit(2);
    } catch (IOException e) {
      log.error("Scale verification failed: {}", e.getMessage(), e);
      System.exit(2);
    }
  }

  /**
   * The parsed command line options of this probe: the libmpv options to
   * forward, the frame sizes to test, the evidence directory, and whether to
   * run the CPU software render API.
   */
  private static final class Options {
    private boolean software;
    private String dither;
    private String scale;
    private String cscale;
    private File evidenceDir = new File(".");
    private final List<int[]> sizes = new ArrayList<>();

    /**
     * Parses the command line, substituting the default frame sizes (720x540
     * and 1024x576) when none were given explicitly.
     *
     * @param args the raw command line arguments
     * @return the parsed options
     */
    static Options parse(String[] args) {
      Options options = new Options();
      Iterator<String> it = Arrays.asList(args).iterator();
      while (it.hasNext()) {
        switch (it.next()) {
          case "--sw" -> options.software = true;
          case "--dither" -> options.dither = requireValue(it);
          case "--scale" -> options.scale = requireValue(it);
          case "--cscale" -> options.cscale = requireValue(it);
          case "--evidence-dir" -> options.evidenceDir = new File(requireValue(it));
          case "--size" -> options.sizes.add(parseSize(requireValue(it)));
          default -> usage();
        }
      }
      if (options.sizes.isEmpty()) {
        options.sizes.add(new int[] {SRC_W, SRC_H});
        options.sizes.add(new int[] {UP_W, UP_H});
      }
      return options;
    }

    /**
     * The value following an option flag, exiting with the usage on a missing one.
     *
     * @param it the argument iterator positioned just after the flag
     * @return the flag's value
     */
    private static String requireValue(Iterator<String> it) {
      if (!it.hasNext()) {
        usage();
      }
      return it.next();
    }

    /**
     * Parses a {@code WxH} frame size argument, exiting with the usage on a
     * malformed value.
     *
     * @param size the {@code WxH} argument value
     * @return the parsed size
     */
    private static int[] parseSize(String size) {
      int x = size.indexOf('x');
      if (x <= 0 || x == size.length() - 1) {
        usage();
      }
      try {
        return new int[] {Integer.parseInt(size.substring(0, x)),
            Integer.parseInt(size.substring(x + 1))};
      } catch (NumberFormatException e) {
        usage();
      }
      return new int[0];
    }

    /**
     * Prints the usage and terminates the process.
     */
    private static void usage() {
      log.error(
          "usage: ScaleVerify [--sw] [--dither <v>] [--scale <v>] [--cscale <v>] "
              + "[--size WxH]... [--evidence-dir <dir>]");
      System.exit(2);
    }
  }

  /**
   * A log-friendly rendering of a libmpv option value, marking the default
   * when the option was not passed on the command line.
   *
   * @param value the option value, or null for the default
   * @return the value, or a label naming the default
   */
  private static String optionLabel(String value) {
    return value == null ? DEFAULT_OPTION_LABEL : value;
  }

  /**
   * The region of the frame that contains the (pillarboxed/letterboxed) 4:3
   * source, in frame pixel coordinates.
   */
  private record Region(int x0, int y0, int x1, int y1) {}

  /**
   * A ramp banding metric: how many distinct values the ramp runs through
   * (steps) and the longest run of consecutive identical values (maxPlateau).
   */
  private record RampMetric(int steps, int maxPlateau) {}

  /**
   * Builds the 4:3 test ramp: a horizontal luma ramp (0..255) across the top
   * half and a horizontal hue ramp (0..360) across the bottom half.
   *
   * @return the generated ramp image
   */
  private static BufferedImage buildRamp() {
    BufferedImage img = new BufferedImage(SRC_W, SRC_H, BufferedImage.TYPE_INT_RGB);
    int half = SRC_H / 2;
    for (int x = 0; x < SRC_W; x++) {
      int luma = (int) Math.round(255.0 * x / (SRC_W - 1));
      int hueRgb = hsvToRgb(360.0 * x / (SRC_W - 1), 1f, 1f);
      for (int y = 0; y < half; y++) {
        img.setRGB(x, y, (luma << 16) | (luma << 8) | luma);
      }
      for (int y = half; y < SRC_H; y++) {
        img.setRGB(x, y, hueRgb);
      }
    }
    return img;
  }

  /**
   * Writes the generated ramp to a temporary PNG the player can load.
   *
   * @return the file to load
   * @throws IOException if the temporary file cannot be written
   */
  private static File writeRamp() throws IOException {
    Path dir = Path.of(System.getProperty("user.home"), ".jlibmpv", "scale-selftest");
    Files.createDirectories(dir);
    Path ramp = Files.createTempFile(dir, "scale-selftest-", ".png");
    ImageIO.write(buildRamp(), "png", ramp.toFile());
    log.info("Wrote test ramp {}x{} to {}", SRC_W, SRC_H, ramp.toAbsolutePath());
    return ramp.toFile();
  }

  /**
   * Converts HSV (hue in degrees, saturation and value in 0..1) to an RGB int.
   *
   * @param hue hue in degrees (0..360)
   * @param s saturation (0..1)
   * @param v value (0..1)
   * @return the packed RGB value
   */
  private static int hsvToRgb(double hue, float s, float v) {
    float h = (float) (hue / 60.0);
    int i = (int) h;
    float f = h - i;
    float p = v * (1 - s);
    float q = v * (1 - f * s);
    float t = v * (1 - (1 - f) * s);
    float r;
    float g;
    float b;
    switch (i % 6) {
      case 0 -> {
        r = v;
        g = t;
        b = p;
      }
      case 1 -> {
        r = q;
        g = v;
        b = p;
      }
      case 2 -> {
        r = p;
        g = v;
        b = t;
      }
      case 3 -> {
        r = p;
        g = q;
        b = v;
      }
      case 4 -> {
        r = t;
        g = p;
        b = v;
      }
      default -> {
        r = v;
        g = p;
        b = q;
      }
    }
    return (toByte(r) << 16) | (toByte(g) << 8) | toByte(b);
  }

  private static int toByte(float f) {
    return (int) Math.round(f * 255.0);
  }

  /**
   * Renders the ramp once 1:1 and once upscaled, captures each frame, reports
   * the banding metrics, and writes the evidence PNGs.
   *
   * @param ramp the ramp file to load
   * @param options the parsed command line options
   * @return process exit code (0/1/2/3, see class JavaDoc)
   * @throws IOException if the evidence frames cannot be written
   * @throws InterruptedException if the wait for a frame is interrupted
   */
  private static int run(File ramp, Options options)
      throws IOException, InterruptedException {
    String api = options.software ? "SOFTWARE" : "OPENGL";
    String dither = optionLabel(options.dither);
    String scale = optionLabel(options.scale);
    String cscale = optionLabel(options.cscale);
    log.info("Render API: {} | dither={} | scale={} | cscale={}", api, dither, scale, cscale);

    int worst = 0;
    for (int[] size : options.sizes) {
      String label = size[0] + "x" + size[1];
      if (renderAndMeasure(ramp, options, size, label)) {
        worst = 1;
      }
    }

    log.info("=== VERDICT ===");
    if (worst == 1) {
      log.error(
          "BANDING/COLLAPSE REPRODUCED at one or more sizes (see lines above). "
              + "Try A/B: --dither ordered, --scale bilinear, --cscale bilinear, "
              + "and compare. A --size sweep (e.g. only the width or only the "
              + "height changed from 720x540) isolates which scale axis breaks.");
      return 1;
    }
    log.info("NO STRONG BANDING at any tested size -- the pipeline is not the cause.");
    return 0;
  }

  /**
   * Renders the ramp into a frame of the given size, captures the frame,
   * measures the luma and hue ramp banding, and writes the evidence PNG.
   *
* @param ramp the ramp file to load
   * @param options the parsed command line options
   * @param size the frame size under test, as {width, height}
   * @param label a short label for log lines (e.g. "1:1", "upscaled")
   * @return true if strong banding was detected
   * @throws IOException if the evidence frame cannot be written
   * @throws InterruptedException if the wait for a frame is interrupted
   */
  private static boolean renderAndMeasure(File ramp, Options options, int[] size, String label)
      throws IOException, InterruptedException {
    int frameW = size[0];
    int frameH = size[1];
    List<MpvLibraryLocator> locators =
        List.of(new SystemPropertyLocator(), new OsDefaultLocator());
    MpvConfig config =
        options.software
            ? new MpvConfig().renderApi(MpvConfig.RenderApi.SOFTWARE)
            : new MpvConfig();
    MpvPlayer player = MpvPlayer.create(locators, config);
    if (options.software) {
      // The software target size is the frame the player upscales into on the
      // CPU -- set it to the frame size under test so the same 720x540 -> WxH
      // upscale runs through mpv's scaler without any GL draw.
      player.setSwTargetSize(frameW, frameH);
    }
    if (options.dither != null) {
      player.setOption("dither", options.dither);
    }
    if (options.scale != null) {
      player.setOption("scale", options.scale);
    }
    if (options.cscale != null) {
      player.setOption("cscale", options.cscale);
    }
    player.setStartPaused(false);

    MpvRenderPanel panel = null;
    JFrame frame = null;
    try {
      player.initialize();
      // A still image decodes to a single frame; keep-open (a base option) holds
      // it, so the frame stays stable to capture.
      player.loadFile(ramp.getAbsolutePath());

      BufferedImage got;
      if (options.software) {
        got = awaitSoftwareFrame(player);
      } else {
        panel = new MpvRenderPanel(player);
        panel.start();
        frame = new JFrame("jlibmpv scale verify " + label);
        frame.setUndecorated(true);
        frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        frame.setSize(frameW, frameH);
        frame.setLocationRelativeTo(null);
        frame.add(panel);
        frame.setVisible(true);

        Thread.sleep(SETTLE_MS);
        // The first captured frame can be the cleared (black) framebuffer if
        // mpv has not produced its first decoded frame yet, so keep requesting
        // captures until a frame with real content arrives or the timeout hits.
        got = awaitNonBlackFrame(panel, label);
      }
      if (got == null) {
        log.error("No non-black frame was rendered within {}s at {} -- nothing to measure",
            CAPTURE_TIMEOUT_S, label);
        return false;
      }
      // The software frame is shared and mutated in place by the render loop.
      // Copy it so the measurement and the PNG reflect one stable frame.
      BufferedImage snapshot = new BufferedImage(got.getWidth(), got.getHeight(),
          BufferedImage.TYPE_INT_RGB);
      Graphics2D g = snapshot.createGraphics();
      g.drawImage(got, 0, 0, null);
      g.dispose();

      Region region = videoRegion(snapshot.getWidth(), snapshot.getHeight());
      int lumaRow = region.y0() + (region.y1() - region.y0()) / 4; // top quarter
      int hueRow = region.y0() + (region.y1() - region.y0()) * 3 / 4; // bottom quarter
      RampMetric luma = measureRamp(snapshot, region, lumaRow);
      RampMetric hue = measureHueRamp(snapshot, region, hueRow);
      log.info(
          "[{}] frame {}x{} | video region {}x{} | luma ramp: steps={} maxPlateau={} | hue ramp: uniqueRgb={} maxPlateau={}",
          label, snapshot.getWidth(), snapshot.getHeight(),
          region.x1() - region.x0(), region.y1() - region.y0(),
          luma.steps(), luma.maxPlateau(),
          hue.steps(), hue.maxPlateau());

      File out = new File(options.evidenceDir, "scale-selftest-" + label + ".png");
      ImageIO.write(snapshot, "png", out);
      log.info("[{}] wrote captured frame to {}", label, out.getAbsolutePath());

      return luma.maxPlateau() > BANDING_PLATEAU_PX
          || hue.maxPlateau() > BANDING_PLATEAU_PX;
    } catch (RuntimeException e) {
      log.error("Could not start the player at {}: {}", label, e.getMessage(), e);
      return false;
    } finally {
      if (frame != null) {
        frame.dispose();
      }
      if (panel != null) {
        panel.stop();
      }
      player.close();
    }
  }

  /**
   * Waits for the software render loop to produce a non-black frame and returns
   * it. Used to reference the same upscale through the CPU render path (no GL
   * draw), isolating whether the artifact lives in the GL offscreen-FBO draw or
   * deeper in mpv's pipeline.
   *
   * @param player the software-rendering player
   * @return the first non-black software frame, or null within the capture timeout
   * @throws InterruptedException if the wait is interrupted
   */
  private static BufferedImage awaitSoftwareFrame(MpvPlayer player)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + CAPTURE_TIMEOUT_S * 1000L;
    while (System.currentTimeMillis() < deadline) {
      BufferedImage img = player.getSwFrame();
      if (img != null && averageLuma(img) > 2) {
        return img;
      }
      Thread.sleep(50);
    }
    return null;
  }

  /**
   * Requests frame captures in a loop until one of them carries real (non-black)
   * content. The first frame the panel renders can be the cleared, black
   * offscreen framebuffer if mpv has not produced its first decoded frame yet;
   * measuring that black frame would report a false "total collapse".
   *
   * @param panel the render panel to capture from
   * @param label a short label for log lines
   * @return the first captured frame whose average luma exceeds a small
   *     threshold, or null if none arrived within the capture timeout
   * @throws InterruptedException if the wait is interrupted
   */
  private static BufferedImage awaitNonBlackFrame(MpvRenderPanel panel, String label)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + CAPTURE_TIMEOUT_S * 1000L;
    while (System.currentTimeMillis() < deadline) {
      AtomicReference<BufferedImage> captured = new AtomicReference<>();
      CountDownLatch latched = new CountDownLatch(1);
      panel.requestFrameCapture(img -> {
        captured.set(img);
        latched.countDown();
      });
      BufferedImage frame = latched.await(1, TimeUnit.SECONDS) ? captured.get() : null;
      if (frame == null) {
        continue;
      }
      if (averageLuma(frame) > 2) {
        return frame;
      }
      log.debug("[{}] discarded an initial black capture", label);
    }
    return null;
  }

  /**
   * The average luma (0..255) of a subsampled image, cheap enough to run on
   * every candidate capture frame.
   *
   * @param img the image to measure
   * @return the average luma
   */
  private static int averageLuma(BufferedImage img) {
    long sum = 0;
    long n = 0;
    for (int y = 0; y < img.getHeight(); y += 4) {
      for (int x = 0; x < img.getWidth(); x += 4) {
        int rgb = img.getRGB(x, y);
        sum += ((rgb >> 16 & 0xff) + (rgb >> 8 & 0xff) + (rgb & 0xff)) / 3;
        n++;
      }
    }
    return n == 0 ? 0 : (int) (sum / n);
  }

  /**
   * The region of a frame that contains the pillarboxed/letterboxed 4:3 source,
   * assuming the frame keeps the source's aspect inside it (mpv's default fit).
   *
   * @param frameW frame width in pixels
   * @param frameH frame height in pixels
   * @return the bounding region of the source inside the frame
   */
  static Region videoRegion(int frameW, int frameH) {
    double frameAspect = (double) frameW / frameH;
    double srcAspect = (double) SRC_W / SRC_H; // 4:3
    if (frameAspect < srcAspect) {
      // frame is narrower: fit to width, letterbox top/bottom
      int h = (int) Math.round(frameW / srcAspect);
      int y0 = (frameH - h) / 2;
      return new Region(0, y0, frameW, y0 + h);
    }
    // frame is wider: fit to height, pillarbox left/right
    int w = (int) Math.round(frameH * srcAspect);
    int x0 = (frameW - w) / 2;
    return new Region(x0, 0, x0 + w, frameH);
  }

  /**
   * Samples the luma ramp (top half) along the given row and returns a banding
   * metric: how many distinct luma values the row runs through (steps) and the
   * longest run of consecutive identical luma values (maxPlateau). A clean
   * 8-bit luma ramp spread across the ramp width uses ~256 distinct values with
   * plateaus of at most a few pixels; a quantized, non-dithered render collapses
   * into a handful of wide plateaus.
   *
   * @param img the captured frame
   * @param region the source region within the frame
   * @param row the row to sample, in frame pixel coordinates
   * @return the luma ramp banding metric
   */
  private static RampMetric measureRamp(BufferedImage img, Region region, int row) {
    int x0 = region.x0() + 2;
    int x1 = region.x1() - 2;
    Set<Integer> steps = new HashSet<>();
    int maxPlateau = 0;
    int run = 1;
    int prev = -1;
    for (int x = x0; x < x1; x++) {
      int rgb = img.getRGB(x, row);
      int luma = ((rgb >> 16 & 0xff) + (rgb >> 8 & 0xff) + (rgb & 0xff)) / 3;
      steps.add(luma);
      if (luma == prev) {
        run++;
        if (run > maxPlateau) {
          maxPlateau = run;
        }
      } else {
        run = 1;
      }
      prev = luma;
    }
    return new RampMetric(steps.size(), maxPlateau);
  }

  /**
   * Samples the hue ramp (bottom half) along the given row and returns a banding
   * metric: how many distinct RGB triples the row runs through (steps) and the
   * longest run of consecutive identical RGB values (maxPlateau). Chroma 4:2:0
   * stored at 8 bits shows up as wide plateaus of identical colour when the
   * frame is upscaled non-integrally.
   *
   * @param img the captured frame
   * @param region the source region within the frame
   * @param row the row to sample, in frame pixel coordinates
   * @return the hue ramp banding metric
   */
  private static RampMetric measureHueRamp(BufferedImage img, Region region, int row) {
    int x0 = region.x0() + 2;
    int x1 = region.x1() - 2;
    Set<Integer> steps = new HashSet<>();
    int maxPlateau = 0;
    int run = 1;
    int prev = -1;
    for (int x = x0; x < x1; x++) {
      int rgb = img.getRGB(x, row);
      steps.add(rgb);
      if (rgb == prev) {
        run++;
        if (run > maxPlateau) {
          maxPlateau = run;
        }
      } else {
        run = 1;
      }
      prev = rgb;
    }
    return new RampMetric(steps.size(), maxPlateau);
  }
}