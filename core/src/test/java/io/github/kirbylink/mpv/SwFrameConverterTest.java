package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jna.Memory;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SwFrameConverter}. The converter is pure Java over a JNA
 * {@link Memory} buffer: no native libmpv or display is involved, so these tests
 * must stay platform- and dependency-free.
 */
class SwFrameConverterTest {

  private static final int WIDTH = 4;
  private static final int HEIGHT = 2;
  private static final int STRIDE = 32;

  /**
   * Fills a native bgr0 buffer with the given pixel values.
   *
   * @param r red component (0..255)
   * @param g green component (0..255)
   * @param b blue component (0..255)
   * @return the native buffer
   */
  private static Memory bgr0Buffer(int r, int g, int b) {
    Memory memory = new Memory((long) STRIDE * HEIGHT);
    for (int y = 0; y < HEIGHT; y++) {
      for (int x = 0; x < WIDTH; x++) {
        int off = y * STRIDE + x * 4;
        memory.setByte(off, (byte) b);
        memory.setByte(off + 1, (byte) g);
        memory.setByte(off + 2, (byte) r);
        memory.setByte(off + 3, (byte) 0);
      }
    }
    return memory;
  }

  @Test
  void shouldConvertBgr0Pixels_toRgbInts() {
    SwFrameConverter converter = new SwFrameConverter(WIDTH, HEIGHT, STRIDE);

    BufferedImage image = converter.convert(bgr0Buffer(255, 128, 64));

    assertThat(image.getWidth()).isEqualTo(WIDTH);
    assertThat(image.getHeight()).isEqualTo(HEIGHT);
    for (int y = 0; y < HEIGHT; y++) {
      for (int x = 0; x < WIDTH; x++) {
        // getRGB on a TYPE_INT_RGB image always reports 0xFF in the alpha byte,
        // so mask it off to compare only the RGB channels.
        assertThat(image.getRGB(x, y) & 0xFFFFFF).isEqualTo(0xFF8040);
      }
    }
  }

  @Test
  void shouldIgnoreAlphaByte_whenConverting() {
    SwFrameConverter converter = new SwFrameConverter(WIDTH, HEIGHT, STRIDE);
    Memory memory = new Memory((long) STRIDE * HEIGHT);
    for (int y = 0; y < HEIGHT; y++) {
      for (int x = 0; x < WIDTH; x++) {
        int off = y * STRIDE + x * 4;
        memory.setByte(off, (byte) 10);
        memory.setByte(off + 1, (byte) 20);
        memory.setByte(off + 2, (byte) 30);
        memory.setByte(off + 3, (byte) 42);
      }
    }

    BufferedImage image = converter.convert(memory);

    assertThat(image.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0x1E140A);
  }

  @Test
  void shouldIgnoreBytesBeyondWidth_whenStrideIsPadded() {
    SwFrameConverter converter = new SwFrameConverter(WIDTH, HEIGHT, STRIDE);
    Memory memory = new Memory((long) STRIDE * HEIGHT);
    for (int y = 0; y < HEIGHT; y++) {
      for (int x = 0; x < WIDTH; x++) {
        int off = y * STRIDE + x * 4;
        memory.setByte(off, (byte) 0);
        memory.setByte(off + 1, (byte) 0);
        memory.setByte(off + 2, (byte) 0);
        memory.setByte(off + 3, (byte) 0);
      }
      for (int pad = WIDTH * 4; pad < STRIDE; pad++) {
        memory.setByte(y * STRIDE + pad, (byte) 0xFF);
      }
    }

    BufferedImage image = converter.convert(memory);

    for (int x = 0; x < WIDTH; x++) {
      assertThat(image.getRGB(x, 1) & 0xFFFFFF).isEqualTo(0x000000);
    }
  }

  @Test
  void shouldUpdateSameImage_whenConvertCalledAgain() {
    SwFrameConverter converter = new SwFrameConverter(WIDTH, HEIGHT, STRIDE);
    BufferedImage first = converter.convert(bgr0Buffer(255, 0, 0));

    BufferedImage second = converter.convert(bgr0Buffer(0, 255, 0));

    assertThat(second).isSameAs(first);
    assertThat(first.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0x00FF00);
  }
}