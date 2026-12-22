package dev.apksim.video;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * An MP4, M4A, 3GP or QuickTime file's tracks and samples, read from its boxes: one {@code moov}, or fragments
 * ({@code moof}) after an empty one. For {@link ShadowSimMediaExtractor}, {@link ShadowSimMediaMetadataRetriever} and
 * the MediaStore provider's scan. JDK types only.
 *
 * <p>Durations are what the file says (mdhd, else mehd, else its segment index), as Android's own extractor reports
 * them: a fragmented file that says nothing has none, although its samples could be added up, because that is what
 * the media scanner and an app see on a device.
 *
 * <p>No count or length in the file is trusted with memory the file could not fill: MediaStore reads every file it finds.
 */
final class Mp4 {
  private static final int MOOV_MAX = 128 << 20;
  /** A day and a half at 30 a second, in about 90 MB; a device's extractor has a limit on its tables too. */
  static final int SAMPLES_MAX = 1 << 22;

  static final class Track {
    int id;
    String handler = "";
    /** The sample entry's MIME type as Android names it, or null for one this reader does not know. */
    String mime;
    String language = "und";
    long timescale = 1;
    /** What the file says, in microseconds, or -1. */
    long durationUs = -1;
    int width, height, rotation;
    int rate, channels;
    /** csd-0, csd-1 as MediaFormat carries them: parameter sets behind start codes, an AudioSpecificConfig. */
    final List<byte[]> csd = new ArrayList<>();
    /** Bytes of the length before each NAL unit in a sample (H.264, HEVC), else 0. */
    int nalLength;

    int count;
    long[] offset = {};
    int[] size = {};
    /** Presentation times in microseconds, in decode order. */
    long[] pts = {};
    boolean[] sync = {};

    private long editEmpty, editStart;  // movie ticks before the media starts; media ticks skipped
    private long fragmentTicks;
    private int defDuration, defSize, defFlags;

    boolean video() {
      return mime != null && mime.startsWith("video/");
    }

    boolean audio() {
      return mime != null && mime.startsWith("audio/");
    }

    void add(long off, int bytes, long ticks, boolean key) throws IOException {
      if (bytes < 0) throw new IOException("a sample of " + bytes + " bytes");
      if (count == offset.length) {
        int n = Math.max(256, count * 2);
        offset = Arrays.copyOf(offset, n);
        size = Arrays.copyOf(size, n);
        pts = Arrays.copyOf(pts, n);
        sync = Arrays.copyOf(sync, n);
      }
      offset[count] = off;
      size[count] = bytes;
      pts[count] = ticks;
      sync[count++] = key;
    }

    /** The index of the last sync sample at or before [timeUs] in presentation (the first one if none is). */
    int syncBefore(long timeUs) {
      int best = -1;
      for (int i = 0; i < count; i++) {
        if (sync[i] && (best < 0 || pts[i] <= timeUs && pts[i] >= pts[best])) best = i;
      }
      return Math.max(best, 0);
    }

    /** The index of the first sync sample at or after [timeUs], or -1. */
    int syncAfter(long timeUs) {
      int best = -1;
      for (int i = 0; i < count; i++) {
        if (sync[i] && pts[i] >= timeUs && (best < 0 || pts[i] < pts[best])) best = i;
      }
      return best;
    }

    int maxSize() {
      int m = 0;
      for (int i = 0; i < count; i++) m = Math.max(m, size[i]);
      return m;
    }
  }

  final List<Track> tracks = new ArrayList<>();
  private final MediaProbe.Source in;
  final long length;
  private long movieScale = 1000;
  /** Seconds since 1904, or 0. */
  private long created;
  private long movieDurationUs = -1;
  private int samples;
  boolean fragmented;
  String title, artist, album, albumArtist, composer, genre, year;

  private Mp4(MediaProbe.Source in) throws IOException {
    this.in = in;
    this.length = in.length();
  }

