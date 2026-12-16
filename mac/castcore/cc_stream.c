// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_stream.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "cc_json.h"
#include "cc_rtp.h"

#define RING 256
#define MAX_UNACKED 120
#define BURST 10
#define SR_EVERY_US 500000

typedef struct {
    int active;
    int64_t id;
    int key;
    uint32_t rtp_ts;
    uint64_t capture_us;
    uint8_t *data;   // encrypted
    size_t len;
    int npk;
    uint8_t *want;   // per packet: needs sending
    uint64_t *sent;  // per packet: last send time (0 = never)
    int acked;       // the receiver has all of it (CST2)
} slot_t;

typedef struct {
    int on;
    int kind;
    uint32_t ssrc, rssrc;
    uint8_t pt;
    int rate;
    uint8_t key[16], iv[16];
    slot_t ring[RING];
    int64_t last_id;          // last enqueued (-1: none)
    int64_t checkpoint;       // all frames up to this one received (-1: none)
    int64_t latest_expected;  // the newest frame the receiver knows about
    int64_t last_key_id;
    uint16_t seq;
    uint32_t packets, octets;
    uint32_t last_rtp;
    uint64_t last_capture_us, next_sr_us;
    int need_key;             // drop delta frames until a key frame
    cs_stream_stats st;
} stream_t;

struct cs_sender {
    cc_dev *dev;
    cs_config cfg;
    int sock;
    int wake[2];
    pthread_t thread;
    int running;
    pthread_mutex_t mu;
    stream_t s[2];
    uint64_t epoch_us;
    int rtt_ms;
    int want_key;
    long plis, key_requests, rtcp_in, rtcp_bad;
    uint64_t last_rtcp_us;
    int chunk;
    char *answer;
};

uint64_t cs_now_us(void) { return clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1000; }

static void hex(const uint8_t *b, int n, char *out) {
    static const char *d = "0123456789abcdef";
    for (int i = 0; i < n; i++) {
        out[2 * i] = d[b[i] >> 4];
        out[2 * i + 1] = d[b[i] & 15];
    }
    out[2 * n] = 0;
}

static void slot_free(slot_t *sl) {
    free(sl->data);
    free(sl->want);
    free(sl->sent);
    memset(sl, 0, sizeof *sl);
}

static slot_t *slot_for(stream_t *st, int64_t id) {
    slot_t *sl = &st->ring[(uint64_t)id % RING];
    return sl->active && sl->id == id ? sl : NULL;
}

// ---------------------------------------------------------------------------------------------- negotiation

static int build_offer(cs_sender *s, int seq, char *out, size_t cap) {
    cj_out o;
    cj_out_init(&o, out, cap);
    const cs_config *c = &s->cfg;
    char k[33], iv[33];
    cj_raw(&o, "{\"type\":\"OFFER\",\"seqNum\":%d,\"offer\":{\"castMode\":\"mirroring\",\"receiverGetStatus\":true,"
               "\"supportedStreams\":[", seq);
    int first = 1;
    if (s->s[CS_AUDIO].on) {
        stream_t *a = &s->s[CS_AUDIO];
        hex(a->key, 16, k);
        hex(a->iv, 16, iv);
        cj_raw(&o, "{\"index\":0,\"type\":\"audio_source\",\"codecName\":\"%s\",\"rtpProfile\":\"cast\","
                   "\"rtpPayloadType\":%d,\"ssrc\":%u,\"targetDelay\":%d,\"aesKey\":\"%s\",\"aesIvMask\":\"%s\","
                   "\"timeBase\":\"1/%d\",\"receiverRtcpEventLog\":true,\"bitRate\":%d,\"sampleRate\":%d,"
                   "\"channels\":%d}",
               c->audio_codec, a->pt, a->ssrc, c->target_delay_ms, k, iv, c->audio_rate, c->audio_bitrate,
               c->audio_rate, c->audio_channels);
        first = 0;
    }
    stream_t *v = &s->s[CS_VIDEO];
    hex(v->key, 16, k);
    hex(v->iv, 16, iv);
    cj_raw(&o, "%s{\"index\":1,\"type\":\"video_source\",\"codecName\":\"%s\",\"rtpProfile\":\"cast\","
               "\"rtpPayloadType\":%d,\"ssrc\":%u,\"targetDelay\":%d,\"aesKey\":\"%s\",\"aesIvMask\":\"%s\","
               "\"timeBase\":\"1/90000\",\"receiverRtcpEventLog\":true,\"maxFrameRate\":\"%d000/1000\","
               "\"maxBitRate\":%d,\"channels\":1,\"resolutions\":[{\"width\":%d,\"height\":%d}]}",
           first ? "" : ",", c->video_codec, v->pt, v->ssrc, c->target_delay_ms, k, iv, c->fps, c->video_max_bitrate,
           c->width, c->height);
    cj_raw(&o, "]}}");
    return o.overflow ? -1 : 0;
}

