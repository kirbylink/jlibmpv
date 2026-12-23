package io.github.kirbylink.mpv.jna;

import com.sun.jna.Structure;
import java.util.List;

/**
 * JNA structure mirroring {@code mpv_opengl_fbo} (render_gl.h): 4 x int.
 * Passed to {@code mpv_render_context_render} to describe the target
 * framebuffer for the current frame.
 *
 * <p>Field names match the C declaration verbatim because JNA maps them by
 * name into native memory via {@link #getFieldOrder()}.</p>
 */
public final class OpenGLFbo extends Structure {
  /** The framebuffer object to render into ({@code 0} = default framebuffer). */
  public int fbo;
  /** Framebuffer width in pixels. */
  public int w;
  /** Framebuffer height in pixels. */
  public int h;
  /** The GL internal format of the color attachment (e.g. {@code GL_RGBA8}). */
  public int internal_format;

  @Override
  protected List<String> getFieldOrder() {
    return List.of("fbo", "w", "h", "internal_format");
  }
}