  /** Tracks another container's reader found ({@link OggOpus}, {@link WebM}), their samples' offsets being into [s]. */
  static Mp4 of(MediaProbe.Source s, Track... tracks) throws IOException {
    Mp4 m = new Mp4(s);
    m.tracks.addAll(List.of(tracks));
    return m;
  }

  /** Whether the file starts as one of this family does. */
  static boolean looksLike(MediaProbe.Source s) throws IOException {
    byte[] h = new byte[8];
    if (!fill(s, 0, h, h.length)) return false;
    String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
    return type.equals("ftyp") || type.equals("moov") || type.equals("mdat") || type.equals("wide") || type.equals("free");
  }

  /** The file's movie; IOException when it has none (or it is cut short before it). */
  static Mp4 read(MediaProbe.Source s) throws IOException {
    Mp4 m = new Mp4(s);
    try {
      m.parse();
    } catch (IndexOutOfBoundsException | IllegalArgumentException | NegativeArraySizeException | ArithmeticException e) {
      throw new IOException("malformed MP4", e);
    }
    return m;
  }

  /** Creation time in milliseconds since 1970, or 0 when the file gives none. */
  long createdMs() {
    long unix = created - 2082844800L;
    return created == 0 || unix <= 0 ? 0 : unix * 1000;
  }

  /** The longest track's or the movie's duration in microseconds, or -1 when the file says none. */
  long durationUs() {
    long d = movieDurationUs;
    for (Track t : tracks) d = Math.max(d, t.durationUs);
    return d;
  }

  Track first(boolean video) {
    for (Track t : tracks) if (video ? t.video() : t.audio()) return t;
    return null;
  }

