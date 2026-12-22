package dev.apksim.video;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The Opus, VP8, VP9 and AV1 tracks of a WebM file, as {@link Mp4} describes tracks, for {@link ShadowSimMediaExtractor}.
 * What a track's format says, and that a track of another codec is left out, is as in AOSP's MatroskaExtractor.cpp
 * (addTracks). Its elements (RFC 9559) are read in a line, going into those that hold others without minding where they
 * end, so that a live recording's, whose lengths are unknown, are read like any other. JDK types only.
 */
final class WebM {
  private static final int MASTER_SEGMENT = 0x18538067, MASTER_INFO = 0x1549a966, MASTER_TRACKS = 0x1654ae6b, MASTER_CLUSTER = 0x1f43b675,
      MASTER_VIDEO = 0xe0, MASTER_AUDIO = 0xe1, TRACK_ENTRY = 0xae, BLOCK_GROUP = 0xa0;
  private static final int BYTES_MAX = 1 << 24;

  private static final class Entry {
    final Mp4.Track track = new Mp4.Track();
    String codec = "";
    byte[] priv = {};
    long delayNs, preRollNs;
    /** Compressed or encrypted: its blocks are not what the codec takes. */
    boolean encoded;
  }

  private static final int TRACKS_MAX = 128;

  private final MediaProbe.Source file;
  private final List<Entry> entries = new ArrayList<>();
  /** Bytes of the number {@link #vint} read last; 0 when there was none. */
  private int width;
  private long scaleNs = 1_000_000;
  private long clusterTime;
  /** Of all tracks. */
  private int samples;
  // The block group being read: its block's track and first sample, and whether it refers to other blocks.
  private Mp4.Track grouped;
  private int groupedFrom;
  private boolean refers;

  private WebM(MediaProbe.Source file) {
    this.file = file;
  }

  static boolean looksLike(MediaProbe.Source file) throws IOException {
    byte[] h = new byte[4];
    return Mp4.fill(file, 0, h, 4) && ByteBuffer.wrap(h).getInt() == 0x1a45dfa3;
  }

  /** The file's tracks, or null when it has none this class knows. */
  static Mp4 read(MediaProbe.Source file) throws IOException {
    Mp4.Track[] tracks = new WebM(file).tracks();
    return tracks.length == 0 ? null : Mp4.of(file, tracks);
  }

  private Mp4.Track[] tracks() throws IOException {
    long end = file.length();
    double duration = 0;
    Entry e = new Entry();  // what a file that is not one says of a track before any begins goes nowhere
    byte[] h = new byte[12];
    for (long p = 0; p < end; ) {
      int n = (int) Math.min(h.length, end - p);
      if (!Mp4.fill(file, p, h, n)) break;
      int idBytes = Integer.numberOfLeadingZeros(h[0] & 0xff) - 23;
      if (idBytes > 4 || idBytes >= n) break;
      int id = (int) big(h, 0, idBytes);
      long size = vint(h, idBytes, n);
      if (width == 0) break;
      p += idBytes + width;
      switch (id) {
        case MASTER_SEGMENT, MASTER_INFO, MASTER_TRACKS, MASTER_CLUSTER, MASTER_VIDEO, MASTER_AUDIO -> {
          continue;
        }
        case TRACK_ENTRY -> {
          if (entries.size() == TRACKS_MAX) throw new IOException("more than " + TRACKS_MAX + " tracks");
          entries.add(e = new Entry());
          continue;
        }
        case BLOCK_GROUP -> {
          grouped = null;
          refers = false;
          continue;
        }
        default -> {
          // One that holds a value
        }
      }
      if (size < 0 || size > end - p) break;  // cut short, or not an element: what came before it counts
      switch (id) {
        case 0x2ad7b1 -> scaleNs = number(p, size);
        case 0x4489 -> duration = real(p, size);
        case 0xd7 -> e.track.id = (int) number(p, size);
        case 0x86 -> e.codec = new String(bytes(p, size), StandardCharsets.ISO_8859_1).replace("\0", "");
        case 0x63a2 -> e.priv = bytes(p, size);
        case 0x56aa -> e.delayNs = number(p, size);
        case 0x56bb -> e.preRollNs = number(p, size);
        case 0x22b59c -> e.track.language = new String(bytes(p, Math.min(size, 3)), StandardCharsets.ISO_8859_1).replace("\0", "");
        case 0x6d80 -> e.encoded = true;
        case 0xb0 -> e.track.width = (int) number(p, size);
        case 0xba -> e.track.height = (int) number(p, size);
        case 0xb5 -> e.track.rate = (int) real(p, size);
        case 0x9f -> e.track.channels = (int) number(p, size);
        case 0xe7 -> clusterTime = number(p, size);
        case 0xa3 -> block(p, size, true);  // SimpleBlock
        case 0xa1 -> block(p, size, false);
        case 0xfb -> {  // ReferenceBlock, before the group's block or after it
          refers = true;
          if (grouped != null) for (int i = groupedFrom; i < grouped.count; i++) grouped.sync[i] = false;
        }
        default -> {
          // Cues, tags, padding...
        }
      }
      p += size;
    }
    List<Mp4.Track> known = new ArrayList<>();
    for (Entry entry : entries) {
      if (!known(entry)) continue;
      entry.track.durationUs = Math.max(0, Math.round(duration * scaleNs / 1000));
      known.add(entry.track);
    }
    return known.toArray(new Mp4.Track[0]);
  }

