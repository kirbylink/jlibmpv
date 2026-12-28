package io.github.kirbylink.mpv;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import org.junit.jupiter.api.Test;

/**
 * Layout and roundtrip tests for the JNA structures mirroring libmpv's C ABI
 * (client.h). A wrong field order or a missing alignment would silently
 * corrupt the event data the player reads, so the native sizes are asserted
 * explicitly against the C declarations and the fields are written to native
 * memory and read back through {@code Structure.newInstance}.
 */
class LibmpvStructuresTest {

  @SuppressWarnings("java:S125") // documents the C struct layout, not commented-out code
  @Test
  void shouldMatchCLayout_whenMpvEventSizeIsChecked() {
    // client.h: { int event_id; int error; int64_t reply_userdata; void* data; }
    assertThat(nativeSize(Libmpv.mpv_event.class)).isEqualTo(24);
  }

  @SuppressWarnings("java:S125") // documents the C struct layout, not commented-out code
  @Test
  void shouldMatchCLayout_whenMpvEventPropertySizeIsChecked() {
    // client.h: { char* name; mpv_format format; void* data; }
    // (8 + 4 + 4 padding + 8 = 24 on 64-bit)
    assertThat(nativeSize(Libmpv.mpv_event_property.class)).isEqualTo(24);
  }

  @SuppressWarnings("java:S125") // documents the C struct layout, not commented-out code
  @Test
  void shouldMatchCLayout_whenMpvEventLogMessageSizeIsChecked() {
    // client.h: { char* prefix; char* level; char* text; int log_level; }
    // (8 + 8 + 8 + 4 + 4 padding = 32 on 64-bit)
    assertThat(nativeSize(Libmpv.mpv_event_log_message.class)).isEqualTo(32);
  }

  @SuppressWarnings("java:S125") // documents the C struct layout, not commented-out code
  @Test
  void shouldMatchCLayout_whenMpvRenderParamSizeIsChecked() {
    // render.h: { mpv_render_param_type type; void* data; }
    assertThat(nativeSize(Libmpv.mpv_render_param.class)).isEqualTo(16);
  }

  @Test
  void shouldReadBackFields_whenMpvEventIsWrittenToNativeMemory() {
    Memory mem = new Memory(24);
    mem.setInt(0, Libmpv.MPV_EVENT_PROPERTY_CHANGE);
    mem.setInt(4, 0);
    mem.setLong(8, 42L);

    Pointer data = new Memory(8);
    mem.setPointer(16, data);

    Libmpv.mpv_event ev = Structure.newInstance(Libmpv.mpv_event.class, mem);
    ev.read();

    assertThat(ev.event_id).isEqualTo(Libmpv.MPV_EVENT_PROPERTY_CHANGE);
    assertThat(ev.error).isZero();
    assertThat(ev.reply_userdata).isEqualTo(42L);
    // JNA reads pointer fields as address-equal Pointer views, not the same object.
    assertThat(ev.data).isEqualTo(data);
  }

  @Test
  void shouldReadBackFields_whenMpvEventPropertyIsWrittenToNativeMemory() {
    Memory nameMem = new Memory(16);
    nameMem.setString(0, "time-pos");
    Memory dataMem = new Memory(8);
    dataMem.setDouble(0, 3.5);

    Memory mem = new Memory(24);
    mem.setPointer(0, nameMem);
    mem.setInt(8, Libmpv.MPV_FORMAT_DOUBLE);
    mem.setPointer(16, dataMem);

    Libmpv.mpv_event_property prop =
        Structure.newInstance(Libmpv.mpv_event_property.class, mem);
    prop.read();

    assertThat(prop.name.getString(0)).isEqualTo("time-pos");
    assertThat(prop.format).isEqualTo(Libmpv.MPV_FORMAT_DOUBLE);
    assertThat(prop.data.getDouble(0)).isEqualTo(3.5);
  }

  @Test
  void shouldReadBackFields_whenMpvEventLogMessageIsWrittenToNativeMemory() {
    Memory levelMem = new Memory(8);
    levelMem.setString(0, "info");
    Memory textMem = new Memory(16);
    textMem.setString(0, "hello mpv");

    Memory mem = new Memory(32);
    mem.setPointer(0, Pointer.NULL);
    mem.setPointer(8, levelMem);
    mem.setPointer(16, textMem);
    mem.setInt(24, 1);

    Libmpv.mpv_event_log_message msg =
        Structure.newInstance(Libmpv.mpv_event_log_message.class, mem);
    msg.read();

    assertThat(msg.level.getString(0)).isEqualTo("info");
    assertThat(msg.text.getString(0)).isEqualTo("hello mpv");
    assertThat(msg.log_level).isEqualTo(1);
  }

  @Test
  void shouldReadBackFields_whenMpvRenderParamIsWrittenToNativeMemory() {
    Memory dataMem = new Memory(4);
    dataMem.setInt(0, 1280);

    Memory mem = new Memory(16);
    mem.setInt(0, Libmpv.MPV_RENDER_PARAM_API_TYPE);
    mem.setPointer(8, dataMem);

    Libmpv.mpv_render_param param =
        Structure.newInstance(Libmpv.mpv_render_param.class, mem);
    param.read();

    assertThat(param.type).isEqualTo(Libmpv.MPV_RENDER_PARAM_API_TYPE);
    assertThat(param.data).isEqualTo(dataMem);
  }

  /**
   * Returns the native size of a JNA structure in bytes. JNA's own
   * {@code Structure.size(Class)} is not part of the public API, so the size is
   * read from the memory the structure allocates in its constructor.
   *
   * @param type the structure type
   * @return the size in bytes
   */
  private static int nativeSize(Class<? extends Structure> type) {
    // newInstance(Class) allocates the native backing store as a Memory.
    return (int) ((Memory) Structure.newInstance(type).getPointer()).size();
  }
}
