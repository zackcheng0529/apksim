// H.264 encoding of the screen for `apksim serve`'s video stream (dev.apksim.video.H264Encoder), on VideoToolbox. Input
// is a presented frame's BGRA pixels; output one access unit in Annex B (start codes), with the SPS and PPS in front of
// every keyframe, as WebCodecs takes H.264 without a description. Low latency: real time, no frame reordering, and
// each frame waited for before the call returns. And MediaCodec's encoder (SimEncoder): YUV frames an app wrote into
// its input buffers, at the profile, bit rate and colours it asked for, every one of them encoded.
#import <CoreMedia/CoreMedia.h>
#import <VideoToolbox/VideoToolbox.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>

// A low-latency session opened here and then failed its first frame: no more of them in this process.
static _Atomic int lowLatencyFails;

typedef struct {
  VTCompressionSessionRef session;
  int w, h, kbps;
  int lowLatency;  // the session is the low-latency encoder's
  int delivered;   // it has given a frame
  uint8_t *out;  // [0] keyframe flag, then Annex B
  size_t outLen, outCap;
  int ok;
  // MediaCodec's encoder only
  int media;
  CVPixelBufferRef frame;  // the one being encoded: 4:2:0 from an input buffer, or BGRA from an input Surface
  int fullRange, constant;
} Encoder;

// Returns 0 when the buffer could not grow (the old one is kept, unchanged).
static int append(Encoder *e, const void *p, size_t n) {
  if (e->outLen + n > e->outCap) {
    size_t cap = e->outCap ? e->outCap : 1 << 16;
    while (cap < e->outLen + n) cap *= 2;
    uint8_t *grown = realloc(e->out, cap);
    if (!grown) return 0;
    e->out = grown;
    e->outCap = cap;
  }
  memcpy(e->out + e->outLen, p, n);
  e->outLen += n;
  return 1;
}

static const uint8_t START[4] = {0, 0, 0, 1};

static void onEncoded(void *ref, void *frameRef, OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sample) {
  Encoder *e = ref;
  if (status != noErr || !sample || !CMSampleBufferDataIsReady(sample)) return;
  int key = 1;
  CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, false);
  if (attachments && CFArrayGetCount(attachments) > 0) {
    CFDictionaryRef a = CFArrayGetValueAtIndex(attachments, 0);
    key = !CFDictionaryContainsKey(a, kCMSampleAttachmentKey_NotSync);
  }
  // Any append that cannot grow the buffer leaves e->ok 0: nativeEncode then returns null (a failed encode).
  e->outLen = 0;
  uint8_t flag = key;
  if (!append(e, &flag, 1)) return;
  if (key) {
    CMFormatDescriptionRef format = CMSampleBufferGetFormatDescription(sample);
    size_t count = 0;
    CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, 0, NULL, NULL, &count, NULL);
    for (size_t i = 0; i < count; i++) {
      const uint8_t *set;
      size_t len;
      if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, i, &set, &len, NULL, NULL) != noErr) continue;
      if (!append(e, START, 4) || !append(e, set, len)) return;
    }
  }
  CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
  size_t total = 0;
  char *data = NULL;
  if (CMBlockBufferGetDataPointer(block, 0, NULL, &total, &data) != noErr) return;
  // AVCC: each NAL unit after a 4-byte big-endian length.
  for (size_t at = 0; at + 4 <= total;) {
    uint32_t len = ((uint8_t)data[at] << 24) | ((uint8_t)data[at + 1] << 16) | ((uint8_t)data[at + 2] << 8) | (uint8_t)data[at + 3];
    at += 4;
    if (len > total - at) break;
    if (!append(e, START, 4) || !append(e, data + at, len)) return;
    at += len;
  }
  e->ok = 1;
}

static void setInt(VTCompressionSessionRef s, CFStringRef key, int v) {
  CFNumberRef n = CFNumberCreate(NULL, kCFNumberIntType, &v);
  VTSessionSetProperty(s, key, n);
  CFRelease(n);
}

