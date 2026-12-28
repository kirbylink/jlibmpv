package io.github.kirbylink.mpv.swing;

import java.util.function.Supplier;

/**
 * Maps OpenGL startup failures to an actionable, platform-specific hint.
 *
 * <p>The most frequent OpenGL startup failure on Windows is a JOGL
 * {@code GLException: Unable to determine GraphicsConfiguration}: JOGL 2.x
 * reflects into the encapsulated {@code sun.awt.*} internals to map WGL pixel
 * formats onto AWT graphics configurations, and without
 * {@code --add-opens java.desktop/sun.awt=ALL-UNNAMED} that reflection fails
 * and no window can be created. Because the flag is easy to forget, this class
 * turns the bare exception into the exact launch command to run. The same
 * fingerprint can also mean the display itself offers no usable graphics
 * context (virtual machine without 3D acceleration, RDP session), so the hint
 * covers both remedies.</p>
 */
public final class GlStartupHint {

  private static final String WINDOWS_GC_FINGERPRINT = "Unable to determine GraphicsConfiguration";

  private GlStartupHint() {
  }

  /**
   * Returns a human-readable hint for the given OpenGL startup failure, or the
   * empty string when the failure does not match a known, actionable pattern.
   *
   * @param failure the exception that prevented the video window from opening
   * @return the hint text, or an empty string if no specific hint applies
   */
  public static String hintFor(Throwable failure) {
    return hintFor(failure, () -> System.getProperty("os.name", ""));
  }

  /**
   * Testable overload of {@link #hintFor(Throwable)} with an injectable OS
   * name, so the Windows branch can be exercised on any platform.
   *
   * @param failure the exception that prevented the video window from opening
   * @param osName supplier of the {@code os.name} system property
   * @return the hint text, or an empty string if no specific hint applies
   */
  static String hintFor(Throwable failure, Supplier<String> osName) {
    String message = messageOf(failure);
    if (failure != null && osName.get().toLowerCase().contains("windows")
        && message != null && message.contains(WINDOWS_GC_FINGERPRINT)) {
      return "No OpenGL window could be created on Windows. Start the JVM with "
          + "'--add-opens java.desktop/sun.awt=ALL-UNNAMED' in front of -jar, e.g. "
          + "'java --add-opens java.desktop/sun.awt=ALL-UNNAMED -jar "
          + "<examples-jar> <video>'. If the flag is already set, the session "
          + "itself has no usable graphics context (virtual machine without 3D "
          + "acceleration, RDP session) -- enable 3D acceleration or relaunch "
          + "with --sw (software rendering).";
    }
    return "";
  }

  /**
   * Collects the message of the given throwable and its causes.
   *
   * @param failure the throwable to inspect
   * @return the combined message, or {@code null} if nothing carries one
   */
  private static String messageOf(Throwable failure) {
    StringBuilder messages = new StringBuilder();
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t.getMessage() != null) {
        messages.append(t.getMessage()).append(' ');
      }
    }
    String result = messages.toString().trim();
    return result.isEmpty() ? null : result;
  }
}