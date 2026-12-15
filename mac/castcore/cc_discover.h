// SPDX-License-Identifier: GPL-3.0-or-later
//
// Finds Chromecasts: mDNS/DNS-SD browse for _googlecast._tcp (dns_sd.h, on macOS and iOS), then resolve each to its
// IPv4 address, port and TXT record (fn = friendly name, md = model, id = device id, ca = capabilities, rs = what it
// is showing).

#ifndef CC_DISCOVER_H
#define CC_DISCOVER_H

#define CC_MAX_DEVICES 16

typedef struct {
    char instance[128];  // the DNS-SD instance name
    char name[128];      // fn
    char model[64];      // md
    char id[64];         // id
    char status[128];    // rs
    long caps;           // ca
    char host[256];      // target host name
    char ip[64];         // IPv4 address
    int port;
} cc_device;

// Browses for timeout_ms and resolves what it found. Returns the number of devices (0..max), or -1 when browsing
// could not start (err says why).
int cc_discover(cc_device *out, int max, int timeout_ms, char *err, int errlen);

#endif
