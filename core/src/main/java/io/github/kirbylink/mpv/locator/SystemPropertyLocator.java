package io.github.kirbylink.mpv.locator;

import java.util.Optional;

/**
 * Locates {@code libmpv} from the {@code mpv.libmpv.path} system property.
 *
 * <p>This is the developer override: it lets a machine without a system-wide
 * {@code libmpv} (or a build pipeline) point the loader at an explicit shared
 * library. When the property is unset or blank, this locator reports an empty
 * result so the next locator in the chain is consulted.</p>
 */
public final class SystemPropertyLocator implements MpvLibraryLocator {

  /**
   * The system property holding the location of the {@code libmpv} shared
   * library: either an absolute path or a plain JNA library name.
   */
  public static final String PROPERTY_NAME = "mpv.libmpv.path";

  /**
   * {@inheritDoc}
   *
   * <p>The reported value is trimmed of surrounding whitespace. It is passed on
   * as a JNA load key, so it may be either an absolute path or a plain library
   * name; an unset or blank property yields an empty result.</p>
   */
  @Override
  public Optional<String> locate() {
    String value = System.getProperty(PROPERTY_NAME);
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(value.trim());
  }
}