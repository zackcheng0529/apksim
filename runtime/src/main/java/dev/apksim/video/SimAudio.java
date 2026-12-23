package dev.apksim.video;

import java.nio.ByteBuffer;

/**
 * Sound (native/audio.m): AAC, MP3 and Opus decoding and AAC encoding on AudioToolbox for MediaCodec, and AudioTrack's
 * PCM played on the Mac's default output. Output is Mac only ({@link #available}; elsewhere Robolectric's silent AudioTrack
 * stays, or the Linux image's {@code VirtualOut}). The codecs are also on Linux, in libavcodec and, for Opus, libopus
 * (native/linux/avaudio_linux.c).
 * {@code --audio off} turns it off, {@code --audio mute} keeps the timing but plays silence ({@link dev.apksim.Features}:
 * read at each launch, so a standby that loaded the library still serves a launch without sound).
 */
public final class SimAudio {
  private SimAudio() {}

  static final int AAC = 0, MP3 = 1, OPUS = 2;
  /** Whether libsimaudio loaded: on a Mac with its output too, on Linux only its codecs. */
  private static final boolean AVAILABLE = load();

  /** Sound output (CoreAudio): Mac only. On Linux AudioTrack's clock is {@code VirtualOut}. */
  static boolean available() {
    return AVAILABLE && dev.apksim.HostOs.MAC && dev.apksim.Features.audio() != dev.apksim.Features.Audio.OFF;
  }

  /** The AAC and MP3 MediaCodec decoders: AudioToolbox on a Mac, libavcodec in the Linux image. */
  static boolean decodersAvailable() {
    return AVAILABLE && dev.apksim.Features.audio() != dev.apksim.Features.Audio.OFF;
  }

  /** The Opus decoder: always on a Mac, on Linux where libopus is installed (the image has it). */
  static boolean opusAvailable() {
    return decodersAvailable() && nativeOpusAvailable();
  }

  /** The AAC encoder: always on a Mac, on Linux unless the image was built without it (AUDIO_ENCODERS). */
  static boolean encoderAvailable() {
    return decodersAvailable() && nativeEncoderAvailable();
  }

  /** Whether streams play silence (--audio mute), read when a stream opens or its volume changes. */
  static boolean muted() {
    return dev.apksim.Features.audio() == dev.apksim.Features.Audio.MUTE;
  }

  private static final java.util.Set<ShadowSimAudioTrack> TRACKS = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());  // weak: an app may drop a track without release

  static void track(ShadowSimAudioTrack t, boolean open) {
    synchronized (TRACKS) {
      if (open) TRACKS.add(t); else TRACKS.remove(t);
    }
  }

  /** Applies the current mute state and stream volumes to every open track (`audio`, {@link StreamGains}). */
  public static void remuteAll() {
    java.util.List<ShadowSimAudioTrack> open;
    synchronized (TRACKS) {
      open = new java.util.ArrayList<>(TRACKS);
    }
    for (ShadowSimAudioTrack t : open) t.remute();
  }

  private static boolean load() {
    try {
      // A launch without sound never loads the library (a standby loads it, and Features then turns it off).
      String option = System.getProperty("apksim.audio", "on");
      if (option.equals("off") || option.equals("false")) return false;
      java.nio.file.Path lib = dev.apksim.HostOs.runtimeLib("libsimaudio");
      // Linux: libsimaudio.so is the codecs alone (docker/Dockerfile), and an install without it just has none.
      if (!dev.apksim.HostOs.MAC && !java.nio.file.Files.exists(lib)) return false;
      System.load(lib.toString());
      return true;
    } catch (Throwable t) {
      System.err.println("[apksim] no sound: " + t);
      return false;
    }
  }

  /** A sound file read as PCM for MediaPlayer ({@link MediaSound}): where there is output, a Mac. */
  static boolean filesAvailable() {
    return available();
  }

  /** A file's sound as 16-bit interleaved PCM at its own rate, mono or stereo; 0 when AudioToolbox cannot read it. */
  static native long nativeFileOpen(String path);
  static native int nativeFileRate(long file);
  static native int nativeFileChannels(long file);
  /** Its length in frames, -1 when the file does not say. */
  static native long nativeFileFrames(long file);
  /** Up to {@code frames} frames into a direct buffer: the frames read, 0 at the end, -1 for an error. */
  static native int nativeFileRead(long file, ByteBuffer pcm, int frames);
  static native boolean nativeFileSeek(long file, long frame);
  static native void nativeFileClose(long file);

  private static native boolean nativeOpusAvailable();

  private static native boolean nativeEncoderAvailable();

  /** An AAC-LC encoder from 16-bit PCM of one or two channels at 8 to 48 kHz, or 0. */
  static native long nativeEncoderCreate(int sampleRate, int channels, int bitrate);

  /**
   * Takes up to 1024 samples a channel and writes at most one packet, a raw AAC frame; both buffers are direct. Returns its
   * length, 0 when there is none yet, or -1. With end no PCM follows: called again with none until it answers 0.
   */
  static native int nativeEncode(long encoder, ByteBuffer pcm, int offset, int frames, boolean end, ByteBuffer out, int capacity);

  static native void nativeEncoderReset(long encoder);

  static native void nativeEncoderRelease(long encoder);

  /**
   * A decoder from AAC (config: the AudioSpecificConfig, MediaCodec's csd-0), MP3 or Opus (one or two channels, always
   * 48 kHz) to 16-bit PCM, or 0.
   */
  static native long nativeDecoderCreate(int codec, int sampleRate, int channels, byte[] config);

  /** Decodes one access unit; returns the PCM bytes written to out, or -1. Both buffers are direct. */
  static native int nativeDecode(long decoder, ByteBuffer in, int offset, int length, ByteBuffer out, int capacity);

  /** The sample rate and channel count of the PCM a decoder gives (an HE-AAC stream's config sets them, not the format). */
  static native int nativeDecoderRate(long decoder);

  static native int nativeDecoderChannels(long decoder);

  /** Whether an AAC frame of an AAC-LC config carries SBR (1) and parametric stereo too (2), or neither (0): implicit HE-AAC. */
  static native int nativeSniffSbr(byte[] config, ByteBuffer frame, int offset, int length);

  static native void nativeDecoderReset(long decoder);

  static native void nativeDecoderRelease(long decoder);

  /** An output stream; encoding is AudioFormat's ENCODING_PCM_16BIT, _8BIT or _FLOAT. 0 if CoreAudio refused. */
  static native long nativeOutCreate(int sampleRate, int channels, int encoding, int bufferBytes);

  /** Queues PCM from a direct buffer; returns the bytes taken (all of them when blocking, unless paused). */
  static native int nativeOutWrite(long out, ByteBuffer pcm, int offset, int length, boolean blocking);

  static native void nativeOutPlay(long out, boolean play);

  static native void nativeOutFlush(long out);

  /** Frames played since creation or the last flush. */
  static native long nativeOutPlayed(long out);

  static native long nativeOutPending(long out);

  static native long nativeOutUnderruns(long out);

  static native void nativeOutVolume(long out, float volume, boolean muted);

  static native void nativeOutRelease(long out);

  /** Streams released while a writer was still inside nativeOutWrite (a bug: that writer then reads freed memory). */
  static native long nativeReleasedUnderWrite();
}
