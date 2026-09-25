package io.github.kirbylink.mpv.jna;

import com.sun.jna.Pointer;

/**
 * JNA callback mirroring mpv's {@code void* (*)(void* ctx, const char* name)}
 * proc-address resolver, used by the OpenGL render context to look up GL
 * entry points at load time.
 *
 * <p>The method name matches the native C signature verbatim because JNA
 * dispatches it by name against the process's GL resolver.</p>
 */
public interface GetProcAddress extends com.sun.jna.Callback {
  /**
   * Resolves a GL entry point by name.
   *
   * @param ctx opaque context passed from mpv
   * @param name the GL entry point to resolve
   * @return the resolved function pointer, or {@code null} if unresolved
   */
  Pointer getProcAddress(Pointer ctx, String name);
}