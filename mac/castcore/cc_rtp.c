// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_rtp.h"

#include <CommonCrypto/CommonCryptor.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>

static void w16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v; }
static void w32(uint8_t *p, uint32_t v) { p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16); p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v; }
static uint16_t r16(const uint8_t *p) { return (uint16_t)(p[0] << 8 | p[1]); }
static uint32_t r32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }

size_t cs_rtp_write(uint8_t *out, size_t cap, const cs_rtp *h, const uint8_t *payload, size_t plen) {
    int ext = h->playout_delay_ms > 0 && h->packet_id == 0;
    size_t hl = CS_RTP_HEADER + CS_CAST_HEADER + (ext ? 4 : 0);
    if (!out || hl > cap || plen > cap - hl || (plen && !payload)) return 0;
    out[0] = 0x80;
    out[1] = (uint8_t)((h->marker ? 0x80 : 0) | (h->payload_type & 0x7F));
    w16(out + 2, h->seq);
    w32(out + 4, h->rtp_ts);
    w32(out + 8, h->ssrc);
    out[12] = (uint8_t)((h->key ? 0x80 : 0) | 0x40 | (ext ? 1 : 0));
    out[13] = h->frame_id;
    w16(out + 14, h->packet_id);
    w16(out + 16, h->max_packet_id);
    out[18] = h->ref_frame_id;
    if (ext) {
        w16(out + 19, (uint16_t)(1 << 10 | 2));
        w16(out + 21, (uint16_t)(h->playout_delay_ms > 0xFFFF ? 0xFFFF : h->playout_delay_ms));
    }
    if (plen) memcpy(out + hl, payload, plen);
    return hl + plen;
}

int cs_rtp_read(const uint8_t *p, size_t n, cs_rtp *h) {
    if (!p || !h || n < 18 || p[0] != 0x80) return -1;
    memset(h, 0, sizeof *h);
    h->marker = p[1] >> 7;
    h->payload_type = p[1] & 0x7F;
    h->seq = r16(p + 2);
    h->rtp_ts = r32(p + 4);
    h->ssrc = r32(p + 8);
    h->key = p[12] >> 7;
    int has_ref = (p[12] >> 6) & 1;
    int n_ext = p[12] & 0x3F;
    h->frame_id = p[13];
    h->packet_id = r16(p + 14);
    h->max_packet_id = r16(p + 16);
    size_t o = 18;
    if (has_ref) {
        if (o + 1 > n) return -1;
        h->ref_frame_id = p[o++];
    }
    for (int i = 0; i < n_ext; i++) {
        if (o + 2 > n) return -1;
        uint16_t tl = r16(p + o);
        o += 2;
        size_t l = tl & 0x3FF;
        if (l > n - o) return -1;
        if ((tl >> 10) == 1 && l >= 2) h->playout_delay_ms = r16(p + o);
        o += l;
    }
    if (h->packet_id > h->max_packet_id) return -1;
    return (int)o;
}

size_t cs_rtcp_sr(uint8_t *out, size_t cap, uint32_t ssrc, uint64_t ntp, uint32_t rtp_ts, uint32_t packets,
                  uint32_t octets) {
    if (!out || cap < 28) return 0;
    out[0] = 0x80;  // V=2, no report blocks
    out[1] = 200;
    w16(out + 2, 6);  // 28 bytes = 7 words, minus one
    w32(out + 4, ssrc);
    w32(out + 8, (uint32_t)(ntp >> 32));
    w32(out + 12, (uint32_t)ntp);
    w32(out + 16, rtp_ts);
    w32(out + 20, packets);
    w32(out + 24, octets);
    return 28;
}

uint64_t cs_ntp_now(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    uint64_t sec = (uint64_t)tv.tv_sec + 2208988800ULL;
    uint64_t frac = ((uint64_t)tv.tv_usec << 32) / 1000000ULL;
    return sec << 32 | frac;
}

int64_t cs_expand_le(int64_t max, uint8_t low) {
    int64_t v = (max & ~(int64_t)0xFF) | low;
    if (v > max) v -= 0x100;
    return v;
}

