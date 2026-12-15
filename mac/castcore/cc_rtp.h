// SPDX-License-Identifier: GPL-3.0-or-later
//
// Cast Streaming wire formats (pure, no I/O): the Cast RTP packet (RTP header + Cast header: key frame, frame id,
// packet id, last packet id, referenced frame id, optional playout-delay extension), the RTCP Sender Report a sender
// writes, and the RTCP a receiver sends back (receiver report, Cast feedback with packet NACKs and frame ACKs,
// picture loss, extended reports, receiver frame logs). Parsing is bounds-checked: the input is the receiver's.

#ifndef CC_RTP_H
#define CC_RTP_H

#include <stddef.h>
#include <stdint.h>

#define CS_RTP_HEADER 12
#define CS_CAST_HEADER 7          // flags, frame id, packet id (2), max packet id (2), referenced frame id
#define CS_MAX_HEADER (CS_RTP_HEADER + CS_CAST_HEADER + 4)
#define CS_ALL_PACKETS_LOST 0xFFFF

typedef struct {
    uint8_t payload_type;
    int marker;               // last packet of the frame
    uint16_t seq;
    uint32_t rtp_ts;
    uint32_t ssrc;
    int key;
    uint8_t frame_id;         // low 8 bits
    uint16_t packet_id, max_packet_id;
    uint8_t ref_frame_id;     // low 8 bits
    int playout_delay_ms;     // > 0: adds the adaptive-latency extension (first packet only)
} cs_rtp;

// Writes header + payload into out. Returns the packet size, or 0 when it does not fit.
size_t cs_rtp_write(uint8_t *out, size_t cap, const cs_rtp *h, const uint8_t *payload, size_t plen);
// Reads a Cast RTP packet back (used by the tests). Returns the payload offset, or -1.
int cs_rtp_read(const uint8_t *p, size_t n, cs_rtp *h);

// Sender Report (24 bytes + 4 header). Returns its size, or 0.
size_t cs_rtcp_sr(uint8_t *out, size_t cap, uint32_t ssrc, uint64_t ntp, uint32_t rtp_ts, uint32_t packets,
                  uint32_t octets);

#define CS_MAX_NACKS 512
#define CS_MAX_ACKS 256
#define CS_MAX_LOG 512

typedef struct {
    uint8_t frame;            // low 8 bits
    uint16_t packet;          // or CS_ALL_PACKETS_LOST
} cs_nack;

typedef struct {
    uint32_t rtp_ts;          // as sent (32 bits)
    uint8_t type;             // wire type (see the receiver-log types)
    int16_t delay_ms;         // for render/playout events
    uint16_t packet_id;       // for packet-received events
} cs_log_event;

enum {
    CS_LOG_AUDIO_ACK = 1, CS_LOG_AUDIO_PLAYOUT = 2, CS_LOG_AUDIO_DECODED = 3, CS_LOG_AUDIO_PACKET = 4,
    CS_LOG_VIDEO_ACK = 5, CS_LOG_VIDEO_RENDER = 6, CS_LOG_VIDEO_DECODED = 7, CS_LOG_VIDEO_PACKET = 8,
    CS_LOG_ACK = 11, CS_LOG_RENDER = 12, CS_LOG_DECODED = 13, CS_LOG_PACKET = 14,
};

typedef struct {
    // receiver report block about our stream
    int has_report;
    uint8_t fraction_lost;
    int32_t cumulative_lost;
    uint32_t highest_seq, jitter, lsr, dlsr;
    // Cast feedback
    int has_feedback;
    uint8_t checkpoint;       // low 8 bits
    uint16_t playout_delay_ms;
    int n_nacks;
    cs_nack nacks[CS_MAX_NACKS];
    int n_acks;               // frames received beyond checkpoint+1 (CST2), low 8 bits
    uint8_t acks[CS_MAX_ACKS];
    // picture loss
    int pli;
    // extended report: receiver reference time
    int has_rrtr;
    uint64_t rrtr_ntp;
    // receiver frame log
    int n_log;
    cs_log_event log[CS_MAX_LOG];
    int bad;                  // something malformed was skipped
} cs_rtcp_in;

// Parses one compound RTCP packet from the receiver about the stream (receiver_ssrc -> sender_ssrc).
// Returns 0 when the packet was well-formed (parts about other SSRCs are ignored), -1 otherwise.
int cs_rtcp_parse(const uint8_t *p, size_t n, uint32_t receiver_ssrc, uint32_t sender_ssrc, cs_rtcp_in *out);
// The SSRC that sent an RTCP packet (its first sub-packet's), to route it to a stream. 0 when unreadable.
uint32_t cs_rtcp_sender(const uint8_t *p, size_t n);

// Cast Streaming frame encryption: AES-128-CTR with the nonce = iv_mask XOR the frame id (big-endian, bytes 8..11)
// and a full 128-bit big-endian counter (as OpenSSL's AES_ctr128_encrypt; CommonCrypto's CTR mode carries only within
// the low 64 bits, so the keystream is made here from AES-ECB). Encrypting and decrypting are the same. in == out is
// allowed. 0 on success.
int cs_frame_crypt(const uint8_t key[16], const uint8_t iv_mask[16], uint32_t frame_id, const uint8_t *in,
                   size_t len, uint8_t *out);

// NTP time now (wall clock) as a 64-bit NTP timestamp.
uint64_t cs_ntp_now(void);

// Expands an 8-bit truncated frame id to the full id closest to (and not above) `max`.
int64_t cs_expand_le(int64_t max, uint8_t low);
// Expands an 8-bit truncated frame id to the smallest full id above `above`.
int64_t cs_expand_gt(int64_t above, uint8_t low);

#endif
