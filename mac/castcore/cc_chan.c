// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_chan.h"

#include <Network/Network.h>
#include <arpa/inet.h>
#include <dispatch/dispatch.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

void (*cc_trace)(char dir, const char *ns, const char *src, const char *dst, const char *payload);

#define INBOX 128

enum { ST_CONNECTING, ST_READY, ST_CLOSED };

struct cc_chan {
    nw_connection_t conn;
    dispatch_queue_t q;
    dispatch_source_t ping;
    pthread_mutex_t mu;
    pthread_cond_t cv;
    cc_inmsg inbox[INBOX];
    int head, count;
    int state;
    char err[256];
    atomic_int refs;
    atomic_llong last_rx_ms;
};

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

void cc_inmsg_free(cc_inmsg *m) {
    if (!m) return;
    free(m->payload);
    m->payload = NULL;
    m->payload_len = 0;
}

static void ref(cc_chan *c) { atomic_fetch_add(&c->refs, 1); }

static void unref(cc_chan *c) {
    if (atomic_fetch_sub(&c->refs, 1) != 1) return;
    for (int i = 0; i < c->count; i++) cc_inmsg_free(&c->inbox[(c->head + i) % INBOX]);
    if (c->conn) nw_release(c->conn);
    if (c->q) dispatch_release(c->q);
    pthread_mutex_destroy(&c->mu);
    pthread_cond_destroy(&c->cv);
    free(c);
}

static void fail(cc_chan *c, const char *why) {
    pthread_mutex_lock(&c->mu);
    int was = c->state;
    if (!c->err[0] && why) snprintf(c->err, sizeof c->err, "%s", why);
    c->state = ST_CLOSED;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->mu);
    if (was != ST_CLOSED) nw_connection_cancel(c->conn);
}

static void describe(nw_error_t e, const char *what, char *out, size_t cap) {
    if (!e) { snprintf(out, cap, "%s", what); return; }
    int code = nw_error_get_error_code(e);
    const char *dom = "";
    switch (nw_error_get_error_domain(e)) {
    case nw_error_domain_posix: dom = "POSIX"; break;
    case nw_error_domain_dns: dom = "DNS"; break;
    case nw_error_domain_tls: dom = "TLS"; break;
    default: dom = "network"; break;
    }
    if (nw_error_get_error_domain(e) == nw_error_domain_posix)
        snprintf(out, cap, "%s: %s error %d (%s)", what, dom, code, strerror(code));
    else
        snprintf(out, cap, "%s: %s error %d", what, dom, code);
}

static int copy_data(dispatch_data_t d, uint8_t *out, size_t cap) {
    __block size_t o = 0;
    __block int ok = 1;
    dispatch_data_apply(d, ^bool(dispatch_data_t region, size_t offset, const void *buf, size_t size) {
        (void)region; (void)offset;
        if (size > cap - o) { ok = 0; return false; }
        memcpy(out + o, buf, size);
        o += size;
        return true;
    });
    return ok ? (int)o : -1;
}

static int send_raw(cc_chan *c, const char *src, const char *dst, const char *ns, const char *json);

static void deliver(cc_chan *c, const uint8_t *body, size_t len) {
    cc_msg m;
    if (cc_msg_decode(body, len, &m) < 0) {
        fail(c, "malformed message from the device");
        return;
    }
    atomic_store(&c->last_rx_ms, now_ms());
    char *payload = malloc(m.payload_len + 1);
    if (!payload) { fail(c, "out of memory"); return; }
    if (m.payload_len) memcpy(payload, m.payload, m.payload_len);
    payload[m.payload_len] = 0;
    if (strcmp(m.ns, NS_HEARTBEAT) == 0) {
        if (strstr(payload, "\"PING\"")) send_raw(c, m.dst, m.src, NS_HEARTBEAT, "{\"type\":\"PONG\"}");
        free(payload);
        return;
    }
    if (cc_trace) cc_trace('<', m.ns, m.src, m.dst, m.binary ? "(binary)" : payload);
    pthread_mutex_lock(&c->mu);
    if (c->count == INBOX) {  // nobody reads: drop the oldest
        cc_inmsg_free(&c->inbox[c->head]);
        c->head = (c->head + 1) % INBOX;
        c->count--;
    }
    cc_inmsg *slot = &c->inbox[(c->head + c->count) % INBOX];
    memcpy(slot->src, m.src, sizeof slot->src);
    memcpy(slot->dst, m.dst, sizeof slot->dst);
    memcpy(slot->ns, m.ns, sizeof slot->ns);
    slot->binary = m.binary;
    slot->payload = payload;
    slot->payload_len = m.payload_len;
    c->count++;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->mu);
}

static void read_header(cc_chan *c);