  /** Names an entry's codec as Android does; false for one that is left out. */
  private static boolean known(Entry e) {
    Mp4.Track t = e.track;
    if (e.encoded) return false;
    if (e.codec.equals("A_OPUS")) {
      if (e.priv.length < 19) return false;
      t.mime = "audio/opus";
      if (t.rate <= 0) t.rate = 8000;  // the format's default, as is one channel
      t.channels = Math.max(1, t.channels);
      t.csd.add(e.priv);
      t.csd.add(nanos(e.delayNs));
      t.csd.add(nanos(e.preRollNs));
      return true;
    }
    t.mime = switch (e.codec) {
      case "V_VP8" -> "video/x-vnd.on2.vp8";
      case "V_VP9" -> "video/x-vnd.on2.vp9";
      case "V_AV1" -> "video/av01";
      default -> null;
    };
    if (t.mime == null || t.width <= 0 || t.height <= 0) return false;
    if (e.priv.length > 0 && !e.codec.equals("V_VP8")) t.csd.add(e.priv);
    return true;
  }

  /** The frames of one block: its track's number, its time after the cluster's, flags, and how its frames are laced. */
  private void block(long at, long size, boolean simple) throws IOException {
    byte[] h = new byte[(int) Math.min(size, 11)];
    if (!Mp4.fill(file, at, h, h.length)) return;
    long number = vint(h, 0, h.length);
    int head = width + 3;
    if (width == 0 || head > h.length) return;
    Mp4.Track t = null;
    for (Entry e : entries) if (e.track.id == number) t = e.track;
    if (t == null) return;
    int flags = h[head - 1];
    boolean key = simple ? (flags & 0x80) != 0 : !refers;
    long us = ((clusterTime + (short) big(h, width, 2)) * scaleNs + 500) / 1000;
    if (!simple) {
      grouped = t;
      groupedFrom = t.count;
    }
    int[] sizes = {(int) Math.min(size - head, Integer.MAX_VALUE)};
    if ((flags & 6) != 0) {
      if (size > BYTES_MAX) return;
      byte[] b = bytes(at, size);
      sizes = laced(b, head, flags >> 1 & 3);
      if (sizes == null) return;
      head = b.length;
      for (int s : sizes) head -= s;
    }
    if (sizes.length > Mp4.SAMPLES_MAX - samples) throw new IOException("more than " + Mp4.SAMPLES_MAX + " frames");
    samples += sizes.length;
    long from = at + head;
    for (int s : sizes) {
      t.add(from, s, us, key);  // all at the block's time, as the platform has them
      from += s;
    }
  }

  /** The sizes of a laced block's frames, which end where the block does; null when they do not fit it. */
  private int[] laced(byte[] b, int p, int kind) {
    if (p >= b.length) return null;
    int[] sizes = new int[(b[p++] & 0xff) + 1];
    int last = sizes.length - 1;
    long sum = 0;
    if (kind == 2) {  // all the same
      if ((b.length - p) % sizes.length != 0) return null;
      java.util.Arrays.fill(sizes, (b.length - p) / sizes.length);
      return sizes;
    }
    for (int i = 0; i < last; i++) {
      long s = 0;
      if (kind == 1) {  // in bytes that add up, to the first below 255
        int v;
        do {
          if (p >= b.length) return null;
          s += v = b[p++] & 0xff;
        } while (v == 255);
      } else {  // the first, then the differences
        s = vint(b, p, b.length);
        if (width == 0) return null;
        if (i > 0) s += sizes[i - 1] - ((1L << 7 * width - 1) - 1);
        p += width;
      }
      sum += s;
      if (s < 0 || sum > b.length - p) return null;
      sizes[i] = (int) s;
    }
    sizes[last] = (int) (b.length - p - sum);
    return sizes;
  }

  /** The number at [off], whose first bit set says how many bytes it has ({@link #width}); -1 for an unknown length. */
  private long vint(byte[] b, int off, int end) {
    width = off < end ? Integer.numberOfLeadingZeros(b[off] & 0xff) - 23 : 0;
    if (width > 8 || off + width > end) width = 0;
    if (width == 0) return -1;
    long mask = (1L << 7 * width) - 1, v = big(b, off, width) & mask;
    return v == mask ? -1 : v;
  }

  private static long big(byte[] b, int off, int n) {
    long v = 0;
    for (int i = 0; i < n; i++) v = v << 8 | b[off + i] & 0xff;
    return v;
  }

  private long number(long at, long size) throws IOException {
    return size > 8 ? 0 : big(bytes(at, size), 0, (int) size);
  }

  private double real(long at, long size) throws IOException {
    long v = number(at, size);
    return size == 4 ? Float.intBitsToFloat((int) v) : size == 8 ? Double.longBitsToDouble(v) : 0;
  }

  private byte[] bytes(long at, long size) throws IOException {
    byte[] b = new byte[(int) Math.min(size, BYTES_MAX)];
    if (!Mp4.fill(file, at, b, b.length)) throw new IOException("an element is cut short");
    return b;
  }

  private static byte[] nanos(long ns) {
    return ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(ns).array();
  }
}
