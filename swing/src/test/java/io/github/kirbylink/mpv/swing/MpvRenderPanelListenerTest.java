package io.github.kirbylink.mpv.swing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jogamp.opengl.GL;
import com.jogamp.opengl.GL3;
import com.jogamp.opengl.GLAutoDrawable;
import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the extracted GL-callback seams of {@link MpvRenderPanel}
 * (glInit / glDisplay / glDispose / ensureOffscreenFbo). They drive the
 * callbacks against mocked JOGL contexts, so every skip path and the offscreen
 * framebuffer lifecycle are covered headlessly without a display.
 */
@ExtendWith(MockitoExtension.class)
class MpvRenderPanelListenerTest {

  private static final int SURF_W = 640;
  private static final int SURF_H = 360;
  private static final int FB_COMPLETE = 0x8cd5;
  private static final int FB_INCOMPLETE = 0x8cd6;

  @Mock
  private MpvPlayer player;

  @Mock
  private GL3 gl3;

  @Mock
  private GLAutoDrawable drawable;

  private MpvRenderPanel panel;
  private boolean startupFailureReported;

  @BeforeEach
  void setUp() {
    // The panel only reports a GL startup failure through the handler it is
    // given (a library never exits the JVM itself); the test installs a
    // recording handler so it can observe the report on the EDT.
    panel = new MpvRenderPanel(player);
    panel.setStartupFailureHandler(() -> startupFailureReported = true);
  }

  private void stubGenFramebuffers(int id) {
    doAnswer(inv -> {
      ((IntBuffer) inv.getArgument(1)).put(id);
      return null;
    }).when(gl3).glGenFramebuffers(anyInt(), any());
  }

  private void stubGenTextures(int id) {
    doAnswer(inv -> {
      ((IntBuffer) inv.getArgument(1)).put(id);
      return null;
    }).when(gl3).glGenTextures(anyInt(), any());
  }

  /**
   * Runs the EDT task scheduled by {@link MpvRenderPanel#onStartupFailure()}
   * so its {@code exit()} seam fires synchronously before the assertion.
   */
  private void flushStartupFailure() {
    try {
      SwingUtilities.invokeAndWait(() -> {});
    } catch (Exception e) {
      throw new AssertionError("Could not flush the event dispatch thread", e);
    }
  }

  @Nested
  class GlInit {

    @Test
    void shouldHandOverToPlayer_whenGlInitIsInvoked() {
      when(drawable.getGL()).thenReturn(gl3);
      when(gl3.glGetString(GL.GL_VERSION)).thenReturn("4.6 Core");
      when(gl3.glGetString(GL.GL_RENDERER)).thenReturn("Mock GPU");

      panel.glInit(drawable);

      verify(gl3).glClearColor(0f, 0f, 0f, 1f);
      verify(player).onGlInit();
    }

    @Test
    void shouldNotStartPipeline_whenGlVersionIsTooOld() {
      when(drawable.getGL()).thenReturn(gl3);
      when(gl3.glGetString(GL.GL_VERSION)).thenReturn("2.1 Legacy");
      when(gl3.glGetString(GL.GL_RENDERER)).thenReturn("GDI Generic");

      panel.glInit(drawable);
      flushStartupFailure();

      verify(gl3).glClearColor(0f, 0f, 0f, 1f);
      verify(player, never()).onGlInit();
      assertThat(startupFailureReported).isTrue();
    }

    @Test
    void shouldNotStartPipeline_whenRenderContextCreationFails() {
      when(drawable.getGL()).thenReturn(gl3);
      when(gl3.glGetString(GL.GL_VERSION)).thenReturn("4.6 Core");
      when(gl3.glGetString(GL.GL_RENDERER)).thenReturn("Mock GPU");
      org.mockito.Mockito.doThrow(
              new IllegalStateException("mpv_render_context_create(opengl) failed: -18"))
          .when(player)
          .onGlInit();

      panel.glInit(drawable);
      flushStartupFailure();

      verify(gl3).glClearColor(0f, 0f, 0f, 1f);
      verify(player).onGlInit();
      assertThat(startupFailureReported).isTrue();
    }
  }

  @Nested
  class GlDisplay {

