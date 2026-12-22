# Video, audio, camera and per-instance costs

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Video
WebRTC (libwebrtc in the APK) works end to end: `bionic_net.c` translates sockets and emulates the netlink
interface dump; `HostNetworks` shows the host's interfaces to ConnectivityManager (libwebrtc ignores unnamed ones);
`SimVideoDecoderFactory` adds H.264 (`VtH264Decoder`: VideoToolbox, `native/videotoolbox.m`; on Linux libavcodec, below); `SimEglRenderer`
draws frames without GL into TextureViews via `ShadowSimTextureView` and `VideoSurfaces`. The translator substitutes
these for `DefaultVideoDecoderFactory` and `EglRenderer` (`MethodTranslator.SUBSTITUTES`). `runtime/stubs/` holds
compile-only org.webrtc signatures: never give a stub field an initializer, javac inlines constants. Code that runs
for every app (startup, shadows) must not touch a class that references org.webrtc: APKs without libwebrtc then fail
to start (NoClassDefFoundError). `VideoToolbox` holds the natives for both paths and references no APK library.
`scripts/train.sh` trains on the test app, so a regression like that shows up there as a failed stage.

On ImageReader surfaces, the direct framework post is followed by ShadowNativeSurface's listener filter.
If the runtime lacks SurfaceNatives.nativeLockCanvas, an RGBA_8888 reader takes the software bitmap through
the same bounded image queue as the fake camera. The reader keeps premultiplied RGBA bytes. A full queue
or a concurrent close drops the incoming frame. SurfaceCanvasTest checks notification, pixels and queue reuse.

A software producer can lock the Surface of a registered texture. `ShadowSimSurface` uses the buffer
size or the view size, widens the dirty region to the full frame and publishes on unlock through `VideoSurfaces`.
This lets Rive Android 11.10.0 draw through its Canvas fallback after its native EGL probe fails.
View draws and bitmap copies pin the selected picture for the duration of the call. Hardware display lists and
`Picture` recordings can still read the bitmap after draw returns. Keep the two latest distinct recorded frames
pinned across producer updates, since HWUI can rasterize the preceding frame while the next is being recorded.
Detaching drops the current and recorded references. When the producer replaces a busy or resized pool slot or
releases the Surface, its retired bitmap is recycled after its last pin drops. A locked frame stays writable until
unlock. A matching unlock after release intentionally discards the unfinished frame, for Java and JNI producers
alike. The last posted picture remains visible until replaced or detached.

A direct JNI worker can enter lock before layout or during teardown, even before its first frame. Rive queries
the canvas width even if lock threw. Return a private 1x1 discard canvas in that case and recycle it on unlock.
Java callers still get the normal exception when locking a released surface. `SurfaceCanvasTest` covers Java
release, slow reads, resizing and deferred rasterization. It does not exercise the direct JNI late lock.
Hardware canvas locks remain unsupported.