static int parse_answer(cs_sender *s, const char *ans, int *port, char *err, size_t errlen) {
    int max = (int)strlen(ans) / 2 + 16;
    cj_tok *t = malloc(sizeof(cj_tok) * (size_t)max);
    cj_doc j;
    int rc = -1;
    if (!t || cj_parse(&j, ans, strlen(ans), t, max) < 0) {
        snprintf(err, errlen, "unreadable ANSWER");
        goto out;
    }
    char result[32] = "";
    cj_str(&j, cj_key(&j, 0, "result"), result, sizeof result);
    if (strcmp(result, "ok") != 0) {
        char desc[200] = "";
        cj_str(&j, cj_path(&j, 0, "error.description"), desc, sizeof desc);
        long long code = 0;
        cj_int(&j, cj_path(&j, 0, "error.code"), &code);
        snprintf(err, errlen, "the receiver refused the offer: %s (code %lld) %s", result, code, desc);
        goto out;
    }
    int a = cj_key(&j, 0, "answer");
    long long p = 0;
    if (cj_int(&j, cj_key(&j, a, "udpPort"), &p) < 0 || p <= 0 || p > 65535) {
        snprintf(err, errlen, "ANSWER without a UDP port");
        goto out;
    }
    *port = (int)p;
    int idx = cj_key(&j, a, "sendIndexes"), ss = cj_key(&j, a, "ssrcs");
    int got_video = 0, got_audio = 0;
    for (int i = 0; i < cj_count(&j, idx); i++) {
        long long index = -1, ssrc = 0;
        cj_int(&j, cj_at(&j, idx, i), &index);
        cj_int(&j, cj_at(&j, ss, i), &ssrc);
        if (index == 0 && s->s[CS_AUDIO].on) { s->s[CS_AUDIO].rssrc = (uint32_t)ssrc; got_audio = 1; }
        if (index == 1) { s->s[CS_VIDEO].rssrc = (uint32_t)ssrc; got_video = 1; }
    }
    if (!got_video) {
        snprintf(err, errlen, "the receiver did not take the video stream");
        goto out;
    }
    s->s[CS_AUDIO].on = got_audio;
    rc = 0;
out:
    free(t);
    return rc;
}

// ---------------------------------------------------------------------------------------------- sending

static void send_packet(cs_sender *s, stream_t *st, slot_t *sl, int pid, uint64_t now, int kick) {
    uint8_t pkt[2048];
    size_t off = (size_t)pid * (size_t)s->chunk;
    size_t len = pid == sl->npk - 1 ? sl->len - off : (size_t)s->chunk;
    cs_rtp h = {
        .payload_type = st->pt,
        .marker = pid == sl->npk - 1,
        .seq = st->seq++,
        .rtp_ts = sl->rtp_ts,
        .ssrc = st->ssrc,
        .key = sl->key,
        .frame_id = (uint8_t)sl->id,
        .packet_id = (uint16_t)pid,
        .max_packet_id = (uint16_t)(sl->npk - 1),
        .ref_frame_id = (uint8_t)(sl->key ? sl->id : sl->id - 1),
        .playout_delay_ms = 0,
    };
    size_t n = cs_rtp_write(pkt, sizeof pkt, &h, sl->data + off, len);
    if (!n) return;
    if (send(s->sock, pkt, n, 0) < 0 && errno != ENOBUFS && errno != EAGAIN) return;
    if (sl->sent[pid] && !kick) st->st.retransmits++;  // a resend the receiver asked for (NACK)
    sl->sent[pid] = now;
    sl->want[pid] = 0;
    st->packets++;
    st->octets += (uint32_t)len;
    st->st.packets++;
    st->st.bytes += (long)n;
}

