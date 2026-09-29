package io.github.kirbylink.mpv.jna;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import java.util.List;

/**
 * JNA structure mirroring {@code mpv_opengl_init_params} (render_gl.h):
 * <pre>
 *   void *(*get_proc_address)(void *ctx, const char *name);
 *   void *get_proc_address_ctx;
 * </pre>
 * Passed to {@code mpv_render_context_create} to register the proc-address
 * resolver callback that mpv will invoke to look up GL entry points.
 *
 * <p>Field names match the C declaration verbatim because JNA maps them by
 * name into native memory via {@link #getFieldOrder()}.</p>
 */
public final class OpenGLInitParams extends Structure {
  /** The mpv GL proc-address resolver callback. */
  public GetProcAddress get_proc_address;
  /** Opaque context passed to {@link #get_proc_address}. */
  public Pointer get_proc_address_ctx;

  @Override
  protected List<String> getFieldOrder() {
    return List.of("get_proc_address", "get_proc_address_ctx");
  }
}