    @Test
    void shouldSkipFrame_whenStartupPreviouslyFailed() {
      // A too-old context makes glInit report a startup failure. The redraw
      // timer can still deliver a display() call before the scheduled exit
      // runs, and that call must not touch GL at all (the JOGL GL object
      // advertises every interface, so e.g. glGenFramebuffers would throw).
      when(drawable.getGL()).thenReturn(gl3);
      when(gl3.glGetString(GL.GL_VERSION)).thenReturn("1.1.0");
      when(gl3.glGetString(GL.GL_RENDERER)).thenReturn("GDI Generic");
      panel.glInit(drawable);

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3, never()).glGenFramebuffers(anyInt(), any());
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void shouldSkipFrame_whenContextIsNotGl3() {
      // A GL implementation that is not a GL3 context (e.g. a legacy 2.1
      // compatibility context). A small proxy is used instead of mocking the
      // huge JOGL interface, whose mock class exceeds the JVM method-size limit.
      GL notGl3 = (GL) Proxy.newProxyInstance(
          GL.class.getClassLoader(), new Class<?>[] {GL.class}, (proxy, method, args) -> null);
      when(drawable.getGL()).thenReturn(notGl3);

      panel.glDisplay(drawable);

      verifyNoInteractions(gl3);
      verifyNoInteractions(player);
    }

    @Test
    void shouldSkipFrame_whenWindowIsNotSizedYet() {
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(0);
      when(drawable.getSurfaceHeight()).thenReturn(0);

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void shouldSkipFrame_whenFboAllocationPreviouslyFailed() {
      stubGenFramebuffers(41);
      stubGenTextures(42);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_INCOMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      panel.ensureOffscreenFbo(gl3, SURF_W, SURF_H);

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void shouldBlitWithoutRender_whenRenderContextIsNotReady() {
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3).glBlitFramebuffer(0, 0, SURF_W, SURF_H, 0, 0, SURF_W, SURF_H,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
      verify(gl3).glGetError();
    }

    @Test
    void shouldRenderAndBlit_whenEverythingIsReady() {
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(gl3).glBlitFramebuffer(0, 0, SURF_W, SURF_H, 0, 0, SURF_W, SURF_H,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
      verify(gl3).glGetError();
      verify(player, times(1)).onGlDisplay(7, SURF_W, SURF_H);
    }

    @Test
    void shouldRenderAtNativeSizeAndBlitLinear_whenVideoMustBeUpscaled() {
      // The OTR case: a square-pixel 4:3 video (720x540) shown in a 16:9 640x360
      // window. mpv must render 1:1 into a native-sized framebuffer (where it is
      // reliable) and the panel takes over the scale with a GL_LINEAR blit into
      // the centered fit region. Square pixels: the display size equals the
      // native size, so the fit is computed from both.
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.getDisplaySize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      // mpv renders into the native video FBO at the video's own size (scale
      // 1.0), not the window size.
      verify(player).onGlDisplay(7, 720, 540);
      // The window buffer is cleared so the pillarbox bars are black...
      verify(gl3).glClear(GL.GL_COLOR_BUFFER_BIT);
      // ...and the scaled frame is blitted into the centered fit region
      // (4:3 into 16:9: fit height 360, fit width 480, centered at x=80).
      verify(gl3).glBlitFramebuffer(0, 0, 720, 540, 80, 0, 560, 360,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_LINEAR);
      // The final (already scaled) window buffer is then presented.
      verify(gl3).glBlitFramebuffer(0, 0, SURF_W, SURF_H, 0, 0, SURF_W, SURF_H,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
    }

    @Test
    void shouldFitByDisplaySize_whenVideoIsAnamorphic() {
      // Anamorphic 16:9 TV recording: 720x576 (5:4) native, 1024x576 display
      // size (SAR 16:15). Shown in a 16:9 1024x576 window, mpv's own fit fills
      // the whole window - the fit must be computed from the DISPLAY size, not
      // the native one (fitting the native 5:4 would pillarbox it).
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(720, 576));
      when(player.getDisplaySize()).thenReturn(new MpvPlayer.VideoSize(1024, 576));
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(1024);
      when(drawable.getSurfaceHeight()).thenReturn(576);

      panel.glDisplay(drawable);

      // mpv still renders 1:1 into the NATIVE-sized FBO (scale 1.0 stays
      // reliable; the pixel-aspect stretch rides on the blit).
      verify(player).onGlDisplay(7, 720, 576);
      verify(gl3).glClear(GL.GL_COLOR_BUFFER_BIT);
      // mpv applies the pixel-aspect correction inside the native FBO, fitting
      // the 16:9 (1024x576) frame into the 720x576 surface: content 720x405,
      // centered at y=85 (letterbox bars top and bottom). Only that content
      // sub-region is blitted into the full-window fit - blitting the whole FBO
      // would stretch the bars along with the frame and distort it.
      verify(gl3).glBlitFramebuffer(0, 85, 720, 490, 0, 0, 1024, 576,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_LINEAR);
      verify(gl3).glBlitFramebuffer(0, 0, 1024, 576, 0, 0, 1024, 576,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
    }

    @Test
    void shouldFitByNativeSize_whenDisplaySizeIsNotYetAvailable() {
      // Before the display size is known (e.g. right after a track switch) the
      // fit falls back to the native size, same as before the display-size fix.
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.getDisplaySize()).thenReturn(new MpvPlayer.VideoSize(0, 0));
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(player).onGlDisplay(7, 720, 540);
      verify(gl3).glBlitFramebuffer(0, 0, 720, 540, 80, 0, 560, 360,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_LINEAR);
    }

    @Test
    void shouldRenderDirectly_whenVideoAlreadyMatchesWindow() {
      // When the video already matches the window size there is no scaling, so
      // mpv renders straight into the window-sized offscreen FBO exactly as
      // before this fix (no native FBO, no linear blit).
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(SURF_W, SURF_H));
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(player).onGlDisplay(7, SURF_W, SURF_H);
      verify(gl3, never()).glClear(GL.GL_COLOR_BUFFER_BIT);
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), eq(GL.GL_LINEAR));
      verify(gl3).glBlitFramebuffer(0, 0, SURF_W, SURF_H, 0, 0, SURF_W, SURF_H,
          GL.GL_COLOR_BUFFER_BIT, GL.GL_NEAREST);
    }

