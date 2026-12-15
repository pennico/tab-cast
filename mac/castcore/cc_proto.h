// SPDX-License-Identifier: GPL-3.0-or-later
//
// The CASTV2 envelope: every message on the TLS connection is a 4-byte big-endian length and a protobuf
// "CastMessage" (protocol_version=1, source_id=2, destination_id=3, namespace=4, payload_type=5, payload_utf8=6,
// payload_binary=7). Only these fields are written; any other field read is skipped. Bounds-checked: the input is
// the Chromecast's.

#ifndef CC_PROTO_H
#define CC_PROTO_H

#include <stddef.h>
#include <stdint.h>

#define CC_MAX_MESSAGE 65536  // the Cast limit for one message body
#define CC_ID_MAX 128

typedef struct {
    char src[CC_ID_MAX];
    char dst[CC_ID_MAX];
    char ns[CC_ID_MAX];
    int binary;                // payload_type BINARY
    const uint8_t *payload;    // points into the decoded buffer (not terminated)
    size_t payload_len;
} cc_msg;

// Writes the length prefix and the message into out. Returns the total size, or 0 when it does not fit or a field
// is too long.
size_t cc_msg_encode(uint8_t *out, size_t cap, const char *src, const char *dst, const char *ns,
                     const char *utf8, size_t utf8_len);

// Decodes one message body (without the 4-byte prefix). Returns 0, or -1 when it is malformed.
int cc_msg_decode(const uint8_t *buf, size_t len, cc_msg *m);

#endif
