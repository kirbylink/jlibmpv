package io.github.kirbylink.mpv;

import com.sun.jna.Pointer;
import java.awt.image.BufferedImage;

/**
 * Converts a libmpv software-render frame from the native bgr0 pixel buffer
 * into a {@link BufferedImage}.
 *
 * <p>The software render API writes 4 bytes per pixel (B, G, R, undefined
 * alpha), row length {@code stride} bytes. Each row is read in one bulk native
 * call and reinterpreted to the 0x00RRGGBB raster of a
 * {@link BufferedImage#TYPE_INT_RGB} image.</p>
 *
 * <p>Instances are not thread-safe; the converter is owned by the single
 * software render loop of one player.</p>
 */
final class SwFrameConverter {

  private final int width;
  private final int height;
  private final int stride;
  private BufferedImage image;
  private int[] raster;

  SwFrameConverter(int width, int height, int stride) {
    this.width = width;
    this.height = height;
    this.stride = stride;
  }

  /**
   * Converts the given native bgr0 buffer into a shared
   * {@link BufferedImage}. The returned image must not be kept across the
   * next call: it is reused and updated in place.
   *
   * @param buffer the native pixel buffer as written by the software render API
   * @return the updated image
   */
  BufferedImage convert(Pointer buffer) {
    if (image == null) {
      image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
      raster = new int[width * height];
    }
    byte[] row = new byte[stride];
    for (int y = 0; y < height; y++) {
      buffer.read((long) y * stride, row, 0, width * 4);
      int base = y * width;
      for (int x = 0; x < width; x++) {
        int off = x * 4;
        int b = row[off] & 0xff;
        int g = row[off + 1] & 0xff;
        int r = row[off + 2] & 0xff;
        raster[base + x] = (r << 16) | (g << 8) | b;
      }
    }
    image.getRaster().setDataElements(0, 0, width, height, raster);
    return image;
  }
}