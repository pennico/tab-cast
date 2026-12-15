// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_avenc.h"

#include <AudioToolbox/AudioToolbox.h>
#include <VideoToolbox/VideoToolbox.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// ---------------------------------------------------------------------------------------------- video

struct cc_venc {
    VTCompressionSessionRef s;
    cc_venc_out out;
    void *ctx;
    int fps;
    uint8_t *buf;
    size_t cap;
    char desc[128];
};

static int grow(uint8_t **buf, size_t *cap, size_t need) {
    if (need <= *cap) return 0;
    size_t c = *cap ? *cap : 65536;
    while (c < need) c *= 2;
    uint8_t *n = realloc(*buf, c);
    if (!n) return -1;
    *buf = n;
    *cap = c;
    return 0;
}

static void on_encoded(void *ref, void *frame_ref, OSStatus status, VTEncodeInfoFlags flags, CMSampleBufferRef sb) {
    (void)frame_ref;
    cc_venc *v = ref;
    if (status != noErr || !sb || (flags & kVTEncodeInfo_FrameDropped)) return;
    int key = 1;
    CFArrayRef att = CMSampleBufferGetSampleAttachmentsArray(sb, false);
    if (att && CFArrayGetCount(att) > 0)
        key = !CFDictionaryContainsKey(CFArrayGetValueAtIndex(att, 0), kCMSampleAttachmentKey_NotSync);
    static const uint8_t sc[4] = { 0, 0, 0, 1 };
    size_t n = 0;
    if (key) {
        CMFormatDescriptionRef fd = CMSampleBufferGetFormatDescription(sb);
        size_t count = 0;
        if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fd, 0, NULL, NULL, &count, NULL) == noErr) {
            for (size_t i = 0; i < count; i++) {
                const uint8_t *p = NULL;
                size_t l = 0;
                if (CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fd, i, &p, &l, NULL, NULL) != noErr) continue;
                if (grow(&v->buf, &v->cap, n + 4 + l) < 0) return;
                memcpy(v->buf + n, sc, 4);
                memcpy(v->buf + n + 4, p, l);
                n += 4 + l;
            }
        }
    }
    CMBlockBufferRef bb = CMSampleBufferGetDataBuffer(sb);
    size_t total = 0;
    char *data = NULL;
    if (!bb || CMBlockBufferGetDataPointer(bb, 0, NULL, &total, &data) != noErr) return;
    for (size_t off = 0; off + 4 <= total;) {  // AVCC lengths -> Annex-B start codes
        uint32_t l = (uint32_t)(uint8_t)data[off] << 24 | (uint32_t)(uint8_t)data[off + 1] << 16 |
                     (uint32_t)(uint8_t)data[off + 2] << 8 | (uint8_t)data[off + 3];
        off += 4;
        if (l > total - off) break;
        if (grow(&v->buf, &v->cap, n + 4 + l) < 0) return;
        memcpy(v->buf + n, sc, 4);
        memcpy(v->buf + n + 4, data + off, l);
        n += 4 + l;
        off += l;
    }
    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sb);
    uint64_t us = (uint64_t)CMTimeConvertScale(pts, 1000000, kCMTimeRoundingMethod_Default).value;
    v->out(v->ctx, v->buf, n, key, us);
}

static void setnum(VTCompressionSessionRef s, CFStringRef key, int v) {
    CFNumberRef n = CFNumberCreate(NULL, kCFNumberIntType, &v);
    VTSessionSetProperty(s, key, n);
    CFRelease(n);
}

