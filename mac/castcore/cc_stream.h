// SPDX-License-Identifier: GPL-3.0-or-later
//
// Cast Streaming sender (the protocol Chrome's tab and screen mirroring uses): launches the mirroring receiver that is
// built into every Chromecast, negotiates the streams with OFFER/ANSWER on the webrtc channel, then sends encoded
// frames as AES-128-CTR encrypted Cast RTP over UDP. A network thread paces the packets, answers the receiver's
// NACKs with retransmits, sends a Sender Report per stream every 500 ms (lip sync), kickstarts a stalled receiver and
// turns picture-loss reports into key-frame requests for the encoder.
//
// Frames come in already encoded: H.264 in Annex-B with the parameter sets in front of every key frame, VP8 frames
// as the encoder wrote them, Opus/AAC packets one per frame.

#ifndef CC_STREAM_H
#define CC_STREAM_H

#include <stddef.h>
#include <stdint.h>

#include "cc_dev.h"

enum { CS_AUDIO = 0, CS_VIDEO = 1 };

typedef struct {
    const char *audio_codec;   // "opus", "aac", or NULL for no sound
    int audio_rate;            // 48000
    int audio_channels;        // 2
    int audio_bitrate;         // bit/s
    const char *video_codec;   // "h264" or "vp8"
    int width, height, fps;
    int video_max_bitrate;     // bit/s
    int target_delay_ms;       // receiver's playout delay (100-...)
    int android_hack;          // payload types 127 (audio) / 96 (video), as Chrome sends; else 96.. / 100..
    int max_packet;            // UDP payload size; 0 = 1400
} cs_config;

typedef struct {
    long frames, dropped, bytes, packets, retransmits, kickstarts, acked;  // retransmits: asked for by NACK
    int in_flight;             // frames sent and not yet acknowledged
    long played, late, decoded;
    int late_max_ms;
    double late_sum_ms;
    int receiver_delay_ms;     // the playout delay the receiver reports using
    int fraction_lost;         // 0..255 from the last receiver report
    long nacked_packets;
    long drop_full, drop_late, drop_wait;  // why frames were dropped: too many unacknowledged, too old, waiting for a key frame
} cs_stream_stats;

typedef struct {
    cs_stream_stats s[2];
    int rtt_ms;
    long plis, key_requests, rtcp_in, rtcp_bad;
    long long last_rtcp_age_ms;  // -1 before the first one
} cs_stats;

typedef struct cs_sender cs_sender;

// Launches the mirroring receiver on dev and negotiates. NULL with a reason on failure. The ANSWER is in
// cs_answer() for the log.
cs_sender *cs_start(cc_dev *dev, const char *device_ip, const cs_config *cfg, char *err, size_t errlen);
// Whether the receiver accepted that stream.
int cs_has(cs_sender *s, int kind);
// The RTP timestamp for a capture time (cs_now_us clock) of that stream.
uint32_t cs_rtp_for(cs_sender *s, int kind, uint64_t capture_us);
// Queues one encoded frame. Returns 0, or 1 when it was dropped (too much in flight, or a delta frame while a key
// frame is needed), -1 on error.
int cs_frame(cs_sender *s, int kind, const uint8_t *data, size_t len, int key, uint32_t rtp_ts, uint64_t capture_us);
// 1 (once) when the encoder should make the next frame a key frame.
int cs_want_key(cs_sender *s);
void cs_get_stats(cs_sender *s, cs_stats *out);
const char *cs_answer(cs_sender *s);
// Stops sending and the receiver app.
void cs_stop(cs_sender *s);

// The clock capture times use (monotonic microseconds, the same as the host clock CoreMedia uses).
uint64_t cs_now_us(void);

#endif
