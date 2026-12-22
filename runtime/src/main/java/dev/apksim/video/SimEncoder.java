package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * An encoder behind MediaCodec, fed from its input buffers: AAC-LC ({@link SimAudio}) and H.264 ({@link H264Encoder}), which can
 * have its pictures from an input Surface instead ({@link InputSurface}).
 * Robolectric's bookkeeping gives each input buffer one output, in the buffer of the same number, which no sound encoder
 * can keep to (an input holds any number of samples, a packet 1024). So an encoder has buffers of its own here, and
 * {@link ShadowSimMediaCodec} sends it every call. An input is encoded inside the call that queues it.
 *
 * <p>What comes out is in the order a device's codec gives: the output format with its {@code csd-*}, the same again as a
 * {@code BUFFER_FLAG_CODEC_CONFIG} buffer, the packets, and an empty end-of-stream buffer. Input buffers are offered while
 * fewer than {@link #WAITING} packets wait for the app, so one that feeds without draining is held up, not the heap filled. One
 * that draws into the Surface waits before its next picture for the same reason; a decoder's releaseOutputBuffer into it does not.
 */
abstract class SimEncoder implements InputSurface.Taker {
  private static final int INPUTS = 4, OUTPUTS = 8;
  private static final int WAITING = 16;

  /** Where the callbacks of asynchronous mode go: MediaCodec's own handler, by its event numbers. */
  interface Events {
    void post(int callback, int index, Object what);
  }

  private static final int INPUT_AVAILABLE = 1, OUTPUT_AVAILABLE = 2, ERROR = 3, FORMAT_CHANGED = 4;

  record Packet(byte[] data, long timeUs, int flags) {}

  final String name;
  private final Events events;
  private boolean async, running, ended, formatSent, formatPending;
  /** Counts configure, stop and flush, so a call that waited over one of them ends. */
  private int generation;
  private Map<String, Object> inputFormat, outputFormat;
  private final ByteBuffer[] inputs = new ByteBuffer[INPUTS], outputs = new ByteBuffer[OUTPUTS];
  private final boolean[] inputOut = new boolean[INPUTS], outputOut = new boolean[OUTPUTS];  // with the app
  private final ArrayDeque<Packet> packets = new ArrayDeque<>();
  private MediaCodec.CodecException failure;
  /** Where the pictures come from, in place of input buffers; [ownSurface]: made here, and closed with the configuration. */
  private InputSurface surface;
  private boolean ownSurface;
  private long lastPictureUs;

  SimEncoder(String name, Events events) {
    this.name = name;
    this.events = events;
  }

  /** Opens the encoder; fills in what getInputFormat adds and what getOutputFormat says. Returns an input buffer's size. */
  abstract int open(MediaFormat format, Map<String, Object> input, Map<String, Object> output);

  /** Encodes what an input buffer holds, giving {@link #emit} what comes out. */
  abstract void encode(ByteBuffer in, int offset, int size, long timeUs);

  /** Whether it was opened for pictures from a Surface, which {@link #encode(Bitmap, long)} gets. */
  boolean takesSurface() {
    return false;
  }

  void encode(Bitmap picture, long timeUs) {
    throw new IllegalStateException(name + " takes no pictures");
  }

  /** No more input: gives {@link #emit} what the encoder still holds. */
  abstract void finish();

  /** Forgets the stream so far (flush). */
  abstract void restart();

  abstract void close();

  void parameter(String key, Object value) {}

  Image image(ByteBuffer buffer) {
    return null;
  }

  // ---------------------------------------------------------------- what MediaCodec's calls do

  synchronized void configure(MediaFormat format, boolean async, int flags) {
    release();
    if ((flags & MediaCodec.CONFIGURE_FLAG_ENCODE) == 0) throw new IllegalArgumentException(name + " needs CONFIGURE_FLAG_ENCODE");
    if ((flags & 2 /* CONFIGURE_FLAG_USE_BLOCK_MODEL */) != 0) throw new IllegalArgumentException(name + " has no block model");
    Map<String, Object> in = new LinkedHashMap<>(ReflectionHelpers.<Map<String, Object>>callInstanceMethod(format, "getMap"));
    Map<String, Object> out = new LinkedHashMap<>();
    out.put(MediaFormat.KEY_MIME, format.getString(MediaFormat.KEY_MIME));
    int size = Math.max(open(format, in, out), integer(format, MediaFormat.KEY_MAX_INPUT_SIZE, 0));
    for (int i = 0; i < INPUTS; i++) inputs[i] = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    for (int i = 0; i < OUTPUTS; i++) outputs[i] = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder());
    in.put(MediaFormat.KEY_MAX_INPUT_SIZE, size);
    inputFormat = in;
    outputFormat = out;
    this.async = async;
    System.err.println("[apksim] MediaCodec " + name + " configured: " + format);
  }

  synchronized void start() {
    if (inputFormat == null) throw new IllegalStateException(name + " is not configured");
    running = true;
    offer();
    notifyAll();  // a producer that waits, when the packets went to the app's callback
  }

  /** Back to where configure can be called again; the buffers go, as an app may still hold views of them. */
  synchronized void release() {
    generation++;
    running = ended = formatSent = formatPending = false;
    failure = null;
    packets.clear();
    Arrays.fill(inputOut, false);
    Arrays.fill(outputOut, false);
    Arrays.fill(inputs, null);
    Arrays.fill(outputs, null);
    inputFormat = outputFormat = null;
    if (surface != null) {
      if (ownSurface) surface.close();
      else surface.leave(this);
    }
    surface = null;
    close();
    notifyAll();
  }

  synchronized void flush() {
    started();
    generation++;
    packets.clear();
    Arrays.fill(inputOut, false);
    Arrays.fill(outputOut, false);
    ended = false;
    lastPictureUs = Long.MIN_VALUE;
    restart();
    if (async) running = false;  // until start()
    notifyAll();
  }

  private void started() {
    if (failure != null) throw failure;
    if (!running) throw new IllegalStateException(name + " is not started");
  }

  private int freeInput() {
    if (ended || packets.size() >= WAITING || takesSurface()) return -1;
    for (int i = 0; i < INPUTS; i++) if (!inputOut[i]) return i;
    return -1;
  }

  private int freeOutput() {
    for (int i = 0; i < OUTPUTS; i++) if (!outputOut[i]) return i;
    return -1;
  }

  /** Asynchronous mode: every buffer that can go to the app goes. */
  private void offer() {
    if (!async || !running || failure != null) return;
    if (formatPending) {
      formatPending = false;
      events.post(FORMAT_CHANGED, 0, copyFormat(outputFormat));
    }
    for (int i; !packets.isEmpty() && (i = freeOutput()) >= 0; ) {
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      fill(i, info);
      events.post(OUTPUT_AVAILABLE, i, info);
    }
    for (int i; (i = freeInput()) >= 0; ) {
      inputOut[i] = true;
      inputs[i].clear();
      events.post(INPUT_AVAILABLE, i, null);
    }
  }

  private void fill(int index, MediaCodec.BufferInfo info) {
    Packet p = packets.poll();
    if (outputs[index].capacity() < p.data.length) {
      outputs[index] = ByteBuffer.allocateDirect(p.data.length * 3 / 2).order(ByteOrder.nativeOrder());
    }
    outputs[index].clear();
    outputs[index].put(p.data).flip();
    outputOut[index] = true;
    info.set(0, p.data.length, p.timeUs, p.flags);
  }

  private interface Ready {
    int get();
  }

  /** Waits for [ready] to give 0 or more, or for the time to be up (-1: no limit). */
  private int await(long timeoutUs, Ready ready) {
    if (async) throw new IllegalStateException(name + " is in asynchronous mode");
    started();
    int at = generation;
    long end = System.nanoTime() + Math.min(timeoutUs, Long.MAX_VALUE / 4000) * 1000;
    while (true) {
      int r = ready.get();
      if (r >= 0) return r;
      long left = timeoutUs < 0 ? Long.MAX_VALUE : end - System.nanoTime();
      if (left <= 0) return -1;
      try {
        wait(Math.min(left / 1_000_000 + 1, 1000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return -1;
      }
      if (generation != at) throw new IllegalStateException(name + " was flushed or stopped");
      started();
    }
  }

  synchronized int dequeueInput(long timeoutUs) {
    if (takesSurface()) throw new IllegalStateException(name + " has an input Surface, not input buffers");
    int i = await(timeoutUs, this::freeInput);
    if (i < 0) return MediaCodec.INFO_TRY_AGAIN_LATER;
    inputOut[i] = true;
    inputs[i].clear();
    return i;
  }

  synchronized void queueInput(int index, int offset, int size, long timeUs, int flags) {
    started();
    if (index < 0 || index >= INPUTS || !inputOut[index]) throw new IllegalStateException("input buffer " + index + " is not the app's");
    if (offset < 0 || size < 0 || offset > inputs[index].capacity() - size) {
      throw new IllegalArgumentException(size + " bytes at " + offset + " in a buffer of " + inputs[index].capacity());
    }
    boolean done = took(() -> {
      if (size > 0 && (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) encode(inputs[index], offset, size, timeUs);
      if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) end(timeUs);
    });
    if (!done) {
      if (!async) throw failure;
      return;
    }
    inputOut[index] = false;
    offer();
    notifyAll();
  }

  private void end(long timeUs) {
    finish();
    ended = true;
    packets.add(new Packet(new byte[0], timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM));
  }

  /** Runs [input]. False when the encoder failed: the codec is in error, and an app in asynchronous mode told so. */
  private boolean took(Runnable input) {
    try {
      input.run();
      return true;
    } catch (EncodeFailed e) {
      System.err.println("[apksim] MediaCodec " + name + ": " + e.getMessage());
      failure = ReflectionHelpers.callConstructor(MediaCodec.CodecException.class, ClassParameter.from(int.class, 0x80000000),
          ClassParameter.from(int.class, 0), ClassParameter.from(String.class, name + ": " + e.getMessage()));
      notifyAll();
      if (async) events.post(ERROR, 0, failure);
      return false;
    }
  }

  // ---------------------------------------------------------------- the input Surface

  /** createInputSurface (null) and setInputSurface: between configure and start, for a format of COLOR_FormatSurface. */
  synchronized Surface surface(InputSurface persistent) {
    if (inputFormat == null || running) throw new IllegalStateException("an input Surface is for " + name + " between configure and start");
    if (!takesSurface()) throw new IllegalStateException(name + " was not configured for an input Surface (COLOR_FormatSurface)");
    if (surface != null) throw new IllegalStateException(name + " has an input Surface");
    int width = ((Number) inputFormat.get(MediaFormat.KEY_WIDTH)).intValue(), height = ((Number) inputFormat.get(MediaFormat.KEY_HEIGHT)).intValue();
    lastPictureUs = Long.MIN_VALUE;
    ownSurface = persistent == null;
    if (ownSurface) surface = new InputSurface(this, width, height);
    else (surface = persistent).take(this, width, height);
    return surface.surface;
  }

  /**
   * A picture, on the thread that drew it. One drawn before start is encoded too: it comes out after. As Android's
   * GraphicBufferSource has it, one whose time is not after the last one's is dropped, and so is one after the end.
   */
  @Override
  public synchronized void picture(Bitmap picture, long timeNs) {
    if (surface == null || ended || failure != null) return;
    long us = timeNs == InputSurface.NOW ? Math.max(System.nanoTime() / 1000, lastPictureUs + 1) : timeNs / 1000;
    if (us <= lastPictureUs) return;
    lastPictureUs = us;
    if (!took(() -> encode(picture, us))) return;
    offer();
    notifyAll();
  }

  @Override
  public synchronized boolean room() {
    return packets.size() < WAITING;
  }

  @Override
  public synchronized void awaitRoom() {
    int at = generation;
    boolean told = false;
    while (packets.size() >= WAITING && !ended && failure == null && generation == at) {
      try {
        wait(told ? 0 : 5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      if (!told && packets.size() >= WAITING && generation == at) {
        System.err.println("[apksim] MediaCodec " + name + ": " + Thread.currentThread().getName() + " waits to draw the next picture: nobody takes the "
            + packets.size() + " packets there are");
        told = true;
      }
    }
  }

  /** signalEndOfInputStream. The end has time 0, as an empty buffer submitted without one has (OmxGraphicBufferSource.submitEos). */
  synchronized void endOfSurface() {
    started();
    if (surface == null) throw new IllegalStateException(name + " has no input Surface");
    if (ended) throw new IllegalStateException(name + " has had the end of its input");
    if (!took(() -> end(0))) return;
    offer();
    notifyAll();
  }

  synchronized int dequeueOutput(MediaCodec.BufferInfo info, long timeoutUs) {
    int i = await(timeoutUs, () -> formatPending ? OUTPUTS : packets.isEmpty() ? -1 : freeOutput());
    if (i < 0) return MediaCodec.INFO_TRY_AGAIN_LATER;
    if (i == OUTPUTS) {
      formatPending = false;
      return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED;
    }
    fill(i, info);
    notifyAll();
    return i;
  }

  synchronized void releaseOutput(int index) {
    started();
    if (index < 0 || index >= OUTPUTS || !outputOut[index]) throw new IllegalStateException("output buffer " + index + " is not the app's");
    outputOut[index] = false;
    offer();
    notifyAll();
  }

  /** The app's view of a buffer it holds, or null. */
  synchronized ByteBuffer buffer(boolean input, int index) {
    ByteBuffer[] all = input ? inputs : outputs;
    boolean[] out = input ? inputOut : outputOut;
    return index >= 0 && index < all.length && out[index] ? all[index].duplicate().order(ByteOrder.nativeOrder()) : null;
  }

  synchronized ByteBuffer[] buffers(boolean input) {
    started();
    return input ? inputs : outputs;
  }

  synchronized Image image(boolean input, int index) {
    ByteBuffer b = input ? buffer(true, index) : null;
    return b == null ? null : image(b);
  }

  synchronized MediaFormat format(boolean input) {
    Map<String, Object> f = input ? inputFormat : outputFormat;
    if (f == null) throw new IllegalStateException(name + " is not configured");
    return mediaFormat(f);
  }

  synchronized void setParameters(String[] keys, Object[] values) {
    for (int i = 0; i < keys.length; i++) parameter(keys[i], values[i]);
  }

  private static Map<String, Object> copyFormat(Map<String, Object> f) {
    Map<String, Object> copy = new java.util.HashMap<>(f.size());
    for (Map.Entry<String, Object> e : f.entrySet()) {
      Object v = e.getValue();
      copy.put(e.getKey(), v instanceof ByteBuffer b ? b.duplicate().order(b.order()) : v);
    }
    return copy;
  }

  private static MediaFormat mediaFormat(Map<String, Object> f) {
    return ReflectionHelpers.callConstructor(MediaFormat.class, ClassParameter.from(Map.class, copyFormat(f)));
  }

  // ---------------------------------------------------------------- for the encoders below

  /** The encoder gave nothing for its input: the codec is in error from then on. */
  private static final class EncodeFailed extends RuntimeException {
    EncodeFailed(String what) {
      super(what);
    }
  }

  static RuntimeException failed(String what) {
    return new EncodeFailed(what);
  }

  /** The first call says what the stream's decoder needs: the output format has it from then on, and a buffer of its own. */
  void describe(byte[]... csd) {
    if (formatSent) return;
    formatSent = true;
    int length = 0;
    for (int i = 0; i < csd.length; i++) {
      outputFormat.put("csd-" + i, ByteBuffer.wrap(csd[i]));
      length += csd[i].length;
    }
    formatPending = true;
    ByteBuffer all = ByteBuffer.allocate(length);
    for (byte[] c : csd) all.put(c);
    packets.add(new Packet(all.array(), 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG));
  }

  void emit(byte[] data, long timeUs, boolean key) {
    packets.add(new Packet(data, timeUs, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0));
  }

  static int integer(MediaFormat f, String key, int otherwise) {
    if (!f.containsKey(key)) return otherwise;
    Number n = f.getNumber(key);
    return n == null ? otherwise : n.intValue();
  }

  static int required(MediaFormat f, String key) {
    int v = integer(f, key, -1);
    if (v <= 0) throw new IllegalArgumentException("the format needs " + key + ": " + f);
    return v;
  }

  // ---------------------------------------------------------------- AAC

  static final class Aac extends SimEncoder {
    static final List<Integer> RATES = List.of(48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000);
    private static final int FRAME = 1024, MAX_PACKET = 8192;
    private long handle;
    private int rate, channels;
    private boolean floats;
    private ByteBuffer pcm, packet;
    /** Samples a channel taken in, packets given, and where each input's sound begins: {sample, time}. */
    private long samples, given;
    private final ArrayList<long[]> times = new ArrayList<>();
    private long lastUs;

    Aac(String name, Events events) {
      super(name, events);
    }

    @Override
    int open(MediaFormat format, Map<String, Object> input, Map<String, Object> output) {
      rate = required(format, MediaFormat.KEY_SAMPLE_RATE);
      channels = required(format, MediaFormat.KEY_CHANNEL_COUNT);
      int bitrate = required(format, MediaFormat.KEY_BIT_RATE);
      int lc = MediaCodecInfo.CodecProfileLevel.AACObjectLC;
      int profile = integer(format, MediaFormat.KEY_AAC_PROFILE, integer(format, MediaFormat.KEY_PROFILE, lc));
      int encoding = integer(format, MediaFormat.KEY_PCM_ENCODING, 2 /* AudioFormat.ENCODING_PCM_16BIT */);
      if (!RATES.contains(rate) || channels > 2 || profile != lc || encoding != 2 && encoding != 4 /* PCM_FLOAT */) {
        throw new IllegalArgumentException(name + " takes 16-bit or float PCM of one or two channels at 8 to 48 kHz, to AAC-LC: " + format);
      }
      floats = encoding == 4;
      handle = SimAudio.nativeEncoderCreate(rate, channels, bitrate);
      if (handle == 0) throw new IllegalArgumentException(name + " cannot be opened for " + format);
      pcm = ByteBuffer.allocateDirect(FRAME * 2 * channels).order(ByteOrder.LITTLE_ENDIAN);
      packet = ByteBuffer.allocateDirect(MAX_PACKET);
      forget();
      output.put(MediaFormat.KEY_SAMPLE_RATE, rate);
      output.put(MediaFormat.KEY_CHANNEL_COUNT, channels);
      output.put(MediaFormat.KEY_BIT_RATE, bitrate);
      output.put(MediaFormat.KEY_AAC_PROFILE, lc);
      output.put(MediaFormat.KEY_PROFILE, lc);
      return 1 << 16;
    }

    /** The AudioSpecificConfig: object type 2, the rate's number, the channels, 1024 samples a frame. */
    private void header() {
      int config = lcConfig(rate, channels);
      describe(new byte[] {(byte) (config >> 8), (byte) config});
    }

    static int lcConfig(int rate, int channels) {
      return MediaCodecInfo.CodecProfileLevel.AACObjectLC << 11 | (3 + RATES.indexOf(rate)) << 7 | channels << 3;
    }

    @Override
    void encode(ByteBuffer in, int offset, int size, long timeUs) {
      header();
      ByteBuffer b = in.duplicate().order(ByteOrder.LITTLE_ENDIAN);
      b.limit(offset + size).position(offset);
      if (floats) {
        ByteBuffer shorts = ByteBuffer.allocate(size / 4 * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (b.remaining() >= 4) shorts.putShort((short) Math.round(Math.max(-1f, Math.min(1f, b.getFloat())) * 32767));
        b = shorts.flip();
      }
      times.add(new long[] {samples + pcm.position() / (2 * channels), timeUs});
      while (b.hasRemaining()) {
        int n = Math.min(b.remaining(), pcm.remaining());
        pcm.put(b.slice(b.position(), n));
        b.position(b.position() + n);
        if (!pcm.hasRemaining()) frame(FRAME, false);
      }
    }

    private int frame(int count, boolean end) {
      int n = SimAudio.nativeEncode(handle, pcm, 0, count, end, packet, MAX_PACKET);
      if (n < 0) throw failed("a frame of sound was not encoded");
      samples += count;
      pcm.clear();
      if (n == 0) return 0;
      byte[] data = new byte[n];
      packet.get(0, data);
      // The first packet has the first input's time, each later one 1024 samples more, or its own input's where the app's times
      // leave a gap. The encoder's lead-in (about 2100 samples of silence before the sound) is not taken off, as on Android.
      long at = given++ * FRAME;
      while (times.size() > 1 && times.get(1)[0] <= at) times.remove(0);
      long[] from = times.get(0);
      lastUs = Math.max(lastUs + 1, from[1] + (at - from[0]) * 1_000_000 / rate);
      emit(data, lastUs, true);
      return n;
    }

    @Override
    void finish() {
      header();
      if (samples == 0 && pcm.position() == 0) return;  // no sound at all: no packets of lead-in either
      frame(pcm.position() / (2 * channels), true);
      while (frame(0, true) > 0) { }
    }

    private void forget() {
      pcm.clear();
      times.clear();
      samples = given = 0;
      lastUs = Long.MIN_VALUE;
    }

    @Override
    void restart() {
      SimAudio.nativeEncoderReset(handle);
      forget();
    }

    @Override
    void close() {
      if (handle != 0) SimAudio.nativeEncoderRelease(handle);
      handle = 0;
      dev.apksim.DirectBuffers.free(pcm);
      dev.apksim.DirectBuffers.free(packet);
      pcm = packet = null;
    }
  }

  // ---------------------------------------------------------------- H.264

  static final class Avc extends SimEncoder {
    static final int MIN_SIDE = 16, MAX_SIDE = 4096;
    /** Where a frame's samples are in an input buffer. */
    private int width, height, stride, slice, u, v, chromaStride, step, frameSize;
    private int bitrate, fps, profile, primaries, transfer, matrix;
    private boolean fromSurface;
    private boolean constant, fullRange, prependHeaders;
    /** Frames from one key frame to the next; -1: only the first. */
    private long keyEvery;
    private long sinceKey, lastUs;
    private boolean keyWanted, suspended;
    private H264Encoder encoder;
    /** The parameter sets the output format has. */
    private byte[] told;

    Avc(String name, Events events) {
      super(name, events);
    }

    @Override
    int open(MediaFormat format, Map<String, Object> input, Map<String, Object> output) {
      width = required(format, MediaFormat.KEY_WIDTH);
      height = required(format, MediaFormat.KEY_HEIGHT);
      bitrate = required(format, MediaFormat.KEY_BIT_RATE);
      fps = required(format, MediaFormat.KEY_FRAME_RATE);
      if (!format.containsKey(MediaFormat.KEY_I_FRAME_INTERVAL)) throw new IllegalArgumentException("the format needs an i-frame-interval: " + format);
      double interval = format.getNumber(MediaFormat.KEY_I_FRAME_INTERVAL).doubleValue();
      keyEvery = interval < 0 ? -1 : Math.max(1, Math.round(interval * fps));
      if ((width | height) % 2 != 0 || width < MIN_SIDE || height < MIN_SIDE || width > MAX_SIDE || height > MAX_SIDE) {
        throw new IllegalArgumentException(name + " takes even sizes from " + MIN_SIDE + " to " + MAX_SIDE + ", not " + width + "x" + height);
      }
      int colour = integer(format, MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
      fromSurface = colour == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
      if (fromSurface && !surfaces()) {
        System.err.println("[apksim] MediaCodec " + name + ": no input Surface without OpenGL (COLOR_FormatSurface is not listed), only YUV input"
            + " buffers: --gles on");
        throw new IllegalArgumentException(name + " takes no input Surface here");
      }
      stride = Math.max(width, integer(format, MediaFormat.KEY_STRIDE, 0));
      slice = Math.max(height, integer(format, MediaFormat.KEY_SLICE_HEIGHT, 0));
      if (stride % 2 != 0 || slice % 2 != 0 || stride > 2 * MAX_SIDE || slice > 2 * MAX_SIDE) {
        throw new IllegalArgumentException("a stride of " + stride + " and a slice height of " + slice);
      }
      u = stride * slice;
      if (fromSurface) {
        stride = slice = 0;
      } else if (colour == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
        chromaStride = stride / 2;
        v = u + chromaStride * (slice / 2);
        step = 1;
      } else if (colour == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar || colour == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
        chromaStride = stride;
        v = u + 1;
        step = 2;
      } else {
        throw new IllegalArgumentException(name + " takes no color-format " + colour);
      }
      frameSize = stride * slice * 3 / 2;
      profile = profile(integer(format, MediaFormat.KEY_PROFILE, 0));
      constant = integer(format, MediaFormat.KEY_BITRATE_MODE, 1) == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
      prependHeaders = integer(format, MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 0) == 1;
      colours(format);
      encoder = openEncoder();
      if (encoder == null) throw new IllegalArgumentException(name + " cannot be opened for " + format);
      keyWanted = suspended = false;
      told = null;
      sinceKey = 0;
      lastUs = Long.MIN_VALUE;
      input.put(MediaFormat.KEY_COLOR_FORMAT, colour);
      if (!fromSurface) {
        input.put(MediaFormat.KEY_STRIDE, stride);
        input.put(MediaFormat.KEY_SLICE_HEIGHT, slice);
      }
      output.put(MediaFormat.KEY_WIDTH, width);
      output.put(MediaFormat.KEY_HEIGHT, height);
      for (String key : new String[] {MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_FRAME_RATE, MediaFormat.KEY_I_FRAME_INTERVAL,
          MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE}) {
        if (input.get(key) != null) output.put(key, input.get(key));
      }
      if (fromSurface) {
        output.put(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        output.put(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        output.put(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
      }
      output.put(MediaFormat.KEY_PROFILE, android(profile));
      return frameSize;
    }

    /** The profiles this host's encoder gives, as Android numbers them. */
    static int[] profiles() {
      int have = H264Encoder.yuvProfiles(), n = 0;
      int[] out = new int[Integer.bitCount(have)];
      for (int bit = 1; bit <= H264Encoder.HIGH; bit <<= 1) if ((have & bit) != 0) out[n++] = android(bit);
      return out;
    }

    private static int android(int bit) {
      return switch (bit) {
        case H264Encoder.HIGH -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
        case H264Encoder.MAIN -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
        case H264Encoder.BASELINE -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        default -> MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline;
      };
    }

    /**
     * The bit for a profile the app asked for. Without one, or with one there is not here, the simplest there is, which
     * every decoder takes, as Android's own encoder does (C2SoftAvcEnc's ProfileLevelSetter); the output format says which.
     */
    private int profile(int asked) {
      int have = H264Encoder.yuvProfiles(), simplest = Integer.lowestOneBit(have);
      if (asked == 0) return simplest;
      for (int bit = 1; bit <= H264Encoder.HIGH; bit <<= 1) if ((have & bit) != 0 && android(bit) == asked) return bit;
      System.err.println("[apksim] MediaCodec " + name + " has no profile " + asked + " here: " + android(simplest) + " instead");
      return simplest;
    }

    /**
     * Whether an app's pictures reach an input Surface: OpenGL is how most draw into one, and without it they would come to
     * nothing. In a running instance that is with --gles on.
     */
    static boolean surfaces() {
      return dev.apksim.gl.Gl.on();
    }

    @Override
    boolean takesSurface() {
      return fromSurface;
    }

    /**
     * What the stream says its colours are: what the app says of its frames, in ISO/IEC 23091-2's numbers, else nothing. The
     * pictures of a Surface are made BT.709 in the limited range, whatever it says, and the output format has that.
     */
    private void colours(MediaFormat format) {
      if (fromSurface) {
        primaries = transfer = matrix = 1;
        fullRange = false;
        return;
      }
      fullRange = integer(format, MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL;
      int standard = integer(format, MediaFormat.KEY_COLOR_STANDARD, 0);
      primaries = standard == MediaFormat.COLOR_STANDARD_BT709 ? 1 : standard == MediaFormat.COLOR_STANDARD_BT601_PAL ? 5
          : standard == MediaFormat.COLOR_STANDARD_BT601_NTSC ? 6 : standard == MediaFormat.COLOR_STANDARD_BT2020 ? 9 : 0;
      matrix = primaries == 5 ? 6 : primaries;
      int t = integer(format, MediaFormat.KEY_COLOR_TRANSFER, 0);
      transfer = t == MediaFormat.COLOR_TRANSFER_SDR_VIDEO ? 1 : t == MediaFormat.COLOR_TRANSFER_LINEAR ? 8
          : t == MediaFormat.COLOR_TRANSFER_ST2084 ? 16 : t == MediaFormat.COLOR_TRANSFER_HLG ? 18 : 0;
    }

    private H264Encoder openEncoder() {
      return H264Encoder.openYuv(width, height, bitrate, fps, profile, constant, fullRange, primaries, transfer, matrix);
    }

    @Override
    Image image(ByteBuffer buffer) {
      ByteBuffer[] planes = new ByteBuffer[3];
      int[] at = {0, u, v}, rows = {stride, chromaStride, chromaStride}, steps = {1, step, step};
      for (int i = 0; i < 3; i++) {
        int w = i == 0 ? width : width / 2, h = i == 0 ? height : height / 2;
        planes[i] = buffer.slice(at[i], (h - 1) * rows[i] + (w - 1) * steps[i] + 1).order(ByteOrder.nativeOrder());
      }
      return new MediaCodec.MediaImage(planes, rows, steps, width, height, android.graphics.ImageFormat.YUV_420_888, false, 0, 0, 0,
          new Rect(0, 0, width, height), 0);
    }

    @Override
    void encode(Bitmap picture, long timeUs) {
      encode(timeUs, (us, key) -> encoder.encode(picture, us, key));
    }

    private interface Frame {
      byte[] encode(long us, boolean key);
    }

    @Override
    void encode(ByteBuffer in, int offset, int size, long timeUs) {
      if (offset > in.capacity() - frameSize) throw new IllegalArgumentException("a frame of " + frameSize + " bytes at " + offset + " in a buffer of " + in.capacity());
      encode(timeUs, (us, key) -> encoder.encodeYuv(in, offset, stride, offset + u, offset + v, chromaStride, step, us, key));
    }

    private void encode(long timeUs, Frame frame) {
      if (suspended) return;
      boolean key = lastUs == Long.MIN_VALUE || keyWanted || keyEvery > 0 && sinceKey >= keyEvery;
      // The encoder's clock may not stand still, whatever the app's timestamps do; they come out as they went in.
      lastUs = lastUs == Long.MIN_VALUE ? timeUs : Math.max(lastUs + 1, timeUs);
      byte[] unit = frame.encode(lastUs, key);
      if (unit == null || unit.length < 2) throw failed("a picture was not encoded");
      boolean isKey = unit[0] == 1;
      sinceKey = isKey ? 1 : sinceKey + 1;
      if (!isKey) {
        emit(Arrays.copyOfRange(unit, 1, unit.length), timeUs, false);
        return;
      }
      keyWanted = false;
      // The parameter sets in front of a key frame are the output format's csd-0 and csd-1 on a device, not part of the frame.
      List<byte[]> units = Mp4Writer.units(unit);
      byte[] sps = {}, pps = {}, slices = {};
      for (byte[] nal : units) {
        int type = nal.length == 0 ? 0 : nal[0] & 31;
        if (type == 7) sps = join(sps, nal);
        else if (type == 8) pps = join(pps, nal);
        else slices = join(slices, nal);
      }
      byte[] headers = Arrays.copyOf(sps, sps.length + pps.length);
      System.arraycopy(pps, 0, headers, sps.length, pps.length);
      if (told == null) told = headers;
      describe(sps, pps);
      if (prependHeaders || !Arrays.equals(told, headers)) {  // others than the format's: an encoder made again for a bit rate
        byte[] both = Arrays.copyOf(headers, headers.length + slices.length);
        System.arraycopy(slices, 0, both, headers.length, slices.length);
        slices = both;
      }
      emit(slices, timeUs, true);
    }

    private static byte[] join(byte[] before, byte[] nal) {
      byte[] out = Arrays.copyOf(before, before.length + 4 + nal.length);
      out[before.length + 3] = 1;
      System.arraycopy(nal, 0, out, before.length + 4, nal.length);
      return out;
    }

    @Override
    void parameter(String key, Object value) {
      if (encoder == null || !(value instanceof Number n)) return;
      if (key.equals(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME)) {
        keyWanted = true;
      } else if (key.equals(MediaCodec.PARAMETER_KEY_SUSPEND)) {
        suspended = n.intValue() != 0;
      } else if (key.equals(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE) && n.intValue() > 0 && n.intValue() != bitrate) {
        bitrate = n.intValue();
        if (encoder.setBitrate(Math.max(1, bitrate / 1000))) return;
        // Out of what an open encoder can be changed to: a new one, which starts at a key frame.
        H264Encoder next = openEncoder();
        if (next == null) return;
        encoder.close();
        encoder = next;
        keyWanted = true;
      }
    }

    @Override
    void finish() {}  // a picture comes out of the call that put it in

    @Override
    void restart() {
      keyWanted = true;
    }

    @Override
    void close() {
      if (encoder != null) encoder.close();
      encoder = null;
    }
  }
}
