// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_dev.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "cc_json.h"

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// Parses a payload with enough tokens for it. Returns 0 and fills d/toks (free *toks), or -1.
static int parse(const char *s, size_t len, cj_doc *doc, cj_tok **toks) {
    int max = (int)(len / 2) + 16;
    if (max > 40000) max = 40000;
    *toks = malloc(sizeof(cj_tok) * (size_t)max);
    if (!*toks) return -1;
    if (cj_parse(doc, s, len, *toks, max) < 0 || cj_type(doc, 0) != CJ_OBJ) {
        free(*toks);
        *toks = NULL;
        return -1;
    }
    return 0;
}

static void on_receiver_status(cc_dev *d, cj_doc *j) {
    int st = cj_key(j, 0, "status");
    if (st < 0) return;
    d->have_status = 1;
    double v;
    int b;
    if (cj_num(j, cj_path(j, st, "volume.level"), &v) == 0) d->volume = v;
    if (cj_bool(j, cj_path(j, st, "volume.muted"), &b) == 0) d->muted = b;
    int app = cj_path(j, st, "applications.0");
    char transport[CC_ID_MAX] = "";
    if (app >= 0) {
        cj_str(j, cj_key(j, app, "appId"), d->app_id, sizeof d->app_id);
        cj_str(j, cj_key(j, app, "displayName"), d->app_name, sizeof d->app_name);
        cj_str(j, cj_key(j, app, "sessionId"), d->session_id, sizeof d->session_id);
        cj_str(j, cj_key(j, app, "transportId"), transport, sizeof transport);
    } else {
        d->app_id[0] = d->app_name[0] = d->session_id[0] = 0;
    }
    if (d->connected_app && strcmp(transport, d->transport_id) != 0) {
        d->app_closed = 1;  // our app is gone or was replaced
        d->connected_app = 0;
    }
    snprintf(d->transport_id, sizeof d->transport_id, "%s", transport);
}

static void on_media_status(cc_dev *d, cj_doc *j) {
    int s = cj_path(j, 0, "status.0");
    if (s < 0) return;
    long long id;
    double v;
    if (cj_int(j, cj_key(j, s, "mediaSessionId"), &id) == 0) d->media_session = id;
    cj_str(j, cj_key(j, s, "playerState"), d->player_state, sizeof d->player_state);
    if (cj_str(j, cj_key(j, s, "idleReason"), d->idle_reason, sizeof d->idle_reason) < 0) d->idle_reason[0] = 0;
    if (cj_num(j, cj_key(j, s, "currentTime"), &v) == 0) { d->current_time = v; d->media_at_ms = now_ms(); }
    d->rate = cj_num(j, cj_key(j, s, "playbackRate"), &v) == 0 ? v : 1;
    d->media_updates++;
    if (cj_num(j, cj_path(j, s, "media.duration"), &v) == 0) d->duration = v;
    int at = cj_key(j, s, "activeTrackIds");
    if (at >= 0) d->active_tracks = cj_count(j, at);
}

// Folds one message into the status fields. Returns its parsed type in type (may be "").
static void handle(cc_dev *d, cc_inmsg *m, char *type, size_t tcap) {
    if (type && tcap) type[0] = 0;
    if (m->binary) return;
    cj_doc j;
    cj_tok *toks;
    if (parse(m->payload, m->payload_len, &j, &toks) < 0) return;
    char t[64] = "";
    cj_str(&j, cj_key(&j, 0, "type"), t, sizeof t);
    if (type && tcap) snprintf(type, tcap, "%s", t);
    if (strcmp(m->ns, NS_CONNECTION) == 0 && strcmp(t, "CLOSE") == 0 && d->connected_app &&
        strcmp(m->src, d->transport_id) == 0) {
        d->app_closed = 1;
        d->connected_app = 0;
    } else if (strcmp(t, "RECEIVER_STATUS") == 0) {
        on_receiver_status(d, &j);
    } else if (strcmp(t, "MEDIA_STATUS") == 0) {
        on_media_status(d, &j);
    }
    free(toks);
}

