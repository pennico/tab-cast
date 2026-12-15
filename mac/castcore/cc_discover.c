// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_discover.h"

#include <arpa/inet.h>
#include <dns_sd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/select.h>
#include <time.h>

typedef struct {
    char name[128], type[64], domain[64];
    uint32_t ifindex;
} found;

typedef struct {
    found f[CC_MAX_DEVICES * 2];
    int n;
} browse_ctx;

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// Runs the callbacks of ref until done() or the deadline.
static void pump(DNSServiceRef ref, long long deadline, int (*done)(void *), void *ctx) {
    int fd = DNSServiceRefSockFD(ref);
    if (fd < 0) return;
    for (;;) {
        long long left = deadline - now_ms();
        if (left <= 0 || (done && done(ctx))) return;
        fd_set rf;
        FD_ZERO(&rf);
        FD_SET(fd, &rf);
        struct timeval tv = { (time_t)(left / 1000), (int)(left % 1000) * 1000 };
        int r = select(fd + 1, &rf, NULL, NULL, &tv);
        if (r < 0) return;
        if (r > 0 && DNSServiceProcessResult(ref) != kDNSServiceErr_NoError) return;
    }
}

static void DNSSD_API on_browse(DNSServiceRef ref, DNSServiceFlags flags, uint32_t ifindex, DNSServiceErrorType err,
                                const char *name, const char *type, const char *domain, void *ctx) {
    (void)ref;
    browse_ctx *b = ctx;
    if (err != kDNSServiceErr_NoError || !(flags & kDNSServiceFlagsAdd)) return;
    for (int i = 0; i < b->n; i++)
        if (strcmp(b->f[i].name, name) == 0) return;  // seen on another interface
    if (b->n >= (int)(sizeof b->f / sizeof b->f[0])) return;
    found *f = &b->f[b->n++];
    snprintf(f->name, sizeof f->name, "%s", name);
    snprintf(f->type, sizeof f->type, "%s", type);
    snprintf(f->domain, sizeof f->domain, "%s", domain);
    f->ifindex = ifindex;
}

typedef struct {
    cc_device *d;
    int done;
} resolve_ctx;

static void txt(const unsigned char *rec, uint16_t len, const char *key, char *out, size_t cap) {
    uint8_t vl = 0;
    const void *v = TXTRecordGetValuePtr(len, rec, key, &vl);
    if (!v || cap == 0) return;
    size_t n = vl < cap - 1 ? vl : cap - 1;
    memcpy(out, v, n);
    out[n] = 0;
    for (size_t i = 0; i < n; i++)
        if ((unsigned char)out[i] < 0x20) out[i] = ' ';
}

static void DNSSD_API on_resolve(DNSServiceRef ref, DNSServiceFlags flags, uint32_t ifindex,
                                 DNSServiceErrorType err, const char *fullname, const char *host, uint16_t port,
                                 uint16_t txtlen, const unsigned char *txtrec, void *ctx) {
    (void)ref; (void)flags; (void)ifindex; (void)fullname;
    resolve_ctx *r = ctx;
    r->done = 1;
    if (err != kDNSServiceErr_NoError) return;
    snprintf(r->d->host, sizeof r->d->host, "%s", host);
    r->d->port = ntohs(port);
    txt(txtrec, txtlen, "fn", r->d->name, sizeof r->d->name);
    txt(txtrec, txtlen, "md", r->d->model, sizeof r->d->model);
    txt(txtrec, txtlen, "id", r->d->id, sizeof r->d->id);
    txt(txtrec, txtlen, "rs", r->d->status, sizeof r->d->status);
    char ca[32] = "";
    txt(txtrec, txtlen, "ca", ca, sizeof ca);
    r->d->caps = strtol(ca, NULL, 10);
}

static void DNSSD_API on_addr(DNSServiceRef ref, DNSServiceFlags flags, uint32_t ifindex, DNSServiceErrorType err,
                              const char *host, const struct sockaddr *addr, uint32_t ttl, void *ctx) {
    (void)ref; (void)flags; (void)ifindex; (void)host; (void)ttl;
    resolve_ctx *r = ctx;
    if (err != kDNSServiceErr_NoError || !addr || addr->sa_family != AF_INET) return;
    if (inet_ntop(AF_INET, &((const struct sockaddr_in *)addr)->sin_addr, r->d->ip, sizeof r->d->ip)) r->done = 1;
}

static int is_done(void *ctx) { return ((resolve_ctx *)ctx)->done; }

int cc_discover(cc_device *out, int max, int timeout_ms, char *err, int errlen) {
    if (err && errlen) err[0] = 0;
    browse_ctx *b = calloc(1, sizeof *b);
    if (!b) return -1;
    DNSServiceRef ref = NULL;
    DNSServiceErrorType e = DNSServiceBrowse(&ref, 0, 0, "_googlecast._tcp", "local.", on_browse, b);
    if (e != kDNSServiceErr_NoError) {
        if (err) snprintf(err, (size_t)errlen, "mDNS browse failed (error %d)", (int)e);
        free(b);
        return -1;
    }
    pump(ref, now_ms() + timeout_ms, NULL, NULL);
    DNSServiceRefDeallocate(ref);

    int n = 0;
    for (int i = 0; i < b->n && n < max; i++) {
        cc_device *d = &out[n];
        memset(d, 0, sizeof *d);
        snprintf(d->instance, sizeof d->instance, "%s", b->f[i].name);
        resolve_ctx r = { d, 0 };
        if (DNSServiceResolve(&ref, 0, b->f[i].ifindex, b->f[i].name, b->f[i].type, b->f[i].domain, on_resolve, &r) !=
            kDNSServiceErr_NoError)
            continue;
        pump(ref, now_ms() + 3000, is_done, &r);
        DNSServiceRefDeallocate(ref);
        if (!d->host[0]) continue;
        r.done = 0;
        if (DNSServiceGetAddrInfo(&ref, 0, b->f[i].ifindex, kDNSServiceProtocol_IPv4, d->host, on_addr, &r) !=
            kDNSServiceErr_NoError)
            continue;
        pump(ref, now_ms() + 3000, is_done, &r);
        DNSServiceRefDeallocate(ref);
        if (!d->ip[0]) continue;
        if (!d->name[0]) snprintf(d->name, sizeof d->name, "%s", d->instance);
        n++;
    }
    free(b);
    return n;
}
