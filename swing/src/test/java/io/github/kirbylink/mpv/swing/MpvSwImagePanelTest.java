package io.github.kirbylink.mpv.swing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for {@link MpvSwImagePanel}. The panel is plain Java2D: it can be
 * instantiated, painted and timed without a display, which keeps these tests
 * platform- and dependency-free (no JOGL, no native libmpv).
 */
@ExtendWith(MockitoExtension.class)
class MpvSwImagePanelTest {

  @Mock
  private MpvPlayer player;

  private static BufferedImage solidImage(int width, int height, int rgb) {
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    g.setColor(new Color(rgb));
    g.fillRect(0, 0, width, height);
    g.dispose();
    return image;
  }

  private static int paintAndSample(MpvSwImagePanel panel, int width, int height) {
    BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    panel.setSize(width, height);
    Graphics2D g = canvas.createGraphics();
    panel.paint(g);
    g.dispose();
    // mask the alpha byte: getRGB on a TYPE_INT_RGB image reports 0xFF there
    return canvas.getRGB(width / 2, height / 2) & 0xFFFFFF;
  }

  @Test
  void shouldPaintBlack_whenNoSwFrameYet() {
    when(player.getSwFrame()).thenReturn(null);
    MpvSwImagePanel panel = new MpvSwImagePanel(player);

    int center = paintAndSample(panel, 100, 100);

    assertThat(center).isEqualTo(0x000000);
  }

  @Test
  void shouldPaintFrameColor_whenSwFrameAvailable() {
    when(player.getSwFrame()).thenReturn(solidImage(50, 50, 0x00FF00));
    MpvSwImagePanel panel = new MpvSwImagePanel(player);

    int center = paintAndSample(panel, 100, 100);

    // center-fit of a 50x50 image into 100x100 covers the whole panel.
    assertThat(center).isEqualTo(0x00FF00);
  }

  @Test
  void shouldRepaint_whenSwFrameBecomesAvailable() throws Exception {
    when(player.getSwFrame()).thenReturn(solidImage(10, 10, 0x123456));
    MpvSwImagePanel panel = spy(new MpvSwImagePanel(player));
    panel.start();

    // the timer repaints on every tick, so at least one repaint must arrive
    verify(panel, timeout(5000).atLeast(1)).repaint();
    panel.stop();
  }
}