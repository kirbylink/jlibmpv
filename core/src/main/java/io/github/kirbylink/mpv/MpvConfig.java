package io.github.kirbylink.mpv;

/**
 * Configuration for an {@link MpvPlayer}.
 *
 * <p>The render API is fixed per native mpv handle and can only be chosen before
 * the handle is initialized; it therefore travels with the config that the player
 * is created with. The default is the OpenGL render API; the software render API
 * renders frames into a CPU pixel buffer and needs no GPU or OpenGL support,
 * which makes it the option for headless setups, virtual machines without 3D
 * acceleration, and the library's own headless integration tests.</p>
 *
 * <p>Usage:</p>
 *
 * <pre>{@code
 * MpvPlayer player = MpvPlayer.create(new MpvConfig().renderApi(MpvConfig.RenderApi.SOFTWARE));
 * }</pre>
 */
public final class MpvConfig {

  /**
   * The render API the player uses to receive video frames.
   */
  public enum RenderApi {
    /**
     * OpenGL render API (default). Requires an OpenGL 3.0+ core-profile
     * context; frames are presented into the JOGL canvas of the swing
     * module's render panel. macOS only negotiates a 2.1 context in its
     * default (compatibility) profile, which is why the panel requests the
     * core profile explicitly.
     */
    OPENGL,
    /**
     * Software render API. Frames are decoded into a CPU pixel buffer (bgr0);
     * no GPU or OpenGL is required.
     */
    SOFTWARE
  }

  private RenderApi renderApi = RenderApi.OPENGL;

  /**
   * Selects the render API. Must be set before the player is created with
   * this config; the render API is read only when the player is constructed
   * and cannot be changed afterwards.
   *
   * @param renderApi the render API to use
   * @return this config for fluent chaining
   */
  public MpvConfig renderApi(RenderApi renderApi) {
    this.renderApi = renderApi;
    return this;
  }

  /**
   * Returns the configured render API.
   *
   * @return the render API, never null
   */
  public RenderApi getRenderApi() {
    return renderApi;
  }
}