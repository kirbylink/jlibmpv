package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for {@link MpvPlayer} against a mocked {@link Libmpv} binding.
 *
 * <p>All stubbing happens before {@link MpvPlayer#initialize()} starts the
 * event thread, because the event thread calls {@code mpv_wait_event} on the
 * mock continuously and stubbing concurrently with it is racy. Behaviour that
 * must vary per test (property values, render context creation result) is
 * therefore routed through mutable state read inside the answers.</p>
 */
@ExtendWith(MockitoExtension.class)
class MpvPlayerTest {

  @Mock
  private Libmpv mpv;

  private final Map<String, Double> propertyValues = new ConcurrentHashMap<>();
  private final AtomicInteger renderContextCreateResult = new AtomicInteger(0);

  private Pointer handle;
  private Pointer renderCtx;
  private MpvPlayer player;

  @BeforeEach
  void setUp() {
    handle = new Memory(16);
    renderCtx = new Memory(16);
    player = new MpvPlayer(mpv);

    lenient().when(mpv.mpv_create()).thenReturn(handle);
    // The mock returns immediately (no real timeout), so the answer sleeps a
    // little to keep the event loop from hammering the mock.
    lenient().when(mpv.mpv_wait_event(any(), anyDouble())).thenAnswer(invocation -> {
      Thread.sleep(10);
      return null;
    });
    lenient().when(mpv.mpv_render_context_create(any(PointerByReference.class), any(), any()))
        .thenAnswer(invocation -> {
          int rc = renderContextCreateResult.get();
          if (rc == 0) {
            ((PointerByReference) invocation.getArgument(0)).setValue(renderCtx);
          }
          return rc;
        });
    lenient().when(mpv.mpv_get_property(any(), any(), anyInt(), any()))
        .thenAnswer(invocation -> {
          Double value = propertyValues.get(invocation.getArgument(1));
          if (value == null) {
            return -1;
          }
          ((Memory) invocation.getArgument(3)).setDouble(0, value);
          return 0;
        });
  }

  @AfterEach
  void tearDown() {
    player.close();
  }

  // ------------------------------------------------------------------
  // lifecycle
  // ------------------------------------------------------------------

  @Test
  void shouldThrow_whenInitializeCalledTwice() {
    player.initialize();

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("already initialized");
  }

  @Test
  void shouldThrow_whenMpvCreateReturnsNull() {
    when(mpv.mpv_create()).thenReturn(null);

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_create");
  }

  @Test
  void shouldDestroyHandle_whenMpvInitializeFails() {
    when(mpv.mpv_initialize(handle)).thenReturn(-1);

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_initialize");

    verify(mpv).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldApplyBaseOptions_whenInitialized() {
    player.initialize();

    verify(mpv).mpv_set_option_string(handle, "vo", "libmpv");
    verify(mpv).mpv_set_option_string(handle, "config", "no");
    verify(mpv).mpv_set_option_string(handle, "keep-open", "yes");
    verify(mpv).mpv_set_option_string(handle, "pause", "yes");
    verify(mpv).mpv_set_option_string(handle, "hr-seek", "yes");
  }

  @Test
  void shouldStartPlaying_whenStartPausedIsFalse() {
    player.setStartPaused(false);
    player.initialize();

    verify(mpv).mpv_set_option_string(handle, "pause", "no");
  }

  @Test
  void shouldObservePlaybackProperties_whenInitialized() {
    player.initialize();

    verify(mpv).mpv_observe_property(handle, 0L, "time-pos", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_observe_property(handle, 0L, "duration", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_observe_property(handle, 0L, "framerate", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_request_log_messages(handle, "info");
  }

  @Test
  void shouldDestroyHandle_whenClose() {
    player.initialize();

    player.close();

    verify(mpv).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldDoNothing_whenCloseBeforeInitialize() {
    player.close();

    verify(mpv, never()).mpv_terminate_destroy(any());
  }

  @Test
  void shouldDestroyHandleOnlyOnce_whenCloseCalledTwice() {
    player.initialize();

    player.close();
    player.close();

    verify(mpv, times(1)).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldDestroyHandleAsynchronously_whenCloseAsync() {
    player.initialize();

    player.closeAsync();

    verify(mpv, timeout(2000)).mpv_terminate_destroy(handle);
  }

  // ------------------------------------------------------------------
  // file loading
  // ------------------------------------------------------------------

  @Test
  void shouldThrow_whenLoadFileBeforeInitialize() {
    assertThatThrownBy(() -> player.loadFile("/tmp/video.mkv"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not initialized");
  }

  @Test
  void shouldDeferLoadFile_whenRenderContextNotReady() {
    player.initialize();

    player.loadFile("/tmp/video.mkv");

    verify(mpv, never()).mpv_command(any(), any(String[].class));
  }

  @Test
  void shouldIssueLoadFile_whenRenderContextReady() {
    player.initialize();
    player.onGlInit();
    assertThat(player.isRenderCtxReady()).isTrue();

    player.loadFile("/tmp/video.mkv");

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"loadfile", "/tmp/video.mkv"})));
  }

  @Test
  void shouldIssuePendingFile_whenOnGlInit() {
    player.initialize();
    player.loadFile("/tmp/video.mkv");

    player.onGlInit();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"loadfile", "/tmp/video.mkv"})));
  }

  // ------------------------------------------------------------------
  // GL render context
  // ------------------------------------------------------------------

  @Test
  void shouldThrow_whenRenderContextCreationFails() {
    player.initialize();
    renderContextCreateResult.set(-1);

    assertThatThrownBy(() -> player.onGlInit())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_render_context_create");

    assertThat(player.isRenderCtxReady()).isFalse();
  }

  @Test
  void shouldCreateRenderContext_whenOnGlInit() {
    player.initialize();

    player.onGlInit();

    verify(mpv).mpv_render_context_create(any(PointerByReference.class), eq(handle), any());
    assertThat(player.isRenderCtxReady()).isTrue();
  }

  @Test
  void shouldDoNothing_whenOnGlDisplayWithoutRenderContext() {
    player.initialize();

    player.onGlDisplay(640, 480);

    verify(mpv, never()).mpv_render_context_render(any(), any());
  }

  @Test
  void shouldRenderFrame_whenOnGlDisplayWithRenderContext() {
    player.initialize();
    player.onGlInit();

    player.onGlDisplay(640, 480);

    verify(mpv).mpv_render_context_render(eq(renderCtx), any());
  }

  @Test
  void shouldFreeRenderContext_whenOnGlDispose() {
    player.initialize();
    player.onGlInit();

    player.onGlDispose();

    verify(mpv).mpv_render_context_free(renderCtx);
    assertThat(player.isRenderCtxReady()).isFalse();
  }

  // ------------------------------------------------------------------
  // transport
  // ------------------------------------------------------------------

  @Test
  void shouldSendPauseCommand_whenPause() {
    player.initialize();

    player.pause();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"set_property", "pause", "yes"})));
  }

  @Test
  void shouldSendPlayCommand_whenPlay() {
    player.initialize();

    player.play();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"set_property", "pause", "no"})));
  }

  @Test
  void shouldSendCycleCommand_whenTogglePlay() {
    player.initialize();

    player.togglePlay();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(args, new String[] {"cycle", "pause"})));
  }

  @Test
  void shouldSeekAbsolute_whenSeek() {
    player.initialize();

    player.seek(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "5.0", "absolute", "exact"})));
  }

  @Test
  void shouldSeekRelative_whenSeekRelative() {
    player.initialize();

    player.seekRelative(-1.5);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "-1.5", "relative", "exact"})));
  }

  @Test
  void shouldSendFrameStepCommands() {
    player.initialize();

    player.frameStep();
    player.frameBackStep();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(args, new String[] {"frame_step"})));
    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(args, new String[] {"frame_back_step"})));
  }

  @Test
  void shouldSeekByDefaultFramerate_whenFrameStepTen() {
    player.initialize();

    player.frameStepTen();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "0.4", "relative", "exact"})));
  }

  @Test
  void shouldSeekByDefaultFramerate_whenFrameBackStepTen() {
    player.initialize();

    player.frameBackStepTen();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "-0.4", "relative", "exact"})));
  }

  @Test
  void shouldDropCommands_whenNotInitialized() {
    player.play();
    player.pause();
    player.seek(1.0);

    verify(mpv, never()).mpv_command(any(), any(String[].class));
  }

  @Test
  void shouldConvertFramesUsingDefaultFramerate_whenNoFramerateCached() {
    assertThat(player.framesToSeconds(25)).isEqualTo(1.0);
  }

  @Test
  void shouldReadCurrentTimeFromMpv_whenNotCached() {
    player.initialize();
    propertyValues.put("time-pos", 3.5);

    double time = player.getCurrentTime();

    assertThat(time).isEqualTo(3.5);
  }

  @Test
  void shouldReadDurationFromMpv_whenNotCached() {
    player.initialize();
    propertyValues.put("duration", 120.0);

    double duration = player.getDuration();

    assertThat(duration).isEqualTo(120.0);
  }

  @Test
  void shouldSeekKeyframeForward_whenSecondsGiven() {
    player.initialize();
    propertyValues.put("time-pos", 10.0);

    player.seekKeyframeForward(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "15.0", "absolute", "exact"})));
  }

  @Test
  void shouldSeekKeyframeBackward_whenSecondsGiven() {
    player.initialize();
    propertyValues.put("time-pos", 10.0);

    player.seekKeyframeBackward(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(
            args, new String[] {"seek", "5.0", "absolute-backward", "exact"})));
  }
}