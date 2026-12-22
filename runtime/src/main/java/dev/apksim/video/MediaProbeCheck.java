package dev.apksim.video;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Random;

/**
 * scripts/check-media-probe.sh: {@link MediaProbe} on synthetic files of known durations (none 1000 ms, the fallback),
 * a non-MP3 that holds MP3-like bytes, and {@link ShadowSimMediaPlayer}'s descriptor probe on an interrupted thread,
 * which must leave the app's descriptor open and the flag set; {@link OggOpus} and {@link WebM} on files put together piece by piece.
 * Exits 1 on any failure.
 */
public final class MediaProbeCheck {
  private static int failures;

  public static void main(String[] args) throws Exception {
    expect("wav 2.5 s", wav(2500), 2500);
    expect("flac 3.2 s", flac(44100, 141120), 3200);
    expect("mp4 2.75 s, moov after 400 KB of mdat", mp4(2750, 400_000), 2750);
    expect("ogg vorbis 1.5 s", ogg(48000, 72000), 1500);
    expect("mp3 CBR, 60 frames at 128 kbps", mp3(60), 60 * 417 * 8 / 128);
    expect("adts, 43 frames at 44.1 kHz", adts(43), 43 * 1024 * 1000 / 44100);
    expect("mp3-like bytes in noise fall back", noise(), MediaProbe.UNKNOWN_MS);
    expect("garbage falls back", new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13}, MediaProbe.UNKNOWN_MS);
    opusPages();
    webm();
    interruptedProbe();
    if (failures > 0) {
      System.out.println(failures + " media probe check(s) failed");
      System.exit(1);
    }
    System.out.println("media probe checks passed");
  }

  private static void expect(String name, byte[] file, int ms) {
    int got = MediaProbe.durationMs(source(file));
    System.out.println((got == ms ? "ok   " : "FAIL ") + name + ": " + got + " ms (expected " + ms + ")");
    if (got != ms) failures++;
  }

  private static MediaProbe.Source source(byte[] file) {
    return new MediaProbe.Source() {
      @Override public long length() { return file.length; }
      @Override public int read(long pos, byte[] b, int off, int len) {
        if (pos >= file.length) return -1;
        int n = (int) Math.min(len, file.length - pos);
        System.arraycopy(file, (int) pos, b, off, n);
        return n;
      }
    };
  }

  private static void check(String name, boolean ok, Object got) {
    System.out.println((ok ? "ok   " : "FAIL ") + name + ": " + got);
    if (!ok) failures++;
  }

  /** The packets come back whole and at their times however the file's pages cut them, and a broken file is no more than a short one. */
  private static void opusPages() throws Exception {
    byte[] head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 1, (byte) 0x80, (byte) 0xbb, 0, 0, 0, 0, 0}, tags = ascii("OpusTags12345678");
    byte[][] packets = new byte[6][];
    int[] sizes = {200, 255, 70_000, 510, 3, 40};
    Random random = new Random(3);
    for (int i = 0; i < packets.length; i++) {
      random.nextBytes(packets[i] = new byte[sizes[i]]);
      packets[i][0] = (byte) (19 << 3);  // CELT, 20 ms, one frame
    }
    ByteArrayOutputStream f = new ByteArrayOutputStream();
    page(f, 7, 2, 0, head, true);
    page(f, 9, 2, 0, ascii("another stream"), true);
    page(f, 7, 0, 0, tags, true);
    page(f, 7, 0, 960, packets[0], true);
    page(f, 9, 0, 5, ascii("in between"), true);
    page(f, 7, 0, 1920, packets[1], true);
    page(f, 7, 0, -1, java.util.Arrays.copyOf(packets[2], 65025), false);  // the first of a packet's two pages
    page(f, 7, 1, 2880, java.util.Arrays.copyOfRange(packets[2], 65025, 70_000), true);
    page(f, 7, 0, 3840, packets[3], true);
    page(f, 7, 0, 4800, packets[4], true);
    page(f, 7, 4, 5000, packets[5], true);  // the end, 200 samples into the last packet
    byte[] file = f.toByteArray();
    Mp4 ogg = OggOpus.read(source(file));
    Mp4.Track t = ogg.tracks.get(0);
    boolean whole = t.count == packets.length;
    for (int i = 0; whole && i < packets.length; i++) whole = java.util.Arrays.equals(packets[i], ogg.sample(t, i));
    check("ogg opus, 6 packets over pages", whole, t.count);
    long[] times = java.util.Arrays.copyOf(t.pts, t.count);
    long[] want = {0, 13_500, 33_500, 53_500, 73_500, 93_500};
    check("their times", java.util.Arrays.equals(times, want), java.util.Arrays.toString(times));
    check("its length", t.durationUs == (5000 - 312) * 1_000_000L / 48_000, t.durationUs);
    check("its channels", t.channels == 2, t.channels);
    Mp4.Track cut = OggOpus.read(source(java.util.Arrays.copyOf(file, 60_000))).tracks.get(0);
    check("cut short in its third packet", cut.count == 2, cut.count);
    check("ogg vorbis is not opus", OggOpus.read(source(ogg(48000, 72000))) == null, "no track");
    for (int i = 0; i < 2000; i++) {
      byte[] broken = file.clone();
      for (int k = 0; k < 4; k++) broken[random.nextInt(k < 2 ? 700 : broken.length)] = (byte) random.nextInt();
      try {
        Mp4 m = OggOpus.read(source(broken));
        if (m != null) for (int s = 0; s < m.tracks.get(0).count; s++) m.sample(m.tracks.get(0), s);
      } catch (java.io.IOException refused) {
        // an answer too
      } catch (RuntimeException e) {
        check("a broken ogg file", false, e);
        break;
      }
    }
  }

  /** A WebM as it is streamed (segment and clusters of unknown length), with each way a block's frames may be laced. */
  private static void webm() throws Exception {
    byte[] head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 1, (byte) 0x80, (byte) 0xbb, 0, 0, 0, 0, 0};
    Random random = new Random(5);
    byte[][] frames = new byte[13][];
    int[] sizes = {300, 40, 600, 7, 100, 90, 400, 64, 64, 64, 5, 5000, 20};
    for (int i = 0; i < frames.length; i++) random.nextBytes(frames[i] = new byte[sizes[i]]);
    ByteArrayOutputStream f = new ByteArrayOutputStream();
    f.writeBytes(element(0x1a45dfa3, element(0x4282, ascii("webm"))));
    f.writeBytes(HexFormat.of().parseHex("1853806701ffffffffffffff"));  // the segment, for as long as it lasts
    f.writeBytes(element(0x1549a966, element(0x2ad7b1, new byte[] {0x0f, 0x42, 0x40}), element(0x4489, ByteBuffer.allocate(4).putFloat(1234).array())));
    f.writeBytes(element(0x1654ae6b,
        element(0xae, element(0xd7, new byte[] {1}), element(0x86, ascii("S_TEXT/UTF8"))),
        element(0xae, element(0xd7, new byte[] {2}), element(0x86, ascii("A_OPUS")), element(0x63a2, head), element(0x56aa, new byte[] {0x63, 0x2e, (byte) 0xa0}),
            element(0x56bb, new byte[] {4, (byte) 0xc4, (byte) 0xb4, 0}), element(0xe1, element(0xb5, ByteBuffer.allocate(8).putDouble(48000).array()), element(0x9f, new byte[] {2}))),
        element(0xae, element(0xd7, new byte[] {3}), element(0x86, ascii("V_VP9")), element(0xe0, element(0xb0, new byte[] {1, 64}), element(0xba, new byte[] {(byte) 240})))));
    f.writeBytes(HexFormat.of().parseHex("1f43b675ff"));  // a cluster, until the next
    f.writeBytes(element(0xe7, new byte[] {0}));
    f.writeBytes(element(0xa3, block(2, 0, 0x80, frames[0])));
    f.writeBytes(element(0xa3, block(1, 5, 0x80, ascii("a subtitle"))));
    f.writeBytes(element(0xa3, block(2, 20, 0x82, new byte[] {2, 40, (byte) 255, (byte) 255, 90}, frames[1], frames[2], frames[3])));  // Xiph
    f.writeBytes(element(0xa0, element(0xa1, block(3, 33, 0, frames[11]))));  // a key frame: it refers to no other
    f.writeBytes(HexFormat.of().parseHex("1f43b67501ffffffffffffff"));
    f.writeBytes(element(0xe7, new byte[] {1, 0}));
    f.writeBytes(element(0xa3, block(2, -16, 0x86, new byte[] {2, 0x41, (byte) 0x90, 0x5e, (byte) 0xc9}, frames[6], frames[5], frames[4])));  // EBML: 400, 310 less
    f.writeBytes(element(0xa3, block(2, 4, 0x84, new byte[] {2}, frames[7], frames[8], frames[9])));  // all the same
    f.writeBytes(element(0xa0, element(0xa1, block(3, 10, 0, frames[12])), element(0xfb, new byte[] {-33})));
    f.writeBytes(element(0x1c53bb6b, ascii("cues")));
    f.writeBytes(element(0xa3, block(2, 24, 0x80, frames[10])));
    byte[] file = f.toByteArray();
    check("a webm", WebM.looksLike(source(file)) && !Mp4.looksLike(source(file)), "known by its first bytes");
    Mp4 m = WebM.read(source(file));
    check("its tracks, but for the subtitles", m.tracks.size() == 2 && m.tracks.get(0).mime.equals("audio/opus") && m.tracks.get(1).mime.equals("video/x-vnd.on2.vp9"), m.tracks.size());
    Mp4.Track sound = m.tracks.get(0), video = m.tracks.get(1);
    int[] heard = {0, 1, 2, 3, 6, 5, 4, 7, 8, 9, 10};
    boolean whole = sound.count == heard.length;
    for (int i = 0; whole && i < heard.length; i++) whole = java.util.Arrays.equals(frames[heard[i]], m.sample(sound, i));
    check("its opus frames, laced and not", whole, sound.count);
    long[] times = java.util.Arrays.copyOf(sound.pts, sound.count), want = {0, 20_000, 20_000, 20_000, 240_000, 240_000, 240_000, 260_000, 260_000, 260_000, 280_000};
    check("their times", java.util.Arrays.equals(times, want), java.util.Arrays.toString(times));
    check("what the decoder is told", sound.rate == 48000 && sound.channels == 2 && java.util.Arrays.equals(sound.csd.get(0), head)
        && ByteBuffer.wrap(sound.csd.get(1)).order(ByteOrder.nativeOrder()).getLong() == 6_500_000 && ByteBuffer.wrap(sound.csd.get(2)).order(ByteOrder.nativeOrder()).getLong() == 80_000_000, sound.csd.size());
    check("its length", sound.durationUs == 1_234_000 && video.durationUs == 1_234_000, sound.durationUs);
    check("its pictures", video.width == 320 && video.height == 240 && video.count == 2 && java.util.Arrays.equals(frames[11], m.sample(video, 0)) && java.util.Arrays.equals(frames[12], m.sample(video, 1)), video.count);
    check("which are key frames", video.sync[0] && !video.sync[1], video.sync[0] + " " + video.sync[1]);
    Mp4.Track cut = WebM.read(source(java.util.Arrays.copyOf(file, file.length - 400))).tracks.get(0);
    check("cut short in a block", cut.count == 4, cut.count);
    // What a small file may ask for: 256 empty frames in 8 bytes, for a few tracks at once; and tracks of 2 bytes each.
    ByteArrayOutputStream many = new ByteArrayOutputStream(), blocks = new ByteArrayOutputStream();
    many.writeBytes(element(0x1a45dfa3, element(0x4282, ascii("webm"))));
    for (int t = 1; t <= 8; t++) {
      many.writeBytes(element(0xae, element(0xd7, new byte[] {(byte) t})));
      byte[] laced = element(0xa3, block(t, 0, 0x84, new byte[] {(byte) 255}));
      for (int i = 0; i < Mp4.SAMPLES_MAX / 256 / 4; i++) blocks.writeBytes(laced);
    }
    many.writeBytes(blocks.toByteArray());
    refused("a webm of more frames in all than any file has", many.toByteArray(), "frames");
    many.reset();
    many.writeBytes(element(0x1a45dfa3, element(0x4282, ascii("webm"))));
    for (int i = 0; i < 1000; i++) many.writeBytes(element(0xae));
    refused("a webm of a thousand tracks", many.toByteArray(), "tracks");
    for (int i = 0; i < 4000; i++) {
      byte[] broken = file.clone();
      for (int k = 0; k < 4; k++) broken[random.nextInt(k < 2 ? 700 : broken.length)] = (byte) random.nextInt();
      try {
        Mp4 b = WebM.read(source(broken));
        if (b != null) for (Mp4.Track t : b.tracks) for (int s = 0; s < t.count; s++) b.sample(t, s);
      } catch (java.io.IOException refused) {
        // an answer too
      } catch (RuntimeException e) {
        check("a broken webm file", false, e);
        break;
      }
    }
  }

  private static void refused(String name, byte[] file, String why) {
    try {
      WebM.read(source(file));
      check(name, false, "read");
    } catch (java.io.IOException e) {
      check(name, e.getMessage().contains(why), e.getMessage());
    }
  }

  /** An EBML element, its length in as few bytes as it takes. */
  private static byte[] element(int id, byte[]... contents) {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int n = 0, width = 1;
    for (byte[] c : contents) n += c.length;
    for (int i = 3; i >= 0; i--) if (id >>> 8 * i != 0) b.write(id >>> 8 * i);
    while (n >= (1 << 7 * width) - 1) width++;
    for (int i = width - 1; i >= 0; i--) b.write((n | 1 << 7 * width) >>> 8 * i);
    for (byte[] c : contents) b.writeBytes(c);
    return b.toByteArray();
  }

  /** A block's contents: the track's number, its time in the cluster, flags, then the lacing and the frames. */
  private static byte[] block(int track, int time, int flags, byte[]... rest) {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    b.write(0x80 | track);
    b.write(time >> 8);
    b.write(time);
    b.write(flags);
    for (byte[] r : rest) b.writeBytes(r);
    return b.toByteArray();
  }

  /** One page of one packet, or of the beginning of one (whole segments of 255 bytes). */
  private static void page(ByteArrayOutputStream out, int serial, int flags, long granule, byte[] data, boolean last) {
    int segments = data.length / 255 + (last ? 1 : 0);
    ByteBuffer h = le(27 + segments);
    h.put(ascii("OggS")).put((byte) 0).put((byte) flags).putLong(granule).putInt(serial).putInt(0).putInt(0).put((byte) segments);
    for (int i = 0; i < segments; i++) h.put((byte) (i < data.length / 255 ? 255 : data.length % 255));
    out.writeBytes(h.array());
    out.writeBytes(data);
  }

  private static void interruptedProbe() throws Exception {
    File f = File.createTempFile("apksim-probe", ".wav");
    f.deleteOnExit();
    byte[] data = wav(2500);
    try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
    try (FileInputStream app = new FileInputStream(f)) {
      FileDescriptor fd = app.getFD();
      Method m = ShadowSimMediaPlayer.class.getDeclaredMethod("fdDuration", FileDescriptor.class, long.class, long.class);
      m.setAccessible(true);
      Thread.currentThread().interrupt();
      int ms = (int) m.invoke(null, fd, 0L, (long) data.length);
      boolean flag = Thread.interrupted();
      boolean open = fd.valid() && app.read() == 'R';
      boolean ok = ms == 2500 && flag && open;
      System.out.println((ok ? "ok   " : "FAIL ") + "probe on an interrupted thread: " + ms + " ms, flag kept " + flag + ", app's descriptor open " + open);
      if (!ok) failures++;
    }
  }

  private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

  private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }

  static byte[] wav(int ms) {
    int rate = 44100, bytes = rate * 2 * ms / 1000;
    ByteBuffer b = le(44 + bytes);
    b.put(ascii("RIFF")).putInt(36 + bytes).put(ascii("WAVE"));
    b.put(ascii("fmt ")).putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2)
        .putShort((short) 2).putShort((short) 16);
    b.put(ascii("data")).putInt(bytes);
    return b.array();
  }

  private static byte[] flac(int rate, long samples) {
    byte[] b = new byte[42 + 100];
    System.arraycopy(ascii("fLaC"), 0, b, 0, 4);
    b[4] = (byte) 0x80; b[7] = 34;  // last metadata block, STREAMINFO, 34 bytes
    // bytes 18..21: sample rate (20 bits), channels-1 (3), bits-1 (5), total samples' top 4 bits; 22..25 the rest.
    long packed = ((long) rate << 44) | (1L << 41) | (15L << 36) | samples;
    for (int i = 0; i < 8; i++) b[18 + i] = (byte) (packed >>> (56 - 8 * i));
    return b;
  }

  private static byte[] box(String type, byte[] body) {
    ByteBuffer b = ByteBuffer.allocate(8 + body.length);
    b.putInt(8 + body.length).put(ascii(type)).put(body);
    return b.array();
  }

  private static byte[] mp4(int ms, int mdat) throws Exception {
    ByteBuffer mvhd = ByteBuffer.allocate(100);
    mvhd.putInt(0).putInt(0).putInt(0).putInt(1000).putInt(ms);  // version/flags, created, modified, timescale, duration
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(box("ftyp", ascii("M4A \0\0\0\0isomM4A ")));
    out.write(box("mdat", new byte[mdat]));
    out.write(box("moov", box("mvhd", mvhd.array())));
    return out.toByteArray();
  }

  private static byte[] oggPage(long granule, byte[] body) {
    ByteBuffer b = le(28 + body.length);
    b.put(ascii("OggS")).put((byte) 0).put((byte) 0).putLong(granule).putInt(1).putInt(0).putInt(0)
        .put((byte) 1).put((byte) body.length).put(body);
    return b.array();
  }

  private static byte[] ogg(int rate, long samples) throws Exception {
    ByteBuffer ident = le(30);
    ident.put((byte) 1).put(ascii("vorbis")).putInt(0).put((byte) 2).putInt(rate);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(oggPage(0, ident.array()));
    out.write(oggPage(samples / 2, new byte[200]));
    out.write(oggPage(samples, new byte[200]));
    return out.toByteArray();
  }

  private static byte[] mp3(int frames) {
    byte[] b = new byte[frames * 417];  // MPEG-1 Layer III, 128 kbps, 44.1 kHz, no padding: 417 bytes a frame
    for (int f = 0; f < frames; f++) {
      b[f * 417] = (byte) 0xff; b[f * 417 + 1] = (byte) 0xfb; b[f * 417 + 2] = (byte) 0x90; b[f * 417 + 3] = 0x40;
    }
    return b;
  }

  private static byte[] adts(int frames) {
    int length = 200;
    byte[] b = new byte[frames * length];
    new Random(488).nextBytes(b);
    for (int f = 0; f < frames; f++) {
      int i = f * length;  // AAC-LC, 44.1 kHz (index 4), stereo, one raw data block
      b[i] = (byte) 0xff; b[i + 1] = (byte) 0xf1; b[i + 2] = (byte) (0x40 | (4 << 2)); b[i + 3] = (byte) 0x80;
      b[i + 4] = (byte) (length >> 3); b[i + 5] = (byte) ((length & 7) << 5 | 0x1f); b[i + 6] = (byte) 0xfc;
    }
    return b;
  }

  private static byte[] noise() {
    byte[] b = new byte[6000];
    new Random(488).nextBytes(b);
    b[0] = 0x12;  // no container's magic
    b[1500] = (byte) 0xff; b[1501] = (byte) 0xfb; b[1502] = (byte) 0x90; b[1503] = 0x40;  // one MP3-looking header
    return b;
  }
}