    @Test
    void shouldSkipRender_whenScalingNeededButRenderContextIsNotReady() {
      // A video that differs from the window requires the native-FBO scale
      // path; if the mpv render context is not ready, the frame must be
      // skipped without any GL clear or blit.
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.isRenderCtxReady()).thenReturn(false);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3, never()).glClear(GL.GL_COLOR_BUFFER_BIT);
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), eq(GL.GL_LINEAR));
    }

    @Test
    void shouldSkipRender_whenVideoFboAllocationFails() {
      // The window FBO allocates fine, but the native video-sized FBO comes
      // back incomplete: the scale path cannot proceed, so the frame is
      // skipped (mpv is never asked to render) and no linear blit happens.
      when(player.getVideoSize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.getDisplaySize()).thenReturn(new MpvPlayer.VideoSize(720, 540));
      when(player.isRenderCtxReady()).thenReturn(true);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);
      // First allocation (the window-sized offscreen FBO) succeeds, the second
      // (the native video FBO) fails: stubs are consumed in call order.
      doAnswer(inv -> {
        ((IntBuffer) inv.getArgument(1)).put(7);
        return null;
      }).doAnswer(inv -> {
        ((IntBuffer) inv.getArgument(1)).put(41);
        return null;
      }).when(gl3).glGenFramebuffers(anyInt(), any());
      doAnswer(inv -> {
        ((IntBuffer) inv.getArgument(1)).put(9);
        return null;
      }).doAnswer(inv -> {
        ((IntBuffer) inv.getArgument(1)).put(42);
        return null;
      }).when(gl3).glGenTextures(anyInt(), any());
      doReturn(FB_COMPLETE).doReturn(FB_INCOMPLETE)
          .when(gl3).glCheckFramebufferStatus(anyInt());

      panel.glDisplay(drawable);

      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
      verify(gl3).glDeleteTextures(1, new int[] {42}, 0);
      verify(gl3).glDeleteFramebuffers(1, new int[] {41}, 0);
      verify(gl3, never()).glBlitFramebuffer(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          anyInt(), anyInt(), anyInt(), anyInt(), eq(GL.GL_LINEAR));
    }

    @Test
    void shouldDrainBenignGlError_whenBlitLeavesOnePending() {
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(gl3.glGetError()).thenReturn(0x0501);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(gl3).glGetError();
      verify(player, never()).onGlDisplay(anyInt(), anyInt(), anyInt());
    }
  }

  @Nested
  class FrameCapture {

    @Test
    void shouldCaptureRenderedFrame_whenCaptureIsRequested() {
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);
      // The framebuffer's pixels come back through glReadPixels into a Buffer.
      doAnswer(inv -> {
        ByteBuffer buf = (ByteBuffer) inv.getArgument(6);
        buf.limit(buf.capacity());
        for (int i = 0; i < buf.capacity(); i++) {
          buf.put((byte) 200); // uniform 0x200 row, RGBA -> 200 per channel
        }
        return null;
      }).when(gl3).glReadPixels(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          (java.nio.Buffer) any());

      AtomicReference<BufferedImage> captured = new AtomicReference<>();
      panel.requestFrameCapture(captured::set);

      panel.glDisplay(drawable);

      assertThat(captured.get()).isNotNull();
      BufferedImage img = captured.get();
      assertThat(img.getWidth()).isEqualTo(SURF_W);
      assertThat(img.getHeight()).isEqualTo(SURF_H);
      // 200 per channel is the pixel that glReadPixels returned.
      int rgb = img.getRGB(SURF_W / 2, SURF_H / 2);
      assertThat(((rgb >> 16) & 0xff)).isEqualTo(200);
      assertThat(((rgb >> 8) & 0xff)).isEqualTo(200);
      assertThat((rgb & 0xff)).isEqualTo(200);
    }

    @Test
    void shouldNotCapture_whenNoCaptureWasRequested() {
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);

      panel.glDisplay(drawable);

      verify(gl3, never()).glReadPixels(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          (java.nio.Buffer) any());
    }

    @Test
    void shouldCaptureOnce_whenSecondDisplayFiresWithoutNewRequest() {
      when(player.isRenderCtxReady()).thenReturn(true);
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);
      when(drawable.getGL()).thenReturn(gl3);
      when(drawable.getSurfaceWidth()).thenReturn(SURF_W);
      when(drawable.getSurfaceHeight()).thenReturn(SURF_H);
      doAnswer(inv -> {
        ByteBuffer buf = (ByteBuffer) inv.getArgument(6);
        for (int i = 0; i < buf.capacity(); i++) {
          buf.put((byte) 1);
        }
        return null;
      }).when(gl3).glReadPixels(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          (java.nio.Buffer) any());

      AtomicReference<BufferedImage> captured = new AtomicReference<>();
      panel.requestFrameCapture(captured::set);
      panel.glDisplay(drawable);
      panel.glDisplay(drawable);

      verify(gl3, times(1)).glReadPixels(anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
          (java.nio.Buffer) any());
    }
  }

  @Nested
  class FitRegion {

    @Test
    void shouldPillarbox_whenVideoIsNarrowerThanWindow() {
      // A 4:3 video (720x540) in a 16:9 window (1024x576): fits the height and
      // leaves equal bars left and right.
      MpvRenderPanel.FitRegion region =
          MpvRenderPanel.fitRegion(1024, 576, 720, 540);

      assertThat(region).isEqualTo(new MpvRenderPanel.FitRegion(128, 0, 768, 576));
    }

    @Test
    void shouldLetterbox_whenVideoIsWiderThanWindow() {
      // A 2.4:1 video (1920x800) in a 16:9 window (1024x576): fits the width
      // and leaves equal bars top and bottom.
      MpvRenderPanel.FitRegion region =
          MpvRenderPanel.fitRegion(1024, 576, 1920, 800);

      assertThat(region).isEqualTo(new MpvRenderPanel.FitRegion(0, 74, 1024, 427));
    }

    @Test
    void shouldFillExactly_whenVideoMatchesWindowAspect() {
      MpvRenderPanel.FitRegion region = MpvRenderPanel.fitRegion(640, 360, 640, 360);

      assertThat(region).isEqualTo(new MpvRenderPanel.FitRegion(0, 0, 640, 360));
    }
  }

  @Nested
  class GlDispose {

    @Test
    void shouldReleaseFboAndHandOver_whenGlDisposeIsInvoked() {
      when(drawable.getGL()).thenReturn(gl3);

      panel.glDispose(drawable);

      verify(player).onGlDispose();
    }
  }

  @Nested
  class SimulateStartupFailure {

    @Test
    void shouldReportStartupFailure_whenFailureIsSimulated() {
      panel.simulateStartupFailureForTests();
      flushStartupFailure();

      assertThat(startupFailureReported).isTrue();
    }
  }

  @Nested
  class RemoveNotify {

    @Test
    void shouldStop_whenPanelIsRemovedFromScreen() {
      MpvRenderPanel spyPanel = org.mockito.Mockito.spy(new MpvRenderPanel(player));

      spyPanel.removeNotify();

      verify(spyPanel).stop();
    }

    @Test
    void shouldStopAgain_whenPanelIsRemovedTwice() {
      MpvRenderPanel spyPanel = org.mockito.Mockito.spy(new MpvRenderPanel(player));

      spyPanel.removeNotify();
      spyPanel.removeNotify();

      // stop() must stay idempotent: a second removal must not throw.
      verify(spyPanel, times(2)).stop();
    }
  }

  @Nested
  class EnsureOffscreenFbo {

    @Test
    void shouldCreateFramebuffer_whenFirstAllocationIsRequested() {
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);

      panel.ensureOffscreenFbo(gl3, SURF_W, SURF_H);

      verify(gl3).glBindFramebuffer(GL.GL_FRAMEBUFFER, 7);
      verify(gl3).glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0,
          GL.GL_TEXTURE_2D, 9, 0);
    }

    @Test
    void shouldNotCreateFramebuffer_whenDimensionsAreInvalid() {
      panel.ensureOffscreenFbo(gl3, 0, SURF_H);

      verify(gl3, never()).glGenFramebuffers(anyInt(), any());
    }

    @Test
    void shouldFlagAllocationFailure_whenFramebufferIsIncomplete() {
      stubGenFramebuffers(41);
      stubGenTextures(42);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_INCOMPLETE);

      panel.ensureOffscreenFbo(gl3, SURF_W, SURF_H);

      verify(gl3).glDeleteTextures(1, new int[] {42}, 0);
      verify(gl3).glDeleteFramebuffers(1, new int[] {41}, 0);
    }

    @Test
    void shouldReleasePreviousFramebuffer_whenDimensionsChange() {
      stubGenFramebuffers(7);
      stubGenTextures(9);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);

      panel.ensureOffscreenFbo(gl3, SURF_W, SURF_H);
      panel.ensureOffscreenFbo(gl3, SURF_W, SURF_H);

      verify(gl3, times(1)).glGenFramebuffers(eq(1), any());

      panel.ensureOffscreenFbo(gl3, SURF_W * 2, SURF_H);

      verify(gl3).glDeleteTextures(1, new int[] {9}, 0);
      verify(gl3).glDeleteFramebuffers(1, new int[] {7}, 0);
      verify(gl3, times(2)).glGenFramebuffers(eq(1), any());
    }
  }

  @Nested
  class EnsureVideoFbo {

    @Test
    void shouldCreateFramebuffer_whenFirstAllocationIsRequested() {
      stubGenFramebuffers(31);
      stubGenTextures(32);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);

      panel.ensureVideoFbo(gl3, 720, 540);

      verify(gl3).glBindFramebuffer(GL.GL_FRAMEBUFFER, 31);
      verify(gl3).glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0,
          GL.GL_TEXTURE_2D, 32, 0);
    }

    @Test
    void shouldNotCreateFramebuffer_whenDimensionsAreInvalid() {
      panel.ensureVideoFbo(gl3, 0, 540);

      verify(gl3, never()).glGenFramebuffers(anyInt(), any());
    }

    @Test
    void shouldFlagAllocationFailure_whenFramebufferIsIncomplete() {
      stubGenFramebuffers(41);
      stubGenTextures(42);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_INCOMPLETE);

      panel.ensureVideoFbo(gl3, 720, 540);

      verify(gl3).glDeleteTextures(1, new int[] {42}, 0);
      verify(gl3).glDeleteFramebuffers(1, new int[] {41}, 0);
    }

    @Test
    void shouldReleasePreviousFramebuffer_whenDimensionsChange() {
      stubGenFramebuffers(31);
      stubGenTextures(32);
      when(gl3.glCheckFramebufferStatus(anyInt())).thenReturn(FB_COMPLETE);

      panel.ensureVideoFbo(gl3, 720, 540);
      panel.ensureVideoFbo(gl3, 720, 540);

      verify(gl3, times(1)).glGenFramebuffers(eq(1), any());

      panel.ensureVideoFbo(gl3, 1280, 720);

      verify(gl3).glDeleteTextures(1, new int[] {32}, 0);
      verify(gl3).glDeleteFramebuffers(1, new int[] {31}, 0);
      verify(gl3, times(2)).glGenFramebuffers(eq(1), any());
    }
  }
}