int cc_dev_open(cc_dev *d, const char *host, int port, char *err, size_t errlen) {
    memset(d, 0, sizeof *d);
    d->ch = cc_chan_open(host, port, 8000, err, errlen);
    if (!d->ch) return -1;
    srand((unsigned)time(NULL) ^ (unsigned)(uintptr_t)d);
    snprintf(d->sender, sizeof d->sender, "sender-%d", 10000 + rand() % 89999);
    d->req = 1 + rand() % 1000;
    d->volume = -1;
    // Our virtual connection to the platform receiver.
    cc_chan_send(d->ch, d->sender, "receiver-0", NS_CONNECTION,
                 "{\"type\":\"CONNECT\",\"origin\":{},\"userAgent\":\"castcore\",\"senderInfo\":{\"sdkType\":2,"
                 "\"version\":\"1.0\",\"platform\":4,\"connectionType\":1}}");
    return 0;
}

void cc_dev_close(cc_dev *d) {
    if (!d->ch) return;
    if (d->connected_app) cc_chan_send(d->ch, d->sender, d->transport_id, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
    cc_chan_send(d->ch, d->sender, "receiver-0", NS_CONNECTION, "{\"type\":\"CLOSE\"}");
    cc_dev_poll(d, 150);  // lets the sends go out
    cc_chan_close(d->ch);
    d->ch = NULL;
}

int cc_dev_send(cc_dev *d, const char *ns, const char *dst, const char *json) {
    if (!d->ch) return -1;
    return cc_chan_send(d->ch, d->sender, dst, ns, json);
}

int cc_dev_poll(cc_dev *d, int ms) {
    if (!d->ch) return -1;
    long long dl = now_ms() + ms;
    for (;;) {
        long long left = dl - now_ms();
        cc_inmsg m;
        int r = cc_chan_recv(d->ch, &m, left > 0 ? (int)left : 0);
        if (r < 0) {
            snprintf(d->err, sizeof d->err, "%s", cc_chan_error(d->ch));
            return -1;
        }
        if (r == 0) return 0;
        handle(d, &m, NULL, 0);
        cc_inmsg_free(&m);
    }
}

int cc_dev_wait_id(cc_dev *d, const char *ns, const char *key, long long id, int timeout_ms, char **reply) {
    if (reply) *reply = NULL;
    if (!d->ch) return -1;
    long long dl = now_ms() + timeout_ms;
    for (;;) {
        long long left = dl - now_ms();
        if (left <= 0) {
            snprintf(d->err, sizeof d->err, "no answer within %d s", timeout_ms / 1000);
            return -1;
        }
        cc_inmsg m;
        int r = cc_chan_recv(d->ch, &m, (int)left);
        if (r < 0) {
            snprintf(d->err, sizeof d->err, "%s", cc_chan_error(d->ch));
            return -1;
        }
        if (r == 0) continue;
        handle(d, &m, NULL, 0);
        int match = 0;
        if (strcmp(m.ns, ns) == 0 && !m.binary) {
            cj_doc j;
            cj_tok *toks;
            if (parse(m.payload, m.payload_len, &j, &toks) == 0) {
                long long v;
                match = cj_int(&j, cj_key(&j, 0, key), &v) == 0 && v == id;
                free(toks);
            }
        }
        if (match) {
            if (reply) {
                *reply = m.payload;
                m.payload = NULL;
            }
            cc_inmsg_free(&m);
            return 0;
        }
        cc_inmsg_free(&m);
    }
}

int cc_dev_request(cc_dev *d, const char *ns, const char *dst, int timeout_ms, char *type_out, size_t type_cap,
                   char **reply, const char *fields_fmt, ...) {
    if (type_out && type_cap) type_out[0] = 0;
    if (reply) *reply = NULL;
    if (!d->ch) return -1;
    char fields[8192];
    va_list ap;
    va_start(ap, fields_fmt);
    int n = vsnprintf(fields, sizeof fields, fields_fmt, ap);
    va_end(ap);
    if (n < 0 || n >= (int)sizeof fields) return -1;
    int id = ++d->req;
    char *json = malloc((size_t)n + 64);
    if (!json) return -1;
    snprintf(json, (size_t)n + 64, "{\"requestId\":%d,%s}", id, fields);
    int rc = cc_chan_send(d->ch, d->sender, dst, ns, json);
    free(json);
    if (rc < 0) return -1;
    char *ans = NULL;
    if (cc_dev_wait_id(d, ns, "requestId", id, timeout_ms, &ans) < 0) return -1;
    if (type_out && type_cap) {
        cj_doc j;
        cj_tok *toks;
        if (parse(ans, strlen(ans), &j, &toks) == 0) {
            cj_str(&j, cj_key(&j, 0, "type"), type_out, type_cap);
            free(toks);
        }
    }
    if (reply) *reply = ans;
    else free(ans);
    return 0;
}

int cc_dev_get_status(cc_dev *d) {
    char type[64];
    if (cc_dev_request(d, NS_RECEIVER, "receiver-0", 5000, type, sizeof type, NULL, "\"type\":\"GET_STATUS\"") < 0)
        return -1;
    return strcmp(type, "RECEIVER_STATUS") == 0 ? 0 : -1;
}

static void connect_app(cc_dev *d) {
    cc_chan_send(d->ch, d->sender, d->transport_id, NS_CONNECTION,
                 "{\"type\":\"CONNECT\",\"origin\":{},\"userAgent\":\"castcore\",\"senderInfo\":{\"sdkType\":2,"
                 "\"version\":\"1.0\",\"platform\":4,\"connectionType\":1}}");
    d->connected_app = 1;
    d->app_closed = 0;
}

int cc_dev_launch(cc_dev *d, const char *app_id, int timeout_ms) {
    char type[64];
    if (cc_dev_get_status(d) == 0 && strcmp(d->app_id, app_id) == 0 && d->transport_id[0]) {
        connect_app(d);
        return 0;
    }
    if (cc_dev_request(d, NS_RECEIVER, "receiver-0", timeout_ms, type, sizeof type, NULL,
                       "\"type\":\"LAUNCH\",\"appId\":\"%s\",\"language\":\"en-US\",\"supportedAppTypes\":[\"WEB\"]",
                       app_id) < 0)
        return -1;
    if (strcmp(type, "RECEIVER_STATUS") != 0) {
        snprintf(d->err, sizeof d->err, "launch refused: %s", type);
        return -1;
    }
    // The answer can come before the app is fully up; wait for a status that names its transport.
    long long dl = now_ms() + timeout_ms;
    while ((strcmp(d->app_id, app_id) != 0 || !d->transport_id[0]) && now_ms() < dl)
        if (cc_dev_poll(d, 250) < 0) return -1;
    if (strcmp(d->app_id, app_id) != 0 || !d->transport_id[0]) {
        snprintf(d->err, sizeof d->err, "the app did not start (running: %s)", d->app_id[0] ? d->app_id : "none");
        return -1;
    }
    connect_app(d);
    return 0;
}

int cc_dev_stop_app(cc_dev *d) {
    if (!d->session_id[0]) return 0;
    char type[64];
    int rc = cc_dev_request(d, NS_RECEIVER, "receiver-0", 5000, type, sizeof type, NULL,
                            "\"type\":\"STOP\",\"sessionId\":\"%s\"", d->session_id);
    d->connected_app = 0;
    return rc;
}

int cc_dev_set_volume(cc_dev *d, double level) {
    if (level < 0) level = 0;
    if (level > 1) level = 1;
    char type[64];
    return cc_dev_request(d, NS_RECEIVER, "receiver-0", 5000, type, sizeof type, NULL,
                          "\"type\":\"SET_VOLUME\",\"volume\":{\"level\":%.3f}", level);
}

int cc_dev_set_muted(cc_dev *d, int muted) {
    char type[64];
    return cc_dev_request(d, NS_RECEIVER, "receiver-0", 5000, type, sizeof type, NULL,
                          "\"type\":\"SET_VOLUME\",\"volume\":{\"muted\":%s}", muted ? "true" : "false");
}

int cc_media_load(cc_dev *d, const cc_load *l, int timeout_ms) {
    if (!d->connected_app || !l || !l->url) return -1;
    char media[6144];
    cj_out o;
    cj_out_init(&o, media, sizeof media);
    cj_raw(&o, "\"type\":\"LOAD\",\"autoplay\":true,\"currentTime\":%.3f,\"media\":{\"contentId\":", l->start);
    cj_qstr(&o, l->url);
    cj_raw(&o, ",\"contentUrl\":");
    cj_qstr(&o, l->url);
    cj_raw(&o, ",\"streamType\":\"%s\",\"contentType\":", l->live ? "LIVE" : "BUFFERED");
    cj_qstr(&o, l->content_type ? l->content_type : "video/mp4");
    if (l->hls_segment_format) { cj_raw(&o, ",\"hlsSegmentFormat\":"); cj_qstr(&o, l->hls_segment_format); }
    if (l->hls_video_segment_format) { cj_raw(&o, ",\"hlsVideoSegmentFormat\":"); cj_qstr(&o, l->hls_video_segment_format); }
    cj_raw(&o, ",\"metadata\":{\"metadataType\":0,\"title\":");
    cj_qstr(&o, l->title ? l->title : "");
    cj_raw(&o, "}");
    if (l->subtitle_url) {
        cj_raw(&o, ",\"tracks\":[{\"trackId\":1,\"type\":\"TEXT\",\"subtype\":\"SUBTITLES\",\"trackContentId\":");
        cj_qstr(&o, l->subtitle_url);
        cj_raw(&o, ",\"trackContentType\":");
        cj_qstr(&o, l->subtitle_type ? l->subtitle_type : "text/vtt");
        cj_raw(&o, ",\"name\":\"Subtitles\",\"language\":");
        cj_qstr(&o, l->subtitle_lang ? l->subtitle_lang : "en");
        cj_raw(&o, "}],\"textTrackStyle\":{\"backgroundColor\":\"#00000000\",\"edgeType\":\"OUTLINE\","
                   "\"edgeColor\":\"#000000FF\",\"foregroundColor\":\"#FFFFFFFF\",\"fontScale\":1.0}");
    }
    cj_raw(&o, "}");
    if (l->subtitle_url) cj_raw(&o, ",\"activeTrackIds\":[%s]", l->subtitles_off ? "" : "1");
    if (o.overflow) return -1;
    char type[64];
    if (cc_dev_request(d, NS_MEDIA, d->transport_id, timeout_ms, type, sizeof type, NULL, "%s", media) < 0) return -1;
    if (strcmp(type, "MEDIA_STATUS") != 0) {
        snprintf(d->err, sizeof d->err, "LOAD answered %s", type);
        return -1;
    }
    return 0;
}

int cc_media_cmd(cc_dev *d, const char *cmd) {
    char type[64];
    if (!d->connected_app) return -1;
    if (cc_dev_request(d, NS_MEDIA, d->transport_id, 8000, type, sizeof type, NULL,
                       "\"type\":\"%s\",\"mediaSessionId\":%lld", cmd, d->media_session) < 0)
        return -1;
    return strcmp(type, "MEDIA_STATUS") == 0 ? 0 : -1;
}

int cc_media_seek(cc_dev *d, double seconds) {
    char type[64];
    if (!d->connected_app) return -1;
    if (cc_dev_request(d, NS_MEDIA, d->transport_id, 10000, type, sizeof type, NULL,
                       "\"type\":\"SEEK\",\"mediaSessionId\":%lld,\"currentTime\":%.3f", d->media_session,
                       seconds) < 0)
        return -1;
    return strcmp(type, "MEDIA_STATUS") == 0 ? 0 : -1;
}

int cc_media_status(cc_dev *d) {
    char type[64];
    if (!d->connected_app) return -1;
    if (cc_dev_request(d, NS_MEDIA, d->transport_id, 5000, type, sizeof type, NULL, "\"type\":\"GET_STATUS\"") < 0)
        return -1;
    return strcmp(type, "MEDIA_STATUS") == 0 ? 0 : -1;
}

int cc_media_subtitles(cc_dev *d, int on) {
    char type[64];
    if (!d->connected_app) return -1;
    if (cc_dev_request(d, NS_MEDIA, d->transport_id, 8000, type, sizeof type, NULL,
                       "\"type\":\"EDIT_TRACKS_INFO\",\"mediaSessionId\":%lld,\"activeTrackIds\":[%s]",
                       d->media_session, on ? "1" : "") < 0)
        return -1;
    return strcmp(type, "MEDIA_STATUS") == 0 ? 0 : -1;
}

long long cc_dev_now_ms(void) { return now_ms(); }

double cc_media_position(const cc_dev *d) {
    double t = d->current_time;
    if (!strcmp(d->player_state, "PLAYING") && d->media_at_ms > 0) t += (double)(now_ms() - d->media_at_ms) / 1000.0 * (d->rate > 0 ? d->rate : 1);
    if (d->duration > 0 && t > d->duration) t = d->duration;
    return t;
}
