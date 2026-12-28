package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import java.awt.image.BufferedImage;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the software render API of {@link MpvPlayer} against a mocked
 * {@link Libmpv} binding. No native libmpv, no display and no GPU are involved:
 * the render thread runs against the mock, which writes test pixels into the
 * native buffer the player passes as the SW render target.
 */
@ExtendWith(MockitoExtension.class)
class MpvPlayerSoftwareRenderTest {

  // render.h param types, duplicated here to keep the test independent of the
  // private constants in MpvPlayer.
  private static final int PARAM_API_TYPE = 1;
  private static final int PARAM_SW_SIZE = 17;
  private static final int PARAM_SW_STRIDE = 19;
  private static final int PARAM_SW_POINTER = 20;

  @Mock
  private Libmpv mpv;

  // Event the mocked event loop waits on; always empty in this test, so the
  // poll timeout is what paces the loop (no busy spinning, no sleep).
  private final java.util.concurrent.LinkedBlockingQueue<Pointer> eventQueue =
      new java.util.concurrent.LinkedBlockingQueue<>();

  private Pointer handle;
  private Pointer renderCtx;
  private MpvPlayer player;
  private int renderContextCreateResult;
  // The api-type string passed to mpv_render_context_create, captured while
  // the packed params memory is still alive (it must not be read from a
  // verify() matcher: by then the memory has been freed).
  private final java.util.concurrent.atomic.AtomicReference<String> apiTypeAtCreate =
      new java.util.concurrent.atomic.AtomicReference<>();

  @BeforeEach
  void setUp() {
    handle = new Memory(16);
    renderCtx = new Memory(16);
  }

  @AfterEach
  void tearDown() {
    if (player != null) {
      player.close();
    }
  }

  @Test
  void shouldNotCreateRenderContext_whenOpenGlApiIsDefault() {
    player = new MpvPlayer(mpv);
    stubCreate();
    stubWaitEvent();

    player.initialize();

    verify(mpv, never()).mpv_render_context_create(any(), any(), any());
    assertThat(player.getSwFrame()).isNull();
  }

  @Test
  void shouldCreateSoftwareRenderContext_andRenderFrames_whenSoftwareApi() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRenderWritingPixel(0, 0, 0xFF, 0, 0);

    player.initialize();

    verify(mpv).mpv_render_context_create(any(PointerByReference.class), eq(handle), any());
    assertThat(player.isRenderCtxReady()).isTrue();
    await().atMost(5, TimeUnit.SECONDS).until(() -> player.getSwFramesRendered() > 0);