int64_t cs_expand_gt(int64_t above, uint8_t low) {
    int64_t v = (above & ~(int64_t)0xFF) | low;
    if (v <= above) v += 0x100;
    return v;
}

uint32_t cs_rtcp_sender(const uint8_t *p, size_t n) {
    if (!p || n < 8 || (p[0] >> 6) != 2) return 0;
    return r32(p + 4);
}

static void parse_feedback(const uint8_t *p, size_t n, cs_rtcp_in *o) {
    // p: after receiver + sender SSRC
    if (n < 8 || r32(p) != 0x43415354) { o->bad = 1; return; }  // "CAST"
    o->has_feedback = 1;
    o->checkpoint = p[4];
    int losses = p[5];
    o->playout_delay_ms = r16(p + 6);
    size_t k = 8;
    if ((size_t)losses * 4 > n - k) { o->bad = 1; return; }
    for (int i = 0; i < losses; i++, k += 4) {
        uint8_t frame = p[k];
        uint16_t pid = r16(p + k + 1);
        uint8_t bits = p[k + 3];
        if (o->n_nacks < CS_MAX_NACKS) o->nacks[o->n_nacks++] = (cs_nack){ frame, pid };
        if (pid != CS_ALL_PACKETS_LOST) {
            for (uint16_t q = pid; bits; bits >>= 1) {
                q++;
                if ((bits & 1) && o->n_nacks < CS_MAX_NACKS) o->nacks[o->n_nacks++] = (cs_nack){ frame, q };
            }
        }
    }
    if (n - k < 6 || r32(p + k) != 0x43535432) return;  // "CST2" is optional
    int octets = p[k + 5];
    k += 6;
    if ((size_t)octets > n - k) { o->bad = 1; return; }
    uint8_t start = (uint8_t)(o->checkpoint + 2);
    for (int i = 0; i < octets; i++) {
        uint8_t bits = p[k + (size_t)i];
        for (int b = 0; b < 8; b++)
            if ((bits >> b & 1) && o->n_acks < CS_MAX_ACKS) o->acks[o->n_acks++] = (uint8_t)(start + i * 8 + b);
    }
}

static void parse_log(const uint8_t *p, size_t n, cs_rtcp_in *o) {
    size_t k = 0;
    while (k < n) {
        if (n - k < 8) { o->bad = 1; return; }
        uint32_t ts = r32(p + k);
        int events = 1 + p[k + 4];
        k += 8;
        if ((size_t)events * 4 > n - k) { o->bad = 1; return; }
        for (int e = 0; e < events; e++, k += 4) {
            if (o->n_log >= CS_MAX_LOG) continue;
            uint16_t v = r16(p + k);
            uint8_t type = p[k + 2] >> 4;
            cs_log_event *ev = &o->log[o->n_log++];
            ev->rtp_ts = ts;
            ev->type = type;
            ev->packet_id = v;
            ev->delay_ms = (int16_t)v;
        }
    }
}

