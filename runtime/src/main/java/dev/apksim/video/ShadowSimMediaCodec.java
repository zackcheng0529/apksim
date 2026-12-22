package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.util.ReflectionHelpers;

/**
 * H.264, HEVC and VP9 MediaCodec decoders on VideoToolbox, rendering to the Surface they were configured with, and AAC,
 * MP3 and Opus decoders on AudioToolbox, as media players (Media3/ExoPlayer) use them. Robolectric's MediaCodec does the buffer
 * bookkeeping (both modes) and calls a process function per buffer; each codec here gets its own decoder. A video
 * output buffer carries a reference to its decoded picture, drawn into the Surface's TextureView when the app
 * releases the buffer with render=true; an audio one carries 16-bit PCM, for AudioTrack ({@link ShadowSimAudioTrack}).
 * The AAC and H.264 encoders do not fit that bookkeeping and have their own ({@link SimEncoder}).
 */
@Implements(MediaCodec.class)
public class ShadowSimMediaCodec extends ShadowMediaCodec {
  static final String AVC_DECODER = "apksim.avc.decoder";
  static final String HEVC_DECODER = "apksim.hevc.decoder";
  static final String VP9_DECODER = "apksim.vp9.decoder";
  static final String VP9_MIME = "video/x-vnd.on2.vp9";
  static final String AAC_DECODER = "apksim.aac.decoder";
  static final String MP3_DECODER = "apksim.mp3.decoder";
  static final String OPUS_DECODER = "apksim.opus.decoder";
  static final String AAC_ENCODER = "apksim.aac.encoder";
  static final String AVC_ENCODER = "apksim.avc.encoder";

  /**
   * Stand for each decoder in Robolectric's table until a codec is made and gets its own. Told apart by identity, so
   * each is its own object (one lambda would be a single shared instance).
   */
  private static final CodecConfig.Codec AVC = new Placeholder(), HEVC = new Placeholder(), VP9 = new Placeholder(), AAC = new Placeholder(), MP3 = new Placeholder(),
      OPUS = new Placeholder(), AAC_OUT = new Placeholder(), AVC_OUT = new Placeholder();

  private static final class Placeholder implements CodecConfig.Codec {
    @Override
    public void process(ByteBuffer in, ByteBuffer out) {
      throw new IllegalStateException("not configured");
    }
  }

  private static volatile boolean installed;

  /** Installs decoders lazily on first {@code MediaCodec} or {@code MediaCodecList} use. */
  public static void ensureInstalled() {
    if (installed) return;
    synchronized (ShadowSimMediaCodec.class) {
      if (installed) return;
      installed = true;
      dev.apksim.SimRunner.noteMediaCodecInstalled();
      install();
    }
  }

  /** Called by {@code SimRunner.resetState()} only when decoders were installed in this process. */
  public static void resetInstalled() {
    synchronized (ShadowSimMediaCodec.class) {
      installed = false;
    }
  }

  /** Lazy trigger for {@code android.media.MediaCodecList}: installs VideoToolbox/AudioToolbox codecs on first query. */
  @Implements(android.media.MediaCodecList.class)
  public static class CodecList extends ShadowMediaCodecList {
    @Implementation
    protected static int native_getCodecCount() {
      ensureInstalled();
      return ShadowMediaCodecList.native_getCodecCount();
    }

    @Implementation
    protected static MediaCodecInfo getNewCodecInfoAt(int index) {
      ensureInstalled();
      return ShadowMediaCodecList.getNewCodecInfoAt(index);
    }
  }