    BufferedImage frame = player.getSwFrame();
    assertThat(frame).isNotNull();
    assertThat(frame.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0xFF0000);
  }

  @Test
  void shouldDeliverWrittenPixel_whenSoftwareRenderTargetIsUpdated() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRenderWritingPixel(3, 5, 0, 255, 128);

    player.initialize();

    await().atMost(5, TimeUnit.SECONDS).until(() -> player.getSwFramesRendered() > 1);

    BufferedImage frame = player.getSwFrame();
    assertThat(frame.getRGB(3, 5) & 0xFFFFFF).isEqualTo(0x00FF80);
  }

  @Test
  void shouldStopRenderThread_andFreeContext_whenClose() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRenderWritingPixel(0, 0, 0, 0, 255);
    player.initialize();
    await().atMost(5, TimeUnit.SECONDS).until(() -> player.getSwFramesRendered() > 0);

    player.close();

    verify(mpv).mpv_render_context_free(renderCtx);
    verify(mpv).mpv_terminate_destroy(handle);
    // close() joins the render thread before returning, so the frame counter
    // must be stable afterwards: no render call can still be in flight.
    long afterClose = player.getSwFramesRendered();
    await().atMost(2, TimeUnit.SECONDS)
        .pollInterval(25, TimeUnit.MILLISECONDS)
        .until(() -> player.getSwFramesRendered() == afterClose);
    assertThat(player.getSwFramesRendered()).isEqualTo(afterClose);
  }

  @Test
  void shouldReleasePixelBuffer_whenClose() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRenderWritingPixel(0, 0, 0, 0, 255);
    player.initialize();

    Memory buffer = player.getSwPixelBuffer();
    assertThat(buffer).isNotNull();
    // Let the render thread perform at least one render pass so the
    // pixel-writing stub is exercised (and thus not "unnecessary"); this
    // mirrors shouldStopRenderThread_andFreeContext_whenClose.
    await().atMost(5, TimeUnit.SECONDS).until(() -> player.getSwFramesRendered() > 0);

    player.close();

    // close() frees the native buffer deterministically (render thread joined
    // first), so the field must be null afterwards and a second close() a
    // no-op that does not attempt to free it again.
    assertThat(player.getSwPixelBuffer()).isNull();
    assertThatCode(() -> player.close()).doesNotThrowAnyException();
  }

  @Test
  void shouldNotAllocatePixelBuffer_whenSoftwareRenderContextCreationFails() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    renderContextCreateResult = -1;

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class);

    assertThat(player.getSwPixelBuffer()).isNull();
  }

  @Test
  void shouldDestroyHandle_whenSoftwareRenderContextCreationFails() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    renderContextCreateResult = -1;

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_render_context_create(sw)");

    verify(mpv).mpv_terminate_destroy(handle);
    verify(mpv, never()).mpv_render_context_free(any());
    assertThat(player.isRenderCtxReady()).isFalse();
  }

  @Test
  void shouldThrow_whenSetSwTargetSizeAfterInitialize() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    player.initialize();

    // The assertion only checks the initialized-guard, so no render call is
    // required. Stubbing the render call here would be racy: the background
    // render thread may or may not have issued one before the test ends, which
    // surfaces as a spurious UnnecessaryStubbingException on slow CI.
    assertThatThrownBy(() -> player.setSwTargetSize(640, 360))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("before initialization");
  }

  @Test
  void shouldUseSize_setBeforeInitialize_whenSoftwareRenderThreadStarts() {
    player = newPlayerWithSoftwareApi();
    player.setSwTargetSize(640, 360);
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRenderWritingPixel(3, 5, 0, 255, 128);

    player.initialize();

    await().atMost(5, TimeUnit.SECONDS).until(() -> player.getSwFramesRendered() > 0);
    // Contract: the size set before initialize() is what the software render
    // path uses. A stale default (1280x720) would show up both in the frame
    // dimensions and in the pixel offset the render thread computes from the
    // SW_SIZE/SW_STRIDE params it passes to mpv_render_context_render.
    BufferedImage customFrame = player.getSwFrame();
    assertThat(customFrame.getWidth()).isEqualTo(640);
    assertThat(customFrame.getHeight()).isEqualTo(360);
    assertThat(customFrame.getRGB(3, 5) & 0xFFFFFF).isEqualTo(0x00FF80);
  }

  @Test
  void shouldPassSwApiType_whenRenderContextCreate() {
    player = newPlayerWithSoftwareApi();
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();

    player.initialize();

    // The api-type is captured synchronously during render context creation,
    // so no render call is required (and stubbing it would be racy/unnecessary).
    assertThat(apiTypeAtCreate.get()).isEqualTo("sw");
  }

  @Test
  void shouldCreatePlayerWithSoftwareApi_whenCreateWithConfig() {
    try (MockedStatic<Libmpv> mockedLibmpv = mockStatic(Libmpv.class)) {
      mockedLibmpv.when(() -> Libmpv.load(anyString())).thenReturn(mpv);

      MpvPlayer created = MpvPlayer.create(new MpvConfig().renderApi(MpvConfig.RenderApi.SOFTWARE));

      assertThat(created).isNotNull();
    }
  }

  // ------------------------------------------------------------------
  // helpers
  // ------------------------------------------------------------------

  private MpvPlayer newPlayerWithSoftwareApi() {
    return new MpvPlayer(mpv, new MpvConfig().renderApi(MpvConfig.RenderApi.SOFTWARE));
  }

  private void stubCreate() {
    when(mpv.mpv_create()).thenReturn(handle);
  }

  private void stubWaitEvent() {
    when(mpv.mpv_wait_event(any(), anyDouble())).thenAnswer(invocation -> {
      try {
        // The queue is always empty in this test, so the poll timeout paces the
        // event loop the same way a sleep would, without busy spinning.
        return eventQueue.poll(50, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      }
    });
  }

  private void stubRenderContextCreate() {
    when(mpv.mpv_render_context_create(any(PointerByReference.class), any(), any()))
        .thenAnswer(invocation -> {
          captureApiType(invocation.getArgument(2));
          int rc = renderContextCreateResult;
          if (rc == 0) {
            ((PointerByReference) invocation.getArgument(0)).setValue(renderCtx);
          }
          return rc;
        });
  }

  /**
   * Reads the api-type string from the packed render params while they are
   * still alive (inside the stubbed call) and stores it for later assertion.
   */
  private void captureApiType(Pointer params) {
    for (long off = 0; ; off += 16) {
      int type = params.getInt(off);
      if (type == 0) {
        break;
      }
      if (type == PARAM_API_TYPE) {
        apiTypeAtCreate.set(params.getPointer(off + 8).getString(0));
      }
    }
  }

  /**
   * Stubs the render call so that it writes a single bgr0 pixel at (x, y) into
   * the native buffer the player passes as SW render target, then reports
   * success. The buffer layout (width, stride) is read from the packed render
   * params the same way the native code does.
   */
  private void stubRenderWritingPixel(int x, int y, int r, int g, int b) {
    when(mpv.mpv_render_context_render(any(), any())).thenAnswer(invocation -> {
      Pointer params = invocation.getArgument(1);
      long stride = 0;
      Pointer buffer = null;
      for (long off = 0; ; off += 16) {
        int type = params.getInt(off);
        if (type == 0) {
          break;
        }
        Pointer data = params.getPointer(off + 8);
        switch (type) {
          case PARAM_SW_SIZE -> {
            // the frame size is not needed: the pixel offset uses stride only
          }
          case PARAM_SW_STRIDE -> stride = data.getLong(0);
          case PARAM_SW_POINTER -> buffer = data;
          default -> {
            // other params are not needed here
          }
        }
      }
      long pixelOff = (long) y * stride + (long) x * 4;
      buffer.setByte(pixelOff, (byte) b);
      buffer.setByte(pixelOff + 1, (byte) g);
      buffer.setByte(pixelOff + 2, (byte) r);
      buffer.setByte(pixelOff + 3, (byte) 0);
      return 0;
    });
  }
}