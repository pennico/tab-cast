// SPDX-License-Identifier: GPL-3.0-or-later
//
// Encoders for Cast Streaming on Apple systems (macOS and iOS): H.264 with VideoToolbox (hardware, real time, no
// frame reordering, Annex-B output with the parameter sets in front of each key frame) and sound with AudioToolbox
// (Opus, 10 ms packets, or AAC-LC, 1024 samples). VP8 is not offered by VideoToolbox.

#ifndef CC_AVENC_H
#define CC_AVENC_H

#include <CoreVideo/CoreVideo.h>
#include <stddef.h>
#include <stdint.h>

typedef void (*cc_venc_out)(void *ctx, const uint8_t *data, size_t len, int key, uint64_t capture_us);
typedef struct cc_venc cc_venc;

// codec: "h264". bitrate in bit/s. The callback runs on VideoToolbox's thread.
cc_venc *cc_venc_new(const char *codec, int width, int height, int fps, int bitrate, cc_venc_out out, void *ctx,
                     char *err, size_t errlen);
int cc_venc_encode(cc_venc *v, CVPixelBufferRef px, uint64_t capture_us, int force_key);
void cc_venc_set_bitrate(cc_venc *v, int bitrate);
const char *cc_venc_describe(cc_venc *v);
void cc_venc_free(cc_venc *v);

// sample_index: the position of the packet's first sample since the start (for the RTP timestamp).
typedef void (*cc_aenc_out)(void *ctx, const uint8_t *data, size_t len, uint64_t capture_us, uint64_t sample_index);
typedef struct cc_aenc cc_aenc;

// codec: "opus" or "aac". Input is 16-bit interleaved PCM at `rate` with `channels`.
cc_aenc *cc_aenc_new(const char *codec, int rate, int channels, int bitrate, cc_aenc_out out, void *ctx, char *err,
                     size_t errlen);
// capture_us: the capture time of the first frame in pcm. Calls the callback for every finished packet.
int cc_aenc_push(cc_aenc *a, const int16_t *pcm, int frames, uint64_t capture_us);
int cc_aenc_frames_per_packet(cc_aenc *a);
void cc_aenc_free(cc_aenc *a);

#endif
