// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_proto.h"

#include <string.h>

static size_t put_varint(uint8_t *out, size_t cap, size_t o, uint64_t v) {
    do {
        if (o >= cap) return 0;
        uint8_t b = v & 0x7F;
        v >>= 7;
        out[o++] = b | (v ? 0x80 : 0);
    } while (v);
    return o;
}

static size_t put_bytes(uint8_t *out, size_t cap, size_t o, int field, const void *p, size_t l) {
    if (!o) return 0;
    o = put_varint(out, cap, o, (uint64_t)field << 3 | 2);
    if (!o) return 0;
    o = put_varint(out, cap, o, l);
    if (!o || l > cap - o) return 0;
    memcpy(out + o, p, l);
    return o + l;
}

size_t cc_msg_encode(uint8_t *out, size_t cap, const char *src, const char *dst, const char *ns,
                     const char *utf8, size_t utf8_len) {
    if (!out || cap < 8 || !src || !dst || !ns || (!utf8 && utf8_len)) return 0;
    size_t ls = strlen(src), ld = strlen(dst), ln = strlen(ns);
    if (ls >= CC_ID_MAX || ld >= CC_ID_MAX || ln >= CC_ID_MAX || utf8_len > CC_MAX_MESSAGE) return 0;
    size_t o = 4;
    o = put_varint(out, cap, o, 1 << 3 | 0);  // protocol_version = CASTV2_1_0
    o = o ? put_varint(out, cap, o, 0) : 0;
    o = put_bytes(out, cap, o, 2, src, ls);
    o = put_bytes(out, cap, o, 3, dst, ld);
    o = put_bytes(out, cap, o, 4, ns, ln);
    o = o ? put_varint(out, cap, o, 5 << 3 | 0) : 0;  // payload_type = STRING
    o = o ? put_varint(out, cap, o, 0) : 0;
    o = put_bytes(out, cap, o, 6, utf8 ? utf8 : "", utf8_len);
    if (!o) return 0;
    size_t body = o - 4;
    if (body > CC_MAX_MESSAGE) return 0;
    out[0] = (uint8_t)(body >> 24);
    out[1] = (uint8_t)(body >> 16);
    out[2] = (uint8_t)(body >> 8);
    out[3] = (uint8_t)body;
    return o;
}

static int get_varint(const uint8_t *b, size_t len, size_t *o, uint64_t *v) {
    uint64_t r = 0;
    for (int shift = 0; shift < 64; shift += 7) {
        if (*o >= len) return -1;
        uint8_t c = b[(*o)++];
        r |= (uint64_t)(c & 0x7F) << shift;
        if (!(c & 0x80)) {
            *v = r;
            return 0;
        }
    }
    return -1;
}

static int copy_id(char *dst, const uint8_t *p, uint64_t l) {
    if (l >= CC_ID_MAX) return -1;
    memcpy(dst, p, (size_t)l);
    dst[l] = 0;
    if (memchr(dst, 0, (size_t)l)) return -1;
    return 0;
}

int cc_msg_decode(const uint8_t *buf, size_t len, cc_msg *m) {
    if (!buf || !m || len > CC_MAX_MESSAGE) return -1;
    memset(m, 0, sizeof *m);
    int have = 0;
    size_t o = 0;
    while (o < len) {
        uint64_t key, v;
        if (get_varint(buf, len, &o, &key) < 0) return -1;
        uint64_t field = key >> 3;
        int wt = (int)(key & 7);
        if (field == 0) return -1;
        switch (wt) {
        case 0:
            if (get_varint(buf, len, &o, &v) < 0) return -1;
            if (field == 5) m->binary = v == 1;
            if (field == 1) have |= 1;
            break;
        case 1:
            if (len - o < 8) return -1;
            o += 8;
            break;
        case 5:
            if (len - o < 4) return -1;
            o += 4;
            break;
        case 2: {
            if (get_varint(buf, len, &o, &v) < 0) return -1;
            if (v > len - o) return -1;
            const uint8_t *p = buf + o;
            if (field == 2) { if (copy_id(m->src, p, v) < 0) return -1; have |= 2; }
            else if (field == 3) { if (copy_id(m->dst, p, v) < 0) return -1; have |= 4; }
            else if (field == 4) { if (copy_id(m->ns, p, v) < 0) return -1; have |= 8; }
            else if (field == 6 || field == 7) { m->payload = p; m->payload_len = (size_t)v; }
            o += (size_t)v;
            break;
        }
        default:
            return -1;
        }
    }
    return (have & 14) == 14 ? 0 : -1;
}