  /** One sample's bytes as MediaExtractor hands them out: NAL units behind start codes rather than lengths. */
  byte[] sample(Track t, int i) throws IOException {
    if (t.size[i] > length - t.offset[i]) throw new IOException("sample " + i + " is cut short");
    byte[] b = new byte[t.size[i]];
    if (!fill(in, t.offset[i], b, b.length)) throw new IOException("sample " + i + " is cut short");
    if (t.nalLength == 0) return b;
    if (t.nalLength == 4) {
      for (int p = 0; p + 4 <= b.length; ) {
        long n = be(b, p, 4);
        if (n > b.length - p - 4) break;
        b[p] = b[p + 1] = b[p + 2] = 0;
        b[p + 3] = 1;
        p += 4 + (int) n;
      }
      return b;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(b.length + 64);
    for (int p = 0; p + t.nalLength <= b.length; ) {
      int n = (int) be(b, p, t.nalLength);
      p += t.nalLength;
      if (n > b.length - p) break;
      out.write(0);
      out.write(0);
      out.write(0);
      out.write(1);
      out.write(b, p, n);
      p += n;
    }
    return out.toByteArray();
  }

  /** The sample's size as {@link #sample} gives it. */
  int sampleSize(Track t, int i) throws IOException {
    return t.nalLength == 0 || t.nalLength == 4 ? t.size[i] : sample(t, i).length;
  }

  // ---------------------------------------------------------------- boxes

  static boolean fill(MediaProbe.Source s, long pos, byte[] b, int len) throws IOException {
    int n = 0;
    while (n < len) {
      int r = s.read(pos + n, b, n, len - n);
      if (r <= 0) return false;
      n += r;
    }
    return true;
  }

  private static long be(byte[] b, int off, int n) {
    long v = 0;
    for (int i = 0; i < n; i++) v = v << 8 | b[off + i] & 0xff;
    return v;
  }

  private static int i32(byte[] b, int off) {
    return (int) be(b, off, 4);
  }

  private static String type(byte[] b, int off) {
    return new String(b, off, 4, StandardCharsets.ISO_8859_1);
  }

  /** One box inside an array: its type and its contents' range. */
  private record Box(String type, int from, int to) {}

  private static List<Box> boxes(byte[] b, int from, int to) {
    List<Box> out = new ArrayList<>();
    for (int p = from; p + 8 <= to; ) {
      long size = be(b, p, 4);
      int header = 8;
      if (size == 1 && p + 16 <= to) {
        size = be(b, p + 8, 8);
        header = 16;
      } else if (size == 0) {
        size = to - p;
      }
      if (size < header || size > to - p) break;
      out.add(new Box(type(b, p + 4), p + header, p + (int) size));
      p += (int) size;
    }
    return out;
  }

  private void parse() throws IOException {
    long len = length;
    boolean moov = false;
    byte[] h = new byte[16];
    for (long p = 0; p + 8 <= len; ) {
      if (!fill(in, p, h, 8)) break;
      long size = be(h, 0, 4);
      int header = 8;
      String type = type(h, 4);
      if (size == 1) {
        if (!fill(in, p, h, 16)) break;
        size = be(h, 8, 8);
        header = 16;
      } else if (size == 0) {
        size = len - p;
      }
      if (size < header) break;
      if (type.equals("moov") || type.equals("moof") || type.equals("sidx")) {
        if (size > len - p) break;  // cut short: what came before it counts
        if (size - header > MOOV_MAX) throw new IOException(type + " of " + size + " bytes");
        byte[] b = new byte[(int) (size - header)];
        if (!fill(in, p + header, b, b.length)) break;
        if (type.equals("moov") && !moov) {
          moov = true;
          moov(b);
        } else if (type.equals("moof")) {
          fragmented = true;
          moof(b, p, header);
        } else if (type.equals("sidx")) {
          sidx(b);
        }
      }
      p += size;
    }
    if (!moov) throw new IOException("no moov box");
    for (Track t : tracks) finish(t);
  }

  private void moov(byte[] b) throws IOException {
    for (Box x : boxes(b, 0, b.length)) {
      if (x.type.equals("mvhd")) {
        boolean v1 = b[x.from] == 1;
        created = v1 ? be(b, x.from + 4, 8) : be(b, x.from + 4, 4);
        movieScale = Math.max(1, be(b, x.from + (v1 ? 20 : 12), 4));
        long d = v1 ? be(b, x.from + 24, 8) : be(b, x.from + 16, 4);
        if (d > 0 && d != 0xffffffffL) movieDurationUs = us(d, movieScale);
      } else if (x.type.equals("trak")) {
        Track t = new Track();
        trak(b, x, t);
        tracks.add(t);
      } else if (x.type.equals("mvex")) {
        for (Box y : boxes(b, x.from, x.to)) {
          if (y.type.equals("trex")) {
            Track t = byId(i32(b, y.from + 4));
            if (t == null) continue;
            t.defDuration = i32(b, y.from + 12);
            t.defSize = i32(b, y.from + 16);
            t.defFlags = i32(b, y.from + 20);
          } else if (y.type.equals("mehd")) {
            long d = b[y.from] == 1 ? be(b, y.from + 4, 8) : be(b, y.from + 4, 4);
            if (d > 0) movieDurationUs = us(d, movieScale);
            for (Track t : tracks) if (d > 0 && t.durationUs <= 0) t.durationUs = us(d, movieScale);
          }
        }
      } else if (x.type.equals("udta")) {
        for (Box y : boxes(b, x.from, x.to)) if (y.type.equals("meta")) tags(b, y);
      } else if (x.type.equals("meta")) {
        tags(b, x);
      }
    }
  }

  private void tags(byte[] b, Box meta) {
    int from = meta.from;
    if (from + 8 <= meta.to && !type(b, from + 4).equals("hdlr")) from += 4;  // a full box in MP4, not in QuickTime
    for (Box x : boxes(b, from, meta.to)) {
      if (!x.type.equals("ilst")) continue;
      for (Box tag : boxes(b, x.from, x.to)) {
        for (Box d : boxes(b, tag.from, tag.to)) {
          if (!d.type.equals("data") || d.to - d.from <= 8) continue;
          String v = new String(b, d.from + 8, d.to - d.from - 8, StandardCharsets.UTF_8);
          switch (tag.type) {
            case "\u00a9nam" -> title = v;
            case "\u00a9ART" -> artist = v;
            case "\u00a9alb" -> album = v;
            case "aART" -> albumArtist = v;
            case "\u00a9wrt" -> composer = v;
            case "\u00a9gen" -> genre = v;
            case "\u00a9day" -> year = v;
            default -> { }
          }
        }
      }
    }
  }

  private Track byId(int id) {
    for (Track t : tracks) if (t.id == id) return t;
    return null;
  }

  private static long us(long ticks, long scale) {
    return Math.multiplyHigh(ticks, 1_000_000L) == 0 && ticks >= 0 && ticks < Long.MAX_VALUE / 1_000_000L
        ? ticks * 1_000_000L / scale : (long) (ticks * 1e6 / scale);
  }

  private void trak(byte[] b, Box trak, Track t) throws IOException {
    for (Box x : boxes(b, trak.from, trak.to)) {
      switch (x.type) {
        case "tkhd" -> {
          boolean v1 = b[x.from] == 1;
          t.id = i32(b, x.from + (v1 ? 20 : 12));
          int m = x.from + (v1 ? 52 : 40);
          int a = i32(b, m), c01 = i32(b, m + 4), c10 = i32(b, m + 12), d = i32(b, m + 16);
          if (a == 0 && d == 0 && c01 > 0 && c10 < 0) t.rotation = 90;
          else if (a == 0 && d == 0 && c01 < 0 && c10 > 0) t.rotation = 270;
          else if (a < 0 && d < 0) t.rotation = 180;
        }
        case "edts" -> {
          for (Box y : boxes(b, x.from, x.to)) {
            if (!y.type.equals("elst")) continue;
            boolean v1 = b[y.from] == 1;
            int n = i32(b, y.from + 4);
            for (int i = 0, p = y.from + 8; i < n && i < 2; i++, p += v1 ? 20 : 12) {
              long dur = v1 ? be(b, p, 8) : be(b, p, 4);
              long start = v1 ? be(b, p + 8, 8) : i32(b, p + 4);
              if (start == -1) {
                t.editEmpty += dur;
              } else {
                t.editStart = start;
                break;
              }
            }
          }
        }
        case "mdia" -> mdia(b, x, t);
        default -> { }
      }
    }
  }

  private void mdia(byte[] b, Box mdia, Track t) throws IOException {
    List<Box> in = boxes(b, mdia.from, mdia.to);
    for (Box x : in) {
      if (x.type.equals("mdhd")) {
        boolean v1 = b[x.from] == 1;
        t.timescale = Math.max(1, be(b, x.from + (v1 ? 20 : 12), 4));
        long d = v1 ? be(b, x.from + 24, 8) : be(b, x.from + 16, 4);
        if (d > 0 && d != 0xffffffffL) t.durationUs = us(d, t.timescale);
        int lang = (int) be(b, x.from + (v1 ? 32 : 20), 2);
        if (lang >= 0x400 && lang != 0x7fff) {
          t.language = "" + (char) (0x60 + (lang >> 10 & 31)) + (char) (0x60 + (lang >> 5 & 31)) + (char) (0x60 + (lang & 31));
        }
      } else if (x.type.equals("hdlr")) {
        t.handler = type(b, x.from + 8);
      }
    }
    for (Box x : in) {
      if (!x.type.equals("minf")) continue;
      for (Box y : boxes(b, x.from, x.to)) if (y.type.equals("stbl")) stbl(b, y, t);
    }
  }

  /** Counts [n] more samples; IOException past what is kept. */
  private void room(int n) throws IOException {
    if (n > SAMPLES_MAX - samples) throw new IOException("more than " + SAMPLES_MAX + " samples");
    samples += n;
  }

  /** [n] samples of [size] bytes that no table lists one by one: as many as the file has bytes for. */
  private int held(int n, int size) {
    return (int) Math.min(n, length / Math.max(1, size));
  }

  private void stbl(byte[] b, Box stbl, Track t) throws IOException {
    Box stts = null, ctts = null, stsc = null, stsz = null, stco = null, stss = null;
    for (Box x : boxes(b, stbl.from, stbl.to)) {
      switch (x.type) {
        case "stsd" -> {
          List<Box> entries = boxes(b, x.from + 8, x.to);
          if (!entries.isEmpty()) entry(b, entries.get(0), t);
        }
        case "stts" -> stts = x;
        case "ctts" -> ctts = x;
        case "stsc" -> stsc = x;
        case "stsz" -> stsz = x;
        case "stco", "co64" -> stco = x;
        case "stss" -> stss = x;
        default -> { }
      }
    }
    if (stts == null || stsc == null || stsz == null || stco == null) return;
    int fixed = i32(b, stsz.from + 4), n = i32(b, stsz.from + 8);
    int chunks = i32(b, stco.from + 4), runs = i32(b, stsc.from + 4);
    boolean wide = stco.type.equals("co64");
    if (n <= 0 || runs <= 0) return;
    if (fixed != 0) {
      if (t.mime == null) return;  // PCM, mostly: a sample for every few bytes, of a track nothing here plays
      n = held(n, fixed);
    }
    room(n);
    // Walks the chunks; times run alongside.
    int sttsLeft = 0, sttsAt = 0, sttsN = i32(b, stts.from + 4), delta = 0;
    int cttsLeft = 0, cttsAt = 0, cttsN = ctts == null ? 0 : i32(b, ctts.from + 4), shift = 0;
    long dts = 0;
    int s = 0;
    for (int run = 0; run < runs && s < n; run++) {
      int r = stsc.from + 8 + run * 12;
      int firstChunk = i32(b, r) - 1, perChunk = i32(b, r + 4);
      int endChunk = run + 1 < runs ? i32(b, r + 12) - 1 : chunks;
      for (int c = firstChunk; c < endChunk && c < chunks && s < n; c++) {
        long off = wide ? be(b, stco.from + 8 + c * 8, 8) : be(b, stco.from + 8 + c * 4, 4);
        for (int k = 0; k < perChunk && s < n; k++, s++) {
          while (sttsLeft == 0 && sttsAt < sttsN) {
            sttsLeft = i32(b, stts.from + 8 + sttsAt * 8);
            delta = i32(b, stts.from + 12 + sttsAt++ * 8);
          }
          while (cttsLeft == 0 && cttsAt < cttsN) {
            cttsLeft = i32(b, ctts.from + 8 + cttsAt * 8);
            shift = i32(b, ctts.from + 12 + cttsAt++ * 8);
          }
          int bytes = fixed != 0 ? fixed : i32(b, stsz.from + 12 + s * 4);
          t.add(off, bytes, dts + (cttsLeft > 0 ? shift : 0), stss == null);
          off += bytes;
          dts += delta;
          if (sttsLeft > 0) sttsLeft--;
          if (cttsLeft > 0) cttsLeft--;
        }
      }
    }
    if (stss != null) {
      int k = i32(b, stss.from + 4);
      for (int i = 0; i < k; i++) {
        int at = i32(b, stss.from + 8 + i * 4) - 1;
        if (at >= 0 && at < t.count) t.sync[at] = true;
      }
    }
  }

  private static void startCoded(ByteArrayOutputStream out, byte[] b, int from, int n) {
    out.write(0);
    out.write(0);
    out.write(0);
    out.write(1);
    out.write(b, from, n);
  }

  private static void entry(byte[] b, Box e, Track t) throws IOException {
    int p = e.from;
    int children;
    if (t.handler.equals("vide")) {
      t.width = (int) be(b, p + 24, 2);
      t.height = (int) be(b, p + 26, 2);
      children = p + 78;
    } else if (t.handler.equals("soun")) {
      int version = (int) be(b, p + 8, 2);
      t.channels = (int) be(b, p + 16, 2);
      t.rate = (int) be(b, p + 24, 2);
      children = p + 28 + (version == 1 ? 16 : version == 2 ? 36 : 0);
    } else {
      return;
    }
    t.mime = switch (e.type) {
      case "avc1", "avc3" -> "video/avc";
      case "hvc1", "hev1" -> "video/hevc";
      case "vp08" -> "video/x-vnd.on2.vp8";
      case "vp09" -> "video/x-vnd.on2.vp9";
      case "av01" -> "video/av01";
      case "mp4v" -> "video/mp4v-es";
      case "s263", "h263" -> "video/3gpp";
      case "mp4a" -> "audio/mp4a-latm";
      case ".mp3" -> "audio/mpeg";
      case "samr" -> "audio/3gpp";
      case "sawb" -> "audio/amr-wb";
      case "Opus" -> "audio/opus";
      case "fLaC" -> "audio/flac";
      case "ac-3" -> "audio/ac3";
      case "ec-3" -> "audio/eac3";
      default -> null;
    };
    for (Box x : boxes(b, children, e.to)) {
      switch (x.type) {
        case "avcC" -> {
          t.nalLength = (b[x.from + 4] & 3) + 1;
          int q = x.from + 5;
          for (int set = 0; set < 2; set++) {
            int n = b[q++] & (set == 0 ? 31 : 255);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < n; i++) {
              int len = (int) be(b, q, 2);
              startCoded(out, b, q + 2, len);
              q += 2 + len;
            }
            t.csd.add(out.toByteArray());
          }
        }
        case "hvcC" -> {
          t.nalLength = (b[x.from + 21] & 3) + 1;
          int arrays = b[x.from + 22] & 0xff, q = x.from + 23;
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          for (int a = 0; a < arrays; a++) {
            int n = (int) be(b, q + 1, 2);
            q += 3;
            for (int i = 0; i < n; i++) {
              int len = (int) be(b, q, 2);
              startCoded(out, b, q + 2, len);
              q += 2 + len;
            }
          }
          t.csd.add(out.toByteArray());
        }
        case "av1C", "vpcC" -> t.csd.add(Arrays.copyOfRange(b, x.from, x.to));
        case "esds" -> esds(b, x.from + 4, x.to, t);
        case "wave" -> {  // QuickTime
          for (Box y : boxes(b, x.from, x.to)) if (y.type.equals("esds")) esds(b, y.from + 4, y.to, t);
        }
        default -> { }
      }
    }
  }

