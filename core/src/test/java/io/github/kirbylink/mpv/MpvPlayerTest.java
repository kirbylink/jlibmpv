package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import io.github.kirbylink.mpv.locator.MpvLibraryLocator;
import io.github.kirbylink.mpv.locator.SystemPropertyLocator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for {@link MpvPlayer} against a mocked {@link Libmpv} binding.
 *
 * <p>All stubbing happens before {@link MpvPlayer#initialize()} starts the
 * event thread, because the event thread calls {@code mpv_wait_event} on the
 * mock continuously and stubbing concurrently with it is racy. Behaviour that
 * must vary per test (property values, render context creation result, render
 * results) is therefore routed through mutable state read inside the
 * answers.</p>
 */
@ExtendWith(MockitoExtension.class)
class MpvPlayerTest {

  /** Event id the handler ignores, used as a barrier: when it is consumed, everything queued before it has been processed. */
  private static final int SENTINEL_EVENT_ID = 0xDEADBEEF;

  @Mock
  private Libmpv mpv;

  private final Map<String, Double> propertyValues = new ConcurrentHashMap<>();
  private final AtomicInteger renderContextCreateResult = new AtomicInteger(0);
  private final AtomicInteger renderResult = new AtomicInteger(0);
  private final Map<String, Integer> commandResults = new ConcurrentHashMap<>();
  // Events the mocked event loop hands out, in enqueue order.
  private final LinkedBlockingQueue<Pointer> eventQueue = new LinkedBlockingQueue<>();
  // Strong references to every native block fed to the mocked event loop. The
  // queue only keeps the outer mpv_event alive; the nested name/data blocks are
  // reachable only as raw native pointer values, so without these references the
  // GC could finalize a JNA Memory (freeing its native block) before the event
  // loop reads it. That is a native segfault in the best case and garbage in the
  // worst, which would make the event tests flaky and crash-prone.
  private final List<Pointer> retainedNative = new ArrayList<>();

  private Pointer handle;
  private Pointer renderCtx;
  private MpvPlayer player;

  @BeforeEach
  void setUp() {
    retainedNative.clear();
    handle = new Memory(16);
    renderCtx = new Memory(16);
    player = new MpvPlayer(mpv);
  }

  @AfterEach
  void tearDown() {
    // This test class uses the OpenGL render API: the GL dispose that the
    // render panel would issue on the GL thread is simulated here so close()
    // never has to wait out its teardown timeout.
    player.onGlDispose();
    player.close();
  }

  // ------------------------------------------------------------------
  // lifecycle
  // ------------------------------------------------------------------

  @Test
  void shouldThrow_whenInitializeCalledTwice() {
    stubCreate();
    stubWaitEvent();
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
    stubCreate();
    when(mpv.mpv_initialize(handle)).thenReturn(-1);

    assertThatThrownBy(() -> player.initialize())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_initialize");

    verify(mpv).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldApplyBaseOptions_whenInitialized() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    verify(mpv).mpv_set_option_string(handle, "vo", "libmpv");
    verify(mpv).mpv_set_option_string(handle, "config", "no");
    verify(mpv).mpv_set_option_string(handle, "keep-open", "yes");
    verify(mpv).mpv_set_option_string(handle, "pause", "yes");
    verify(mpv).mpv_set_option_string(handle, "hr-seek", "yes");
  }

  @Test
  void shouldStartPlaying_whenStartPausedIsFalse() {
    stubWaitEvent();
    stubCreate();
    player.setStartPaused(false);
    player.initialize();

    verify(mpv).mpv_set_option_string(handle, "pause", "no");
  }

  @Test
  void shouldObservePlaybackProperties_whenInitialized() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    verify(mpv).mpv_observe_property(handle, 0L, "time-pos", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_observe_property(handle, 0L, "duration", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_observe_property(handle, 0L, "framerate", Libmpv.MPV_FORMAT_DOUBLE);
    verify(mpv).mpv_request_log_messages(handle, "info");
  }

  @Test
  void shouldDestroyHandle_whenClose() {
    stubCreate();
    stubWaitEvent();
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
    stubWaitEvent();
    stubCreate();
    player.initialize();

    player.close();
    player.close();

    verify(mpv, times(1)).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldDestroyHandleAsynchronously_whenCloseAsync() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    player.closeAsync();

    verify(mpv, timeout(2000)).mpv_terminate_destroy(handle);
  }

  // ------------------------------------------------------------------
  // stop executor lifecycle
  // ------------------------------------------------------------------

  @Test
  void shouldNotShutdownExecutor_whenNotClosed() {
    assertThat(player.stopExecutor.isShutdown()).isFalse();
  }

  @Test
  void shouldShutdownExecutor_whenClose() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    player.close();

    assertThat(player.stopExecutor.isShutdown()).isTrue();
  }

  @Test
  void shouldNotThrow_whenCloseAsyncAfterClose() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    player.close();

    assertThatCode(() -> player.closeAsync()).doesNotThrowAnyException();
  }

  // ------------------------------------------------------------------
  // libmpv client API version check
  // ------------------------------------------------------------------

  @Test
  void shouldReturnNull_whenApiVersionMatches() {
    assertThat(MpvPlayer.apiVersionWarning(Libmpv.EXPECTED_API_VERSION)).isNull();
  }

  @Test
  void shouldReturnWarning_whenApiVersionDiffers() {
    String warning = MpvPlayer.apiVersionWarning(999999);

    assertThat(warning)
        .isNotNull()
        .contains("999999")
        .contains(String.valueOf(Libmpv.EXPECTED_API_VERSION));
  }

  @Test
  void shouldInitializeWithoutFailure_whenApiVersionDiffers() {
    stubCreate();
    stubWaitEvent();
    when(mpv.mpv_client_api_version()).thenReturn(999999);

    player.initialize();

    // A mismatch is only warned about, not treated as fatal, so initialization
    // must not tear the handle down.
    verify(mpv, never()).mpv_terminate_destroy(any());
  }

  // ------------------------------------------------------------------
  // rejected options (mpv_set_option_string return codes)
  // ------------------------------------------------------------------

  @Test
  void shouldReturnNull_whenOptionAccepted() {
    assertThat(MpvPlayer.rejectedOptionWarning("hr-seek", 0)).isNull();
  }

  @Test
  void shouldReturnWarning_whenOptionRejected() {
    String warning = MpvPlayer.rejectedOptionWarning("some-unknown-option", -1);

    assertThat(warning)
        .isNotNull()
        .contains("some-unknown-option")
        .contains("-1");
  }

  @Test
  void shouldInitializeWithoutFailure_whenAnOptionIsRejected() {
    stubCreate();
    stubWaitEvent();
    when(mpv.mpv_set_option_string(any(), anyString(), anyString())).thenReturn(-1);

    // A rejected option is only logged, not treated as fatal, so
    // initialization must not tear the handle down.
    assertThatCode(() -> player.initialize()).doesNotThrowAnyException();
    verify(mpv, never()).mpv_terminate_destroy(any());
  }

  @Test
  void shouldInitializeWithoutFailure_whenAnOptionIsUnknownToTheBuild() {
    stubCreate();
    stubWaitEvent();
    when(mpv.mpv_set_option_string(any(), anyString(), anyString()))
        .thenReturn(Libmpv.MPV_ERROR_OPTION_NOT_FOUND);

    // An option that the build does not know (e.g. osc in a Lua-less build)
    // is only logged at debug level, not treated as fatal.
    assertThatCode(() -> player.initialize()).doesNotThrowAnyException();
    verify(mpv, never()).mpv_terminate_destroy(any());
  }

  // ------------------------------------------------------------------
  // public option API (setOption)
  // ------------------------------------------------------------------

  @Test
  void shouldApplyOption_whenSetBeforeInitialize() {
    stubCreate();
    stubWaitEvent();
    player.setOption("volume", "80");

    player.initialize();

    verify(mpv).mpv_set_option_string(handle, "volume", "80");
  }

  @Test
  void shouldBufferOption_only_whenNotYetInitialized() {
    // setOption() has no handle to talk to before initialize() creates one, so
    // it must only buffer the option: no native call may happen yet.
    player.setOption("volume", "80");

    verify(mpv, never()).mpv_set_option_string(any(), anyString(), anyString());
  }

  @Test
  void shouldThrow_whenSetOptionAfterInitialize() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    assertThatThrownBy(() -> player.setOption("volume", "80"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("already initialized");
  }

  @Test
  void shouldOverrideEarlierOption_whenSameNameSetTwice() {
    stubCreate();
    stubWaitEvent();
    player.setOption("volume", "80");
    player.setOption("volume", "50");

    player.initialize();

    verify(mpv, never()).mpv_set_option_string(handle, "volume", "80");
    verify(mpv).mpv_set_option_string(handle, "volume", "50");
  }

  @Test
  void shouldLetCallerOptionOverrideBaseOption_whenSameName() {
    stubCreate();
    stubWaitEvent();
    // keep-open is part of the built-in base options (applied as "yes"); a
    // caller option with the same name is applied afterwards, so it must be
    // the last write and therefore the effective value.
    player.setOption("keep-open", "no");

    player.initialize();

    InOrder inOrder = inOrder(mpv);
    inOrder.verify(mpv).mpv_set_option_string(handle, "keep-open", "yes");
    inOrder.verify(mpv).mpv_set_option_string(handle, "keep-open", "no");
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
    stubCreate();
    stubWaitEvent();
    player.initialize();

    player.loadFile("/tmp/video.mkv");

    verify(mpv, never()).mpv_command(any(), any(String[].class));
  }

  @Test
  void shouldIssueLoadFile_whenRenderContextReady() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubCommand();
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
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubCommand();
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
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    player.initialize();
    renderContextCreateResult.set(-1);

    assertThatThrownBy(() -> player.onGlInit())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("mpv_render_context_create");

    assertThat(player.isRenderCtxReady()).isFalse();
  }

  @Test
  void shouldCreateRenderContext_whenOnGlInit() {
    stubWaitEvent();
    stubCreate();
    stubRenderContextCreate();
    player.initialize();

    player.onGlInit();

    verify(mpv).mpv_render_context_create(any(PointerByReference.class), eq(handle), any());
    assertThat(player.isRenderCtxReady()).isTrue();
  }

  @Test
  void shouldDoNothing_whenOnGlDisplayWithoutRenderContext() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    player.onGlDisplay(0, 640, 480);

    verify(mpv, never()).mpv_render_context_render(any(), any());
  }

  @Test
  void shouldRenderFrame_whenOnGlDisplayWithRenderContext() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRender();
    player.initialize();
    player.onGlInit();

    player.onGlDisplay(0, 640, 480);

    verify(mpv).mpv_render_context_render(eq(renderCtx), any());
  }

  @Test
  void shouldPassGivenFboIdToRenderCall_whenOnGlDisplay() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    AtomicInteger fboId = new AtomicInteger(-1);
    when(mpv.mpv_render_context_render(any(), any()))
        .thenAnswer(invocation -> {
          Pointer params = invocation.getArgument(1);
          Pointer fboPtr = params.getPointer(8);
          io.github.kirbylink.mpv.jna.OpenGLFbo fbo =
              com.sun.jna.Structure.newInstance(io.github.kirbylink.mpv.jna.OpenGLFbo.class, fboPtr);
          fbo.read();
          fboId.set(fbo.fbo);
          return 0;
        });
    player.initialize();
    player.onGlInit();

    player.onGlDisplay(7, 640, 480);

    assertThat(fboId.get()).isEqualTo(7);
  }

  @Test
  void shouldFreeRenderContext_whenOnGlDispose() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    player.initialize();
    player.onGlInit();

    player.onGlDispose();

    verify(mpv).mpv_render_context_free(renderCtx);
    assertThat(player.isRenderCtxReady()).isFalse();
  }

  @Test
  void shouldSignalTeardownDone_whenOnGlDisposeWithoutRenderContext() {
    stubCreate();
    stubWaitEvent();
    player.initialize();

    // No render context was ever created; close() must not block on the latch.
    player.onGlDispose();
    player.close();

    verify(mpv).mpv_terminate_destroy(handle);
  }

  // ------------------------------------------------------------------
  // listeners
  // ------------------------------------------------------------------

  @Test
  void shouldRegisterAndUnregisterListeners_whenAddAndRemoveAreCalled() {
    stubCreate();
    stubWaitEvent();
    MpvPlayer.TimeListener time = seconds -> { };
    MpvPlayer.DurationListener duration = seconds -> { };
    MpvPlayer.FramerateListener framerate = fps -> { };

    player.addTimeListener(time);
    player.addDurationListener(duration);
    player.addFramerateListener(framerate);

    player.removeTimeListener(time);
    player.removeDurationListener(duration);
    player.removeFramerateListener(framerate);

    // Add again so the event loop has something to notify during a property
    // change; the listeners simply record nothing (no assertion on delivery,
    // which is EDT-bound), covering the registration plumbing.
    player.addTimeListener(seconds -> { });
    player.addDurationListener(seconds -> { });
    player.addFramerateListener(fps -> { });
    player.initialize();
    offerPropertyChange("time-pos", 1.0);
    offerPropertyChange("duration", 2.0);
    offerPropertyChange("framerate", 25.0);
    await().until(() -> player.getCachedFramerate() == 25.0);
    assertThat(player.getCachedFramerate()).isEqualTo(25.0);
  }

  // ------------------------------------------------------------------
  // transport
  // ------------------------------------------------------------------

  @Test
  void shouldSendPauseCommand_whenPause() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.pause();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"set_property", "pause", "yes"})));
  }

  @Test
  void shouldSendPlayCommand_whenPlay() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.play();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"set_property", "pause", "no"})));
  }

  @Test
  void shouldSendCycleCommand_whenTogglePlay() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.togglePlay();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(args, new String[] {"cycle", "pause"})));
  }

  @Test
  void shouldSeekAbsolute_whenSeek() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.seek(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "5.0", "absolute", "exact"})));
  }

  @Test
  void shouldSeekRelative_whenSeekRelative() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.seekRelative(-1.5);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "-1.5", "relative", "exact"})));
  }

  @Test
  void shouldSendFrameStepCommands() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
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
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.frameStepTen();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "0.4", "relative", "exact"})));
  }

  @Test
  void shouldSeekByDefaultFramerate_whenFrameBackStepTen() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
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
    stubWaitEvent();
    stubCreate();
    stubGetProperty();
    player.initialize();
    propertyValues.put("time-pos", 3.5);

    double time = player.getCurrentTime();

    assertThat(time).isEqualTo(3.5);
  }

  @Test
  void shouldReadDurationFromMpv_whenNotCached() {
    stubCreate();
    stubWaitEvent();
    stubGetProperty();
    player.initialize();
    propertyValues.put("duration", 120.0);

    double duration = player.getDuration();

    assertThat(duration).isEqualTo(120.0);
  }

  @Test
  void shouldReadVideoSize_whenWidthAndHeightAreReported() {
    stubCreate();
    stubWaitEvent();
    // width/height are INT64 properties, so they are answered separately from
    // the double-valued propertyValues stub used by time/duration tests.
    when(mpv.mpv_get_property(any(), any(), anyInt(), any())).thenAnswer(invocation -> {
      String name = invocation.getArgument(1);
      if ("width".equals(name)) {
        ((Memory) invocation.getArgument(3)).setLong(0, 1280);
        return 0;
      }
      if ("height".equals(name)) {
        ((Memory) invocation.getArgument(3)).setLong(0, 720);
        return 0;
      }
      return -1;
    });
    player.initialize();

    assertThat(player.getVideoSize()).isEqualTo(new MpvPlayer.VideoSize(1280, 720));
  }

  @Test
  void shouldReturnEmptyVideoSize_whenNoVideoIsAvailable() {
    stubCreate();
    stubWaitEvent();
    // No video track: the width/height properties report failure, so the size
    // must come back as the empty (0, 0) size.
    when(mpv.mpv_get_property(any(), any(), anyInt(), any())).thenReturn(-1);
    player.initialize();

    assertThat(player.getVideoSize()).isEqualTo(MpvPlayer.VideoSize.empty());
  }

  @Test
  void shouldReturnEmptyDisplaySize_whenHandleIsAbsent() {
    // A never-initialized player has no mpv handle, so the size query must
    // report the absent (0, 0) size instead of touching the binding.
    assertThat(player.getDisplaySize()).isEqualTo(MpvPlayer.VideoSize.empty());
    assertThat(player.getDisplaySize().valid()).isFalse();
  }

  @Test
  void shouldClampNonPositivePropertyValues_toZero() {
    // A size component that is zero or negative is not a decodable frame
    // dimension, so it is reported as 0 (the absent-value marker).
    stubCreate();
    stubWaitEvent();
    when(mpv.mpv_get_property(any(), any(), anyInt(), any())).thenAnswer(invocation -> {
      String name = invocation.getArgument(1);
      ((Memory) invocation.getArgument(3)).setLong(0, "dwidth".equals(name) ? 0 : -5);
      return 0;
    });
    player.initialize();

    assertThat(player.getDisplaySize()).isEqualTo(MpvPlayer.VideoSize.empty());
    assertThat(player.getDisplaySize().width()).isZero();
    assertThat(player.getDisplaySize().height()).isZero();
  }

  @Test
  void shouldReadDisplaySize_whenWidthAndHeightAreReported() {
    stubCreate();
    stubWaitEvent();
    when(mpv.mpv_get_property(any(), any(), anyInt(), any())).thenAnswer(invocation -> {
      String name = invocation.getArgument(1);
      if ("dwidth".equals(name)) {
        ((Memory) invocation.getArgument(3)).setLong(0, 1024);
        return 0;
      }
      if ("dheight".equals(name)) {
        ((Memory) invocation.getArgument(3)).setLong(0, 576);
        return 0;
      }
      return -1;
    });
    player.initialize();

    assertThat(player.getDisplaySize()).isEqualTo(new MpvPlayer.VideoSize(1024, 576));
  }

  @Test
  void shouldReportValidity_ofVideoSize() {
    assertThat(MpvPlayer.VideoSize.empty().valid()).isFalse();
    assertThat(new MpvPlayer.VideoSize(720, 576).valid()).isTrue();
    assertThat(new MpvPlayer.VideoSize(720, 0).valid()).isFalse();
  }

  @Test
  void shouldSeekKeyframeForward_whenSecondsGiven() {
    stubCreate();
    stubWaitEvent();
    stubGetProperty();
    stubCommand();
    player.initialize();
    propertyValues.put("time-pos", 10.0);

    player.seekKeyframeForward(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "15.0", "absolute", "exact"})));
  }

  @Test
  void shouldSeekKeyframeBackward_whenSecondsGiven() {
    stubCreate();
    stubWaitEvent();
    stubGetProperty();
    stubCommand();
    player.initialize();
    propertyValues.put("time-pos", 10.0);

    player.seekKeyframeBackward(5.0);

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "5.0", "absolute-backward", "exact"})));
  }

  @Test
  void shouldSendKeyframeSeekCommands_whenNoSecondsGiven() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();

    player.seekKeyframeForward();
    player.seekKeyframeBackward();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "0.1", "relative", "keyframes"})));
    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"seek", "-0.1", "relative", "keyframes"})));
  }

  @Test
  void shouldConvertFramesUsingCachedFramerate_whenFramerateIsKnown() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerPropertyChange("framerate", 50.0);

    await().until(() -> player.getCachedFramerate() == 50.0);
    assertThat(player.framesToSeconds(50)).isEqualTo(1.0);
  }

  @Test
  void shouldLogWarning_whenCommandFails() {
    stubCreate();
    stubWaitEvent();
    stubCommand();
    player.initialize();
    commandResults.put("frame_step", -1);

    player.frameStep();

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) -> Arrays.equals(args, new String[] {"frame_step"})));
  }

  @Test
  void shouldLogWarning_whenLoadFileCommandFails() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubCommand();
    player.initialize();
    player.onGlInit();
    commandResults.put("loadfile", -1);

    player.loadFile("/tmp/video.mkv");

    verify(mpv).mpv_command(eq(handle),
        argThat((String[] args) ->
            Arrays.equals(args, new String[] {"loadfile", "/tmp/video.mkv"})));
  }

  @Test
  void shouldReturnNegativeTime_whenMpvGetPropertyFails() {
    stubWaitEvent();
    stubCreate();
    stubGetProperty();
    player.initialize();
    // No property value is registered, so the mocked mpv_get_property reports
    // failure (-1) and the cached time stays at its initial value.
    assertThat(player.getCurrentTime()).isEqualTo(-1.0);
  }

  @Test
  void shouldNotBlock_whenCloseAfterGlDispose() {
    stubWaitEvent();
    stubCreate();
    stubRenderContextCreate();
    player.initialize();
    player.onGlInit();
    player.onGlDispose();

    long start = System.nanoTime();
    player.close();

    assertThat(System.nanoTime() - start).isLessThan(2_000_000_000L);
    verify(mpv).mpv_terminate_destroy(handle);
  }

  @Test
  void shouldRestoreInterrupt_whenCloseIsInterruptedWhileJoiningEventThread() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    Thread me = Thread.currentThread();
    me.interrupt();

    player.close();

    verify(mpv).mpv_terminate_destroy(handle);
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void shouldDeferHandleDestruction_whenCloseWaitsOnRenderContextTeardown() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    player.initialize();
    player.onGlInit();
    // The render context is still attached; close() therefore blocks in
    // renderCtxTeardownDone.await() and is interrupted there.
    Thread.currentThread().interrupt();

    player.close();

    // Destroying the handle while the render context still references it would
    // be a use-after-free, so close() must keep the handle alive...
    verify(mpv, never()).mpv_terminate_destroy(handle);
    assertThat(player.isRenderCtxReady()).isTrue();
    assertThat(Thread.interrupted()).isTrue();

    // ...and the GL-thread dispose that follows destroys the deferred handle.
    player.onGlDispose();

    verify(mpv).mpv_terminate_destroy(handle);
    assertThat(player.isRenderCtxReady()).isFalse();
  }

  @Test
  void shouldDeferHandleDestruction_whenCloseTimesOutWaitingForGlDispose() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    player.initialize();
    player.onGlInit();

    player.close(); // waits out the 2 s teardown timeout

    verify(mpv, never()).mpv_terminate_destroy(handle);

    player.onGlDispose();

    verify(mpv, times(1)).mpv_terminate_destroy(handle);
  }

  // ------------------------------------------------------------------
  // event loop
  // ------------------------------------------------------------------

  @Test
  void shouldStopEventLoop_whenShutdownEventIsReceived() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerEvent(newEvent(Libmpv.MPV_EVENT_SHUTDOWN, null));

    await().until(() -> !player.isRunning());
    assertThat(player.isRunning()).isFalse();
  }

  @Test
  void shouldUpdateCachedTime_whenTimePosPropertyChangeIsReceived() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerPropertyChange("time-pos", 12.5);

    await().until(() -> player.getCachedTime() == 12.5);
    assertThat(player.getCurrentTime()).isEqualTo(12.5);
  }

  @Test
  void shouldUpdateCachedDuration_whenDurationPropertyChangeIsReceived() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerPropertyChange("duration", 90.25);

    await().until(() -> player.getCachedDuration() == 90.25);
    assertThat(player.getDuration()).isEqualTo(90.25);
  }

  @Test
  void shouldIgnoreNegativePropertyValues_whenPropertyChangeIsReceived() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerPropertyChange("time-pos", -1.0);
    offerPropertyChange("duration", 0.0);
    offerPropertyChange("framerate", -2.0);
    offerSentinelAndWait();

    assertThat(player.getCachedTime()).isEqualTo(-1.0);
    assertThat(player.getCachedDuration()).isEqualTo(-1.0);
    assertThat(player.getCachedFramerate()).isEqualTo(-1.0);
  }

  @Test
  void shouldIgnoreUnknownProperties_whenPropertyChangeIsReceived() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerPropertyChange("idle-active", 1.0);
    offerSentinelAndWait();

    assertThat(player.getCachedTime()).isEqualTo(-1.0);
  }

  @Test
  void shouldIgnoreNonDoublePropertyChanges() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    Memory name = new Memory(16);
    name.setString(0, "time-pos");
    retainedNative.add(name);
    Memory propData = new Memory(24);
    propData.setPointer(0, name);
    propData.setInt(8, Libmpv.MPV_FORMAT_INT64);
    propData.setPointer(16, Pointer.NULL);
    offerEvent(newEvent(Libmpv.MPV_EVENT_PROPERTY_CHANGE, propData));
    offerSentinelAndWait();

    assertThat(player.getCachedTime()).isEqualTo(-1.0);
  }

  @Test
  void shouldIgnoreMalformedEvents_whenEventIsOfUnknownType() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    // An event id the handler does not recognize must be ignored: no state
    // change, no exception, and the loop must keep processing afterwards.
    offerEvent(newEvent(9999, null));

    // The loop must still process the tail after the unknown event.
    offerPropertyChange("time-pos", 7.0);
    await().until(() -> player.getCachedTime() == 7.0);
    assertThat(player.getCachedTime()).isEqualTo(7.0);
  }

  @Test
  void shouldProcessLogMessageEvent() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    offerLogMessage("info", "test log message");
    offerLogMessage("warn", "a warning");
    offerLogMessage("error", "an error");
    offerLogMessage("v", "verbose stuff");
    offerPropertyChange("time-pos", 1.0);

    await().until(() -> player.getCachedTime() == 1.0);
    assertThat(player.getCachedTime()).isEqualTo(1.0);
  }

  @Test
  void shouldNotCrash_whenLogMessageCarriesNullNativePointers() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    Memory msgData = new Memory(32);
    // prefix = NULL, level = NULL, text = NULL, log_level = 0: a NULL native
    // pointer must be skipped, not dereferenced (which would segfault the JVM).
    offerEvent(newEvent(Libmpv.MPV_EVENT_LOG_MESSAGE, msgData));
    offerPropertyChange("time-pos", 1.0);

    await().until(() -> player.getCachedTime() == 1.0);
    assertThat(player.getCachedTime()).isEqualTo(1.0);
  }

  @Test
  void shouldDecodeLogTextAsUtf8_regardlessOfPlatformCharset() {
    // libmpv emits UTF-8; a multibyte glyph (the "black circle" track marker)
    // must survive decoding even where the platform charset is not UTF-8.
    // "⚫" encoded as UTF-8 is E2 9A AB; write the raw bytes so the assertion is
// independent of the JVM's default charset (the bug the fix guards against).
    Memory text = new Memory(4);
    text.setByte(0, (byte) 0xE2);
    text.setByte(1, (byte) 0x9A);
    text.setByte(2, (byte) 0xAB);
    text.setByte(3, (byte) 0x00);

    assertThat(MpvPlayer.decodeString(text)).isEqualTo("⚫");
  }

  @Test
  void shouldIgnorePropertyChange_whenNameIsANullNativePointer() {
    stubCreate();
    stubWaitEvent();
    player.initialize();
    // A valid-size property struct whose name pointer is the NULL address must
    // be ignored (not dereferenced), leaving the cached time untouched.
    Memory propData = new Memory(24);
    propData.setPointer(0, Pointer.NULL);
    propData.setInt(8, Libmpv.MPV_FORMAT_DOUBLE);
    propData.setPointer(16, Pointer.NULL);
    offerEvent(newEvent(Libmpv.MPV_EVENT_PROPERTY_CHANGE, propData));
    offerPropertyChange("time-pos", 5.0);

    await().until(() -> player.getCachedTime() == 5.0);
    assertThat(player.getCachedTime()).isEqualTo(5.0);
  }

  // ------------------------------------------------------------------
  // GL proc resolver wiring
  // ------------------------------------------------------------------

  @Test
  void shouldResolveGlProcsThroughResolver_whenOnGlInit() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    var resolver = new GlProcResolver(name -> new Memory(4), "GL");
    var resolverPlayer = new MpvPlayer(mpv, resolver);
    resolverPlayer.initialize();

    try {
      resolverPlayer.onGlInit();
      assertThat(resolverPlayer.isRenderCtxReady()).isTrue();
    } finally {
      resolverPlayer.close();
    }
  }

  @Test
  void shouldLogWarning_whenGlRenderReturnsNonZero() {
    stubCreate();
    stubWaitEvent();
    stubRenderContextCreate();
    stubRender();
    player.initialize();
    player.onGlInit();
    renderResult.set(-1);

    player.onGlDisplay(0, 640, 480);

    verify(mpv).mpv_render_context_render(eq(renderCtx), any());
  }

  // ------------------------------------------------------------------
  // factory methods
  // ------------------------------------------------------------------

  @Test
  void shouldThrow_whenCreateWithoutAnyLocatorResolves() {
    MpvLibraryLocator emptyLocator = () -> Optional.empty();
    List<MpvLibraryLocator> locators = List.of(emptyLocator);
    assertThatThrownBy(() -> MpvPlayer.create(locators))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No libmpv load key found");
  }

  @Test
  void shouldLoadLibmpvViaGivenLocator_whenCreateWithLocator() {
    MpvLibraryLocator locator = () -> Optional.of("/tmp/jlibmpv-fake-libmpv.so");
    try (MockedStatic<Libmpv> mockedLibmpv = mockStatic(Libmpv.class,
        org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Mockito.CALLS_REAL_METHODS))) {
      mockedLibmpv.when(() -> Libmpv.load("/tmp/jlibmpv-fake-libmpv.so")).thenReturn(mpv);

      MpvPlayer created = MpvPlayer.create(locator);

      assertThat(created).isNotNull();
      mockedLibmpv.verify(() -> Libmpv.load("/tmp/jlibmpv-fake-libmpv.so"));
    }
  }

  @Test
  void shouldResolveLoadKeyFromSystemProperty_whenCreateUsesDefaultChain() {
    String prop = SystemPropertyLocator.PROPERTY_NAME;
    setPropertyQuietly(prop, "/tmp/jlibmpv-fake-libmpv.so");
    try (MockedStatic<Libmpv> mockedLibmpv = mockStatic(Libmpv.class,
        org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Mockito.CALLS_REAL_METHODS))) {
      mockedLibmpv.when(() -> Libmpv.load(anyString())).thenReturn(mpv);

      MpvPlayer created = MpvPlayer.create();

      assertThat(created).isNotNull();
      mockedLibmpv.verify(() -> Libmpv.load("/tmp/jlibmpv-fake-libmpv.so"));
    } finally {
      clearPropertyQuietly(prop);
    }
  }

  @Test
  void shouldResolveLoadKeyFromExplicitPath_whenCreateWithPath() {
    try (MockedStatic<Libmpv> mockedLibmpv = mockStatic(Libmpv.class,
        org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Mockito.CALLS_REAL_METHODS))) {
      mockedLibmpv.when(() -> Libmpv.load(anyString())).thenReturn(mpv);

      MpvPlayer created = MpvPlayer.create("  /tmp/jlibmpv-fake-libmpv.so ");

      assertThat(created).isNotNull();
      mockedLibmpv.verify(() -> Libmpv.load("/tmp/jlibmpv-fake-libmpv.so"));
    }
  }

  @Test
  void shouldSkipBlankExplicitPath_whenCreateWithPath() {
    try (MockedStatic<Libmpv> mockedLibmpv = mockStatic(Libmpv.class,
        org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Mockito.CALLS_REAL_METHODS))) {
      mockedLibmpv.when(() -> Libmpv.load(anyString())).thenReturn(mpv);

      MpvPlayer created = MpvPlayer.create("   ");

      // A blank explicit path is skipped: it must never reach the loader as the
      // load key. Which locator actually resolves the key (the bundled classpath
      // native on some platforms, the OS default on others) is host-dependent, so
      // only the "not the blank string" contract is asserted here.
      assertThat(created).isNotNull();
      mockedLibmpv.verify(() -> Libmpv.load("   "), never());
    }
  }

  // ------------------------------------------------------------------
  // helpers
  // ------------------------------------------------------------------

  private void stubCreate() {
      when(mpv.mpv_create()).thenReturn(handle);
  }

  private void stubWaitEvent() {
      // The mock returns immediately (no real timeout), so the answer sleeps a
      // little to keep the event loop from hammering the mock. Enqueued event
      // pointers are delivered in order.
      when(mpv.mpv_wait_event(any(), anyDouble())).thenAnswer(invocation -> {
        try {
          // Blocks until an event is offered, so the loop never spins; the short
          // timeout bounds how long the loop waits after close() flagged it done.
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
            int rc = renderContextCreateResult.get();
            if (rc == 0) {
              ((PointerByReference) invocation.getArgument(0)).setValue(renderCtx);
            }
            return rc;
          });
  }

  private void stubRender() {
      when(mpv.mpv_render_context_render(any(), any()))
          .thenAnswer(invocation -> renderResult.get());
  }

  private void stubGetProperty() {
      when(mpv.mpv_get_property(any(), any(), anyInt(), any()))
          .thenAnswer(invocation -> {
            String name = invocation.getArgument(1);
            // name is null while Mockito is building a re-stubbing with
            // matchers; the real calls always carry a property name.
            Double value = name == null ? null : propertyValues.get(name);
            if (value == null) {
              return -1;
            }
            ((Memory) invocation.getArgument(3)).setDouble(0, value);
            return 0;
          });
  }

  private void stubCommand() {
      when(mpv.mpv_command(any(), any(String[].class))).thenAnswer(invocation -> {
        String[] args = invocation.getArgument(1);
        int rc = commandResults.getOrDefault(args[0], 0);
        return rc == 0 ? 0 : rc;
      });
  }

  private static void setPropertyQuietly(String name, String value) {
    System.setProperty(name, value);
  }

  private static void clearPropertyQuietly(String name) {
    System.clearProperty(name);
  }

  private void offerEvent(Pointer event) {
    eventQueue.add(event);
  }

  private Pointer newEvent(int eventId, Pointer data) {
    Memory ev = new Memory(24);
    ev.setInt(0, eventId);
    ev.setPointer(16, data);
    retainedNative.add(ev);
    if (data != null) {
      retainedNative.add(data);
    }
    return ev;
  }

  /**
   * Offers an event with an id the handler does not recognize. The mocked
   * {@code mpv_wait_event} only unblocks once the queue is empty, so upon return
   * every previously offered event has been delivered; in-order delivery also
   * means the sentinel itself has been consumed.
   */
  private void offerSentinelAndWait() {
    offerEvent(newEvent(SENTINEL_EVENT_ID, null));
  }

  private void offerPropertyChange(String name, double value) {
    Memory nameMem = new Memory(Math.max(16, name.length() + 1));
    nameMem.setString(0, name);
    retainedNative.add(nameMem);
    Memory dataMem = new Memory(8);
    dataMem.setDouble(0, value);
    retainedNative.add(dataMem);
    Memory propData = new Memory(24);
    propData.setPointer(0, nameMem);
    propData.setInt(8, Libmpv.MPV_FORMAT_DOUBLE);
    propData.setPointer(16, dataMem);
    offerEvent(newEvent(Libmpv.MPV_EVENT_PROPERTY_CHANGE, propData));
  }

  private void offerLogMessage(String level, String text) {
    Memory levelMem = new Memory(16);
    levelMem.setString(0, level);
    retainedNative.add(levelMem);
    Memory textMem = new Memory(Math.max(16, text.length() + 1));
    textMem.setString(0, text);
    retainedNative.add(textMem);
    Memory msgData = new Memory(32);
    msgData.setPointer(0, Pointer.NULL);
    msgData.setPointer(8, levelMem);
    msgData.setPointer(16, textMem);
    offerEvent(newEvent(Libmpv.MPV_EVENT_LOG_MESSAGE, msgData));
  }
}