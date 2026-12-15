// SPDX-License-Identifier: GPL-3.0-or-later
//
// One CASTV2 connection: TLS to port 8009 of the Chromecast (Network.framework's C API; the device's certificate is
// self-signed, so it is accepted without a check: the connection is local and nothing secret goes over it).
// Messages arrive on Network.framework's queue and wait in an inbox until cc_chan_recv takes them; PINGs from the
// device are answered there and a PING is sent every 5 s. Works on macOS and iOS.

#ifndef CC_CHAN_H
#define CC_CHAN_H

#include <stddef.h>

#include "cc_proto.h"

#define NS_CONNECTION "urn:x-cast:com.google.cast.tp.connection"
#define NS_HEARTBEAT "urn:x-cast:com.google.cast.tp.heartbeat"
#define NS_RECEIVER "urn:x-cast:com.google.cast.receiver"
#define NS_MEDIA "urn:x-cast:com.google.cast.media"
#define NS_WEBRTC "urn:x-cast:com.google.cast.webrtc"

typedef struct cc_chan cc_chan;

// An owned copy of a received message; the payload is NUL-terminated.
typedef struct {
    char src[CC_ID_MAX], dst[CC_ID_MAX], ns[CC_ID_MAX];
    int binary;
    char *payload;
    size_t payload_len;
} cc_inmsg;

void cc_inmsg_free(cc_inmsg *m);

// Connects (TLS) within timeout_ms. NULL with a reason in err on failure.
cc_chan *cc_chan_open(const char *host, int port, int timeout_ms, char *err, size_t errlen);
// Queues one message. 0, or -1 when the connection is gone.
int cc_chan_send(cc_chan *c, const char *src, const char *dst, const char *ns, const char *json);
// Takes the next message from the inbox: 1 = got one, 0 = timeout, -1 = the connection is closed.
int cc_chan_recv(cc_chan *c, cc_inmsg *out, int timeout_ms);
int cc_chan_alive(cc_chan *c);
// Why it closed, if it did ("" otherwise).
const char *cc_chan_error(cc_chan *c);
// The local address the connection uses (the Mac's address as the Chromecast sees it).
int cc_chan_local_ip(cc_chan *c, char *out, size_t cap);
void cc_chan_close(cc_chan *c);

// Logging hook for every message in and out (NULL = none). dir is '<' (in) or '>' (out).
extern void (*cc_trace)(char dir, const char *ns, const char *src, const char *dst, const char *payload);

#endif