static void read_body(cc_chan *c, uint32_t len) {
    ref(c);
    nw_connection_receive(c->conn, len, len, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t error) {
        (void)ctx; (void)done;
        if (error || !content || dispatch_data_get_size(content) != len) {
            char why[200];
            describe(error, "connection closed by the device", why, sizeof why);
            fail(c, why);
        } else {
            uint8_t *body = malloc(len);
            if (body && copy_data(content, body, len) == (int)len) {
                deliver(c, body, len);
                if (cc_chan_alive(c)) read_header(c);
            } else {
                fail(c, "out of memory");
            }
            free(body);
        }
        unref(c);
    });
}

static void read_header(cc_chan *c) {
    ref(c);
    nw_connection_receive(c->conn, 4, 4, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t error) {
        (void)ctx; (void)done;
        uint8_t h[4];
        if (error || !content || dispatch_data_get_size(content) != 4 || copy_data(content, h, 4) != 4) {
            char why[200];
            describe(error, "connection closed by the device", why, sizeof why);
            fail(c, why);
        } else {
            uint32_t len = (uint32_t)h[0] << 24 | (uint32_t)h[1] << 16 | (uint32_t)h[2] << 8 | h[3];
            if (len == 0 || len > CC_MAX_MESSAGE) fail(c, "message length out of range");
            else read_body(c, len);
        }
        unref(c);
    });
}

cc_chan *cc_chan_open(const char *host, int port, int timeout_ms, char *err, size_t errlen) {
    if (err && errlen) err[0] = 0;
    cc_chan *c = calloc(1, sizeof *c);
    if (!c) return NULL;
    pthread_mutex_init(&c->mu, NULL);
    pthread_cond_init(&c->cv, NULL);
    atomic_init(&c->refs, 1);
    atomic_init(&c->last_rx_ms, now_ms());
    c->q = dispatch_queue_create("castcore.chan", DISPATCH_QUEUE_SERIAL);
    char portstr[16];
    snprintf(portstr, sizeof portstr, "%d", port);
    nw_endpoint_t ep = nw_endpoint_create_host(host, portstr);
    dispatch_queue_t q = c->q;
    nw_parameters_t params = nw_parameters_create_secure_tcp(
        ^(nw_protocol_options_t tls) {
            sec_protocol_options_t so = nw_tls_copy_sec_protocol_options(tls);
            sec_protocol_options_set_verify_block(
                so, ^(sec_protocol_metadata_t md, sec_trust_t trust, sec_protocol_verify_complete_t complete) {
                    (void)md; (void)trust;
                    complete(true);
                },
                q);
            nw_release(so);
        },
        NW_PARAMETERS_DEFAULT_CONFIGURATION);
    c->conn = nw_connection_create(ep, params);
    nw_release(ep);
    nw_release(params);
    nw_connection_set_queue(c->conn, c->q);
    ref(c);  // held by the state handler until the connection is cancelled
    nw_connection_set_state_changed_handler(c->conn, ^(nw_connection_state_t st, nw_error_t e) {
        char why[200];
        switch (st) {
        case nw_connection_state_ready:
            pthread_mutex_lock(&c->mu);
            if (c->state == ST_CONNECTING) c->state = ST_READY;
            pthread_cond_broadcast(&c->cv);
            pthread_mutex_unlock(&c->mu);
            break;
        case nw_connection_state_waiting:
            describe(e, "can't reach the device", why, sizeof why);
            pthread_mutex_lock(&c->mu);
            snprintf(c->err, sizeof c->err, "%s", why);  // kept as the reason if the open times out
            pthread_mutex_unlock(&c->mu);
            break;
        case nw_connection_state_failed:
            describe(e, "connection failed", why, sizeof why);
            fail(c, why);
            break;
        case nw_connection_state_cancelled:
            pthread_mutex_lock(&c->mu);
            c->state = ST_CLOSED;
            pthread_cond_broadcast(&c->cv);
            pthread_mutex_unlock(&c->mu);
            nw_connection_set_state_changed_handler(c->conn, NULL);
            unref(c);
            break;
        default:
            break;
        }
    });
    nw_connection_start(c->conn);

    struct timespec dl;
    clock_gettime(CLOCK_REALTIME, &dl);
    dl.tv_sec += timeout_ms / 1000;
    dl.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&c->mu);
    while (c->state == ST_CONNECTING)
        if (pthread_cond_timedwait(&c->cv, &c->mu, &dl) != 0) break;
    int st = c->state;
    if (st != ST_READY && err) snprintf(err, errlen, "%s", c->err[0] ? c->err : "timed out connecting");
    pthread_mutex_unlock(&c->mu);
    if (st != ST_READY) {
        cc_chan_close(c);
        return NULL;
    }
    read_header(c);

    // Heartbeat: a PING every 5 s; no message at all for 20 s means the device is gone.
    c->ping = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, c->q);
    dispatch_source_set_timer(c->ping, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC), 5 * NSEC_PER_SEC,
                              NSEC_PER_SEC / 10);
    ref(c);
    dispatch_source_set_event_handler(c->ping, ^{
        if (now_ms() - atomic_load(&c->last_rx_ms) > 20000) {
            fail(c, "no answer from the device for 20 s");
            return;
        }
        send_raw(c, "sender-0", "receiver-0", NS_HEARTBEAT, "{\"type\":\"PING\"}");
    });
    dispatch_source_set_cancel_handler(c->ping, ^{ unref(c); });
    dispatch_resume(c->ping);
    return c;
}