// Sends up to `budget` pending packets of one stream, oldest frame first. Returns how many it sent.
static int send_pending(cs_sender *s, stream_t *st, int budget, uint64_t now) {
    int sent = 0;
    for (int64_t id = st->checkpoint + 1; id <= st->last_id && sent < budget; id++) {
        slot_t *sl = slot_for(st, id);
        if (!sl || sl->acked) continue;
        for (int p = 0; p < sl->npk && sent < budget; p++)
            if (sl->want[p]) { send_packet(s, st, sl, p, now, 0); sent++; }
    }
    return sent;
}

static int has_pending(stream_t *st) {
    for (int64_t id = st->checkpoint + 1; id <= st->last_id; id++) {
        slot_t *sl = slot_for(st, id);
        if (!sl || sl->acked) continue;
        for (int p = 0; p < sl->npk; p++)
            if (sl->want[p]) return 1;
    }
    return 0;
}

// When the receiver may have lost every packet of the newest frames, re-send the last packet of the newest one so it
// learns they exist (and NACKs the rest).
static void kickstart(cs_sender *s, stream_t *st, uint64_t now) {
    if (st->latest_expected >= st->last_id || st->last_id < 0) return;
    slot_t *sl = slot_for(st, st->last_id);
    if (!sl || sl->acked) return;
    int p = sl->npk - 1;
    uint64_t wait = (uint64_t)s->cfg.target_delay_ms * 1000 / 20;
    uint64_t rtt2 = (uint64_t)s->rtt_ms * 2000;
    if (rtt2 > wait) wait = rtt2;
    if (sl->sent[p] && now >= sl->sent[p] + wait) {
        send_packet(s, st, sl, p, now, 1);
        st->st.kickstarts++;
    }
}

static void send_sr(cs_sender *s, stream_t *st, uint64_t now) {
    if (st->last_id < 0 || now < st->next_sr_us) return;
    st->next_sr_us = now + SR_EVERY_US;
    uint64_t ntp = cs_ntp_now();
    uint32_t rtp = st->last_rtp + (uint32_t)((now - st->last_capture_us) * (uint64_t)st->rate / 1000000ULL);
    uint8_t pkt[64];
    size_t n = cs_rtcp_sr(pkt, sizeof pkt, st->ssrc, ntp, rtp, st->packets, st->octets);
    if (n) send(s->sock, pkt, n, 0);
}

// ---------------------------------------------------------------------------------------------- receiver feedback

static void on_rtcp(cs_sender *s, stream_t *st, const cs_rtcp_in *in, uint64_t now) {
    if (in->has_report) {
        st->st.fraction_lost = in->fraction_lost;
        if (in->lsr) {
            uint32_t mid = (uint32_t)(cs_ntp_now() >> 16);
            uint32_t rtt = mid - in->lsr - in->dlsr;  // 1/65536 s
            if (rtt < 65536u * 2) {
                int ms = (int)((uint64_t)rtt * 1000 / 65536);
                s->rtt_ms = s->rtt_ms ? (s->rtt_ms * 7 + ms) / 8 : ms;
            }
        }
    }
    if (in->has_feedback && st->last_id >= 0) {
        int64_t cp = cs_expand_le(st->last_id, in->checkpoint);
        if (cp > st->checkpoint) {
            for (int64_t id = st->checkpoint + 1; id <= cp; id++) {
                slot_t *sl = slot_for(st, id);
                if (sl) { slot_free(sl); st->st.acked++; }
            }
            st->checkpoint = cp;
        }
        if (cp > st->latest_expected) st->latest_expected = cp;
        st->st.receiver_delay_ms = in->playout_delay_ms;
        for (int i = 0; i < in->n_acks; i++) {
            int64_t id = cs_expand_gt(cp, in->acks[i]);
            if (id > st->last_id) continue;
            slot_t *sl = slot_for(st, id);
            if (sl) sl->acked = 1;
            if (id > st->latest_expected) st->latest_expected = id;
        }
        uint64_t too_recent = now - (uint64_t)(s->rtt_ms > 0 ? s->rtt_ms : 5) * 1000;
        for (int i = 0; i < in->n_nacks; i++) {
            int64_t id = cs_expand_gt(cp, in->nacks[i].frame);
            if (id > st->last_id) continue;
            slot_t *sl = slot_for(st, id);
            if (!sl) continue;
            if (id > st->latest_expected) st->latest_expected = id;
            uint16_t p = in->nacks[i].packet;
            int from = p == CS_ALL_PACKETS_LOST ? 0 : p, to = p == CS_ALL_PACKETS_LOST ? sl->npk - 1 : p;
            for (int q = from; q <= to && q < sl->npk; q++) {
                st->st.nacked_packets++;
                if (sl->sent[q] <= too_recent) sl->want[q] = 1;
            }
        }
    }
    if (in->pli && st->kind == CS_VIDEO) {
        s->plis++;
        // One key frame answers a burst of PLIs: ignore them while a key frame is still in flight.
        if (st->last_key_id <= st->checkpoint) {
            s->want_key = 1;
        }
    }
    for (int i = 0; i < in->n_log; i++) {
        const cs_log_event *e = &in->log[i];
        int render = e->type == CS_LOG_RENDER || e->type == CS_LOG_VIDEO_RENDER || e->type == CS_LOG_AUDIO_PLAYOUT;
        int decoded = e->type == CS_LOG_DECODED || e->type == CS_LOG_VIDEO_DECODED || e->type == CS_LOG_AUDIO_DECODED;
        if (render) {
            st->st.played++;
            if (e->delay_ms > 0) {
                st->st.late++;
                st->st.late_sum_ms += e->delay_ms;
                if (e->delay_ms > st->st.late_max_ms) st->st.late_max_ms = e->delay_ms;
            }
        } else if (decoded) {
            st->st.decoded++;
        }
    }
}