Recorded video: `ShadowSimMediaCodec` lists `apksim.avc.decoder` (H.264) and `apksim.hevc.decoder` (HEVC Main/Main10),
both on VideoToolbox, and `apksim.aac.decoder` / `apksim.mp3.decoder` on AudioToolbox (`native/audio.m`) in
MediaCodecList, and registers each with Robolectric's MediaCodec under both its type and its name (players create
codecs by name; a miss falls back to Robolectric's 512-byte fake). The AAC decoder takes its format from the stream's
AudioSpecificConfig (csd-0), not the app's rate: AudioToolbox lists the layers it describes and the richest it plays is
decoded (HE-AAC v2, HE-AAC, AAC-LC), and the codec's output format (`getOutputFormat`, and Media3's asynchronous
output-format callback, which Robolectric rebuilds from the configure call's keys) gets that layer's rate and channels,
as a device's decoder reports them. Players read only an HE-AAC config's AAC-LC core (22050 Hz, mono for v2), and before
(2026-11-15) apksim decoded just that core: half the rate, no SBR band, no parametric stereo (`play aac-he*.m4a` in
`scripts/media-protocols-check.py`). ADTS and MPEG-TS can signal HE-AAC only in the frames (implicit: an AAC-LC
config at up to 24 kHz): the first frame goes, behind an ADTS header, to AudioToolbox's own ADTS parser
(`SimAudio.nativeSniffSbr`), which finds SBR and parametric stereo in it; found, the decoder is made again from the
explicit config that stands for (`explicitHe`) and the app gets a new output format before any PCM
(`outputFormatChanged`: the next dequeue's INFO_OUTPUT_FORMAT_CHANGED, or the callback Robolectric posts in async mode),
as a device's decoder does once it sees SBR. Up to 8 frames are tried (a low-bitrate stream's first frame can be too
short to show it: `aac-he-24k.adts`). A genuine 22.05 kHz AAC-LC stream stays at its rate. Limits: the parser lists a PS
layer for every mono core with SBR, so mono HE-AAC v1 is taken as v2 (stereo out); and in synchronous mode a thread
already blocked in dequeueOutputBuffer gets the first PCM before the format change. Robolectric allocates a codec's 10 input buffers,
zero-filled, when it is created, so they start small and `sizeInputs` sizes them at configure from max-input-size
(else 8 MB: a bound from the picture size can be too small for I_PCM frames): a fixed 8 MB held 80 MB per video codec
(playing the test clip, whose player sets max-input-size: +100 → +16-33 MB).
The playback looper also needs Host to advance the clock between pictures. After #796 raised the idle
sleep limit to 250 ms, the test app could drop most of the clip even with zero decode errors. On Linux arm64,
two consecutive 3 s samples after reopening the clip drew 19 and 11 pictures, against 173 and 182 with the
old 40 ms limit. `ShadowSimMediaCodec` timestamps nonempty video input in `VideoSurfaces` so Host can cap
idle sleep during playback (host.md). This leaves the same `video-check.py` deadline and frame count in CI.
Opus (issue 958, `apksim.opus.decoder`): AudioToolbox on the Mac, `libopus0` on Linux (dlopened by `avaudio_linux.c`;
without it the type is not listed), one or two channels, always 48 kHz out. The header in csd-0 (or Android's `AOPUSHDR`
form of it) gives the channels and the lead-in to throw away, csd-1 and csd-2 (nanoseconds) that and what to throw away
after a flush (80 ms without one). AudioToolbox itself drops a new converter's first 120 samples, which `native/audio.m`
puts back as silence so the lead-in is counted once. A `BUFFER_FLAG_CODEC_CONFIG` input of an audio decoder is taken as
configuration and gives no output buffer; when the rate or channels it gives are others (HE-AAC), the app is told.
Encoders (issue 958, `SimEncoder`): `apksim.aac.encoder` (AAC-LC, 8-48 kHz, one or two channels, 16-bit or float PCM;
AudioToolbox, libavcodec's `aac` on Linux) and `apksim.avc.encoder` (H.264 from input buffers or an input Surface; `H264Encoder.openYuv`: an
ordinary VideoToolbox session, OpenH264 on Linux). Robolectric's bookkeeping gives each input one output of the same
number, which no encoder of sound can keep to, so `ShadowSimMediaCodec` sends every call on an encoder to `SimEncoder`,
which has 4 input and 8 output buffers of its own, encodes inside `queueInputBuffer`, and offers no input while 16 packets
wait. The app gets, as on a device, the format with `csd-*`, the same as a CODEC_CONFIG buffer, the packets, and an empty
end-of-stream buffer; both modes. The list says what works and configure refuses the rest (IllegalArgumentException): the
AAC rates and channels above, YUV420 flexible (NV12, `getInputImage`), semi-planar and planar, even sizes from 16 to 4096,
and the profiles the library makes (constrained baseline, baseline, main and high on the Mac; the baselines on Linux, or
high with x264). AAC profiles other than LC are refused. An H.264 profile the library lacks is not: the simplest it makes is
used instead, with a line on stderr, and the output format says which, as AOSP's encoder does (C2SoftAvcEnc's ProfileLevelSetter). Bit rates outside what the
converter takes for a rate are moved to the nearest it takes. Key frames come by
KEY_I_FRAME_INTERVAL and `request-sync`, `video-bitrate` changes the rate while it runs, and the parameter sets leave the
key frames for `csd-0` and `csd-1` unless KEY_PREPEND_HEADER_TO_SYNC_FRAMES asks, or an encoder made again for a bit rate
has others (OpenH264 is opened with CONSTANT_ID: by default every key frame's sets have new ids).
The stream names its colours only when the format does. `getCodecInfo` gives a codec's own entry
(it was the list's first, the H.264 decoder's, for every codec). Both are listed as software: libwebrtc and the like ask Surface input of a hardware encoder. The buffers
are the garbage collector's after release, as an app may still hold views of them.
An input Surface (`createInputSurface`, `createPersistentInputSurface` with `setInputSurface`, MediaRecorder's): `InputSurface`,
a SurfaceTexture's Surface with no view, of the encoder's size. Every producer ends in `VideoSurfaces.publish` already (EGL by
`EglWindow`'s readback at the swap, a Canvas, a decoder's `releaseOutputBuffer`, the simulated camera, native code's EGL and
`ANativeWindow_unlockAndPost`), and that hands a picture for one of these to its encoder, on the thread that drew it, with its time.
- *Times*: `eglPresentationTimeANDROID` (Java's by `ShadowSimEGL14.Extensions`, native code's in `nativegl.c`) holds for every
  swap after it, as AOSP keeps it (Surface.cpp's `mTimestamp`). A decoder's picture has the time given to `releaseOutputBuffer`, or
  its own. The camera's has the moment of its SENSOR_TIMESTAMP on `System.nanoTime`'s clock, as AOSP's Camera3OutputStream gives a video
  encoder's stream (`mTimestampOffset`), so it lines up with sound an app times by that clock; the two clocks are unrelated here. A picture without one (a Canvas has no way to give it) has the time it came, on
  `System.nanoTime`'s clock. One not later than the picture before is dropped (GraphicBufferSource's `calculateCodecTimestamp_l`).
- *Room*: with 16 packets waiting, a swap, `lockCanvas` or a post waits until the app takes some, as a producer does for a buffer
  on a device; stderr says so after 5 s. The camera drops its frame instead. A decoder's `releaseOutputBuffer` into the Surface
  never waits: the packets of an app that shows pictures and takes none pile up.
- *Size*: a window's buffers are of the encoder's size. One made on a persistent Surface that no encoder has taken yet is 1x1,
  as a BufferQueue's default, and gets the size with its first swap; what it showed then is not encoded, where a device has that picture.
- *The end*: `signalEndOfInputStream` gives the empty end-of-stream buffer, with time 0 as AOSP's source has it. The calls throw where
  MediaCodec.cpp refuses them: a Surface outside the configured state, an input buffer beside a Surface, the end twice.
- *Colours*: the picture's RGB is made BT.709 limited range, and format and stream say so.
- *Where*: COLOR_FormatSurface is listed, and configure takes it, only where OpenGL draws (`Gl.on`: test runs with a GLES
  library, on the image Mesa's; a running instance with `--gles on`). Elsewhere what most apps draw would come to nothing: configure
  refuses it with a line that names the option.
- Not done: `eglSwapBuffers` still succeeds on the Surface of a released encoder, where a device gives EGL_BAD_SURFACE; `repeat-previous-frame-after`, `max-fps-to-encoder`, `capture-rate`, `time-offset-us`, a suspension from a given time
  (`drop-start-time-us`). An app that passes its source through OpenGL as an external texture (`SurfaceTexture.updateTexImage`: Media3's
  Transformer on a video, CameraX's effects) still draws nothing, by rendering.md "Window surfaces" (issue 1146). CameraX's VideoCapture was not tried.

Not done: HE-AAC, multichannel AAC and Opus encoders, and encoders of other types. `MediaCodecsTest`: tones by pitch, level and
channel, pictures by colour after a muxer and a retriever, bit rates on noise, key frames, every listed setting opened, and an input
Surface, a codec's own and a persistent one, drawn into by OpenGL, a Canvas, a decoder and native code. On
the image it checks libavcodec's, OpenH264's and libopus's halves, in `mac-native` the Mac's. Not compared with a device.
In async mode (Media3's default) Robolectric's start hands the app one input buffer and gives each back only when the
output it became is released, so a player had one picture in flight and ExoPlayer decoded ~40 a second: a 1080p60
clip showed ~9 pictures a second and dropped the rest as late. `handOutInputs` offers every buffer at start but the
4 kept for held pictures (below), as a device's codec offers several (`apksim://video`: 60 of 60 a second).
Its placeholders are told apart by identity, so
each must be its own object: one non-capturing lambda is a single shared instance. Video decoding happens in
`native_queueInputBuffer`, not Robolectric's per-buffer process call, so that pictures leave in presentation order
with their own timestamps: Robolectric pairs each input with one output that keeps the input's timestamp, and with
B-frames (decode order pts 0, 66, 33, ...) ExoPlayer dropped 58 of 90 frames as late. A few pictures are held back
(2, growing to 4 when one arrives older than one already out). An input whose picture is held keeps its buffer
(the codec owns it, as on a device); at end of stream those buffers carry the held pictures out in order, before the
end-of-stream buffer (`selftest clip.h264` checks every frame arrives). Other inputs that give no output are passed on
with API 34's BUFFER_FLAG_DECODE_ONLY, which Robolectric recycles without an output. Video output buffers carry a
reference to the decoded picture, drawn into the Surface's TextureView on releaseOutputBuffer(render=true), converted
by VideoToolbox at the view's size, up or down (3 pooled Bitmaps of that size per codec), so the raster thread blits it
1:1 (a new view size is taken once it has held for 10 pictures, so a window drag does not replace the pool on
every picture): a 640x360 clip in a 1600x900 view had Skia's upscale at ~40% of raster time (raster 9.4 → 5.9 ms on average,
`apksim://bitmaps?video=1` on `--device tablet`; `-Dapksim.videoAtViewSize=false` keeps the picture's size when
smaller); audio ones
carry 16-bit PCM. `ShadowSimAudioTrack` plays AudioTrack PCM (16-bit, 8-bit, float) on the Mac's default output
through a CoreAudio AudioUnit (on Linux a `VirtualOut` clock, nothing played), and its playback head moves only as frames are played: Robolectric's counts everything
written as played at once, which would let ExoPlayer's audio clock race. Stream volume (issue 755): each track plays at its own gain
(`AudioTrack.setVolume`) times its stream's volume index / max, 0 while that stream is muted (`StreamGains`, set by
`SystemBroadcasts.ShadowSimAudioManager` at each change, read on the Mac's output and in `AudioTap`'s copy; the
stream is the track's `AudioAttributes.getVolumeControlStream()`, STREAM_MUSIC for media). Running instances keep one
volume state for every AudioManager (Robolectric kept one per context, so the Application's never saw an Activity's
change) and start every stream at its max, so sound is as loud as before until something lowers it (Robolectric
started music at 7 of 15); adjustStreamVolume steps its stream alone, down to 0, and toggles mute, and setStreamVolume unmutes at a non-zero
index and mutes at 0, as AudioService does (Robolectric set
every stream, stopped at 1 and ignored ADJUST_TOGGLE_MUTE); adjustVolume and adjustSuggestedStreamVolume adjust the
suggested stream (STREAM_MUSIC by default), and a muted stream's volume reads 0, as AudioService's does. Changes
run under one lock, so the gain heard stays in step with the index when threads race. Volume keys the app does not consume (`key volume_up|volume_down|volume_mute`)
reach PhoneWindow's default handling, which hands them to MediaSessionManager: `VolumeKeys` turns the press into
adjustSuggestedStreamVolume on the activity's volume control stream (STREAM_MUSIC when it set none), as a device's
media session service does for a phone playing media. Not done: volumes start at max on every launch (a device keeps them), the default stream is always
STREAM_MUSIC (a device picks by what is active), the scale is linear in the index (a device maps it through a dB curve), no
volume panel is drawn, a remote session's VolumeProvider is not called, and MediaPlayer and SoundPool play nothing
anyway. Test runs keep Robolectric's volumes and its silent keys. `scripts/audio-tap-check.py` checks it: peak level
at 15, 5 and 0 of 15, muted and unmuted. `--jvm -Dapksim.mute=true` keeps the timing
and plays silence; `--audio off` turns sound and the audio decoders off (`--audio mute`, `--jvm -Dapksim.mute=true` and
`-Dapksim.audio=false` still work). `--video blank|off` and `video on|blank`: see "Per-instance costs". Bitmaps here are BGRA in memory (Skia's macOS order),
not Android's RGBA: write pixels in `VtH264Decoder.BITMAP_BGRA` order.
The framework `MediaPlayer` (`ShadowSimMediaPlayer`, issue 488): a data source nobody registered
with Robolectric's addMediaInfo() (path, Uri, fd + offset + length, AssetFileDescriptor, MediaDataSource) gets the
duration its container gives (`MediaProbe`: WAV, MP3 by Xing/Info less the LAME delay and padding or by CBR, ADTS
frames, MP4/M4A mvhd, Ogg Vorbis/Opus, FLAC; else 1 s, as for a MediaDataSource, whose reader is never
called) and plays silently, so onPrepared and onCompletion come on time; Robolectric threw "Don't know what to do
with dataSource" and the app died. A local file that cannot be opened throws FileNotFoundException, as on a device.
Sources this class registered are probed again at each call (Robolectric's keys are coarse), one registered by anyone
else is left alone. The probe reads the app's descriptor in place, never closes it, and clears an interrupt flag for
the read (an interrupted channel read would close the app's descriptor). A movie's `getVideoWidth`/`Height` come from
its container once prepared, turned as it says. No sound and no picture. A `VideoView` runs its own code over it (issue
898), so a video is prepared, reports its position and completes on time (`scripts/replaced-class-check.sh`).
In test runs a local source the probe can read (a file, a content Uri of MediaStore or the app's own provider) plays the same way; one it cannot (a
MediaDataSource, garbage) stays Robolectric's error, and `addMediaInfo`/`addException` still win; SoundPool is still
Robolectric's. `apksim://mediaplayer?src=NAME` (`ci-smoke.sh`), `scripts/check-media-probe.sh` (CI, `MediaProbeCheck`).
The framework's own reading and writing of movies: `MediaExtractor` (`ShadowSimMediaExtractor`), `MediaMuxer`
(`ShadowSimMediaMuxer`) and `MediaMetadataRetriever` (`ShadowSimMediaMetadataRetriever`), in test runs and running
instances. Robolectric's are props: an extractor with no tracks but those a test adds, a muxer that writes the bare
samples one after another (no player opens the file), a retriever that knows what a test told it. An app that remuxes
what it downloaded (fragments into a plain MP4) saved a file nothing could play. Now `Mp4` reads the ISO family (MP4,
M4A, MOV, 3GP; whole and fragmented, `sidx`/`mehd` durations, edit lists, rotation, iTunes tags) and `Mp4Writer` writes
MP4 and 3GP (H.264, HEVC, MPEG-4 video, AAC; B-frames by `ctts` and an edit list, orientation hint, location; `moov`
at the end). Samples come out of the extractor with start codes and `csd-*` buffers, in decoding order, as from a
device. Frames of `getFrameAtTime`/`getScaledFrameAtTime`/`getFrameAtIndex` are decoded from the key frame before by
the decoder MediaCodec uses (`Frames`), so one the platform has no decoder for is null. Any source is opened again by
its descriptor's path (`MediaInput`, `Descriptors`): the app may close its own right after `setDataSource`, as on a
device. What a test registers (`ShadowMediaExtractor.addTrack`, `ShadowMediaMetadataRetriever.addMetadata`/`addFrame`)
answers for its source as before. An Ogg file's Opus is read too (`OggOpus`: a voice note; packets across pages, the times
from the granule positions less the lead-in; `scripts/check-media-probe.sh` has the odd files), and a WebM's Opus, VP8, VP9 and AV1 tracks (`WebM`: laced blocks and the unknown
lengths of a live recording too; formats as AOSP's MatroskaExtractor gives them, so a file without a duration says 0). VP8 and AV1 have
no decoder here. Not done: other containers (an extractor finds no tracks in MP3, Ogg Vorbis, MPEG-TS; Matroska's H.264, HEVC, AAC and Vorbis
tracks are left out; MediaMetadataRetriever and MediaPlayer know nothing of WebM),
a muxer keeps Robolectric's bare samples for WebM, Ogg and HEIF, and for AMR, H.263, AV1 and Opus tracks in an MP4;
stderr says so once), encrypted samples,
`getImageAtIndex`, embedded pictures. `MediaFilesTest` in the suite (tracks, samples, a round trip through the muxer, a
frame); MediaStore's columns and thumbnails use the same code (`MediaFacts`; storage-and-device.md).

Recording and synchronisation (issue 940):
- `ShadowSimMediaRecorder` writes MP4 or 3GP through `Mp4Writer`. A path or an open file descriptor works.
  The recorder's input Surface, its own or a persistent one (`setInputSurface`), is an `InputSurface` ("Encoders" above): it takes
  what OpenGL and a Canvas draw, Camera2 frames from `FakeCamera`, and pictures a decoder
  releases to it. `H264Encoder` encodes them, timed from `start`: a picture's time counts on `System.nanoTime`'s clock or `SystemClock`'s,
  whichever it is nearer to, and one from before `start` is dropped with a line on stderr (MediaCodecSource's `skip-frames-before`). Pause time is taken out. The microphone is still absent, so
  an audio track is AAC-LC silence (mono or stereo), generated at stop from the elapsed recording time.
  An audio recording still says so through `KnownGaps`. No legacy Camera, file rollover or size
  and duration callbacks. `ShadowSimCamcorderProfile` gives both profile APIs the fake cameras' listed
  sizes up to 1080p, 30 fps, H.264 and AAC. No high-speed or time-lapse profiles.
- `ShadowSimMediaSync` leaves the audio queue, writes and callbacks to the framework. Its clock follows
  AudioTrack's playback head, or elapsed time from the first picture for video alone. A codec releases
  pictures to its input Surface with presentation timestamps in ns. Four pictures can wait for the output
  view, each copied before the decoder reuses its bitmap. Normal speed and pause only, no resampling.
  `createAudioThread` runs the framework's method with `mAudioLock` already held. The framework starts the audio
  thread, then takes the lock and waits with no condition, so on a busy machine the thread could notify before
  the wait and `setAudioTrack` never returned (a suite with `--shards 4` hung there). A debugger holding the caller between
  `start()` and the lock made `setAudioTrack` hang before the change; it returns after it. Android has the
  same framework code, so a device can hang there too.
  `MediaCaptureTest#theAudioThreadCannotNotifyBeforeItsCallerWaits` holds `mAudioLock` and checks that no audio
  thread starts until the caller gets it: 10 of 10 runs failed without the change.
- `MediaHttp` fetches finite HTTP(S) sources through `Net.openConnection` into an unlinked temporary file,
  so extractor, retriever and player see the same bytes as for local files. The download runs during
  `setDataSource` for the extractor and retriever, and during playback preparation for MediaPlayer
  (`prepareAsync` runs it on `apksim-media-download`, reset and release discard late results).
  The limit is 256 MiB, with a 30 s deadline checked between reads. No live streams, ranges, native shared memory or redirects with app headers
  or cookies. MediaPlayer still plays silently and without pictures.
- `MediaCaptureTest` reads recorded sound, decodes a Canvas recording, checks MediaSync's audio callback
  and clock, and serves a movie with a required header on loopback. `CameraTest` checks profiles and
  Camera2 recording with `--camera fake`. A separate Mac check sent one decoded H.264 picture through
  MediaSync to a TextureView. It stayed off screen while paused. With a timestamp 100 ms after the
  first audio sample, the picture arrived when the audio playback head was 107 ms into the track.

On Linux (issue 229) the video decoder is libavcodec (FFmpeg 7.1.5, only the decoders in the Dockerfile's
`VIDEO_DECODERS` and swscale: H.264 alone by default, so the published image lists no HEVC decoder and logs one line
saying so; `--build-arg VIDEO_DECODERS=h264,hevc` adds it, and `VideoToolbox.hevcAvailable()` finds it by opening one;
built in the Dockerfile's build stage and linked statically into `libvtdecoder.so` with private symbols:
`native/linux/avdecoder_linux.c`, the same JNI class). libavcodec returns pictures in presentation order, later than
the input that carried them, where VideoToolbox returns one per input and Java reorders; so behind
`VideoToolbox.REORDERS` (`!HostOs.MAC`) `Decoder` sends each input (`nativeSend`, with a sequence number in place of
its pts: two DECODE_ONLY inputs may share a pts), receives every finished picture (`nativeReceive`) into `held` with
depth 0, counts pictures still inside the decoder in `held()` so an input buffer is reserved for each, drains at end
of stream and resets on flush (`nativeReset`). Every such branch is behind that flag: the Mac path is as before. One
decoding thread (frame threads would add pictures of delay the 4 reserved buffers cannot carry); 1080p60 plays at 60
with no drops in both images (docs/linux-docker.md "Video" has the numbers). `selftest`'s order check there is that
every pts leaves once (it labels inputs in decode order). Linux has AAC/MP3 decoders (libavcodec, docs/linux-docker.md "Audio") but no audio output.
libwebrtc's H.264 on Linux is the same library: `VtH264Decoder` sends each access unit with its capture time as the pts
and delivers every finished picture under the time it came back with, as limited-range I420 (`nativePictureToI420`: a
copy, or swscale for the full range many cameras send). Without B-frames a picture comes out of the call that sent it;
with them libwebrtc drops those that arrive out of capture order (two B-frames: ~9 of 25 a second drawn, the picture
right). `SimEglRenderer` converts with `i420ToRgba`, which Linux also lacked, so no codec's frames could be drawn there.
`native/linux/avdecoder_linux.c` keeps up to 8 idle scalers, one taken per conversion, so streams of different sizes
neither wait for each other nor rebuild theirs. Checked by `scripts/webrtc-check.py` on `testapks/composeapp/webrtc`
(test-app.md), in ci-smoke's app leg. The build stage runs
`native/linux/avdecoder_check.c` on `testapks/media-fixture/clip.h264` (B-frames, pts, size, colours, the I420 conversions, a reset; `.h265`
too when HEVC is built, else it checks HEVC does not open).
Control commands: `video` (decoded/drawn counts, surfaces, `codecsConfigured` (all video codecs so far), each view's own `pictures=N` and `no codec attached` until a codec (configured with it or moved to it) or a publisher reaches it; MediaCodec counters with decode/draw ms, the video decoders
MediaCodecList lists (`listed`), and each live
codec's output: a view size, or `untracked` when the player moved it to its own placeholder surface, i.e. it has no
view to draw to; once a video codec has been configured, a laid-out view still with neither after 3 s gets one stderr
line, once per view, from the daemon thread `apksim-video-watch`), `webrtclog [info|verbose]`,
`selftest [file]` (native scaler, colour order; with a `.h264`/`.h265` file MediaCodec onto a Surface, with an ADTS
`.aac` or `.mp3` file MediaCodec into AudioTrack, checking the sound took real time and that releasing a track while
another thread is blocked writing to it returns the write (`ShadowSimAudioTrack` frees the stream only once no native
call on it is in progress: before, the writer read the freed stream); `scripts/make-media.sh` writes 2 s
clips to `work/media`), `nodes` (accessibility tree: text, hints,
fields, clickables with bounds, of the windows accessibility reports, so not what a dialog covers; `nodes all`: every
window; `tap-text` looks there too), `logcat on|off` (app's android.util.Log to stderr; `APKSIM_LOGCAT=1` at launch).
ELF natives whose stack arguments differ between Apple's and AAPCS64's conventions (more than 8 integer or 8 FP
arguments) are bound through trampolines in `jnibridge.c`; without them they read garbage and crashed. Variadic libc
functions an APK imports need a `THUNK` in `bionic.c` (AAPCS va_list) or they fall through to libSystem, which reads
the arguments the Apple way (`syslog` then crashed in `strlen`). `scripts/so-imports.py APK` lists the imports;
check new variadic ones against `bionic.c`. Condition variables keep the clock `pthread_condattr_setclock` gave them
(`CondShell`): Apple's `pthread_cond_timedwait` reads deadlines as wall-clock time, so a monotonic deadline becomes a
relative wait. It used to return at once, and two of WebRTC's threads spun a core each for as long as an app with
libjingle ran. `jnibridge.c`'s `fill_args` parks a native thread that calls into Java once the VM is exiting (JVMTI
then gives no signature; reading it crashed short test runs' exits while WebRTC's threads were starting). `syscall()` (`s_syscall`) takes Linux arm64's numbers: gettid, getpid, getrandom,
futex WAIT/WAKE (on `os_sync_wait_on_address`), the PI locks (native.md "Futexes that know their owner") and the rest of `rawsyscalls.c`'s table; what that lacks is ENOSYS. libc++abi's guard for function-local
statics needs the first two: with gettid -1 on every thread, two threads meeting at one static aborted an app now
and then at WebRTC start ("__cxa_guard_acquire detected recursive initialization", which it logged via syslog).
libjnigraphics (`native/jnigraphics.c`, the same file in the Linux build; `NativeBitmaps` for the Java side):
`AndroidBitmap_getInfo`, `lockPixels`, `unlockPixels`, `getDataSpace`, `compress`, and `getHardwareBuffer` (always
BAD_PARAMETER: no hardware bitmaps). They were unresolved stubs, so Fresco's postprocessed images (`nativeCopyBitmap`
locks two bitmaps) never loaded. Robolectric gives no pixel address, so the first lock of a Bitmap copies its pixels
(`copyPixelsToBuffer`) into memory of ours, ARGB_8888 turned from the Mac's BGRA into Android's RGBA; locks nest and
are shared across threads (one copy per Bitmap); the last unlock turns it back and, if it changed, copies it in
(`copyPixelsFromBuffer`, which bumps the generation ID GpuBitmaps keys its copies by). Java writes made while native
code holds a lock are not seen by it. Checked by `NativeBitmapTest` in the suite with `testapks/bitmap-fixture` (an NDK
library, built by its `build.sh` into the test app's `jniLibs` for arm64-v8a and x86_64; the `.so` files are committed).
Recorded HLS clips (4K H.264 at 20-25 fps plus 8 kHz AAC, checked 2026-11-03) play at their frame rate, in step
with the audio clock, and seek. Drops with sound on (0-7%) came from the stream: its audio timestamps jump ~240 ms at
segment joins (logcat: "Unexpected audio track timestamp discontinuity") and Media3 moves its clock to match.
Apps that sign in on every cold start can be signed in by apksim itself (`Autofill.java`): it reads
`work/autofill/<package>.properties` (mode 600, written by the owner), finds fields by their label/placeholder in
the accessibility tree, fills them, checks they stuck, presses `submit`, and logs field names only; the `autofill` command answers
where it is (`waiting`, `filling`, `done: filled A, B; pressed X`, `gave up: ...`, `disarmed`, `idle: ...`, or none
saved / `--no-autofill`), `autofill off` stops it looking if nothing is typed yet, and `autofill on` has it look again
for 10 s (nothing else re-arms it: a `restart` alone does not). `crawl.py --autofill` sees each start's sign-in through
before reading a screen, disarms it, stops the walk (exit 2) when a filled form's password field stays, and refuses
anything that records the network, as recordings keep request bodies (docs/crawl.md "Signed-in walks"; the test app's
`apksim://login`, `tester` / `apksim-test`, `LoginActivity`, checked by `crawl-check.py`); without it the crawler passes
`--no-autofill`. `autofill fill FIELDS` hands it a sign-in instead of the file (`Autofill.given`; FIELDS URL-encoded as a
form is, `Label=value&...&submit=Button`, so a value keeps its spaces), looked for for 10 s as `autofill on` does, also
under `--no-autofill`, which keeps only the owner's file out: serve and beam tabs may send it (a dashboard's saved
accounts), and the instance logs its length, not its text (`serve-check.py` signs `apksim://login` in from a tab). Never read,
print or edit the owner's file, and never type the owner's password: if it is missing, ask the owner.

## Audio devices
`AudioDevices` and `SystemBroadcasts.ShadowSimAudioManager`, in test runs and running instances. `getDevices` lists a
built-in speaker and, on a phone or foldable, an earpiece; no input, as there is no microphone (`android.hardware.microphone`
is false). Output is 48000 Hz, 512 frames at a time (CoreAudio's default I/O buffer): PROPERTY_OUTPUT_SAMPLE_RATE and
PROPERTY_OUTPUT_FRAMES_PER_BUFFER, which were null, and `AudioTrack.getNativeOutputSampleRate`, which was 0. A call goes
to the earpiece (the speaker without one) until the app chooses: `setCommunicationDevice(speaker)` and
`setSpeakerphoneOn(true)` are one choice, as in AudioDeviceBroker, and OnCommunicationDeviceChangedListener hears it; `setSpeakerphoneOn(false)` ends the speaker's
choice only, and a headset chosen stays (AudioDeviceBroker, read, not run on a device with one). The
choice is kept per AudioManager (per context), speakerphone for all. Alarm and voice-call volume stop at 1. Robolectric's
setters win, an empty list too. `AudioDevicesTest` (three of its tests pass on the emulator too). `registerAudioDeviceCallback` posts the devices there are
to its handler (the main thread's without one), as a device; Robolectric called back from inside it. Not done: the route does not change what is heard,
`AudioTrack.getRoutedDevice`, devices coming and going (Bluetooth, a headset); those a test
adds through Robolectric's shadow are still told from inside its call, not on the handler.

Microphone probe (issue 1013): `AudioRecordProbeTest` in the test app records today's no-input baseline
(`FEATURE_MICROPHONE` is false, `GET_DEVICES_INPUTS` is empty, `AudioRecord` falls through to Robolectric's
`ShadowAudioRecord` where `DEFAULT_SOURCE` returns the requested length without writing the buffer, and unshadowed
`native_setup`/`native_get_buffer_size_in_frames` leave `bufferSizeInFrames == 0` and do not check `RECORD_AUDIO`)
and holds an opt-in `-e mic synthetic` acceptance gate with a deterministic mono 16-bit PCM pattern. Smallest missing
input hook: an opt-in flag declaring `FEATURE_MICROPHONE` and a `TYPE_BUILTIN_MIC` in `AudioDevices`, plus a
`ShadowSimAudioRecord extends ShadowAudioRecord` that checks `RECORD_AUDIO` in `native_setup`, reports
`native_get_buffer_size_in_frames`, and wires a synthetic `ShadowAudioRecord.AudioRecordSource` via
`ShadowAudioRecord.setSourceProvider(...)`.

## Camera
`--camera fake` (`Cameras`, issue 219; `fake=IMAGE` for a still image, resolved like any path) declares
android.hardware.camera, camera.any and camera.front and lists two cameras in CameraManager, as an emulator: "0" back
(sensor 90) and "1" front (270), LIMITED, in YUV_420_888, JPEG and PRIVATE at 30 fps: 1920x1080, 1440x1080, 1280x720,
1024x768, 960x720 and 640x480 (`FakeCamera.sizes`; 16:9 alone made a CameraX bind that requires a 4:3 size with
FALLBACK_RULE_NONE throw before any openCamera, which an app may retry for ever: issue 414), or exactly the sizes
`--camera-sizes WxH[,WxH...]` names (`-Dapksim.cameraSizes`, warm launches too; the sensor array is their bounding box).
A preview Surface's pictures have its buffer size when the camera lists it (a TextureView's setDefaultBufferSize, kept by
`video.ShadowSimSurfaceTexture`; a SurfaceView's fixed or own size: CameraX's PreviewView lays it out at the resolution),
else 1280x720. `camera` lists the sizes. CameraX counts a size larger than the display (1440x1080 on the phone's
822x1782) as a RECORD stream, so two such use cases are no LIMITED combination, as on a device with that display. A front
camera alone with android.hardware.camera declared (it means a back camera) made CameraX refuse to start ("Expected
camera missing from device"). `ShadowSimCameraManager`: openCamera throws SecurityException without CAMERA (Robolectric
opened it anyway). A camera a test leaves open is free in the next one, and the availability callbacks still registered
hear so, as CameraX's one for the process waits for it (SimRunner's reset: Robolectric runs only its own shadows'
`@Resetter`s, `CameraLeftOpenTest`). Robolectric's CameraDevice opens and configures sessions but never produces a frame, so
`ShadowSimCameraCaptureSession` hands capture, burst and repeating requests (Handler or Executor), stopRepeating,
abortCaptures and close to `FakeCamera`, which runs them on its own thread (`apksim-camera`) at 30 fps, as a device
does: each frame takes the next single capture, else the repeating request; draws the `Scene` (colour bars, a white bar
sweeping across every 2 s, frame number and time, a black triangle at the top; or the still image; or black for
`camera off`) into each target Surface; and calls onCaptureStarted and onCaptureCompleted with a TotalCaptureResult
(SENSOR_TIMESTAMP, 3A converged, the request's modes echoed) on the callback's handler or executor, then
onCaptureSequenceCompleted/Aborted as sequences end. Timestamps are SystemClock.elapsedRealtimeNanos, kept strictly
increasing (the simulated clock may stand still in a test run): CameraX pairs Images with results by timestamp.
Targets: an ImageReader's Surface (Robolectric's native Surface shadow names its reader) gets an Image from
`ShadowSimImageReader` (a subclass of Robolectric's native ImageReader shadow; readers fed by neither the camera nor the software
Canvas fallback, including HWUI's, stay on Robolectric's native path): YUV_420_888 as a device's NV21-backed planes (Y, then U and V views of one interleaved
buffer, pixel stride 2, direct ByteBuffers for native readers), JPEG, RGBA_8888, or PRIVATE without planes, under the
reader's maxImages (a frame with no free buffer is dropped, as the camera stalls on a device). A TextureView's or
SurfaceView's Surface gets a picture through `VideoSurfaces`, as video does, and an encoder's (`InputSurface`) one of its own size, timed on `System.nanoTime`'s clock ("Encoders"; `OutputConfiguration.setTimestampBase` is not read). Orientation follows the device: an
ImageReader's buffer is the scene turned so that the rotation apps compute ((sensor + display) mod 360 front, (sensor -
display) back) makes it upright; a TextureView shows the buffer as the camera's transform turns it (mirrored for the
front camera) and CameraX's PreviewView corrects for the display with the view's transform, which `ShadowSimTextureView`
now applies; a SurfaceView's buffer is composited with the display's rotation, so it shows the scene upright.

Two framework gaps this needed: a Surface made from a SurfaceTexture had no native object, so `isValid()` was false and
CameraX's SurfaceRequest refused the preview ("invalid surface"): `video.ShadowSimSurface` gives it a negative handle that
no native code sees (every native Surface method answers for it), and answers for SurfaceNatives' JNI methods Robolectric's
runtime lacks (isValid, release threw UnsatisfiedLinkError for an ImageReader's Surface). And `ShadowSimSurfaceView`'s
holder honours setFixedSize in surfaceChanged (PreviewView waits there for the camera's resolution).
When a SurfaceView's callbacks are told (running instances; issue 1079): from an OnPreDrawListener, as SurfaceView's own,
so in the traversal, after the layout, before the draw and before any message the frame posted. They were told in `draw()`
and by the message `addCallback` posts: once windows were recorded in their traversals, both told a callback added
before the view was attached, and an app whose surfaceCreated starts its thread crashed. `tell` keeps what each callback has
heard: surfaceCreated once for a surface, surfaceChanged once for a size, whether it was added before the view was
attached, later (then from a posted message, never inside `addCallback`; a device never tells it), inside another's
surfaceCreated, or twice. A view first laid out in the window's draw gets its surface in the next traversal. Hidden views get
none until they are shown. Not done: a device destroys the surface of a hidden view or a stopped activity's window, and here it stays until the
view leaves its window; a callback removed before that or while hidden, and added again, hears of it again, as it would there.
`replaced-class-check.sh` (SurfaceActivity). A TextureView's listener is told in `draw()`, as on a device.
`camera pattern|image PATH|off` and Features > Camera (Image File... opens the file panel) switch the source; `camera`
alone reports it. In test runs it is reachable through `executeShellCommand("apksim camera ...")` until the next setup.
serve accepts `--camera off|fake` as an app option and `camera pattern|off` from a tab. Not done: the Mac's webcam, a
looping video file, CameraX VideoCapture, reprocessing, the flight
recorder (no frames recorded). `CameraTest` (`-e camera fake|off` with `--camera fake|off`; CI runs both) covers
detection, the permission, Camera2 into an ImageReader (layout, changing frames, orientation, results), a recorder's and an encoder's Surface, and CameraX's
Preview and ImageAnalysis on `apksim://camera`.

## Per-instance costs (frame rate, video, audio, animations)
Launch options for what a journey may not need, each per instance and accepted by a warm launch (`Features.java`,
read again as a standby takes the launch, before the app's Application exists; else at first use). docs/parallel.md
has the measurements.
- `--max-fps N` (1-120) and `maxfps N` at run time: at most N frames a second, not 120 Hz or the display's vsync.
  The clock still follows real time and input and commands go out every 8 ms: the Choreographer's frame delay is the
  cap's interval (`Host.applyFrameDelay`; the first frame comes at once). Moving the clock only to an N Hz grid's
  lines put a tap's DOWN and UP a second apart at 1 fps, and ran a long-press timeout between them. Animations keep
  their speed in fewer frames. A video reaches the screen at most N times a second too (`apksim://video` at
  `--max-fps 10`: 10.1 screen frames a second), but every picture is still decoded and converted (59.9 a second for
  its 60 fps clip): `--video blank` saves that. The biggest lever for many headless instances: the test app's Shader
  tab, which never stops animating, costs ~0.7 of a core at 120 fps, ~0.4 at 60, ~0.2 at 30. The display's refresh
  rate the app sees is unchanged.
- `--video on|blank|off`: `blank` keeps the H.264/HEVC decoders listed and a player plays at its pace, but nothing is
  decoded or drawn (each input gives an empty output with its timestamp, in presentation order as before) and
  libwebrtc's frames are dropped before conversion (one an app asks for with addFrameListener is converted for it,
  not drawn); the TextureView stays empty. A MediaCodec takes the mode it is configured in, so `video blank`/`video on` at run time
  apply to the next codec (and libwebrtc's next frame). `off`: the decoders are not listed, as on a device without
  them (ExoPlayer then plays the clip's audio alone); launch only, since players cache the codec list. Test runs never
  list them anyway. On Linux the same switches apply to the libavcodec decoders.
- `--audio on|mute|off`: mute decodes and keeps the timing, silent; off lists no AAC/MP3 decoders and leaves
  AudioTrack to Robolectric (a launch with it cold never loads the CoreAudio library).
- `--anim-scale N`: the animator duration scale from the start (0: animations jump to their end), in running
  instances before the first activity and in test runs at each test's setup, since Robolectric resets it
  (`AnimScaleOptionTest`, CI runs it with `-e animScale 0`). Changes what a test sees: one that waits on an
  animation's middle fails, as on a device with animations off.
- `--gles on|off`: a real GLES (on in test runs by default; off falls back to Robolectric's stand-ins).
Not switchable, because unused features cost nothing: GLES loads at its first call, codecs and CoreAudio only when
the app opens one, WebRTC only in APKs that have it, network hooks one static read.

## Code notes
- `AudioFx`: `android.media.audiofx.Visualizer` (issue 514): Robolectric leaves its natives unshadowed, so `getCaptureSizeRange()` answered null and `getMaxCaptureRate()` 0, and an app sizing its capture from them died on the first play. They answer as AOSP's (128..1024, 20000 mHz, 44.1 kHz); a visualizer's setters return SUCCESS and only the capture size reads back (enabled and the modes read as defaults); it gets no data, and a size change while enabled is not refused. `VisualizerTest`.
- `video/VirtualOut`: see `AudioTap` below. In the Linux image MediaCodec's AAC and MP3 decoders and AAC encoder are libavcodec's and its Opus decoder libopus's (`native/linux/avaudio_linux.c` → `libsimaudio.so`, the codec half of `SimAudio`; `SimAudio.decodersAvailable()` vs `available()`, which is output and Mac only; `AUDIO_DECODERS` and `AUDIO_ENCODERS` build args; checked in the Dockerfile by `avaudio_check.c`: docs/linux-docker.md "Audio", issue 548).
- `video/AudioTap` (`audiowatch`, issue 532): the app's AudioTrack output as 16-bit PCM `u PRESENTED_US TRACK RATE
  CHANNELS BASE64` lines for a serve tab that asked (`/ws?audio=stream`, `Session.watchAudio`; docs/serve.md "Sound";
  `scripts/audio-tap-check.py`, `serve-audio-check.py`), or Opus packets, `o ...` lines, for a listener that sent
  `audiowatch opus` (`OpusTap`, `OpusEncoder`, `Resampler`: serve-and-beam.md "Opus"). On the Linux image the tracks run on `video/VirtualOut`, a clock with no sound device (issue 545): the head moves at the track's rate from `play()`, writes take what fits the buffer and a blocking one waits for room, so the tap and a player's pacing see the Mac's timing; running instances only (test runs and `--audio off` keep Robolectric's); `-Dapksim.virtualAudio=true` uses it on a Mac; `scripts/check-virtual-out.sh` (CI). The image's AAC/MP3 decoders are libavcodec's (issue 548), so a player's compressed audio reaches the tap too.
- `Cameras`, `camera/` (`FakeCamera`, `Scene`, `ShadowSimCameraCaptureSession`, `ShadowSimImageReader`,
  `ShadowSimCameraManager`): the simulated cameras (`--camera fake`, see "Camera").