JNIEXPORT jboolean JNICALL Java_dev_apksim_video_H264Encoder_nativeAvailable(JNIEnv *env, jclass c) {
  return JNI_TRUE;
}

// Opens e->session, the low-latency encoder's or the ordinary one, both set up the same way.
static OSStatus openSession(Encoder *e, int lowLatency) {
  // Low-latency rate control: no frame reordering, and frames come out as they go in.
  CFDictionaryRef spec = NULL;
  if (lowLatency) {
    const void *specKeys[] = {kVTVideoEncoderSpecification_EnableLowLatencyRateControl};
    const void *specValues[] = {kCFBooleanTrue};
    spec = CFDictionaryCreate(NULL, specKeys, specValues, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  }
  int fmt = kCVPixelFormatType_32BGRA;
  CFNumberRef fmtNum = CFNumberCreate(NULL, kCFNumberIntType, &fmt);
  const void *pbKeys[] = {kCVPixelBufferPixelFormatTypeKey};
  const void *pbValues[] = {fmtNum};
  CFDictionaryRef pb = CFDictionaryCreate(NULL, pbKeys, pbValues, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  VTCompressionSessionRef session = NULL;
  OSStatus s = VTCompressionSessionCreate(NULL, e->w, e->h, kCMVideoCodecType_H264, spec, pb, NULL, onEncoded, e, &session);
  if (spec) CFRelease(spec);
  CFRelease(pb);
  CFRelease(fmtNum);
  if (s != noErr) return s;
  e->session = session;
  e->lowLatency = lowLatency;
  e->delivered = 0;
  VTSessionSetProperty(session, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue);
  VTSessionSetProperty(session, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
  VTSessionSetProperty(session, kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel);
  setInt(session, kVTCompressionPropertyKey_AverageBitRate, e->kbps * 1000);
  // Keyframes only when asked for (a new viewer, a decoder that lost its place) and at a size change (a new session).
  setInt(session, kVTCompressionPropertyKey_MaxKeyFrameInterval, 0x7fffffff);
  setInt(session, kVTCompressionPropertyKey_ExpectedFrameRate, 60);
  // BT.709, limited range, written into the stream's VUI: the browser converts back with it.
  VTSessionSetProperty(session, kVTCompressionPropertyKey_ColorPrimaries, kCVImageBufferColorPrimaries_ITU_R_709_2);
  VTSessionSetProperty(session, kVTCompressionPropertyKey_TransferFunction, kCVImageBufferTransferFunction_ITU_R_709_2);
  VTSessionSetProperty(session, kVTCompressionPropertyKey_YCbCrMatrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2);
  VTCompressionSessionPrepareToEncodeFrames(session);
  return noErr;
}

static void closeSession(Encoder *e) {
  if (!e->session) return;
  VTCompressionSessionCompleteFrames(e->session, kCMTimeInvalid);
  VTCompressionSessionInvalidate(e->session);
  CFRelease(e->session);
  e->session = NULL;
}

// Encodes buf and waits for it: 1 when the frame came out (it is in e->out).
static int encodeFrame(Encoder *e, CVPixelBufferRef buf, jlong micros, jboolean key) {
  CFDictionaryRef props = NULL;
  if (key) {
    const void *k[] = {kVTEncodeFrameOptionKey_ForceKeyFrame};
    const void *v[] = {kCFBooleanTrue};
    props = CFDictionaryCreate(NULL, k, v, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  }
  e->ok = 0;
  CMTime pts = CMTimeMake(micros, 1000000);
  OSStatus s = VTCompressionSessionEncodeFrame(e->session, buf, pts, kCMTimeInvalid, props, NULL, NULL);
  if (props) CFRelease(props);
  if (s != noErr) return 0;
  VTCompressionSessionCompleteFrames(e->session, pts);
  if (e->ok) e->delivered = 1;
  return e->ok;
}

JNIEXPORT jlong JNICALL Java_dev_apksim_video_H264Encoder_nativeOpen(JNIEnv *env, jclass c, jint w, jint h, jint kbps) {
  Encoder *e = calloc(1, sizeof(Encoder));
  if (!e) return 0;  // H264Encoder.open reports no encoder
  e->w = w;
  e->h = h;
  e->kbps = kbps;
  // Without the low-latency encoder (older macOS, or a size it refuses): the ordinary one.
  if ((lowLatencyFails || openSession(e, 1) != noErr) && openSession(e, 0) != noErr) {
    free(e);
    return 0;
  }
  return (jlong)e;
}

JNIEXPORT jboolean JNICALL Java_dev_apksim_video_H264Encoder_nativeSetBitrate(JNIEnv *env, jclass c, jlong h, jint kbps) {
  Encoder *e = (Encoder *)h;
  if (!e || !e->session || kbps < 100 || kbps > 100000) return JNI_FALSE;
  int bps = kbps * 1000;
  CFNumberRef n = CFNumberCreate(NULL, kCFNumberIntType, &bps);
  if (!n) return JNI_FALSE;
  OSStatus s = VTSessionSetProperty(e->session, e->constant ? kVTCompressionPropertyKey_ConstantBitRate : kVTCompressionPropertyKey_AverageBitRate, n);
  CFRelease(n);
  if (s != noErr) return JNI_FALSE;
  e->kbps = kbps;
  return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_apksim_video_H264Encoder_nativeClose(JNIEnv *env, jclass c, jlong h) {
  Encoder *e = (Encoder *)h;
  if (!e) return;
  closeSession(e);
  if (e->frame) CVPixelBufferRelease(e->frame);
  free(e->out);
  free(e);
}

JNIEXPORT jint JNICALL Java_dev_apksim_video_H264Encoder_nativeYuvProfiles(JNIEnv *env, jclass c) {
  return 1 | 2 | 4 | 8;  // H264Encoder.CONSTRAINED_BASELINE, BASELINE, MAIN, HIGH
}

/**
 * An encoder for 4:2:0 frames: [profile] one of nativeYuvProfiles' bits, [constant] a constant bit rate rather than an
 * average, and what the stream says its colours are, as ISO/IEC 23091-2 (H.273) numbers (0: nothing). Not the low-latency encoder and not
 * RealTime, which drop frames when they are behind: a MediaCodec encoder has all the time it takes.
 */
JNIEXPORT jlong JNICALL Java_dev_apksim_video_H264Encoder_nativeOpenYuv(JNIEnv *env, jclass c, jint w, jint h, jint bps, jint fps,
                                                                        jint profile, jboolean constant, jboolean fullRange,
                                                                        jint primaries, jint transfer, jint matrix) {
  VTCompressionSessionRef session = NULL;
  Encoder *e = calloc(1, sizeof(Encoder));
  if (!e) return 0;
  e->w = w;
  e->h = h;
  e->media = 1;
  e->fullRange = fullRange;
  if (VTCompressionSessionCreate(NULL, w, h, kCMVideoCodecType_H264, NULL, NULL, NULL, onEncoded, e, &session) != noErr) {
    free(e);
    return 0;
  }
  e->session = session;
  VTSessionSetProperty(session, kVTCompressionPropertyKey_RealTime, kCFBooleanFalse);
  VTSessionSetProperty(session, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
  CFStringRef level = profile == 8 ? kVTProfileLevel_H264_High_AutoLevel : profile == 4 ? kVTProfileLevel_H264_Main_AutoLevel
      : profile == 2 ? kVTProfileLevel_H264_Baseline_AutoLevel : kVTProfileLevel_H264_ConstrainedBaseline_AutoLevel;
  OSStatus s = VTSessionSetProperty(session, kVTCompressionPropertyKey_ProfileLevel, level);
  setInt(session, kVTCompressionPropertyKey_MaxKeyFrameInterval, 0x7fffffff);  // key frames only when asked for: SimEncoder counts
  if (fps > 0) setInt(session, kVTCompressionPropertyKey_ExpectedFrameRate, fps);
  CFNumberRef rate = CFNumberCreate(NULL, kCFNumberIntType, &bps);
  if (constant) {
    if (VTSessionSetProperty(session, kVTCompressionPropertyKey_ConstantBitRate, rate) == noErr) e->constant = 1;
  }
  if (!e->constant) VTSessionSetProperty(session, kVTCompressionPropertyKey_AverageBitRate, rate);
  CFRelease(rate);
  CFStringRef p = primaries ? CVColorPrimariesGetStringForIntegerCodePoint(primaries) : NULL;
  CFStringRef t = transfer ? CVTransferFunctionGetStringForIntegerCodePoint(transfer) : NULL;
  CFStringRef m = matrix ? CVYCbCrMatrixGetStringForIntegerCodePoint(matrix) : NULL;
  if (p) VTSessionSetProperty(session, kVTCompressionPropertyKey_ColorPrimaries, p);
  if (t) VTSessionSetProperty(session, kVTCompressionPropertyKey_TransferFunction, t);
  if (m) VTSessionSetProperty(session, kVTCompressionPropertyKey_YCbCrMatrix, m);
  if (s == noErr) s = VTCompressionSessionPrepareToEncodeFrames(session);
  if (s != noErr) {
    closeSession(e);
    free(e);
    return 0;
  }
  return (jlong)e;
}

// MediaCodec's frame, made with the first in [format]: one for them all, as each is encoded before the call returns.
static CVPixelBufferRef mediaFrame(Encoder *e, OSType format) {
  if (e->frame) return e->frame;
  const void *k[] = {kCVPixelBufferIOSurfacePropertiesKey};
  CFDictionaryRef none = CFDictionaryCreate(NULL, NULL, NULL, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  const void *values[] = {none};
  CFDictionaryRef attributes = CFDictionaryCreate(NULL, k, values, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
  CVPixelBufferCreate(NULL, e->w, e->h, format, attributes, &e->frame);
  CFRelease(attributes);
  CFRelease(none);
  return e->frame;
}

/**
 * Encodes one 4:2:0 frame in a direct buffer: luma rows [stride] apart from [y], and chroma from [u] and [v], rows [chromaStride] and samples
 * [step] apart (1: planar, 2: semi-planar). The caller has checked that they are inside the buffer. Returns as nativeEncode.
 */
JNIEXPORT jbyteArray JNICALL Java_dev_apksim_video_H264Encoder_nativeEncodeYuv(JNIEnv *env, jclass c, jlong h, jobject frame, jint y, jint stride,
                                                                               jint u, jint v, jint chromaStride, jint step, jlong micros,
                                                                               jboolean key) {
  Encoder *e = (Encoder *)h;
  const uint8_t *src = (*env)->GetDirectBufferAddress(env, frame);
  if (!e || !e->session || !src) return NULL;
  CVPixelBufferRef buf = mediaFrame(e, e->fullRange ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
  if (!buf) return NULL;
  if (CVPixelBufferLockBaseAddress(buf, 0) != kCVReturnSuccess) return NULL;
  uint8_t *luma = CVPixelBufferGetBaseAddressOfPlane(buf, 0), *chroma = CVPixelBufferGetBaseAddressOfPlane(buf, 1);
  size_t lumaStride = CVPixelBufferGetBytesPerRowOfPlane(buf, 0), chromaRow = CVPixelBufferGetBytesPerRowOfPlane(buf, 1);
  for (int row = 0; row < e->h; row++) memcpy(luma + row * lumaStride, src + y + (size_t)row * stride, (size_t)e->w);
  for (int row = 0; row < e->h / 2; row++) {
    const uint8_t *a = src + u + (size_t)row * chromaStride, *b = src + v + (size_t)row * chromaStride;
    uint8_t *d = chroma + row * chromaRow;
    if (step == 2 && b == a + 1) {
      memcpy(d, a, (size_t)e->w);
      continue;
    }
    for (int x = 0; x < e->w / 2; x++) {
      d[2 * x] = a[x * step];
      d[2 * x + 1] = b[x * step];
    }
  }
  CVPixelBufferUnlockBaseAddress(buf, 0);
  if (!encodeFrame(e, buf, micros, key)) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)e->outLen);
  if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)e->outLen, (const jbyte *)e->out);
  return out;
}

/**
 * Encodes one frame (rows of stride bytes, the encoder's width and height of them; BGRA unless bgra is false) and
 * returns [keyframe flag] + Annex B, or null. Of nativeOpenYuv's encoder too: VideoToolbox makes 4:2:0 of it by the colours that was given.
 */
JNIEXPORT jbyteArray JNICALL Java_dev_apksim_video_H264Encoder_nativeEncode(JNIEnv *env, jclass c, jlong h, jbyteArray pixels,
                                                                            jint stride, jboolean bgra, jlong micros,
                                                                            jboolean key) {
  Encoder *e = (Encoder *)h;
  if (!e->session) return NULL;  // the ordinary session did not open after the low-latency one failed its first frame
  CVPixelBufferRef buf = NULL;
  if (e->media) {
    buf = CVPixelBufferRetain(mediaFrame(e, kCVPixelFormatType_32BGRA));
    if (!buf) return NULL;
  } else {
    CVPixelBufferPoolRef pool = VTCompressionSessionGetPixelBufferPool(e->session);
    if (!pool || CVPixelBufferPoolCreatePixelBuffer(NULL, pool, &buf) != kCVReturnSuccess) return NULL;
  }
  CVPixelBufferLockBaseAddress(buf, 0);
  uint8_t *dst = CVPixelBufferGetBaseAddress(buf);
  size_t dstStride = CVPixelBufferGetBytesPerRow(buf);
  jsize n = (*env)->GetArrayLength(env, pixels);
  if (stride < e->w * 4 || (size_t)n < (size_t)stride * e->h) {
    CVPixelBufferUnlockBaseAddress(buf, 0);
    CVPixelBufferRelease(buf);
    return NULL;
  }
  uint8_t *src = (*env)->GetPrimitiveArrayCritical(env, pixels, NULL);
  if (!src) {  // an exception is pending (out of memory): it reaches Java once this returns
    CVPixelBufferUnlockBaseAddress(buf, 0);
    CVPixelBufferRelease(buf);
    return NULL;
  }
  for (int y = 0; y < e->h; y++) {
    uint8_t *d = dst + y * dstStride;
    const uint8_t *s = src + (size_t)y * stride;
    if (bgra) {
      memcpy(d, s, (size_t)e->w * 4);
    } else {
      for (int x = 0; x < e->w; x++, d += 4, s += 4) {
        d[0] = s[2];
        d[1] = s[1];
        d[2] = s[0];
        d[3] = s[3];
      }
    }
  }
  (*env)->ReleasePrimitiveArrayCritical(env, pixels, src, JNI_ABORT);
  CVPixelBufferUnlockBaseAddress(buf, 0);
  int ok = encodeFrame(e, buf, micros, key);
  // In a macOS VM (seen with macOS 15 and 26 guests on a macOS 26 host) the paravirtualized encoder opens a low-latency
  // session and then fails each frame (-12908); an ordinary session encodes there. So the first frame decides, and
  // is encoded again: the new session's first frame is a keyframe whatever was asked for.
  if (!ok && e->lowLatency && !e->delivered) {
    closeSession(e);
    if (openSession(e, 0) == noErr) {
      ok = encodeFrame(e, buf, micros, 1);
      if (ok) lowLatencyFails = 1;
    }
  }
  CVPixelBufferRelease(buf);
  if (!ok) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)e->outLen);
  if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)e->outLen, (const jbyte *)e->out);
  return out;
}