static void read_rtcp(cs_sender *s, uint64_t now) {
    uint8_t buf[2048];
    static cs_rtcp_in in;  // only the network thread uses it
    for (;;) {
        ssize_t n = recv(s->sock, buf, sizeof buf, MSG_DONTWAIT);
        if (n <= 0) return;
        s->rtcp_in++;
        s->last_rtcp_us = now;
        uint32_t from = cs_rtcp_sender(buf, (size_t)n);
        for (int k = 0; k < 2; k++) {
            stream_t *st = &s->s[k];
            if (!st->on || st->rssrc != from) continue;
            if (cs_rtcp_parse(buf, (size_t)n, st->rssrc, st->ssrc, &in) < 0) { s->rtcp_bad++; continue; }
            if (in.bad) s->rtcp_bad++;
            on_rtcp(s, st, &in, now);
        }
    }
}

static void *net_thread(void *arg) {
    cs_sender *s = arg;
    struct pollfd pf[2] = { { s->sock, POLLIN, 0 }, { s->wake[0], POLLIN, 0 } };
    while (__atomic_load_n(&s->running, __ATOMIC_ACQUIRE)) {
        pthread_mutex_lock(&s->mu);
        int pending = 0;
        for (int k = 0; k < 2; k++)
            if (s->s[k].on && has_pending(&s->s[k])) pending = 1;
        pthread_mutex_unlock(&s->mu);
        int r = poll(pf, 2, pending ? 1 : 5);
        if (r > 0 && (pf[1].revents & POLLIN)) {
            char drain[64];
            while (read(s->wake[0], drain, sizeof drain) > 0) {}
        }
        uint64_t now = cs_now_us();
        pthread_mutex_lock(&s->mu);
        read_rtcp(s, now);
        int budget = BURST;
        for (int k = 0; k < 2 && budget > 0; k++)  // sound first: it is small and late sound is heard
            if (s->s[k].on) budget -= send_pending(s, &s->s[k], budget, now);
        for (int k = 0; k < 2; k++) {
            if (!s->s[k].on) continue;
            if (!has_pending(&s->s[k])) kickstart(s, &s->s[k], now);
            send_sr(s, &s->s[k], now);
        }
        pthread_mutex_unlock(&s->mu);
    }
    return NULL;
}

// ---------------------------------------------------------------------------------------------- public

