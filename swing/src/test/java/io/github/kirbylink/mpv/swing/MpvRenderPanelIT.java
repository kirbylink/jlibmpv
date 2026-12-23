package io.github.kirbylink.mpv.swing;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kirbylink.mpv.MpvPlayer;
import java.awt.BorderLayout;
import java.awt.Frame;
import java.awt.EventQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Integration test for {@link MpvRenderPanel} that drives a real JOGL canvas
 * (hence the {@code IT} suffix and the need for a display / xvfb) against a
 * mocked {@link MpvPlayer}. It verifies the panel's contract with the player
 * over the full lifecycle: the GL {@code init} and {@code display} callbacks
 * reach the player with a realized canvas, and the GL {@code dispose}
 * callback releases the render context when the panel is stopped.
 *
 * <p>All Swing setup and teardown is dispatched to the event dispatch thread,
 * exactly like a real application does; running it from the test thread would
 * leave the canvas unrealized and the GL callbacks would never fire. The
 * lifecycle is a single scenario on purpose: JOGL keeps JVM-global state
 * (shared AWT event queue, shared X11 connection), so a second canvas that is
 * created after a previous one has been disposed would never come up.</p>
 */
@ExtendWith(MockitoExtension.class)
class MpvRenderPanelIT {

  private static final int GL_TIMEOUT_MS = 15_000;

  @Mock
  private MpvPlayer player;

  private Frame frame;

  private MpvRenderPanel panel;

  @BeforeEach
  void setUp() {
    panel = new MpvRenderPanel(player);
    frame = new Frame();
    frame.setLayout(new BorderLayout());
    frame.add(panel, BorderLayout.CENTER);
    frame.setSize(640, 480);
    when(player.isRenderCtxReady()).thenReturn(true);
  }

  @AfterEach
  void tearDown() {
    try {
      EventQueue.invokeAndWait(() -> {
        frame.setVisible(false);
        frame.dispose();
        panel.stop();
      });
    } catch (Exception ignored) {
      // EDT is shutting down or already disposed: nothing left to clean up
    }
  }

  @Test
  void shouldDelegateGlCallbacksToPlayer_overFullPanelLifecycle() throws Exception {
    EventQueue.invokeAndWait(() -> {
      frame.setVisible(true);
      panel.start();
    });

    verify(player, timeout(GL_TIMEOUT_MS)).onGlInit();
    verify(player, timeout(GL_TIMEOUT_MS).atLeastOnce()).onGlDisplay(anyInt(), anyInt(), anyInt());

    EventQueue.invokeAndWait(() -> {
      frame.setVisible(false);
      frame.dispose();
      panel.stop();
    });

    verify(player, timeout(GL_TIMEOUT_MS)).onGlDispose();
  }
}