  private static final int[] AAC_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};

  private static void esds(byte[] b, int p, int to, Track t) throws IOException {
    while (p + 2 <= to) {
      int tag = b[p++] & 0xff, n = 0, c;
      do {
        c = b[p++] & 0xff;
        n = n << 7 | c & 127;
      } while ((c & 128) != 0 && p < to);
      if (tag == 3) {  // ES_Descriptor: its ID and flags, then the next descriptor inside it
        int flags = b[p + 2] & 0xff;
        p += 3 + ((flags & 0x80) != 0 ? 2 : 0) + ((flags & 0x20) != 0 ? 2 : 0);
        if ((flags & 0x40) != 0) p += 1 + (b[p] & 0xff);
      } else if (tag == 4) {
        int oti = b[p] & 0xff;
        if (oti == 0x69 || oti == 0x6b) t.mime = "audio/mpeg";
        p += 13;
      } else if (tag == 5) {
        if (n < 0 || n > to - p) throw new IOException("a decoder configuration of " + n + " bytes");
        byte[] csd = Arrays.copyOfRange(b, p, p + n);
        t.csd.add(csd);
        if ("audio/mp4a-latm".equals(t.mime) && csd.length >= 2) {
          int type = csd[0] >> 3 & 31, rate = (csd[0] & 7) << 1 | (csd[1] & 0xff) >> 7;
          if (type != 31 && rate < AAC_RATES.length) {
            t.rate = AAC_RATES[rate];
            int ch = csd[1] >> 3 & 15;
            if (ch > 0) t.channels = ch == 7 ? 8 : ch;
          }
        }
        return;
      } else {
        if (n < 0) throw new IOException("a descriptor of " + n + " bytes");
        p += n;
      }
    }
  }

  // ---------------------------------------------------------------- fragments

  private void moof(byte[] b, long at, int header) throws IOException {
    for (Box traf : boxes(b, 0, b.length)) {
      if (!traf.type.equals("traf")) continue;
      Track t = null;
      long base = at, next = -1, time = -1;
      int dur = 0, size = 0, flags = 0;
      for (Box x : boxes(b, traf.from, traf.to)) {
        int f = i32(b, x.from) & 0xffffff;
        if (x.type.equals("tfhd")) {
          t = byId(i32(b, x.from + 4));
          if (t == null) break;
          int p = x.from + 8;
          dur = t.defDuration;
          size = t.defSize;
          flags = t.defFlags;
          if ((f & 1) != 0) { base = be(b, p, 8); p += 8; }
          if ((f & 2) != 0) p += 4;
          if ((f & 8) != 0) { dur = i32(b, p); p += 4; }
          if ((f & 0x10) != 0) { size = i32(b, p); p += 4; }
          if ((f & 0x20) != 0) flags = i32(b, p);
          time = t.fragmentTicks;
        } else if (x.type.equals("tfdt") && t != null) {
          time = b[x.from] == 1 ? be(b, x.from + 4, 8) : be(b, x.from + 4, 4);
        } else if (x.type.equals("trun") && t != null) {
          int n = i32(b, x.from + 4), p = x.from + 8;
          long off = next >= 0 ? next : base;
          if ((f & 1) != 0) { off = base + i32(b, p); p += 4; }
          int first = flags;
          boolean hasFirst = (f & 4) != 0;
          if (hasFirst) { first = i32(b, p); p += 4; }
          if ((f & 0xf00) == 0) n = held(n, size);  // nothing about each
          room(Math.max(0, n));
          for (int i = 0; i < n; i++) {
            int d = dur, s = size, fl = i == 0 && hasFirst ? first : flags, c = 0;
            if ((f & 0x100) != 0) { d = i32(b, p); p += 4; }
            if ((f & 0x200) != 0) { s = i32(b, p); p += 4; }
            if ((f & 0x400) != 0) { fl = i32(b, p); p += 4; }
            if ((f & 0x800) != 0) { c = i32(b, p); p += 4; }
            t.add(off, s, time + c, (fl & 0x10000) == 0);
            off += s;
            time += d;
          }
          next = off;
          t.fragmentTicks = time;
        }
      }
    }
  }

  private void sidx(byte[] b) {
    boolean v1 = b[0] == 1;
    Track t = byId(i32(b, 4));
    long scale = Math.max(1, be(b, 8, 4));
    int p = v1 ? 28 : 20;
    int n = (int) be(b, p + 2, 2);
    long total = 0;
    for (int i = 0; i < n; i++) total += be(b, p + 4 + i * 12 + 4, 4);
    if (t != null && t.durationUs <= 0 && total > 0) t.durationUs = us(total, scale);
  }

  /** Ticks to microseconds, with the edit list's start. An audio track keeps its encoder delay's samples and times. */
  private void finish(Track t) {
    long empty = us(t.editEmpty, movieScale);
    long start = t.audio() ? 0 : t.editStart;
    for (int i = 0; i < t.count; i++) {
      long ticks = t.pts[i] - start;
      t.pts[i] = empty + (ticks < 0 ? -us(-ticks, t.timescale) : us(ticks, t.timescale));
    }
  }
}