static int send_raw(cc_chan *c, const char *src, const char *dst, const char *ns, const char *json) {
    if (!cc_chan_alive(c)) return -1;
    size_t jl = strlen(json);
    size_t cap = jl + 3 * CC_ID_MAX + 64;
    uint8_t *buf = malloc(cap);
    if (!buf) return -1;
    size_t n = cc_msg_encode(buf, cap, src, dst, ns, json, jl);
    if (!n) { free(buf); return -1; }
    dispatch_data_t d = dispatch_data_create(buf, n, c->q, DISPATCH_DATA_DESTRUCTOR_FREE);
    ref(c);
    nw_connection_send(c->conn, d, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true, ^(nw_error_t e) {
        if (e) {
            char why[200];
            describe(e, "send failed", why, sizeof why);
            fail(c, why);
        }
        unref(c);
    });
    dispatch_release(d);
    return 0;
}

int cc_chan_send(cc_chan *c, const char *src, const char *dst, const char *ns, const char *json) {
    if (!c || !json) return -1;
    if (cc_trace && strcmp(ns, NS_HEARTBEAT) != 0) cc_trace('>', ns, src, dst, json);
    return send_raw(c, src, dst, ns, json);
}

int cc_chan_recv(cc_chan *c, cc_inmsg *out, int timeout_ms) {
    struct timespec dl;
    clock_gettime(CLOCK_REALTIME, &dl);
    dl.tv_sec += timeout_ms / 1000;
    dl.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&c->mu);
    for (;;) {
        if (c->count > 0) {
            *out = c->inbox[c->head];
            memset(&c->inbox[c->head], 0, sizeof c->inbox[c->head]);
            c->head = (c->head + 1) % INBOX;
            c->count--;
            pthread_mutex_unlock(&c->mu);
            return 1;
        }
        if (c->state == ST_CLOSED) { pthread_mutex_unlock(&c->mu); return -1; }
        if (timeout_ms <= 0 || pthread_cond_timedwait(&c->cv, &c->mu, &dl) != 0) {
            int closed = c->state == ST_CLOSED && c->count == 0;
            pthread_mutex_unlock(&c->mu);
            return closed ? -1 : 0;
        }
    }
}

int cc_chan_alive(cc_chan *c) {
    if (!c) return 0;
    pthread_mutex_lock(&c->mu);
    int a = c->state == ST_READY;
    pthread_mutex_unlock(&c->mu);
    return a;
}

const char *cc_chan_error(cc_chan *c) { return c ? c->err : "no connection"; }

int cc_chan_local_ip(cc_chan *c, char *out, size_t cap) {
    if (!c || !out || cap < INET6_ADDRSTRLEN) return -1;
    out[0] = 0;
    nw_path_t path = nw_connection_copy_current_path(c->conn);
    if (!path) return -1;
    nw_endpoint_t ep = nw_path_copy_effective_local_endpoint(path);
    int rc = -1;
    if (ep) {
        const struct sockaddr *sa = nw_endpoint_get_address(ep);
        if (sa && sa->sa_family == AF_INET)
            rc = inet_ntop(AF_INET, &((const struct sockaddr_in *)sa)->sin_addr, out, (socklen_t)cap) ? 0 : -1;
        else if (sa && sa->sa_family == AF_INET6)
            rc = inet_ntop(AF_INET6, &((const struct sockaddr_in6 *)sa)->sin6_addr, out, (socklen_t)cap) ? 0 : -1;
        nw_release(ep);
    }
    nw_release(path);
    return rc;
}

void cc_chan_close(cc_chan *c) {
    if (!c) return;
    pthread_mutex_lock(&c->mu);
    int was = c->state;
    c->state = ST_CLOSED;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->mu);
    if (c->ping) {
        dispatch_source_cancel(c->ping);
        dispatch_release(c->ping);
        c->ping = NULL;
    }
    (void)was;
    nw_connection_cancel(c->conn);
    unref(c);
}