cc_venc *cc_venc_new(const char *codec, int width, int height, int fps, int bitrate, cc_venc_out out, void *ctx,
                     char *err, size_t errlen) {
    if (!codec || strcmp(codec, "h264") != 0) {
        snprintf(err, errlen, "video codec %s: only h264 is built in", codec ? codec : "?");
        return NULL;
    }
    cc_venc *v = calloc(1, sizeof *v);
    if (!v) return NULL;
    v->out = out;
    v->ctx = ctx;
    v->fps = fps;
    for (int low_latency = 1; low_latency >= 0 && !v->s; low_latency--) {
        CFMutableDictionaryRef spec = CFDictionaryCreateMutable(NULL, 0, &kCFTypeDictionaryKeyCallBacks,
                                                                &kCFTypeDictionaryValueCallBacks);
        CFDictionarySetValue(spec, kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder, kCFBooleanTrue);
        if (low_latency) CFDictionarySetValue(spec, kVTVideoEncoderSpecification_EnableLowLatencyRateControl, kCFBooleanTrue);
        if (VTCompressionSessionCreate(NULL, width, height, kCMVideoCodecType_H264, spec, NULL, NULL, on_encoded, v,
                                       &v->s) != noErr)
            v->s = NULL;
        else
            snprintf(v->desc, sizeof v->desc, "VideoToolbox H.264 (hardware%s)", low_latency ? ", low-latency rate control" : "");
        CFRelease(spec);
    }
    if (!v->s) {
        snprintf(err, errlen, "no hardware H.264 encoder");
        free(v);
        return NULL;
    }
    VTSessionSetProperty(v->s, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue);
    VTSessionSetProperty(v->s, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
    VTSessionSetProperty(v->s, kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel);
    setnum(v->s, kVTCompressionPropertyKey_MaxKeyFrameInterval, fps * 60);  // key frames come on request
    setnum(v->s, kVTCompressionPropertyKey_ExpectedFrameRate, fps);
    cc_venc_set_bitrate(v, bitrate);
    VTCompressionSessionPrepareToEncodeFrames(v->s);
    return v;
}

void cc_venc_set_bitrate(cc_venc *v, int bitrate) {
    setnum(v->s, kVTCompressionPropertyKey_AverageBitRate, bitrate);
    // At most 1.5x the average over any second, so a key frame does not flood the Wi-Fi.
    int bytes = bitrate / 8 * 3 / 2, secs = 1;
    CFNumberRef a = CFNumberCreate(NULL, kCFNumberIntType, &bytes), b = CFNumberCreate(NULL, kCFNumberIntType, &secs);
    const void *vals[2] = { a, b };
    CFArrayRef lim = CFArrayCreate(NULL, vals, 2, &kCFTypeArrayCallBacks);
    VTSessionSetProperty(v->s, kVTCompressionPropertyKey_DataRateLimits, lim);
    CFRelease(lim);
    CFRelease(a);
    CFRelease(b);
}

int cc_venc_encode(cc_venc *v, CVPixelBufferRef px, uint64_t capture_us, int force_key) {
    CFDictionaryRef props = NULL;
    if (force_key) {
        const void *k[1] = { kVTEncodeFrameOptionKey_ForceKeyFrame }, *val[1] = { kCFBooleanTrue };
        props = CFDictionaryCreate(NULL, k, val, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    }
    OSStatus r = VTCompressionSessionEncodeFrame(v->s, px, CMTimeMake((int64_t)capture_us, 1000000), kCMTimeInvalid,
                                                 props, NULL, NULL);
    if (props) CFRelease(props);
    return r == noErr ? 0 : -1;
}

const char *cc_venc_describe(cc_venc *v) { return v->desc; }

void cc_venc_free(cc_venc *v) {
    if (!v) return;
    VTCompressionSessionCompleteFrames(v->s, kCMTimeInvalid);
    VTCompressionSessionInvalidate(v->s);
    CFRelease(v->s);
    free(v->buf);
    free(v);
}

// ---------------------------------------------------------------------------------------------- audio

#define AQ 128

struct cc_aenc {
    AudioConverterRef conv;
    cc_aenc_out out;
    void *ctx;
    int rate, ch, fpp;
    int16_t *fifo;
    int fifo_frames, fifo_cap;
    uint64_t fifo_first_us;
    uint64_t q_us[AQ], q_idx[AQ];  // packets fed but not out yet
    int qh, qn;
    uint64_t fed;                  // samples fed to the converter
    const int16_t *feed;
    int feed_frames;
    uint8_t obuf[8192];
};

static OSStatus feed_proc(AudioConverterRef c, UInt32 *packets, AudioBufferList *io,
                          AudioStreamPacketDescription **desc, void *ud) {
    (void)c;
    cc_aenc *a = ud;
    if (desc) *desc = NULL;
    if (a->feed_frames <= 0) {
        *packets = 0;
        return 1;  // nothing more now
    }
    UInt32 n = *packets < (UInt32)a->feed_frames ? *packets : (UInt32)a->feed_frames;
    io->mNumberBuffers = 1;
    io->mBuffers[0].mData = (void *)a->feed;
    io->mBuffers[0].mDataByteSize = n * (UInt32)a->ch * 2;
    io->mBuffers[0].mNumberChannels = (UInt32)a->ch;
    a->feed += n * (UInt32)a->ch;
    a->feed_frames -= (int)n;
    *packets = n;
    return noErr;
}

cc_aenc *cc_aenc_new(const char *codec, int rate, int channels, int bitrate, cc_aenc_out out, void *ctx, char *err,
                     size_t errlen) {
    int opus = codec && strcmp(codec, "opus") == 0, aac = codec && strcmp(codec, "aac") == 0;
    if (!opus && !aac) {
        snprintf(err, errlen, "sound codec %s: opus or aac", codec ? codec : "?");
        return NULL;
    }
    cc_aenc *a = calloc(1, sizeof *a);
    if (!a) return NULL;
    a->out = out;
    a->ctx = ctx;
    a->rate = rate;
    a->ch = channels;
    a->fpp = opus ? rate / 100 : 1024;
    AudioStreamBasicDescription in = { 0 }, o = { 0 };
    in.mSampleRate = rate;
    in.mFormatID = kAudioFormatLinearPCM;
    in.mFormatFlags = kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked;
    in.mChannelsPerFrame = (UInt32)channels;
    in.mBitsPerChannel = 16;
    in.mBytesPerFrame = in.mBytesPerPacket = (UInt32)channels * 2;
    in.mFramesPerPacket = 1;
    o.mSampleRate = rate;
    o.mFormatID = opus ? kAudioFormatOpus : kAudioFormatMPEG4AAC;
    if (aac) o.mFormatFlags = kMPEG4Object_AAC_LC;
    o.mChannelsPerFrame = (UInt32)channels;
    o.mFramesPerPacket = (UInt32)a->fpp;
    OSStatus r = AudioConverterNew(&in, &o, &a->conv);
    if (r != noErr) {
        snprintf(err, errlen, "no %s encoder (AudioToolbox %d)", codec, (int)r);
        free(a);
        return NULL;
    }
    UInt32 br = (UInt32)bitrate;
    AudioConverterSetProperty(a->conv, kAudioConverterEncodeBitRate, sizeof br, &br);
    a->fifo_cap = a->fpp * 64;
    a->fifo = malloc(sizeof(int16_t) * (size_t)a->fifo_cap * (size_t)channels);
    if (!a->fifo) { AudioConverterDispose(a->conv); free(a); return NULL; }
    return a;
}

int cc_aenc_frames_per_packet(cc_aenc *a) { return a->fpp; }

static void encode_one(cc_aenc *a) {
    if (a->qn < AQ) {
        int t = (a->qh + a->qn) % AQ;
        a->q_us[t] = a->fifo_first_us;
        a->q_idx[t] = a->fed;
        a->qn++;
    }
    a->feed = a->fifo;
    a->feed_frames = a->fpp;
    for (;;) {
        UInt32 packets = 1;
        AudioStreamPacketDescription pd = { 0 };
        AudioBufferList abl = { 1, { { (UInt32)a->ch, sizeof a->obuf, a->obuf } } };
        OSStatus r = AudioConverterFillComplexBuffer(a->conv, feed_proc, a, &packets, &abl, &pd);
        if (packets == 0 || (r != noErr && r != 1)) break;
        size_t len = pd.mDataByteSize ? pd.mDataByteSize : abl.mBuffers[0].mDataByteSize;
        if (a->qn > 0) {
            uint64_t us = a->q_us[a->qh], idx = a->q_idx[a->qh];
            a->qh = (a->qh + 1) % AQ;
            a->qn--;
            a->out(a->ctx, a->obuf + pd.mStartOffset, len, us, idx);
        }
        if (a->feed_frames <= 0 && r == 1) break;
    }
    a->fed += (uint64_t)a->fpp;
    memmove(a->fifo, a->fifo + a->fpp * a->ch, sizeof(int16_t) * (size_t)(a->fifo_frames - a->fpp) * (size_t)a->ch);
    a->fifo_frames -= a->fpp;
    a->fifo_first_us += (uint64_t)a->fpp * 1000000ULL / (uint64_t)a->rate;
}

int cc_aenc_push(cc_aenc *a, const int16_t *pcm, int frames, uint64_t capture_us) {
    while (frames > 0) {
        if (a->fifo_frames == 0) a->fifo_first_us = capture_us;
        int room = a->fifo_cap - a->fifo_frames;
        int n = frames < room ? frames : room;
        memcpy(a->fifo + a->fifo_frames * a->ch, pcm, sizeof(int16_t) * (size_t)n * (size_t)a->ch);
        a->fifo_frames += n;
        pcm += n * a->ch;
        frames -= n;
        capture_us += (uint64_t)n * 1000000ULL / (uint64_t)a->rate;
        while (a->fifo_frames >= a->fpp) encode_one(a);
    }
    return 0;
}

void cc_aenc_free(cc_aenc *a) {
    if (!a) return;
    AudioConverterDispose(a->conv);
    free(a->fifo);
    free(a);
}