  /**
   * Lists the codecs with MediaCodecList and Robolectric's codec table. Run once on first use. Not the video ones with
   * --video off, nor the audio ones with --audio off (Features): the app then sees a device without them.
   */
  public static void install() {
    if (VideoToolbox.available() && dev.apksim.Features.video() != dev.apksim.Features.Video.OFF) {
      video(AVC_DECODER, MediaFormat.MIMETYPE_VIDEO_AVC, AVC, MediaCodecInfo.CodecProfileLevel.AVCLevel52,
          MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
          MediaCodecInfo.CodecProfileLevel.AVCProfileMain, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
          MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh);
      if (VideoToolbox.hevcAvailable()) {
        video(HEVC_DECODER, MediaFormat.MIMETYPE_VIDEO_HEVC, HEVC, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
      } else {
        // As a device without an HEVC decoder: a player picks an H.264 rendition, or plays the rest of an HEVC clip.
        System.err.println("[apksim] MediaCodec video/hevc: no decoder in this image (H.264 only; docker/Dockerfile VIDEO_DECODERS)");
      }
    }
    if (VideoToolbox.available() && dev.apksim.Features.video() != dev.apksim.Features.Video.OFF) {
      if (VideoToolbox.vp9Available()) {
        // Profile 0 (8-bit 4:2:0) only: what VideoToolbox's output format here holds.
        video(VP9_DECODER, VP9_MIME, VP9, MediaCodecInfo.CodecProfileLevel.VP9Level52, MediaCodecInfo.CodecProfileLevel.VP9Profile0);
      } else {
        System.err.println("[apksim] MediaCodec video/x-vnd.on2.vp9: no decoder here (a VP9 track is dropped by players,"
            + " which play the rest of the file; docker/Dockerfile VIDEO_DECODERS)");
      }
    }
    if (!VideoToolbox.available() && dev.apksim.Features.video() != dev.apksim.Features.Video.OFF) {
      // Players (Media3) then drop the video renderer and play the rest, logging nothing an app owner would see.
      System.err.println("[apksim] MediaCodec video/avc, video/hevc: no decoder on this host (no VideoToolbox or libvtdecoder);"
          + " an app's video will not draw, its audio still plays");
    }
    if (dev.apksim.Features.video() != dev.apksim.Features.Video.OFF) {
      if (H264Encoder.yuvProfiles() != 0) {
        avcEncoder();
      } else {
        System.err.println("[apksim] MediaCodec video/avc: no encoder on this host (no VideoToolbox or OpenH264)");
      }
    }
    if (SimAudio.decodersAvailable()) {
      try {
        audio(AAC_DECODER, MediaFormat.MIMETYPE_AUDIO_AAC, AAC, MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            MediaCodecInfo.CodecProfileLevel.AACObjectHE, MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS);
        audio(MP3_DECODER, MediaFormat.MIMETYPE_AUDIO_MPEG, MP3);
        if (SimAudio.opusAvailable()) {
          audio(OPUS_DECODER, MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS);
        } else {
          System.err.println("[apksim] MediaCodec audio/opus: no decoder here (no libopus)");
        }
        if (SimAudio.encoderAvailable()) {
          aacEncoder();
        } else {
          System.err.println("[apksim] MediaCodec audio/mp4a-latm: no encoder in this image (docker/Dockerfile AUDIO_ENCODERS)");
        }
      } catch (RuntimeException e) {
        // Sound is optional: an app must start without it.
        System.err.println("[apksim] audio codecs not listed: " + e);
      }
    }
  }

  private static void video(String name, String mime, CodecConfig.Codec placeholder, int level, int... profiles) {
    MediaCodecInfo.CodecProfileLevel[] levels = new MediaCodecInfo.CodecProfileLevel[profiles.length];
    for (int i = 0; i < profiles.length; i++) levels[i] = level(profiles[i], level);
    ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
        .setName(name)
        .setIsEncoder(false)
        .setIsHardwareAccelerated(true)
        .setIsVendor(true)
        .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat(mime, 8192, 4320))
            .setIsEncoder(false)
            .setProfileLevels(levels)
            .setColorFormats(new int[] {MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible})
            .build())
        .build());
    // Input sized once the format is known (Decoder.onConfigured, sizeInputs): Robolectric allocates its 10 input
    // buffers here, zero-filled. Output holds only a picture reference. Robolectric looks a codec up by the string it
    // was created with: the type for createDecoderByType, the name for createByCodecName, which is what media
    // players use.
    CodecConfig config = new CodecConfig(64 << 10, 8, placeholder);
    ShadowMediaCodec.addDecoder(mime, config);
    ShadowMediaCodec.addDecoder(name, config);
  }

  private static void audio(String name, String mime, CodecConfig.Codec placeholder, int... profiles) {
    MediaCodecInfo.CodecProfileLevel[] levels = new MediaCodecInfo.CodecProfileLevel[profiles.length];
    for (int i = 0; i < profiles.length; i++) levels[i] = level(profiles[i], 0);
    MediaFormat format = MediaFormat.createAudioFormat(mime, 48000, 8);
    // What AudioCapabilities reads, so players see every common rate rather than only 48 kHz.
    boolean opus = placeholder == OPUS;
    format.setString("sample-rate-ranges", opus ? "8000,12000,16000,24000,48000" : "7350-96000");
    format.setString("max-channel-count", opus ? "2" : "8");
    ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
        .setName(name)
        .setIsEncoder(false)
        .setIsSoftwareOnly(true)
        .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format)
            .setIsEncoder(false)
            .setProfileLevels(levels)
            .build())
        .build());
    // An access unit in; up to 8 channels of 1152 16-bit frames out (an MP3 frame; AAC has 1024), or 120 ms of Opus.
    CodecConfig config = new CodecConfig(1 << 16, 1 << 16, placeholder);
    ShadowMediaCodec.addDecoder(mime, config);
    ShadowMediaCodec.addDecoder(name, config);
  }

  /** What {@link SimEncoder.Aac} takes, and no more: findEncoderForFormat goes by this. */
  private static void aacEncoder() {
    String mime = MediaFormat.MIMETYPE_AUDIO_AAC;
    MediaFormat format = MediaFormat.createAudioFormat(mime, 48000, 2);
    List<String> rates = new ArrayList<>();
    for (int rate : SimEncoder.Aac.RATES) rates.add(0, Integer.toString(rate));
    format.setString("sample-rate-ranges", String.join(",", rates));
    format.setString("max-channel-count", "2");
    format.setString("bitrate-range", "8000-320000");
    format.setString("feature-bitrate-modes", "VBR,CBR");
    encoder(AAC_ENCODER, mime, AAC_OUT, MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
        .setMediaFormat(format)
        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level(MediaCodecInfo.CodecProfileLevel.AACObjectLC, 0)}));
  }

  /** What {@link SimEncoder.Avc} takes: COLOR_FormatSurface, which an app looks for before createInputSurface, only where that works. */
  private static void avcEncoder() {
    String mime = MediaFormat.MIMETYPE_VIDEO_AVC;
    MediaFormat format = MediaFormat.createVideoFormat(mime, SimEncoder.Avc.MIN_SIDE, SimEncoder.Avc.MIN_SIDE);
    format.setInteger(MediaFormat.KEY_MAX_WIDTH, SimEncoder.Avc.MAX_SIDE);
    format.setInteger(MediaFormat.KEY_MAX_HEIGHT, SimEncoder.Avc.MAX_SIDE);
    format.setString("alignment", "2x2");
    format.setString("feature-bitrate-modes", "VBR,CBR");
    int[] profiles = SimEncoder.Avc.profiles();
    MediaCodecInfo.CodecProfileLevel[] levels = new MediaCodecInfo.CodecProfileLevel[profiles.length];
    for (int i = 0; i < profiles.length; i++) levels[i] = level(profiles[i], MediaCodecInfo.CodecProfileLevel.AVCLevel52);
    encoder(AVC_ENCODER, mime, AVC_OUT, MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
        .setMediaFormat(format)
        .setProfileLevels(levels)
        .setColorFormats(java.util.stream.IntStream.of(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar).skip(SimEncoder.Avc.surfaces() ? 0 : 1).toArray()));
  }

  /**
   * Listed as software, as Android's own encoders (c2.android.*) are, on the Mac too: libwebrtc's and other libraries' lists of
   * hardware encoders expect a Surface of them, and pass over a software one for their own.
   */
  private static void encoder(String name, String mime, CodecConfig.Codec placeholder,
      MediaCodecInfoBuilder.CodecCapabilitiesBuilder capabilities) {
    ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
        .setName(name)
        .setIsEncoder(true)
        .setIsSoftwareOnly(true)
        .setCapabilities(capabilities.setIsEncoder(true).build())
        .build());
    CodecConfig config = new CodecConfig(0, 0, placeholder);  // Robolectric's buffers are not used
    ShadowMediaCodec.addEncoder(mime, config);
    ShadowMediaCodec.addEncoder(name, config);
  }

  /** Totals across codecs, for the `video` control command. */
  static final java.util.concurrent.atomic.AtomicLongArray STATS = new java.util.concurrent.atomic.AtomicLongArray(14);

  static final String[] STAT_NAMES = {"inputs", "pictures", "decodeErrors", "rendered", "dropped", "noSurface", "audioInputs",
      "audioErrors", "pcmBytes", "decodeMs", "slowDecodes", "drawMs", "maxDecodeMs", "blank"};

  private static MediaCodecInfo.CodecProfileLevel level(int profile, int level) {
    MediaCodecInfo.CodecProfileLevel l = new MediaCodecInfo.CodecProfileLevel();
    l.profile = profile;
    l.level = level;
    return l;
  }

  private Decoder decoder;
  private AudioDecoder audio;
  private SimEncoder encoder;
  private String canonicalName;

  /** Video codecs not yet released, for the `video` control command. */
  private static final Set<Decoder> LIVE = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** The video decoders MediaCodecList advertises, as an app sees them: " name(type)" each, for the `video` command. */
  static String listedReport() {
    StringBuilder b = new StringBuilder();
    for (MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
      if (info.isEncoder()) continue;
      for (String type : info.getSupportedTypes()) {
        if (type.startsWith("video/")) b.append(' ').append(info.getName()).append('(').append(type).append(')');
      }
    }
    return b.toString();
  }

  /** Each live video codec's output: the view size it draws at, or the Surface name when no TextureView owns it. */
  static String liveReport() {
    StringBuilder b = new StringBuilder();
    for (Decoder d : LIVE) {
      Surface s = d.surface;
      SurfaceTexture t = VideoSurfaces.textureOf(s);
      int[] view = VideoSurfaces.viewSize(t);
      b.append(" [").append(d.kind == VideoToolbox.CODEC_VP9 ? "vp9" : d.kind == VideoToolbox.CODEC_HEVC ? "hevc" : "avc").append(d.blank ? " blank" : "").append(" -> ")
          .append(s == null ? "no surface" : t == null ? "untracked " + ReflectionHelpers.getField(s, "mName")
              : view == null ? "view not laid out" : view[0] + "x" + view[1]).append(']');
    }
    return b.toString();
  }

  @Implementation
  @Override
  protected void __constructor__(String name, boolean nameIsType, boolean encoder) {
    ensureInstalled();
    super.__constructor__(name, nameIsType, encoder);
    Object codec = ReflectionHelpers.getField(this, "fakeCodec");
    if (codec == AVC || codec == HEVC || codec == VP9) {
      decoder = new Decoder(codec == VP9 ? VideoToolbox.CODEC_VP9 : codec == HEVC ? VideoToolbox.CODEC_HEVC : VideoToolbox.CODEC_AVC, this);
      LIVE.add(decoder);
      ReflectionHelpers.setField(this, "fakeCodec", decoder);
    } else if (codec == AAC || codec == MP3 || codec == OPUS) {
      audio = new AudioDecoder(codec == MP3 ? SimAudio.MP3 : codec == OPUS ? SimAudio.OPUS : SimAudio.AAC, this);
      ReflectionHelpers.setField(this, "fakeCodec", audio);
    } else if (codec == AAC_OUT || codec == AVC_OUT) {
      SimEncoder.Events events = (callback, index, what) -> postEvent(callback, index, what);
      this.encoder = codec == AAC_OUT ? new SimEncoder.Aac(AAC_ENCODER, events) : new SimEncoder.Avc(AVC_ENCODER, events);
      ReflectionHelpers.setField(this, "fakeCodec", new EncoderSettings(this));
    }
    canonicalName = !nameIsType ? name : decoder != null ? decoder.name : audio != null ? audio.name : this.encoder != null ? this.encoder.name : nameOfType(name, encoder);
  }

  /** Robolectric tells an encoder its settings as it does a decoder; the rest goes to {@link SimEncoder} from the calls themselves. */
  private record EncoderSettings(ShadowSimMediaCodec codec) implements CodecConfig.Codec {
    @Override
    public void onConfigured(MediaFormat format, Surface surface, MediaCrypto crypto, int flags) {
      codec.encoder.configure(format, ReflectionHelpers.getField(codec, "isAsync"), flags);
    }

    @Override
    public void process(ByteBuffer in, ByteBuffer out) {
      throw new IllegalStateException("an encoder's buffers are its own");
    }
  }

  /** A callback of asynchronous mode, as the codec's own thread sends it. */
  private void postEvent(int callback, int index, Object what) {
    ReflectionHelpers.callInstanceMethod(ShadowMediaCodec.class, this, "postFakeNativeEvent",
        ReflectionHelpers.ClassParameter.from(int.class, 1), ReflectionHelpers.ClassParameter.from(int.class, callback),
        ReflectionHelpers.ClassParameter.from(int.class, index), ReflectionHelpers.ClassParameter.from(Object.class, what));
  }

  /**
   * The name of a codec made by a type with no decoder here: a listed one's (a test may add its own to Robolectric's
   * list), else one made up from the type ("apksim.flac.decoder"), as a device would have refused to make the codec and
   * Robolectric's copies its input to its output.
   */
  private static String nameOfType(String type, boolean encoder) {
    for (MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
      if (info.isEncoder() != encoder) continue;
      for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(type)) return info.getName();
    }
    return "apksim." + type.substring(type.indexOf('/') + 1) + (encoder ? ".encoder" : ".decoder");
  }

  /** The codec's name in MediaCodecList, which getName answers too for one made by type (both were null). */
  @Implementation
  protected String getCanonicalName() {
    return canonicalName;
  }

  /** getCodecInfo: the entry of the list this codec is; without it the framework took the list's first, an H.264 decoder's. */
  @Implementation
  protected MediaCodecInfo getOwnCodecInfo() {
    for (MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
      if (info.getName().equals(canonicalName)) return info;
    }
    return null;
  }

  /**
   * Gives the input buffers the format's max-input-size when it has one (media players set it), else 8 MB, enough for
   * a 4K key frame: a bound from the picture size alone can be too small (an H.264 picture of uncompressed I_PCM
   * macroblocks is bigger than its YUV samples). A fixed 8 MB made every video codec hold 80 MB of zero-filled native
   * memory, freed only when a GC happened to run.
   */
  private void sizeInputs(MediaFormat format) {
    int size = 8 << 20;
    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) && format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) > 0) {
      size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
    } else if (format.containsKey(MediaFormat.KEY_WIDTH) && format.containsKey(MediaFormat.KEY_HEIGHT)) {
      long px = (long) format.getInteger(MediaFormat.KEY_WIDTH) * format.getInteger(MediaFormat.KEY_HEIGHT);
      if (px > 0) size = (int) Math.max(1L << 20, Math.min(8L << 20, px));
    }
    ByteBuffer[] inputs = ReflectionHelpers.getField(this, "inputBuffers");
    for (int i = 0; i < inputs.length; i++) {
      if (inputs[i] == null || inputs[i].capacity() != size) inputs[i] = ByteBuffer.allocateDirect(size);
    }
  }
  /**
   * A new output format from an audio decoder that has started (HE-AAC found in the stream): what the app's next
   * dequeueOutputBuffer returns as INFO_OUTPUT_FORMAT_CHANGED in synchronous mode, or the onOutputFormatChanged callback
   * Robolectric sends in asynchronous mode, posted before the output this input becomes. In synchronous mode with a
   * thread already blocked in dequeueOutputBuffer (Robolectric looks at the pending format before it waits), that thread
   * gets this input's PCM first and the format change at its next call; a feed-then-drain loop gets them in order.
   */
  void outputFormatChanged(int rate, int channels) {
    MediaFormat current = ReflectionHelpers.getField(this, "outputFormat");
    MediaFormat pending = ReflectionHelpers.getField(this, "pendingOutputFormat");
    MediaFormat base = pending != null ? pending : current;
    MediaFormat next = base == null ? new MediaFormat() : new MediaFormat(base);
    if (audio != null) audio.outputFormat(next, rate, channels);
    if (!(Boolean) ReflectionHelpers.getField(this, "isAsync")) {
      ReflectionHelpers.setField(this, "pendingOutputFormat", next);
      return;
    }
    java.util.Map<String, Object> map = new java.util.HashMap<>();
    String[] keys = ReflectionHelpers.getField(this, "initialPendingOutputFormatKeys");
    Object[] values = ReflectionHelpers.getField(this, "initialPendingOutputFormatValues");
    if (keys != null && values != null) for (int i = 0; i < keys.length && i < values.length; i++) map.put(keys[i], values[i]);
    map.put(MediaFormat.KEY_SAMPLE_RATE, rate);
    map.put(MediaFormat.KEY_CHANNEL_COUNT, channels);
    ReflectionHelpers.setField(this, "outputFormat", next);
    postEvent(4, 0, map);
  }


  @Implementation
  protected void native_setSurface(Surface surface) {
    if (decoder != null) decoder.surface = surface;
    VideoSurfaces.codecMoved(surface);
  }

  @Implementation
  @Override
  protected void releaseOutputBuffer(int index, boolean render) {
    if (encoder != null) {
      encoder.releaseOutput(index);
      return;
    }
    if (decoder != null) decoder.finish(outputBuffer(index), render, InputSurface.NOW);
    super.releaseOutputBuffer(index, render);
  }

  @Implementation
  @Override
  protected void releaseOutputBuffer(int index, long renderTimestampNs) {
    if (encoder != null) {
      encoder.releaseOutput(index);
      return;
    }
    if (decoder != null) decoder.finish(outputBuffer(index), true, renderTimestampNs);
    super.releaseOutputBuffer(index, renderTimestampNs);
  }

  /** MediaCodec's flag for an input that is decoded but gives no output (API 34). Robolectric then recycles it. */
  private static final int DECODE_ONLY = 32;

  /**
   * Decodes here rather than in Robolectric's per-buffer process call, so pictures can come out in presentation order.
   * Robolectric pairs each input with one output that keeps the input's timestamp, but with B-frames pictures decode
   * out of order (pts 0, 66, 33, ...) and players drop the ones that seem to go back in time as late.
   */
  @Implementation
  @Override
  protected void native_queueInputBuffer(int index, int offset, int size, long presentationTimeUs, int flags) {
    if (encoder != null) {
      encoder.queueInput(index, offset, size, presentationTimeUs, flags);
      return;
    }
    if (audio != null && size > 0 && (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
      // What the decoder needs to know, queued rather than in the format: no sound comes of it, nor an output buffer.
      ByteBuffer csd = getBuffer(true, index);
      if (csd != null) audio.config(csd.duplicate().limit(offset + size).position(offset));
      flags |= DECODE_ONLY;
    }
    if (decoder == null) {
      super.native_queueInputBuffer(index, offset, size, presentationTimeUs, flags);
      return;
    }
    ByteBuffer[] inputs = ReflectionHelpers.getField(this, "inputBuffers");
    ByteBuffer in = index >= 0 && index < inputs.length ? inputs[index].duplicate() : null;
    if (in != null) in.limit(offset + size).position(offset);
    if (size > 0) VideoSurfaces.lastVideoInputNanos = System.nanoTime();
    int heldBefore = decoder.held();
    long[] out = decoder.queue(in, presentationTimeUs, flags);
    if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
      endOfStream(index, offset, size, presentationTimeUs, flags);
    } else if (out != null) {
      super.native_queueInputBuffer(index, offset, size, out[0], flags & ~DECODE_ONLY);
    } else if (decoder.held() > heldBefore && reserved.size() < Decoder.MAX_DEPTH && reserve(index)) {
      // Its picture is held back: so is the buffer, to carry a picture out at the end of the stream.
    } else {
      super.native_queueInputBuffer(index, offset, size, presentationTimeUs, flags | DECODE_ONLY);
    }
  }

  /**
   * Input buffers kept by the codec while the pictures they brought wait in the decoder to be put in presentation
   * order. Robolectric gives each input one output in its own buffer, so without them the pictures still held when
   * the stream ends (1-4) had no buffer to leave in and were lost.
   */
  private final ArrayDeque<Integer> reserved = new ArrayDeque<>();

  /**
   * Keeps [index] for the codec, if the app can have another buffer instead. In async mode Robolectric hands out one
   * input buffer at a time (the next when an output is released), so a kept one is replaced from its free queue.
   */
  private boolean reserve(int index) {
    java.util.concurrent.BlockingQueue<Integer> free = ReflectionHelpers.getField(this, "inputBuffersPendingDequeue");
    boolean async = ReflectionHelpers.getField(this, "isAsync");
    Integer instead = null;
    if (async && (instead = free.poll()) == null) return false;
    List<Integer> queuing = ReflectionHelpers.getField(this, "inputBuffersPendingQueuing");
    queuing.remove(Integer.valueOf(index));
    reserved.add(index);
    if (instead != null) {
      ReflectionHelpers.callInstanceMethod(ShadowMediaCodec.class, this, "makeInputBufferAvailable",
          ReflectionHelpers.ClassParameter.from(int.class, instead));
    }
    return true;
  }

  /** The held pictures leave in the reserved buffers, earliest first, and the end-of-stream buffer goes last. */
  private void endOfStream(int index, int offset, int size, long presentationTimeUs, int flags) {
    List<long[]> left = decoder.drain();
    int i = 0;
    for (; i < left.size() - 1 && !reserved.isEmpty(); i++) {
      long[] picture = left.get(i);
      decoder.nextPicture(picture[1]);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      info.set(0, 0, picture[0], 0);
      ReflectionHelpers.callInstanceMethod(ShadowMediaCodec.class, this, "makeOutputBufferAvailable",
          ReflectionHelpers.ClassParameter.from(int.class, reserved.poll()),
          ReflectionHelpers.ClassParameter.from(MediaCodec.BufferInfo.class, info));
    }
    // Any the reserved buffers could not take are lost, as before; the latest rides on the end-of-stream buffer.
    for (; i < left.size() - 1; i++) decoder.dropPicture(left.get(i)[1]);
    long[] last = left.isEmpty() ? null : left.get(left.size() - 1);
    decoder.nextPicture(last == null ? 0 : last[1]);
    super.native_queueInputBuffer(index, offset, size, last == null ? presentationTimeUs : last[0], flags & ~DECODE_ONLY);
    // Any left over go back to Robolectric's free queue (sync: for dequeueInputBuffer; async: to be handed out).
    java.util.concurrent.BlockingQueue<Integer> free = ReflectionHelpers.getField(this, "inputBuffersPendingDequeue");
    while (!reserved.isEmpty()) free.add(reserved.poll());
  }

  @Implementation
  @Override
  protected void native_start() {
    if (encoder != null) {
      encoder.start();
      return;
    }
    reserved.clear();
    super.native_start();
    if (decoder != null || audio != null) handOutInputs();
  }

  /**
   * In async mode Robolectric's start hands the app one input buffer, and each buffer comes back only when the output
   * it became is released, so a player had one picture in flight: a video player holds each output until its frame
   * is due, then waits a turn of its work loop for the input callback, so ExoPlayer decoded ~40 pictures a second
   * and dropped most of a 60 fps clip as late. A device's codec offers several inputs at once; here every buffer but
   * the {@link Decoder#MAX_DEPTH} that {@link #reserve} may keep for held pictures.
   */
  private void handOutInputs() {
    boolean async = ReflectionHelpers.getField(this, "isAsync");
    if (!async) return;
    java.util.concurrent.BlockingQueue<Integer> free = ReflectionHelpers.getField(this, "inputBuffersPendingDequeue");
    int keep = decoder != null ? Decoder.MAX_DEPTH : 0;
    Integer next;
    while (free.size() > keep && (next = free.poll()) != null) {
      ReflectionHelpers.callInstanceMethod(ShadowMediaCodec.class, this, "makeInputBufferAvailable",
          ReflectionHelpers.ClassParameter.from(int.class, next));
    }
  }

  @Implementation
  @Override
  protected void native_flush() {
    if (encoder != null) {
      encoder.flush();
      return;
    }
    // Robolectric hands every buffer back to the app on flush (sync) or the start that follows it (async).
    reserved.clear();
    if (decoder != null) decoder.dropPictures();
    if (audio != null) audio.reset();
    super.native_flush();
  }

  @Implementation
  protected void native_release() {
    if (decoder != null) {
      decoder.close();
      LIVE.remove(decoder);
    }
    if (audio != null) audio.close();
    if (encoder != null) encoder.release();
    ByteBuffer[] inputs = ReflectionHelpers.getField(this, "inputBuffers");
    if (inputs != null) java.util.Arrays.fill(inputs, null);
  }

  @Implementation
  protected void native_stop() {
    if (encoder != null) encoder.release();
  }

  @Implementation
  protected void native_reset() {
    if (encoder != null) encoder.release();
  }

  @Implementation
  @Override
  protected int native_dequeueInputBuffer(long timeoutUs) {
    return encoder != null ? encoder.dequeueInput(timeoutUs) : super.native_dequeueInputBuffer(timeoutUs);
  }

  @Implementation
  @Override
  protected int native_dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
    return encoder != null ? encoder.dequeueOutput(info, timeoutUs) : super.native_dequeueOutputBuffer(info, timeoutUs);
  }

  @Implementation
  @Override
  protected ByteBuffer[] getBuffers(boolean input) {
    return encoder != null ? encoder.buffers(input) : super.getBuffers(input);
  }

  @Implementation
  @Override
  protected ByteBuffer getBuffer(boolean input, int index) {
    return encoder != null ? encoder.buffer(input, index) : super.getBuffer(input, index);
  }

  /** An encoder's input buffer as a YUV_420_888 picture to fill in; a decoder's pictures go to its Surface only. */
  @Implementation
  protected android.media.Image getImage(boolean input, int index) {
    return encoder != null ? encoder.image(input, index) : null;
  }

  @Implementation
  @Override
  protected MediaFormat getOutputFormat() {
    return encoder != null ? encoder.format(false) : super.getOutputFormat();
  }

  @Implementation
  @Override
  protected MediaFormat getInputFormat() {
    return encoder != null ? encoder.format(true) : super.getInputFormat();
  }

  /** getOutputFormat(index): the format in force, a codec here changing it for none of the buffers already out. */
  @Implementation
  protected java.util.Map<String, Object> getOutputFormatNative(int index) {
    MediaFormat f = getOutputFormat();
    if (f == null) throw new IllegalStateException();
    return new java.util.HashMap<>(ReflectionHelpers.<java.util.Map<String, Object>>callInstanceMethod(f, "getMap"));
  }

  @Implementation
  protected void setParameters(String[] keys, Object[] values) {
    if (encoder != null) encoder.setParameters(keys, values);
  }

  /** {@link InputSurface}, where MediaCodecList says there is one (COLOR_FormatSurface); configure refuses it elsewhere. */
  @Implementation
  protected Surface createInputSurface() {
    if (encoder == null) throw new IllegalStateException(canonicalName + " has no input Surface");
    return encoder.surface(null);
  }

  @Implementation
  protected static @ClassName("android.media.MediaCodec$PersistentSurface") Object native_createPersistentInputSurface() {
    return new InputSurface().surface;
  }

  @Implementation
  protected static void native_releasePersistentInputSurface(Surface surface) {
    InputSurface s = InputSurface.of(surface);
    if (s != null) s.close();
  }

  @Implementation
  protected void native_setInputSurface(Surface surface) {
    InputSurface s = InputSurface.of(surface);
    if (s == null) throw new IllegalArgumentException("the Surface is released");
    if (encoder == null) throw new IllegalStateException(canonicalName + " has no input Surface");
    encoder.surface(s);
  }

  @Implementation
  protected void signalEndOfInputStream() {
    if (encoder == null) throw new IllegalStateException(canonicalName + " has no input Surface");
    encoder.endOfSurface();
  }

  private ByteBuffer outputBuffer(int index) {
    ByteBuffer[] buffers = ReflectionHelpers.getField(this, "outputBuffers");
    return index >= 0 && index < buffers.length ? buffers[index] : null;
  }

  /** One codec's VideoToolbox session, the Surface it draws to, and the pictures its output buffers hold. */
  private static final class Decoder implements CodecConfig.Codec {
    private final int kind;
    private final String name;
    private long handle;
    volatile Surface surface;
    private final int[] size = new int[2];
    private ByteBuffer input;
    private ByteBuffer rgba;
    private final Bitmap[] pool = new Bitmap[2];
    private static final boolean AT_VIEW_SIZE = !"false".equals(System.getProperty("apksim.videoAtViewSize"));
    private static final int STEADY_PICTURES = 10;
    private int outW;
    private int outH;
    private int seenW;
    private int seenH;
    private int steady;
    private int next;
    /** The pictures the app has in output buffers, and their times. */
    private final java.util.Map<Long, Long> pictures = new java.util.HashMap<>();

    private boolean drewOne;
    /** --video blank when configured (Features): no session; each input gives an empty output with its timestamp. */
    volatile boolean blank;

    private final ShadowSimMediaCodec codec;

    Decoder(int kind, ShadowSimMediaCodec codec) {
      this.kind = kind;
      this.codec = codec;
      name = kind == VideoToolbox.CODEC_VP9 ? VP9_DECODER : kind == VideoToolbox.CODEC_HEVC ? HEVC_DECODER : AVC_DECODER;
    }

    @Override
    public void onConfigured(MediaFormat format, Surface surface, MediaCrypto crypto, int flags) {
      System.err.println("[apksim] MediaCodec " + name + " configured: " + format + (surface == null ? ", no surface" : ""));
      codec.sizeInputs(format);
      this.surface = surface;
      VideoSurfaces.codecConfigured(surface);
      close();
      closed = false;
      blank = dev.apksim.Features.video() == dev.apksim.Features.Video.BLANK;
      // A native decoder that reorders leaves nothing to hold back; blank has none and orders as the Mac does.
      if (VideoToolbox.REORDERS) depth = blank ? 2 : 0;
      if (blank) {
        System.err.println("[apksim] MediaCodec " + name + ": video blank, nothing is decoded or drawn");
        // A picture an earlier codec (with video on) left on this surface comes off: the view stays empty.
        SurfaceTexture t = VideoSurfaces.textureOf(surface);
        if (t != null) VideoSurfaces.publish(t, null);
        return;
      }
      handle = VideoToolbox.create(kind);
      if (handle == 0) System.err.println("[apksim] MediaCodec " + name + ": no decoder on this system, nothing will be drawn");
      // Parameter sets come in the format (Annex B: csd-0 and csd-1 for H.264, all three in csd-0 for HEVC) rather
      // than in the stream.
      for (String key : new String[] {"csd-0", "csd-1"}) {
        ByteBuffer csd = format.getByteBuffer(key);
        if (csd == null || kind == VideoToolbox.CODEC_VP9) continue;  // VP9's (a vpcC) is not a frame
        if (VideoToolbox.REORDERS) send(csd.duplicate(), NO_PTS);
        else decode(csd.duplicate());
      }
    }

    /** Decoded pictures not yet handed out, as {pts, picture}, earliest first. */
    private final java.util.PriorityQueue<long[]> held = new java.util.PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));
    static final int MAX_DEPTH = 4;
    /** How many pictures are held back before the earliest goes out: grows when one arrives older than one already out. */
    private int depth = 2;
    private long lastOut = Long.MIN_VALUE;
    /** The picture the next process() call puts in its output buffer (0: an empty end-of-stream buffer). */
    private long nextPicture;

    /**
     * Decodes one input. Returns {pts} of the picture its output buffer should carry, or null when it gives none yet
     * (and at end of stream, where {@link #drain} hands out what is held).
     */
    long[] queue(ByteBuffer in, long pts, int flags) {
      if (blank && in != null && in.remaining() > 0) {
        // An empty picture (0) for every input the player will look for an output of, in presentation order as below.
        STATS.incrementAndGet(0);
        if ((flags & (DECODE_ONLY | MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) == 0) {
          STATS.incrementAndGet(13);
          if (pts < lastOut) depth = Math.min(depth + 1, MAX_DEPTH);
          held.add(new long[] {pts, 0});
        }
      } else if (VideoToolbox.REORDERS && handle != 0 && in != null && in.remaining() > 0) {
        STATS.incrementAndGet(0);
        long t0 = System.nanoTime();
        sendAndReceive(in, pts, flags);
        long took = System.nanoTime() - t0;
        STATS.addAndGet(9, took / 1_000_000);
        if (took > 20_000_000) STATS.incrementAndGet(10);
        STATS.accumulateAndGet(12, took / 1_000_000, Math::max);
      } else if (handle != 0 && in != null && in.remaining() > 0) {
        STATS.incrementAndGet(0);
        long t0 = System.nanoTime();
        int r = decode(in);
        long took = System.nanoTime() - t0;
        STATS.addAndGet(9, took / 1_000_000);
        if (took > 20_000_000) STATS.incrementAndGet(10);
        STATS.accumulateAndGet(12, took / 1_000_000, Math::max);
        if (r < 0) STATS.incrementAndGet(2);
        if (r > 0) {
          STATS.incrementAndGet(1);
          long picture = VideoToolbox.nativeTakePicture(handle);
          if ((flags & DECODE_ONLY) != 0 || (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            VideoToolbox.nativeReleasePicture(picture);  // decoded for reference only, as the player asked
          } else {
            if (pts < lastOut) depth = Math.min(depth + 1, MAX_DEPTH);
            held.add(new long[] {pts, picture});
          }
        }
      }
      boolean end = (flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
      if (end || (flags & (DECODE_ONLY | MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) != 0 || held.size() <= depth) return null;
      long[] first = held.poll();
      nextPicture = first[1];
      lastOut = Math.max(lastOut, first[0]);
      if (first[1] != 0) {
        synchronized (pictures) {
          pictures.put(first[1], first[0]);
        }
      }
      return new long[] {first[0]};
    }

    /** Pictures waiting here, and (libavcodec only) those still inside the decoder, which will come out later. */
    int held() {
      return held.size() + inside;
    }

    /** The pts a parameter set is sent with: none. */
    private static final long NO_PTS = Long.MIN_VALUE;
    /** Linux: inputs sent and not DECODE_ONLY or CODEC_CONFIG, minus the pictures received for them. */
    private int inside;
    /**
     * Linux: each input sent whose picture has not come out yet, by the number it went to libavcodec with in place of
     * its pts (which comes back with its picture): {pts, 1 if DECODE_ONLY}. Two inputs may share a pts (a seek's
     * preroll), so the pts itself cannot say which input a picture came from.
     */
    private final java.util.Map<Long, long[]> sent = new java.util.HashMap<>();
    private long nextInput;
    private final long[] receivedPts = new long[1];

    /** Linux: one input to the decoder, then every picture it has finished, into {@link #held}. */
    private void sendAndReceive(ByteBuffer in, long pts, int flags) {
      boolean config = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
      boolean only = (flags & DECODE_ONLY) != 0;
      long id = nextInput++;
      int r = send(in, config ? NO_PTS : id);
      if (r < 0) {
        STATS.incrementAndGet(2);
      } else if (!config) {
        sent.put(id, new long[] {pts, only ? 1 : 0});
        if (!only) inside++;
      }
      receiveAll();
    }

    private void receiveAll() {
      long picture;
      while ((picture = VideoToolbox.nativeReceive(handle, receivedPts)) != 0) {
        STATS.incrementAndGet(1);
        long[] input = sent.remove(receivedPts[0]);
        if (input == null || input[1] != 0) {
          // Decoded for reference only, as the player asked (or from no input of ours: nothing to show it for).
          VideoToolbox.nativeReleasePicture(picture);
        } else {
          if (inside > 0) inside--;
          held.add(new long[] {input[0], picture});
        }
      }
    }

    /** Everything held, as {pts, picture} earliest first, each now owned by the output buffer it is given to. */
    List<long[]> drain() {
      if (VideoToolbox.REORDERS && handle != 0) {
        // Everything the decoder still has comes out now, in presentation order.
        VideoToolbox.nativeSend(handle, null, 0, 0, NO_PTS);
        receiveAll();
        inside = 0;
        sent.clear();
      }
      List<long[]> all = new ArrayList<>();
      while (!held.isEmpty()) all.add(held.poll());
      synchronized (pictures) {
        for (long[] p : all) if (p[1] != 0) pictures.put(p[1], p[0]);
      }
      return all;
    }

    /** The picture the next process() call puts in its output buffer (0: an empty buffer). */
    void nextPicture(long picture) {
      nextPicture = picture;
    }

    void dropPicture(long picture) {
      synchronized (pictures) {
        pictures.remove(picture);
      }
      VideoToolbox.nativeReleasePicture(picture);
    }

    @Override
    public void process(ByteBuffer in, ByteBuffer out) {
      out.clear();
      if (nextPicture != 0) out.putLong(nextPicture);
      nextPicture = 0;
    }

    private final Object inputLock = new Object();
    private final Object rgbaLock = new Object();
    private volatile boolean closed;

    private int decode(ByteBuffer data) {
      synchronized (inputLock) {
        if (closed || handle == 0) return -1;
        int n = stage(data);
        return VideoToolbox.nativeDecode(handle, input, 0, n, size);
      }
    }

    /** Linux: [data] to libavcodec with [pts]. Negative: error. */
    private int send(ByteBuffer data, long pts) {
      synchronized (inputLock) {
        if (closed || handle == 0) return -1;
        int n = stage(data);
        if (n == 0) return 0;
        return VideoToolbox.nativeSend(handle, input, 0, n, pts);
      }
    }

    /** Copies [data] into the direct buffer the natives read; returns its length. Caller holds {@link #inputLock}. */
    private int stage(ByteBuffer data) {
      int n = data.remaining();
      if (input == null || input.capacity() < n) {
        ByteBuffer old = input;
        input = null;
        dev.apksim.DirectBuffers.free(old);
        input = ByteBuffer.allocateDirect(Math.max(n, 1 << 20));
      }
      input.clear();
      input.put(data).flip();
      return n;
    }

    /** An output buffer goes back to the codec: draw its picture if asked, then let it go either way. Given no time ({@link InputSurface#NOW}) it has its own. */
    void finish(ByteBuffer buffer, boolean render, long timestampNs) {
      if (buffer == null || buffer.limit() < 8) return;
      long picture = buffer.getLong(0);
      if (picture == 0) return;
      synchronized (pictures) {
        Long pts = pictures.remove(picture);
        if (pts == null) return;
        if (timestampNs == InputSurface.NOW) timestampNs = pts * 1000;
      }
      STATS.incrementAndGet(render ? 3 : 4);
      try {
        long t0 = System.nanoTime();
        if (render) draw(picture, timestampNs);
        STATS.addAndGet(11, (System.nanoTime() - t0) / 1_000_000);
      } finally {
        VideoToolbox.nativeReleasePicture(picture);
      }
    }

    private void draw(long picture, long timestampNs) {
      Surface s = surface;
      SurfaceTexture target = VideoSurfaces.textureOf(s);
      if (target == null && !(s instanceof ShadowSimMediaSync.Input)) {
        STATS.incrementAndGet(5);
        if (!drewOne) System.err.println("[apksim] MediaCodec output surface " + s + " has no TextureView");
        drewOne = true;
        return;
      }
      int w = VideoToolbox.nativePictureWidth(picture);
      int h = VideoToolbox.nativePictureHeight(picture);
      int[] view = VideoSurfaces.viewSize(target);
      if (view != null && AT_VIEW_SIZE) {
        // Converted at the view's size, which the view draws 1:1: scaling on the raster thread every frame (a 4K
        // picture down, or a small one up into a large view) is far slower than in VideoToolbox's transfer here.
        // While the view resizes (a window drag) the size in use is kept, the view stretching it, until the new one
        // has held for STEADY_PICTURES: each new size would otherwise replace the pooled Bitmaps (and grow the
        // buffer) on every picture.
        if (view[0] != seenW || view[1] != seenH) {
          seenW = view[0];
          seenH = view[1];
          steady = 0;
        } else if (steady < STEADY_PICTURES) {
          steady++;
        }
        if (outW <= 0 || steady >= STEADY_PICTURES) {
          outW = seenW;
          outH = seenH;
        }
        w = outW;
        h = outH;
      } else if (view != null) {
        w = Math.min(w, view[0]);
        h = Math.min(h, view[1]);
      }
      if (w <= 0 || h <= 0) return;
      Bitmap b;
      synchronized (rgbaLock) {
        if (closed) return;
        if (rgba == null || rgba.capacity() < w * h * 4) {
          ByteBuffer old = rgba;
          rgba = null;
          dev.apksim.DirectBuffers.free(old);
          rgba = ByteBuffer.allocateDirect(w * h * 4);
        }
        rgba.clear();
        if (!VideoToolbox.nativePictureToRgba(picture, w, h, rgba, VideoToolbox.BITMAP_BGRA)) return;
        rgba.limit(w * h * 4);
        b = pool[next];
        if (b == null || b.getWidth() != w || b.getHeight() != h) {
          // Do not recycle the replaced bitmap: VideoSurfaces or a recorded display list may still reference it.
          pool[next] = b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }
        next = (next + 1) % pool.length;
        b.copyPixelsFromBuffer(rgba);
      }
      if (s instanceof ShadowSimMediaSync.Input sync) sync.owner.enqueue(b, timestampNs);
      else VideoSurfaces.publish(target, b, timestampNs);
      if (!drewOne) {
        drewOne = true;
        System.err.println("[apksim] MediaCodec " + name + " drew its first picture, " + w + "x" + h);
      }
    }

    void dropPictures() {
      for (long[] h : held) VideoToolbox.nativeReleasePicture(h[1]);
      held.clear();
      nextPicture = 0;
      lastOut = Long.MIN_VALUE;
      if (VideoToolbox.REORDERS) {
        // A seek: what is inside the decoder goes, and so do the DECODE_ONLY inputs waiting for their pictures.
        if (handle != 0) VideoToolbox.nativeReset(handle);
        sent.clear();
        inside = 0;
      }
      synchronized (pictures) {
        for (long p : pictures.keySet()) VideoToolbox.nativeReleasePicture(p);
        pictures.clear();
      }
    }

    void close() {
      closed = true;
      dropPictures();
      synchronized (inputLock) {
        VideoToolbox.destroy(handle);
        handle = 0;
        ByteBuffer old = input;
        input = null;
        dev.apksim.DirectBuffers.free(old);
      }
      synchronized (rgbaLock) {
        // Drop references without recycling: VideoSurfaces.Entry.picture may still hold the last published frame for an
        // attached TextureView/SurfaceView, and recycling would throw in Canvas.throwIfCannotDraw.
        java.util.Arrays.fill(pool, null);
        ByteBuffer old = rgba;
        rgba = null;
        dev.apksim.DirectBuffers.free(old);
      }
    }
  }

  /** One codec's decoder (AudioToolbox's converter on a Mac, libavcodec on Linux): an access unit in, 16-bit interleaved PCM out. */
  private static final class AudioDecoder implements CodecConfig.Codec {
    private final int kind;
    final String name;
    private final ShadowSimMediaCodec codec;
    private long handle;
    private ByteBuffer input;
    private final ByteBuffer pcm = ByteBuffer.allocateDirect(1 << 16);
    /** The configured AudioSpecificConfig, rate and channels, and how many more frames to look into for SBR (0: none). */
    private byte[] config;
    private int rate, channels;
    private int curRate, curChannels;  // the output format the app was last told
    private int sniffLeft;
    /** Frames looked into for SBR at most: one may say nothing (a low-rate stream's first frame can be too short). */
    private static final int SNIFF_FRAMES = 8;

    /** Opus: samples a channel still to throw away, and how many of them after a seek. */
    private int skip, preRoll;
    /** Opus: which of its three buffers of configuration a queued one is. */
    private int configs;

    AudioDecoder(int kind, ShadowSimMediaCodec codec) {
      this.kind = kind;
      name = kind == SimAudio.MP3 ? MP3_DECODER : kind == SimAudio.OPUS ? OPUS_DECODER : AAC_DECODER;
      this.codec = codec;
    }

    @Override
    public void onConfigured(MediaFormat format, Surface surface, MediaCrypto crypto, int flags) {
      close();
      rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
      channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      if (kind == SimAudio.OPUS) {
        opus(format);
        return;
      }
      ByteBuffer csd = format.getByteBuffer("csd-0");
      config = null;
      sniffLeft = 0;
      if (csd != null) {
        config = new byte[csd.remaining()];
        csd.duplicate().get(config);
      }
      handle = SimAudio.nativeDecoderCreate(kind, rate, channels, config);
      int outRate = handle == 0 ? rate : SimAudio.nativeDecoderRate(handle);
      int outChannels = handle == 0 ? channels : SimAudio.nativeDecoderChannels(handle);
      System.err.println("[apksim] MediaCodec " + name + " configured: " + rate + " Hz, "
          + channels + " ch" + (handle == 0 ? ", but the decoder refused it"
          : outRate != rate || outChannels != channels ? "; the stream gives " + outRate + " Hz, " + outChannels + " ch (HE-AAC: SBR"
              + (outChannels != channels ? ", parametric stereo" : "") + ")" : ""));
      curRate = outRate;
      curChannels = outChannels;
      if (outRate != rate || outChannels != channels) outputFormat(format, outRate, outChannels);
      sniffLeft = sniffFrames(outRate);
    }

    /**
     * How many frames to look into for SBR: a plain AAC-LC config at up to 24 kHz (its own rate, whatever the app's format
     * says) may be HE-AAC signalled in the stream alone (ADTS, MPEG-TS), which its first frames say.
     */
    private int sniffFrames(int outRate) {
      boolean candidate = kind == SimAudio.AAC && handle != 0 && config != null && config.length == 2 && outRate == rate
          && (config[0] >> 3 & 0x1f) == 2 && explicitHe(config, false) != null;
      return candidate ? SNIFF_FRAMES : 0;
    }

    /**
     * Opus always decodes to 48 kHz, whatever rate went in, with the channels its header says. The header (csd-0, "OpusHead")
     * also says how much of the start is the encoder's lead-in, to be thrown away; csd-1 and csd-2 say that and how much to
     * throw away after a seek, in nanoseconds in the machine's byte order.
     */
    private void opus(MediaFormat format) {
      configs = 0;
      sniffLeft = 0;
      skip = 0;
      preRoll = OPUS_RATE * 80 / 1000;
      if (channels > 2) throw new IllegalArgumentException(name + " takes one or two channels, not " + channels);
      for (int i = 0; i < 3; i++) {
        ByteBuffer csd = format.getByteBuffer("csd-" + i);
        if (csd != null) opusConfig(i, csd.duplicate());
      }
      openOpus();
      if (rate != OPUS_RATE || format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels) outputFormat(format, OPUS_RATE, channels);
      curRate = OPUS_RATE;
      curChannels = channels;
      System.err.println("[apksim] MediaCodec " + name + " configured: " + channels + " ch, " + skip + " samples of lead-in"
          + (handle == 0 ? ", but the decoder refused it" : ""));
    }

    private void openOpus() {
      close();
      handle = SimAudio.nativeDecoderCreate(SimAudio.OPUS, OPUS_RATE, channels, null);
    }

    private static final int OPUS_RATE = 48000;

    private void opusConfig(int which, ByteBuffer csd) {
      if (which > 0) {
        if (csd.remaining() < 8) return;
        long samples = Math.max(0, Math.min(OPUS_RATE * 10L, Math.round(csd.order(java.nio.ByteOrder.nativeOrder()).getLong(csd.position()) * 48e-6)));
        if (which == 1) skip = (int) samples;
        else if (which == 2) preRoll = (int) samples;
        return;
      }
      byte[] h = new byte[csd.remaining()];
      csd.get(h);
      int at = new String(h, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("OpusHead");  // Android's own form has a marker before it
      if (at < 0 || h.length < at + 19) throw new IllegalArgumentException(name + ": csd-0 is not an OpusHead");
      int count = h[at + 9] & 0xff;
      if (count < 1 || count > 2 || h[at + 18] != 0) throw new IllegalArgumentException(name + " takes one or two channels, not " + count);
      channels = count;
      skip = (h[at + 10] & 0xff) | (h[at + 11] & 0xff) << 8;
    }

    /** Configuration that came in an input buffer, before the sound. */
    void config(ByteBuffer csd) {
      if (kind == SimAudio.OPUS) {
        int was = channels;
        opusConfig(configs++, csd);
        if (channels == was) return;
        openOpus();
        curChannels = channels;
        codec.outputFormatChanged(OPUS_RATE, channels);
      } else if (kind == SimAudio.AAC && config == null) {
        config = new byte[csd.remaining()];
        csd.get(config);
        long h = SimAudio.nativeDecoderCreate(kind, rate, channels, config);
        if (h == 0) return;
        close();
        handle = h;
        int outRate = SimAudio.nativeDecoderRate(h), outChannels = SimAudio.nativeDecoderChannels(h);
        sniffLeft = sniffFrames(outRate);
        if (outRate == curRate && outChannels == curChannels) return;
        curRate = outRate;
        curChannels = outChannels;
        codec.outputFormatChanged(outRate, outChannels);
      }
    }

    /**
     * A frame of an AAC-LC stream at up to 24 kHz, looked into for SBR (implicit signalling: ADTS and MPEG-TS streams can
     * say HE-AAC no other way), the first {@link #SNIFF_FRAMES} until one shows it. Found, the decoder is made again
     * from the explicit config it stands for, and the app is told the new output format before that frame's PCM, as a
     * device's decoder tells it once it has seen SBR (usually at the first frame: then before any PCM at all).
     */
    private void sniff(ByteBuffer frame, int n) {
      sniffLeft--;
      int k = SimAudio.nativeSniffSbr(config, frame, 0, n);
      if (k == 0) return;
      sniffLeft = 0;
      byte[] explicit = explicitHe(config, k == 2);
      if (explicit == null) return;
      long h = SimAudio.nativeDecoderCreate(SimAudio.AAC, rate, channels, explicit);
      if (h == 0) return;
      int outRate = SimAudio.nativeDecoderRate(h);
      int outChannels = SimAudio.nativeDecoderChannels(h);
      if (outRate == rate && outChannels == channels) {
        SimAudio.nativeDecoderRelease(h);
        return;
      }
      SimAudio.nativeDecoderRelease(handle);
      handle = h;
      curRate = outRate;
      curChannels = outChannels;
      System.err.println("[apksim] MediaCodec " + AAC_DECODER + ": the stream carries SBR" + (k == 2 ? " and parametric stereo" : "")
          + " (HE-AAC signalled in its frames): " + outRate + " Hz, " + outChannels + " ch");
      codec.outputFormatChanged(outRate, outChannels);
    }

    /**
     * The explicit config (ISO 14496-3 1.6.5, backward-compatible: the AAC-LC config, then the 0x2b7 sync extension with
     * SBR at twice the rate, and 0x548 with parametric stereo) for an AAC-LC config whose stream carries SBR; null when
     * its rate is not one SBR doubles to a listed one (24 kHz down to 8 kHz: rate indices 6 to 11, doubled 3 to 8).
     */
    static byte[] explicitHe(byte[] lc, boolean ps) {
      int rateIndex = (lc[0] & 7) << 1 | (lc[1] & 0xff) >> 7;
      if (rateIndex < 6 || rateIndex > 11) return null;
      long bits = 0;
      int n = 0;
      bits = bits << 16 | ((lc[0] & 0xff) << 8 | (lc[1] & 0xff));  // object type, rate, channels, GASpecificConfig
      n += 16;
      bits = bits << 11 | 0x2b7;
      bits = bits << 5 | 5;  // SBR
      bits = bits << 1 | 1;
      bits = bits << 4 | (rateIndex - 3);  // twice the rate
      n += 21;
      if (ps) {
        bits = bits << 11 | 0x548;
        bits = bits << 1 | 1;
        n += 12;
      }
      int pad = (8 - n % 8) % 8;
      bits <<= pad;
      n += pad;
      byte[] out = new byte[n / 8];
      for (int i = 0; i < out.length; i++) out[i] = (byte) (bits >> (8 * (out.length - 1 - i)));
      return out;
    }

    /**
     * Tells the app the PCM's real rate and channels, as a device's decoder does in its output format: an HE-AAC config
     * whose app format has its AAC-LC core's rate (players read only that part, 22050 Hz for a 44100 Hz stream). `format`
     * is the one Robolectric returns from getOutputFormat in synchronous mode; in asynchronous mode (Media3's) it sends
     * one rebuilt from the configure call's own keys and values, which are changed too.
     */
    void outputFormat(MediaFormat format, int rate, int channels) {
      format.setInteger(MediaFormat.KEY_SAMPLE_RATE, rate);
      format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels);
      String[] keys = ReflectionHelpers.getField(codec, "initialPendingOutputFormatKeys");
      Object[] values = ReflectionHelpers.getField(codec, "initialPendingOutputFormatValues");
      if (keys == null || values == null) return;
      for (int i = 0; i < keys.length && i < values.length; i++) {
        if (MediaFormat.KEY_SAMPLE_RATE.equals(keys[i])) values[i] = rate;
        else if (MediaFormat.KEY_CHANNEL_COUNT.equals(keys[i])) values[i] = channels;
      }
    }

    @Override
    public void process(ByteBuffer in, ByteBuffer out) {
      out.clear();
      int n = in.remaining();
      if (handle == 0 || n == 0) return;
      STATS.incrementAndGet(6);
      if (input == null || input.capacity() < n) input = ByteBuffer.allocateDirect(Math.max(n, 1 << 14));
      input.clear();
      input.put(in).flip();
      if (sniffLeft > 0) sniff(input, n);
      int bytes = SimAudio.nativeDecode(handle, input, 0, n, pcm, Math.min(pcm.capacity(), out.capacity()));
      if (bytes < 0) {
        STATS.incrementAndGet(7);
        return;
      }
      int from = 0;
      if (skip > 0) {
        int samples = Math.min(skip, bytes / (2 * channels));
        skip -= samples;
        from = samples * 2 * channels;
      }
      STATS.addAndGet(8, bytes - from);
      // libavcodec (Linux) learns an implicit HE-AAC stream's real rate and channels from its frames: tell the app before this PCM.
      int r = SimAudio.nativeDecoderRate(handle), c = SimAudio.nativeDecoderChannels(handle);
      if (bytes > 0 && (r != curRate || c != curChannels) && !dev.apksim.HostOs.MAC) {
        curRate = r;
        curChannels = c;
        codec.outputFormatChanged(r, c);
      }
      out.put(pcm.duplicate().limit(bytes).position(from));
    }

    void reset() {
      if (handle != 0) SimAudio.nativeDecoderReset(handle);
      skip = preRoll;
    }

    void close() {
      if (handle != 0) SimAudio.nativeDecoderRelease(handle);
      handle = 0;
    }
  }
}
