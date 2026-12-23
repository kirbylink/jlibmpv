package io.github.kirbylink.mpv.examples;

import java.util.ArrayList;
import java.util.List;

/**
 * Main class of the examples fat jar.
 *
 * <p>Dispatches to the example selected by a selector flag and forwards all
 * remaining arguments unchanged:</p>
 *
 * <p>Reference examples:</p>
 *
 * <pre>{@code
 * java -jar jlibmpv-examples.jar [--sw] <media-file>                     # QuickStart
 * java -jar jlibmpv-examples.jar --interactive [--sw] <media-file>       # InteractivePlayer
 * }</pre>
 *
 * <p>Self-tests / diagnostics (not reference examples):</p>
 *
 * <pre>{@code
 * java -jar jlibmpv-examples.jar --clamp [band-image.png]                # ClampVerify
 * java -jar jlibmpv-examples.jar --scale-verify [--dither <v>] ...       # ScaleVerify
 * }</pre>
 */
public final class Examples {

  private Examples() {
  }

  /**
   * Entry point of the fat jar.
   *
   * @param args a selector flag ({@code --interactive}, {@code --clamp},
   *     {@code --scale-verify}), {@code --sw} selects the software render API,
   *     everything else is forwarded to the selected example
   */
  public static void main(String[] args) {
    boolean interactive = false;
    boolean clamp = false;
    boolean scaleVerify = false;
    List<String> rest = new ArrayList<>();
    for (String arg : args) {
      if ("--interactive".equals(arg)) {
        interactive = true;
      } else if ("--clamp".equals(arg)) {
        clamp = true;
      } else if ("--scale-verify".equals(arg)) {
        scaleVerify = true;
      } else {
        rest.add(arg);
      }
    }
    String[] forwarded = rest.toArray(new String[0]);
    if (clamp) {
      ClampVerify.main(forwarded);
    } else if (scaleVerify) {
      ScaleVerify.main(forwarded);
    } else if (interactive) {
      InteractivePlayer.main(forwarded);
    } else {
      QuickStart.main(forwarded);
    }
  }
}