cs_sender *cs_start(cc_dev *dev, const char *device_ip, const cs_config *cfg, char *err, size_t errlen) {
    err[0] = 0;
    cs_sender *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    s->dev = dev;
    s->cfg = *cfg;
    if (!s->cfg.max_packet) s->cfg.max_packet = 1400;
    s->chunk = s->cfg.max_packet - CS_MAX_HEADER;
    s->sock = -1;
    s->wake[0] = s->wake[1] = -1;
    pthread_mutex_init(&s->mu, NULL);
    for (int k = 0; k < 2; k++) {
        stream_t *st = &s->s[k];
        st->kind = k;
        st->last_id = st->checkpoint = st->latest_expected = st->last_key_id = -1;
        arc4random_buf(st->key, 16);
        arc4random_buf(st->iv, 16);
        st->seq = (uint16_t)arc4random();
    }
    s->s[CS_AUDIO].on = cfg->audio_codec != NULL;
    s->s[CS_AUDIO].ssrc = 1 + arc4random_uniform(50000);           // the ranges Chrome uses
    s->s[CS_VIDEO].ssrc = 50001 + arc4random_uniform(50000);
    s->s[CS_AUDIO].rate = cfg->audio_rate;
    s->s[CS_VIDEO].rate = 90000;
    s->s[CS_VIDEO].on = 1;
    if (cfg->android_hack) {
        s->s[CS_AUDIO].pt = 127;
        s->s[CS_VIDEO].pt = 96;
    } else {
        s->s[CS_AUDIO].pt = cfg->audio_codec && strcmp(cfg->audio_codec, "aac") == 0 ? 97 : 96;
        s->s[CS_VIDEO].pt = strcmp(cfg->video_codec, "vp8") == 0 ? 100 : 101;
    }

    if (cc_dev_launch(dev, CC_APP_MIRRORING, 15000) < 0) {
        snprintf(err, errlen, "could not start the mirroring receiver: %s", dev->err);
        goto fail;
    }
    int seq = 1 + (int)arc4random_uniform(100000);
    char offer[4096];
    if (build_offer(s, seq, offer, sizeof offer) < 0) {
        snprintf(err, errlen, "offer too long");
        goto fail;
    }
    if (cc_dev_send(dev, NS_WEBRTC, dev->transport_id, offer) < 0 ||
        cc_dev_wait_id(dev, NS_WEBRTC, "seqNum", seq, 10000, &s->answer) < 0) {
        snprintf(err, errlen, "no ANSWER from the mirroring receiver: %s", dev->err);
        goto fail;
    }
    int port = 0;
    if (parse_answer(s, s->answer, &port, err, errlen) < 0) goto fail;

    s->sock = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in to = { .sin_len = sizeof to, .sin_family = AF_INET, .sin_port = htons((uint16_t)port) };
    if (s->sock < 0 || inet_pton(AF_INET, device_ip, &to.sin_addr) != 1 ||
        connect(s->sock, (struct sockaddr *)&to, sizeof to) < 0) {
        snprintf(err, errlen, "UDP to %s:%d: %s", device_ip, port, strerror(errno));
        goto fail;
    }
    int sz = 4 << 20;
    setsockopt(s->sock, SOL_SOCKET, SO_SNDBUF, &sz, sizeof sz);
    setsockopt(s->sock, SOL_SOCKET, SO_RCVBUF, &sz, sizeof sz);
    if (pipe(s->wake) < 0) goto fail;
    fcntl(s->wake[0], F_SETFL, O_NONBLOCK);
    fcntl(s->wake[1], F_SETFL, O_NONBLOCK);
    s->epoch_us = cs_now_us();
    s->running = 1;
    if (pthread_create(&s->thread, NULL, net_thread, s) != 0) {
        s->running = 0;
        snprintf(err, errlen, "no thread");
        goto fail;
    }
    return s;
fail:
    if (s->sock >= 0) close(s->sock);
    if (s->wake[0] >= 0) { close(s->wake[0]); close(s->wake[1]); }
    free(s->answer);
    pthread_mutex_destroy(&s->mu);
    free(s);
    return NULL;
}

int cs_has(cs_sender *s, int kind) { return s && kind >= 0 && kind < 2 && s->s[kind].on; }
const char *cs_answer(cs_sender *s) { return s && s->answer ? s->answer : ""; }

uint32_t cs_rtp_for(cs_sender *s, int kind, uint64_t capture_us) {
    uint64_t d = capture_us > s->epoch_us ? capture_us - s->epoch_us : 0;
    return (uint32_t)(d * (uint64_t)s->s[kind].rate / 1000000ULL);
}

static int encrypt_frame(stream_t *st, int64_t id, const uint8_t *in, size_t len, uint8_t *out) {
    return cs_frame_crypt(st->key, st->iv, (uint32_t)id, in, len, out);
}