int cs_rtcp_parse(const uint8_t *p, size_t n, uint32_t receiver_ssrc, uint32_t sender_ssrc, cs_rtcp_in *o) {
    if (!p || !o) return -1;
    memset(o, 0, offsetof(cs_rtcp_in, nacks));
    o->n_nacks = 0;
    o->n_acks = 0;
    o->pli = 0;
    o->has_rrtr = 0;
    o->n_log = 0;
    o->bad = 0;
    size_t k = 0;
    if (n < 4) return -1;
    while (k < n) {
        if (n - k < 4) return -1;
        const uint8_t *h = p + k;
        if ((h[0] >> 6) != 2 || (h[0] & 0x20)) return -1;  // version 2, no padding
        int count = h[0] & 0x1F;
        uint8_t pt = h[1];
        size_t len = ((size_t)r16(h + 2) + 1) * 4;
        if (len > n - k) return -1;
        const uint8_t *b = h + 4;
        size_t bl = len - 4;
        switch (pt) {
        case 201:  // receiver report
            if (bl < 4) return -1;
            if (r32(b) == receiver_ssrc) {
                if ((size_t)count * 24 > bl - 4) return -1;
                for (int i = 0; i < count; i++) {
                    const uint8_t *rb = b + 4 + i * 24;
                    if (r32(rb) != sender_ssrc) continue;
                    o->has_report = 1;
                    o->fraction_lost = rb[4];
                    int32_t lost = (int32_t)((uint32_t)rb[5] << 16 | (uint32_t)rb[6] << 8 | rb[7]);
                    if (lost & 0x800000) lost -= 0x1000000;
                    o->cumulative_lost = lost;
                    o->highest_seq = r32(rb + 8);
                    o->jitter = r32(rb + 12);
                    o->lsr = r32(rb + 16);
                    o->dlsr = r32(rb + 20);
                }
            }
            break;
        case 206:  // payload-specific: picture loss or Cast feedback
            if (bl < 8) return -1;
            if (r32(b) == receiver_ssrc && r32(b + 4) == sender_ssrc) {
                if (count == 1) o->pli = 1;
                else if (count == 15) parse_feedback(b + 8, bl - 8, o);
            }
            break;
        case 207: {  // extended reports
            if (bl < 4) return -1;
            if (r32(b) != receiver_ssrc) break;
            size_t q = 4;
            while (q < bl) {
                if (bl - q < 4) return -1;
                uint8_t bt = b[q];
                size_t blen = (size_t)r16(b + q + 2) * 4;
                q += 4;
                if (blen > bl - q) return -1;
                if (bt == 4 && blen == 8) {
                    o->has_rrtr = 1;
                    o->rrtr_ntp = (uint64_t)r32(b + q) << 32 | r32(b + q + 4);
                }
                q += blen;
            }
            break;
        }
        case 204:  // application-defined: the receiver's frame log
            if (bl < 8) return -1;
            if (r32(b) == receiver_ssrc && r32(b + 4) == 0x43415354 && count == 2) parse_log(b + 8, bl - 8, o);
            break;
        default:
            break;
        }
        k += len;
    }
    return 0;
}

int cs_frame_crypt(const uint8_t key[16], const uint8_t iv_mask[16], uint32_t frame_id, const uint8_t *in,
                   size_t len, uint8_t *out) {
    if (!len) return 0;
    if (!key || !iv_mask || !in || !out) return -1;
    uint8_t ctr[16];
    memcpy(ctr, iv_mask, 16);
    ctr[8] ^= (uint8_t)(frame_id >> 24);
    ctr[9] ^= (uint8_t)(frame_id >> 16);
    ctr[10] ^= (uint8_t)(frame_id >> 8);
    ctr[11] ^= (uint8_t)frame_id;
    CCCryptorRef c = NULL;
    if (CCCryptorCreateWithMode(kCCEncrypt, kCCModeECB, kCCAlgorithmAES, ccNoPadding, NULL, key, 16, NULL, 0, 0, 0, &c) !=
        kCCSuccess)
        return -1;
    enum { CHUNK = 256 };  // blocks per ECB call
    uint8_t ks[CHUNK * 16];
    size_t done = 0;
    int rc = 0;
    while (done < len) {
        size_t blocks = (len - done + 15) / 16;
        if (blocks > CHUNK) blocks = CHUNK;
        for (size_t b = 0; b < blocks; b++) {
            memcpy(ks + b * 16, ctr, 16);
            for (int i = 15; i >= 0; i--)
                if (++ctr[i]) break;
        }
        size_t moved = 0;
        if (CCCryptorUpdate(c, ks, blocks * 16, ks, blocks * 16, &moved) != kCCSuccess || moved != blocks * 16) {
            rc = -1;
            break;
        }
        size_t n = blocks * 16 < len - done ? blocks * 16 : len - done;
        for (size_t i = 0; i < n; i++) out[done + i] = in[done + i] ^ ks[i];
        done += n;
    }
    CCCryptorRelease(c);
    return rc;
}