int cs_frame(cs_sender *s, int kind, const uint8_t *data, size_t len, int key, uint32_t rtp_ts, uint64_t capture_us) {
    if (!cs_has(s, kind) || len > 8u << 20) return -1;
    stream_t *st = &s->s[kind];
    pthread_mutex_lock(&s->mu);
    int drop = 0;
    if (kind == CS_VIDEO && st->need_key && !key) { drop = 1; st->st.drop_wait++; }
    if (!drop && st->last_id - st->checkpoint >= MAX_UNACKED - 8) { drop = 1; st->st.drop_full++; }
    if (kind == CS_VIDEO && !drop && !key && st->checkpoint < st->last_id) {
        // Too much video in flight: the receiver would show it late anyway.
        slot_t *oldest = slot_for(st, st->checkpoint + 1);
        if (oldest && (int32_t)(rtp_ts - oldest->rtp_ts) > s->cfg.target_delay_ms * 90 * 3 / 2 + 9000) { drop = 1; st->st.drop_late++; }
    }
    if (drop) {
        st->st.dropped++;
        if (kind == CS_VIDEO) {
            if (!st->need_key) s->key_requests++;
            st->need_key = 1;
            s->want_key = 1;
        }
        pthread_mutex_unlock(&s->mu);
        return 1;
    }
    int64_t id = st->last_id + 1;
    slot_t *sl = &st->ring[(uint64_t)id % RING];
    if (sl->active) slot_free(sl);  // cannot happen with MAX_UNACKED < RING; kept as a guard
    int npk = len ? (int)((len + (size_t)s->chunk - 1) / (size_t)s->chunk) : 1;
    sl->data = malloc(len ? len : 1);
    sl->want = malloc((size_t)npk);
    sl->sent = calloc((size_t)npk, sizeof(uint64_t));
    if (!sl->data || !sl->want || !sl->sent || encrypt_frame(st, id, data, len, sl->data) < 0) {
        slot_free(sl);
        pthread_mutex_unlock(&s->mu);
        return -1;
    }
    memset(sl->want, 1, (size_t)npk);
    sl->active = 1;
    sl->id = id;
    sl->key = key;
    sl->rtp_ts = rtp_ts;
    sl->capture_us = capture_us;
    sl->len = len;
    sl->npk = npk;
    st->last_id = id;
    st->last_rtp = rtp_ts;
    st->last_capture_us = capture_us;
    if (key) { st->last_key_id = id; st->need_key = 0; }
    st->st.frames++;
    pthread_mutex_unlock(&s->mu);
    (void)!write(s->wake[1], "x", 1);
    return 0;
}

int cs_want_key(cs_sender *s) {
    pthread_mutex_lock(&s->mu);
    int w = s->want_key;
    s->want_key = 0;
    pthread_mutex_unlock(&s->mu);
    return w;
}

void cs_get_stats(cs_sender *s, cs_stats *out) {
    memset(out, 0, sizeof *out);
    pthread_mutex_lock(&s->mu);
    for (int k = 0; k < 2; k++) {
        out->s[k] = s->s[k].st;
        out->s[k].in_flight = (int)(s->s[k].last_id - s->s[k].checkpoint);
    }
    out->rtt_ms = s->rtt_ms;
    out->plis = s->plis;
    out->key_requests = s->key_requests;
    out->rtcp_in = s->rtcp_in;
    out->rtcp_bad = s->rtcp_bad;
    out->last_rtcp_age_ms = s->last_rtcp_us ? (long long)(cs_now_us() - s->last_rtcp_us) / 1000 : -1;
    pthread_mutex_unlock(&s->mu);
}

void cs_stop(cs_sender *s) {
    if (!s) return;
    __atomic_store_n(&s->running, 0, __ATOMIC_RELEASE);
    (void)!write(s->wake[1], "x", 1);
    pthread_join(s->thread, NULL);
    cc_dev_stop_app(s->dev);
    close(s->sock);
    close(s->wake[0]);
    close(s->wake[1]);
    for (int k = 0; k < 2; k++)
        for (int i = 0; i < RING; i++) slot_free(&s->s[k].ring[i]);
    free(s->answer);
    pthread_mutex_destroy(&s->mu);
    free(s);
}
