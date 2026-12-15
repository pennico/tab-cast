// SPDX-License-Identifier: GPL-3.0-or-later
//
// probe-cast: does a Chromecast without Google TV (no apps of our own) work with what is built into it?
//
//   probe-cast list                                  Gate 0: find Chromecasts, connect over CASTV2 (TLS), read
//                                                    name, model, firmware and what is running.
//   probe-cast play FILE [--sub FILE.srt]            Gate 1: the Default Media Receiver plays a file served from this
//                    [--hold 60] [--start 0]         Mac (Range requests): load, play, pause, seek, volume,
//                                                    subtitles, then holds and reports.
//   probe-cast mirror [--source pattern|screen]      Gate 2: Cast Streaming (the mirroring receiver) with H.264 from
//                     [--size 720|1080] [--fps 30]   VideoToolbox and Opus/AAC from AudioToolbox. The pattern has a
//                     [--mbps 5] [--delay 400]       frame counter, a moving bar and a white flash with a beep every
//                     [--audio opus|aac|none]        second (sound in sync: flash and beep together). Reports every
//                     [--secs 60] [--no-hack]        10 s: frames, Mbit/s, retransmits, drops, round trip, frames
//                     [--busy]                       (--busy: random blocks, so the encoder uses its whole bit rate)
//                                                    the TV played late (its own frame log), CPU.
// Common: --device NAME (part of the name) or --ip ADDR, --log FILE, --json FILE, --trace (every CASTV2 message).
//
// Built as a small app (probe-cast.app) so the local-network, incoming-connection and screen-recording permissions go
// to it: open -W build/probe-cast.app --args … --log run.txt. Running build/probe-cast directly also works when the
// terminal has those permissions.

#import <Foundation/Foundation.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreText/CoreText.h>
#include <mach/mach.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <sys/resource.h>

#include "cc_avenc.h"
#include "cc_dev.h"
#include "cc_discover.h"
#include "cc_fileserve.h"
#include "cc_json.h"
#include "cc_stream.h"
#include "cc_subs.h"

// ---------------------------------------------------------------------------------------------- log

static FILE *g_log;
static int g_trace;
static atomic_int g_stop;

static void logf_(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void logf_(const char *fmt, ...) {
    char ts[32];
    struct timeval tv;
    gettimeofday(&tv, NULL);
    struct tm tm;
    localtime_r(&tv.tv_sec, &tm);
    snprintf(ts, sizeof ts, "%02d:%02d:%02d.%03d", tm.tm_hour, tm.tm_min, tm.tm_sec, (int)(tv.tv_usec / 1000));
    char msg[4096];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    printf("%s %s\n", ts, msg);
    fflush(stdout);
    if (g_log) { fprintf(g_log, "%s %s\n", ts, msg); fflush(g_log); }
}
#define LOG(...) logf_(__VA_ARGS__)

static void trace(char dir, const char *ns, const char *src, const char *dst, const char *payload) {
    if (!g_trace) return;
    const char *short_ns = strrchr(ns, '.');
    LOG("  %c %s %s→%s %.1500s", dir, short_ns ? short_ns + 1 : ns, src, dst, payload);
}

static void on_sigint(int sig) { (void)sig; atomic_store(&g_stop, 1); }

// ---------------------------------------------------------------------------------------------- options

typedef struct {
    const char *cmd, *device, *ip, *file, *sub, *source, *audio, *codec, *json, *ctype;
    int size, fps, delay, secs, hold, hack, busy;
    double mbps, start;
} opts_t;

static opts_t O = { .source = "pattern", .audio = "opus", .codec = "h264", .size = 1080, .fps = 30, .delay = 400,
                    .secs = 60, .hold = 60, .hack = 1, .mbps = 5 };

static void usage(void) {
    fprintf(stderr,
            "probe-cast list | play FILE [--sub FILE] [--hold S] [--start S] [--ctype TYPE] |\n"
            "           mirror [--source pattern|screen] [--size 720|1080] [--fps N] [--mbps N] [--delay MS]\n"
            "                  [--audio opus|aac|none] [--secs S] [--no-hack] [--busy]\n"
            "  common: --device NAME | --ip ADDR, --log FILE, --json FILE, --trace\n");
    exit(2);
}

// ---------------------------------------------------------------------------------------------- device

typedef struct {
    char name[128], model[64], ip[64];
    int port;
} target_t;

static int pick_device(target_t *t) {
    memset(t, 0, sizeof *t);
    if (O.ip) {
        snprintf(t->ip, sizeof t->ip, "%s", O.ip);
        snprintf(t->name, sizeof t->name, "%s", O.ip);
        t->port = 8009;
        return 0;
    }
    cc_device d[CC_MAX_DEVICES];
    char err[256];
    LOG("looking for Chromecasts (5 s)…");
    int n = cc_discover(d, CC_MAX_DEVICES, 5000, err, sizeof err);
    if (n < 0) { LOG("discovery failed: %s", err); return -1; }
    for (int i = 0; i < n; i++) {
        if (O.device && !strcasestr(d[i].name, O.device)) continue;
        snprintf(t->name, sizeof t->name, "%s", d[i].name);
        snprintf(t->model, sizeof t->model, "%s", d[i].model);
        snprintf(t->ip, sizeof t->ip, "%s", d[i].ip);
        t->port = d[i].port;
        LOG("using \"%s\" (%s) at %s:%d", t->name, t->model, t->ip, t->port);
        return 0;
    }
    LOG(n ? "no Chromecast matches --device %s" : "no Chromecast found%s", O.device ? O.device : "");
    return -1;
}

// GET http://ip:8008/setup/eureka_info (the device's own info page, no login) into out.
static int eureka(const char *ip, char *out, size_t cap) {
    out[0] = 0;
    NSString *u = [NSString stringWithFormat:@"http://%s:8008/setup/eureka_info?params=version,name,build_info,device_info", ip];
    NSMutableURLRequest *rq = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:u]];
    rq.timeoutInterval = 4;
    __block NSData *body = nil;
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [[[NSURLSession sharedSession] dataTaskWithRequest:rq completionHandler:^(NSData *d, NSURLResponse *r, NSError *e) {
        (void)r; (void)e;
        body = d;
        dispatch_semaphore_signal(sem);
    }] resume];
    dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 6 * NSEC_PER_SEC));
    if (!body || body.length == 0 || body.length >= cap) return -1;
    memcpy(out, body.bytes, body.length);
    out[body.length] = 0;
    return 0;
}

// ---------------------------------------------------------------------------------------------- results

static char g_json[65536];
static cj_out g_jo;
static int g_jfirst = 1;

static void jkey(const char *k) { cj_raw(&g_jo, "%s", g_jfirst ? "" : ","); g_jfirst = 0; cj_qstr(&g_jo, k); cj_raw(&g_jo, ":"); }
static void jstr(const char *k, const char *v) { jkey(k); cj_qstr(&g_jo, v); }
static void jnum(const char *k, double v) { jkey(k); cj_raw(&g_jo, "%.3f", v); }
static void jraw(const char *k, const char *v) { jkey(k); cj_raw(&g_jo, "%s", v && *v ? v : "null"); }

static void json_write(void) {
    cj_raw(&g_jo, "}");
    if (!O.json) return;
    FILE *f = fopen(O.json, "w");
    if (f) { fputs(g_json, f); fputc('\n', f); fclose(f); }
}

static int g_pass = 1;
static void step(int ok, const char *what) {
    LOG("%s  %s", ok ? "PASS" : "FAIL", what);
    if (!ok) g_pass = 0;
}

// ---------------------------------------------------------------------------------------------- gate 0: list

static int cmd_list(void) {
    cc_device d[CC_MAX_DEVICES];
    char err[256];
    LOG("Gate 0: discovery (mDNS _googlecast._tcp, 6 s)");
    int n = O.ip ? 0 : cc_discover(d, CC_MAX_DEVICES, 6000, err, sizeof err);
    if (O.ip) {
        memset(d, 0, sizeof d[0]);
        snprintf(d[0].ip, sizeof d[0].ip, "%s", O.ip);
        snprintf(d[0].name, sizeof d[0].name, "%s", O.ip);
        d[0].port = 8009;
        n = 1;
    }
    if (n < 0) { LOG("discovery failed: %s", err); step(0, "discovery"); return 1; }
    LOG("found %d device(s)", n);
    step(n > 0, "a Chromecast answers mDNS");
    jkey("devices");
    cj_raw(&g_jo, "[");
    for (int i = 0; i < n; i++) {
        LOG("— \"%s\" model \"%s\" at %s:%d (status \"%s\", capabilities %ld)", d[i].name, d[i].model, d[i].ip,
            d[i].port, d[i].status, d[i].caps);
        cc_dev dev;
        char e2[256];
        struct timeval t0, t1;
        gettimeofday(&t0, NULL);
        int ok = cc_dev_open(&dev, d[i].ip, d[i].port, e2, sizeof e2) == 0;
        gettimeofday(&t1, NULL);
        double ms = (t1.tv_sec - t0.tv_sec) * 1000.0 + (t1.tv_usec - t0.tv_usec) / 1000.0;
        int st = ok && cc_dev_get_status(&dev) == 0;
        if (ok) {
            LOG("  TLS + CASTV2 connected in %.0f ms; RECEIVER_STATUS %s: volume %.2f%s, running: %s %s", ms,
                st ? "answered" : "MISSING", dev.volume, dev.muted ? " (muted)" : "", dev.app_id[0] ? dev.app_id : "nothing",
                dev.app_name);
        } else {
            LOG("  connect failed: %s", e2);
        }
        step(ok && st, "CASTV2 over TLS works (connect + RECEIVER_STATUS)");
        char info[16384];
        char build[64] = "", sysbuild[64] = "", model[128] = "", maker[128] = "";
        if (eureka(d[i].ip, info, sizeof info) == 0) {
            cj_tok *t = malloc(sizeof(cj_tok) * 4096);
            cj_doc j;
            if (t && cj_parse(&j, info, strlen(info), t, 4096) > 0) {
                // newer firmware: build_info.*; older (1.x): at the top level
                if (cj_str(&j, cj_path(&j, 0, "build_info.cast_build_revision"), build, sizeof build) < 0)
                    cj_str(&j, cj_key(&j, 0, "cast_build_revision"), build, sizeof build);
                if (cj_str(&j, cj_path(&j, 0, "build_info.system_build_number"), sysbuild, sizeof sysbuild) < 0)
                    cj_str(&j, cj_key(&j, 0, "build_version"), sysbuild, sizeof sysbuild);
                cj_str(&j, cj_path(&j, 0, "device_info.model_name"), model, sizeof model);
                cj_str(&j, cj_path(&j, 0, "device_info.manufacturer"), maker, sizeof maker);
            }
            free(t);
            int sig = 0;
            {
                cj_tok *t2 = malloc(sizeof(cj_tok) * 4096);
                cj_doc j2;
                long long v;
                if (t2 && cj_parse(&j2, info, strlen(info), t2, 4096) > 0 && cj_int(&j2, cj_key(&j2, 0, "signal_level"), &v) == 0) sig = (int)v;
                free(t2);
            }
            LOG("  eureka_info: %s%s%scast firmware %s (build %s), Wi-Fi signal %d dBm", maker, model, maker[0] || model[0] ? ", " : "",
                build, sysbuild, sig);
        } else {
            LOG("  eureka_info (port 8008): not available");
        }
        cj_raw(&g_jo, "%s{", i ? "," : "");
        int jf = g_jfirst;
        g_jfirst = 1;
        jstr("name", d[i].name);
        jstr("model", d[i].model[0] ? d[i].model : model);
        jstr("firmware", build);
        jstr("system_build", sysbuild);
        jnum("connect_ms", ms);
        jnum("castv2_ok", ok && st);
        jstr("running", dev.app_id);
        cj_raw(&g_jo, "}");
        g_jfirst = jf;
        if (ok) cc_dev_close(&dev);
    }
    cj_raw(&g_jo, "]");
    return g_pass ? 0 : 1;
}

// ---------------------------------------------------------------------------------------------- gate 1: play

static const char *guess_type(const char *path) {
    const char *e = strrchr(path, '.');
    if (!e) return "video/mp4";
    if (!strcasecmp(e, ".mp4") || !strcasecmp(e, ".m4v") || !strcasecmp(e, ".mov")) return "video/mp4";
    if (!strcasecmp(e, ".webm")) return "video/webm";
    if (!strcasecmp(e, ".mkv")) return "video/x-matroska";
    if (!strcasecmp(e, ".mp3")) return "audio/mpeg";
    if (!strcasecmp(e, ".m4a")) return "audio/mp4";
    if (!strcasecmp(e, ".m3u8")) return "application/x-mpegURL";
    return "video/mp4";
}

static void fs_log(const char *method, const char *path, const char *range, int status) {
    const char *name = strrchr(path, '/');
    LOG("  http %s …%s %s → %d", method, name ? name : path, range && *range ? range : "", status);
}

// Polls media status until pred holds or timeout. Returns 1 if it held.
static int wait_media(cc_dev *d, int timeout_ms, int (*pred)(cc_dev *, void *), void *arg) {
    for (int t = 0; t < timeout_ms; t += 500) {
        if (pred(d, arg)) return 1;
        if (d->app_closed) { LOG("  the receiver app was closed (another sender?)"); return 0; }
        if (cc_media_status(d) < 0 && cc_dev_poll(d, 500) < 0) return 0;
        cc_dev_poll(d, 500);
    }
    return pred(d, arg);
}
static int is_state(cc_dev *d, void *s) { return strcmp(d->player_state, (const char *)s) == 0; }
static int playing_past(cc_dev *d, void *t) { return is_state(d, "PLAYING") && d->current_time >= *(double *)t; }

static int cmd_play(void) {
    if (!O.file) usage();
    char path[PATH_MAX];
    if (!realpath(O.file, path)) { LOG("no file %s", O.file); return 1; }
    target_t t;
    if (pick_device(&t) < 0) return 1;
    cc_dev d;
    char err[256];
    if (cc_dev_open(&d, t.ip, t.port, err, sizeof err) < 0) { LOG("connect: %s", err); step(0, "connect"); return 1; }
    cc_dev_get_status(&d);
    double vol0 = d.volume;
    char ip[64] = "";
    cc_chan_local_ip(d.ch, ip, sizeof ip);
    cc_fs_log = fs_log;
    cc_fs *fs = cc_fs_start(0, err, sizeof err);
    if (!fs) { LOG("%s", err); return 1; }
    char p[256], url[512], suburl[512] = "";
    cc_fs_add_file(fs, path, O.ctype ? O.ctype : guess_type(path), p, sizeof p);
    snprintf(url, sizeof url, "http://%s:%d%s", ip, cc_fs_port(fs), p);
    if (O.sub) {
        NSData *raw = [NSData dataWithContentsOfFile:@(O.sub)];
        size_t vl = 0;
        char *vtt = raw ? cc_subs_to_vtt(raw.bytes, raw.length, &vl) : NULL;
        if (vtt) {
            cc_fs_add_data(fs, "subtitles.vtt", vtt, vl, "text/vtt; charset=utf-8", p, sizeof p);
            snprintf(suburl, sizeof suburl, "http://%s:%d%s", ip, cc_fs_port(fs), p);
            free(vtt);
            LOG("subtitles: %s → WebVTT, %zu bytes", O.sub, vl);
        } else {
            LOG("subtitles: %s is not SubRip/WebVTT", O.sub);
        }
    }
    LOG("serving %s as %s", path, url);
    jstr("device", t.name);
    jstr("file", strrchr(path, '/') + 1);

    struct timeval t0, t1;
    gettimeofday(&t0, NULL);
    int ok = cc_dev_launch(&d, CC_APP_DEFAULT_MEDIA, 20000) == 0;
    step(ok, "Default Media Receiver launched");
    if (!ok) { LOG("  %s", d.err); goto done; }
    cc_load l = { .url = url, .content_type = O.ctype ? O.ctype : guess_type(path), .title = "Tab Cast probe",
                  .subtitle_url = suburl[0] ? suburl : NULL, .subtitle_lang = "en", .start = O.start };
    ok = cc_media_load(&d, &l, 30000) == 0;
    step(ok, "LOAD accepted");
    if (!ok) { LOG("  %s (idle reason %s)", d.err, d.idle_reason); goto done; }
    double past = O.start + 1;
    ok = wait_media(&d, 30000, playing_past, &past);
    gettimeofday(&t1, NULL);
    double start_s = (t1.tv_sec - t0.tv_sec) + (t1.tv_usec - t0.tv_usec) / 1e6;
    step(ok, "playing (time advancing)");
    LOG("  from launch to playing: %.1f s; duration %.1f s; state %s %s", start_s, d.duration, d.player_state, d.idle_reason);
    jnum("start_s", start_s);
    jnum("duration_s", d.duration);
    if (!ok) goto done;

    // 10 s of playing: the position should move about 10 s.
    cc_media_status(&d);
    double a = d.current_time;
    for (int i = 0; i < 20 && !atomic_load(&g_stop); i++) cc_dev_poll(&d, 500);
    cc_media_status(&d);
    double moved = d.current_time - a;
    step(moved > 8 && moved < 12, "plays at normal speed (10 s wall clock)");
    LOG("  position moved %.2f s in 10 s", moved);
    jnum("speed_10s", moved);

    ok = cc_media_cmd(&d, "PAUSE") == 0 && wait_media(&d, 5000, is_state, "PAUSED");
    double pa = d.current_time;
    for (int i = 0; i < 6; i++) cc_dev_poll(&d, 500);
    cc_media_status(&d);
    step(ok && fabs(d.current_time - pa) < 0.5, "pause holds");
    ok = cc_media_cmd(&d, "PLAY") == 0 && wait_media(&d, 5000, is_state, "PLAYING");
    step(ok, "play again");

    double target = d.duration > 120 ? d.duration / 2 : (d.duration > 20 ? d.duration - 10 : 0);
    if (target > 0) {
        gettimeofday(&t0, NULL);
        ok = cc_media_seek(&d, target) == 0;
        double tt = target + 1;
        ok = ok && wait_media(&d, 15000, playing_past, &tt);
        gettimeofday(&t1, NULL);
        double seek_s = (t1.tv_sec - t0.tv_sec) + (t1.tv_usec - t0.tv_usec) / 1e6;
        step(ok, "seek (Range request) and play on");
        LOG("  seek to %.0f s: playing again at %.1f s after %.1f s", target, d.current_time, seek_s);
        jnum("seek_s", seek_s);
    }

    ok = cc_dev_set_volume(&d, 0.3) == 0;
    cc_dev_poll(&d, 800);
    cc_dev_get_status(&d);
    step(ok && fabs(d.volume - 0.3) < 0.02, "volume set (0.3)");
    if (vol0 >= 0) cc_dev_set_volume(&d, vol0);

    if (suburl[0]) {
        cc_media_status(&d);
        int on = d.active_tracks;
        ok = cc_media_subtitles(&d, 0) == 0;
        cc_media_status(&d);
        int off = d.active_tracks;
        ok = ok && cc_media_subtitles(&d, 1) == 0;
        cc_media_status(&d);
        step(on == 1 && off == 0 && d.active_tracks == 1 && ok, "subtitle track on / off / on");
        LOG("  (look at the TV: are the subtitles shown? the owner checks this)");
    }

    LOG("holding for %d s (Ctrl-C ends)…", O.hold);
    for (int s = 0; s < O.hold && !atomic_load(&g_stop); s += 5) {
        for (int i = 0; i < 10; i++) cc_dev_poll(&d, 500);
        if (cc_media_status(&d) < 0 || d.app_closed) { LOG("  status lost (%s)", d.err); break; }
        long req;
        long long bytes;
        int conns;
        cc_fs_stats(fs, &req, &bytes, &conns);
        LOG("  %s at %.1f / %.1f s; served %ld requests, %.1f MB, %d connections open", d.player_state, d.current_time,
            d.duration, req, bytes / 1e6, conns);
        if (strcmp(d.player_state, "IDLE") == 0) { LOG("  idle: %s", d.idle_reason); break; }
    }
    step(strcmp(d.player_state, "PLAYING") == 0 || strcmp(d.idle_reason, "FINISHED") == 0, "still playing after the hold");
    cc_media_cmd(&d, "STOP");
done:
    jraw("pass", g_pass ? "true" : "false");
    cc_dev_stop_app(&d);
    if (vol0 >= 0) cc_dev_set_volume(&d, vol0);
    cc_dev_close(&d);
    cc_fs_stop(fs);
    return g_pass ? 0 : 1;
}

// ---------------------------------------------------------------------------------------------- gate 2: mirror

typedef struct {
    cs_sender *s;
    cc_venc *venc;
    cc_aenc *aenc;
    int w, h, fps;
    // latest picture, encoded at a steady rate
    CVPixelBufferRef latest;
    pthread_mutex_t mu;
    atomic_long captured;
    // audio RTP anchor
    int a_anchored;
    uint64_t a_idx0;
    uint32_t a_rtp0;
    long a_reanchors;
} mirror_t;

static mirror_t M;

static void on_video(void *ctx, const uint8_t *data, size_t len, int key, uint64_t us) {
    (void)ctx;
    cs_frame(M.s, CS_VIDEO, data, len, key, cs_rtp_for(M.s, CS_VIDEO, us), us);
}

static void on_audio(void *ctx, const uint8_t *data, size_t len, uint64_t us, uint64_t idx) {
    (void)ctx;
    uint32_t actual = cs_rtp_for(M.s, CS_AUDIO, us);
    uint32_t expect = M.a_rtp0 + (uint32_t)(idx - M.a_idx0);
    if (!M.a_anchored || abs((int32_t)(actual - expect)) > 960) {  // more than 20 ms off the capture clock
        if (M.a_anchored) M.a_reanchors++;
        M.a_anchored = 1;
        M.a_idx0 = idx;
        M.a_rtp0 = actual;
        expect = actual;
    }
    cs_frame(M.s, CS_AUDIO, data, len, 1, expect, us);
}

// Encodes one picture. Called from the pattern thread or the capture queue, and by the refresh thread for a still
// screen; serialized, and capture times kept increasing.
static uint64_t g_last_enc_us;
static int g_first_frame = 1;
static void encode_px(CVPixelBufferRef px, uint64_t us) {
    pthread_mutex_lock(&M.mu);
    if (us <= g_last_enc_us) us = g_last_enc_us + 1;
    g_last_enc_us = us;
    int key = g_first_frame || cs_want_key(M.s);
    g_first_frame = 0;
    cc_venc_encode(M.venc, px, us, key);
    pthread_mutex_unlock(&M.mu);
    atomic_fetch_add(&M.captured, 1);
}

static void set_latest(CVPixelBufferRef px, uint64_t us) {
    pthread_mutex_lock(&M.mu);
    if (M.latest) CVPixelBufferRelease(M.latest);
    M.latest = px ? CVPixelBufferRetain(px) : NULL;
    pthread_mutex_unlock(&M.mu);
    if (px) encode_px(px, us);
}

// A still screen gives no new captures: re-send the last picture when nothing came for 200 ms, so the receiver keeps
// a picture and a lost frame is replaced soon.
static void *refresh_thread(void *arg) {
    (void)arg;
    while (!atomic_load(&g_stop)) {
        usleep(50000);
        uint64_t now = cs_now_us();
        pthread_mutex_lock(&M.mu);
        int stale = M.latest && now - g_last_enc_us > 200000;
        CVPixelBufferRef px = stale ? CVPixelBufferRetain(M.latest) : NULL;
        pthread_mutex_unlock(&M.mu);
        if (px) {
            encode_px(px, now);
            CVPixelBufferRelease(px);
        }
    }
    return NULL;
}

// --- test pattern

static CVPixelBufferPoolRef g_pool;
static CTFontRef g_font, g_big;

static void draw_text(CGContextRef c, CTFontRef f, double x, double y, const char *s) {
    CFStringRef str = CFStringCreateWithCString(NULL, s, kCFStringEncodingUTF8);
    const void *k[] = { kCTFontAttributeName, kCTForegroundColorFromContextAttributeName };
    const void *v[] = { f, kCFBooleanTrue };
    CFDictionaryRef a = CFDictionaryCreate(NULL, k, v, 2, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CFAttributedStringRef as = CFAttributedStringCreate(NULL, str, a);
    CTLineRef line = CTLineCreateWithAttributedString(as);
    CGContextSetTextPosition(c, x, y);
    CTLineDraw(line, c);
    CFRelease(line);
    CFRelease(as);
    CFRelease(a);
    CFRelease(str);
}

static CVPixelBufferRef pattern_frame(long n, uint64_t t_us) {
    CVPixelBufferRef px = NULL;
    if (CVPixelBufferPoolCreatePixelBuffer(NULL, g_pool, &px) != kCVReturnSuccess) return NULL;
    CVPixelBufferLockBaseAddress(px, 0);
    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef c = CGBitmapContextCreate(CVPixelBufferGetBaseAddress(px), (size_t)M.w, (size_t)M.h, 8,
                                           CVPixelBufferGetBytesPerRow(px), cs,
                                           kCGImageAlphaNoneSkipFirst | kCGBitmapByteOrder32Little);
    double W = M.w, H = M.h;
    CGContextSetRGBFillColor(c, 0.12, 0.12, 0.14, 1);
    CGContextFillRect(c, CGRectMake(0, 0, W, H));
    int ms = (int)((t_us / 1000) % 1000);
    if (ms < 100) {  // the flash, with the beep
        CGContextSetRGBFillColor(c, 1, 1, 1, 1);
        CGContextFillRect(c, CGRectMake(W * 0.35, H * 0.30, W * 0.30, H * 0.40));
    }
    // frame boxes: one lit per frame, 30 in a row (a skipped box = a dropped or late frame)
    double bw = W / 32;
    for (int i = 0; i < 30; i++) {
        int lit = (int)(n % 30) == i;
        CGContextSetRGBFillColor(c, lit ? 0.2 : 0.25, lit ? 0.9 : 0.25, lit ? 0.3 : 0.28, 1);
        CGContextFillRect(c, CGRectMake(bw + i * bw, H * 0.08, bw * 0.8, bw * 0.8));
    }
    if (O.busy) {  // random blocks in the lower half: the encoder has to spend its whole bit rate
        double bs = H / 27.0;
        for (int i = 0; i < 700; i++) {
            uint32_t r = arc4random();
            CGContextSetRGBFillColor(c, (r & 255) / 255.0, (r >> 8 & 255) / 255.0, (r >> 16 & 255) / 255.0, 1);
            CGContextFillRect(c, CGRectMake(arc4random_uniform((uint32_t)(W - bs)), H * 0.2 + arc4random_uniform((uint32_t)(H * 0.4)), bs, bs));
        }
    }
    // a bar crossing the picture every 2 s (smooth = steady frame rate)
    double x = fmod((double)t_us / 2e6, 1.0) * W;
    CGContextSetRGBFillColor(c, 0.95, 0.75, 0.2, 1);
    CGContextFillRect(c, CGRectMake(x, H * 0.18, W / 80, H * 0.64));
    CGContextSetRGBFillColor(c, 0.9, 0.9, 0.9, 1);
    char s[128];
    struct timeval tv;
    gettimeofday(&tv, NULL);
    struct tm tm;
    localtime_r(&tv.tv_sec, &tm);
    snprintf(s, sizeof s, "%02d:%02d:%02d.%03d", tm.tm_hour, tm.tm_min, tm.tm_sec, (int)(tv.tv_usec / 1000));
    draw_text(c, g_big, W * 0.05, H * 0.85, s);
    snprintf(s, sizeof s, "frame %ld   %dx%d %d fps   flash + beep every second", n, M.w, M.h, M.fps);
    draw_text(c, g_font, W * 0.05, H * 0.80, s);
    CGContextRelease(c);
    CGColorSpaceRelease(cs);
    CVPixelBufferUnlockBaseAddress(px, 0);
    return px;
}

static void *pattern_thread(void *arg) {
    (void)arg;
    const int rate = 48000, chunk = 480;  // sound in 10 ms chunks
    int16_t pcm[480 * 2];
    uint64_t t0 = cs_now_us();
    uint64_t sample = 0;
    long frame = 0;
    while (!atomic_load(&g_stop)) {
        // the next sound chunk and the next picture, each on its own exact grid from t0
        uint64_t ta = t0 + sample * 1000000ULL / (uint64_t)rate;
        uint64_t tv = t0 + (uint64_t)frame * 1000000ULL / (uint64_t)M.fps;
        uint64_t next = ta < tv ? ta : tv, now = cs_now_us();
        if (now < next) { usleep((useconds_t)(next - now)); continue; }
        if (ta <= tv) {
            if (M.aenc) {
                for (int i = 0; i < chunk; i++) {
                    uint64_t si = sample + (uint64_t)i;
                    uint64_t ms_in_s = (si % (uint64_t)rate) * 1000 / (uint64_t)rate;
                    int16_t v = 0;
                    if (ms_in_s < 100) v = (int16_t)(9000 * sin(2 * M_PI * 1000.0 * (double)si / rate));
                    pcm[2 * i] = pcm[2 * i + 1] = v;
                }
                cc_aenc_push(M.aenc, pcm, chunk, ta);
            }
            sample += (uint64_t)chunk;
        } else {
            if (now - tv > 1000000ULL / (uint64_t)M.fps) {  // fell a whole frame behind: skip it, keep the grid
                frame++;
                continue;
            }
            CVPixelBufferRef px = pattern_frame(frame, tv - t0);
            frame++;
            if (px) {
                pthread_mutex_lock(&M.mu);
                if (M.latest) CVPixelBufferRelease(M.latest);
                M.latest = CVPixelBufferRetain(px);
                pthread_mutex_unlock(&M.mu);
                encode_px(px, tv);
                CVPixelBufferRelease(px);
            }
        }
    }
    return NULL;
}

// --- screen capture

@interface ScreenSource : NSObject <SCStreamOutput, SCStreamDelegate>
@property(strong) SCStream *stream;
@end

@implementation ScreenSource
- (void)stream:(SCStream *)stream didOutputSampleBuffer:(CMSampleBufferRef)sb ofType:(SCStreamOutputType)type {
    (void)stream;
    if (type == SCStreamOutputTypeScreen) {
        CFArrayRef att = CMSampleBufferGetSampleAttachmentsArray(sb, false);
        if (att && CFArrayGetCount(att) > 0) {
            CFNumberRef st = CFDictionaryGetValue(CFArrayGetValueAtIndex(att, 0), (__bridge CFStringRef)SCStreamFrameInfoStatus);
            int v = 0;
            if (st) CFNumberGetValue(st, kCFNumberIntType, &v);
            if (v != SCFrameStatusComplete) return;
        }
        CVPixelBufferRef px = CMSampleBufferGetImageBuffer(sb);
        if (px) set_latest(px, (uint64_t)(CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sb)) * 1e6));
        return;
    }
    if (type != SCStreamOutputTypeAudio || !M.aenc) return;
    CMAudioFormatDescriptionRef fd = CMSampleBufferGetFormatDescription(sb);
    const AudioStreamBasicDescription *asbd = fd ? CMAudioFormatDescriptionGetStreamBasicDescription(fd) : NULL;
    if (!asbd || asbd->mFormatID != kAudioFormatLinearPCM || !(asbd->mFormatFlags & kAudioFormatFlagIsFloat)) return;
    size_t need = 0;
    CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sb, &need, NULL, 0, NULL, NULL, 0, NULL);
    AudioBufferList *abl = malloc(need);
    CMBlockBufferRef bb = NULL;
    if (!abl || CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sb, NULL, abl, need, NULL, NULL,
            kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment, &bb) != noErr) { free(abl); return; }
    int frames = (int)CMSampleBufferGetNumSamples(sb);
    int ch = (int)asbd->mChannelsPerFrame;
    int nonint = (asbd->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;
    int16_t *pcm = malloc(sizeof(int16_t) * (size_t)frames * 2);
    for (int i = 0; i < frames && pcm; i++)
        for (int c = 0; c < 2; c++) {
            int src = c < ch ? c : 0;
            float f = nonint ? ((float *)abl->mBuffers[src].mData)[i] : ((float *)abl->mBuffers[0].mData)[i * ch + src];
            if (f > 1) f = 1;
            if (f < -1) f = -1;
            pcm[2 * i + c] = (int16_t)(f * 32767);
        }
    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sb);
    uint64_t us = (uint64_t)(CMTimeGetSeconds(pts) * 1e6);
    if (pcm) cc_aenc_push(M.aenc, pcm, frames, us);
    free(pcm);
    free(abl);
    if (bb) CFRelease(bb);
}
- (void)stream:(SCStream *)stream didStopWithError:(NSError *)error {
    (void)stream;
    LOG("screen capture stopped: %s", error.localizedDescription.UTF8String);
}
@end

static ScreenSource *g_screen;

static int start_screen(void) {
    __block SCShareableContent *content = nil;
    __block NSError *err = nil;
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [SCShareableContent getShareableContentWithCompletionHandler:^(SCShareableContent *c, NSError *e) {
        content = c;
        err = e;
        dispatch_semaphore_signal(sem);
    }];
    dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
    if (!content || content.displays.count == 0) {
        LOG("screen capture not allowed or no display: %s", err.localizedDescription.UTF8String ?: "?");
        return -1;
    }
    SCDisplay *disp = content.displays.firstObject;
    SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:disp excludingWindows:@[]];
    SCStreamConfiguration *cfg = [[SCStreamConfiguration alloc] init];
    cfg.width = (size_t)M.w;
    cfg.height = (size_t)M.h;
    cfg.minimumFrameInterval = CMTimeMake(1, M.fps);
    cfg.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    cfg.queueDepth = 6;
    cfg.showsCursor = YES;
    cfg.capturesAudio = M.aenc != NULL;
    cfg.sampleRate = 48000;
    cfg.channelCount = 2;
    cfg.excludesCurrentProcessAudio = YES;
    g_screen = [[ScreenSource alloc] init];
    g_screen.stream = [[SCStream alloc] initWithFilter:filter configuration:cfg delegate:g_screen];
    NSError *e = nil;
    dispatch_queue_t vq = dispatch_queue_create("probe.video", DISPATCH_QUEUE_SERIAL);
    dispatch_queue_t aq = dispatch_queue_create("probe.audio", DISPATCH_QUEUE_SERIAL);
    if (![g_screen.stream addStreamOutput:g_screen type:SCStreamOutputTypeScreen sampleHandlerQueue:vq error:&e] ||
        (cfg.capturesAudio && ![g_screen.stream addStreamOutput:g_screen type:SCStreamOutputTypeAudio sampleHandlerQueue:aq error:&e])) {
        LOG("screen capture: %s", e.localizedDescription.UTF8String);
        return -1;
    }
    __block NSError *se = nil;
    [g_screen.stream startCaptureWithCompletionHandler:^(NSError *x) {
        se = x;
        dispatch_semaphore_signal(sem);
    }];
    dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
    if (se) { LOG("screen capture: %s", se.localizedDescription.UTF8String); return -1; }
    LOG("capturing display %u at %dx%d", (unsigned)disp.displayID, M.w, M.h);
    return 0;
}

// --- CPU

static double proc_cpu_s(void) {
    struct rusage ru;
    getrusage(RUSAGE_SELF, &ru);
    return ru.ru_utime.tv_sec + ru.ru_stime.tv_sec + (ru.ru_utime.tv_usec + ru.ru_stime.tv_usec) / 1e6;
}

static void host_ticks(unsigned long long *busy, unsigned long long *total) {
    host_cpu_load_info_data_t info;
    mach_msg_type_number_t n = HOST_CPU_LOAD_INFO_COUNT;
    *busy = *total = 0;
    if (host_statistics(mach_host_self(), HOST_CPU_LOAD_INFO, (host_info_t)&info, &n) != KERN_SUCCESS) return;
    *busy = info.cpu_ticks[CPU_STATE_USER] + info.cpu_ticks[CPU_STATE_SYSTEM] + info.cpu_ticks[CPU_STATE_NICE];
    *total = *busy + info.cpu_ticks[CPU_STATE_IDLE];
}

static int cmd_mirror(void) {
    M.fps = O.fps;
    M.h = O.size;
    M.w = O.size * 16 / 9;
    if (M.w % 2) M.w++;
    pthread_mutex_init(&M.mu, NULL);
    target_t t;
    if (pick_device(&t) < 0) return 1;
    cc_dev d;
    char err[512];
    if (cc_dev_open(&d, t.ip, t.port, err, sizeof err) < 0) { LOG("connect: %s", err); step(0, "connect"); return 1; }
    int audio = strcmp(O.audio, "none") != 0;
    cs_config cfg = {
        .audio_codec = audio ? O.audio : NULL, .audio_rate = 48000, .audio_channels = 2,
        .audio_bitrate = strcmp(O.audio, "aac") == 0 ? 160000 : 128000,
        .video_codec = O.codec, .width = M.w, .height = M.h, .fps = M.fps,
        .video_max_bitrate = (int)(O.mbps * 1e6), .target_delay_ms = O.delay, .android_hack = O.hack,
    };
    LOG("Gate 2: Cast Streaming %s %dx%d@%d, %.1f Mbit/s, sound %s, target delay %d ms, payload types %s",
        O.codec, M.w, M.h, M.fps, O.mbps, O.audio, O.delay, O.hack ? "127/96 (as Chrome)" : "by codec");
    jstr("device", t.name);
    jstr("source", O.source);
    jstr("codec", O.codec);
    jstr("audio", O.audio);
    jnum("width", M.w);
    jnum("height", M.h);
    jnum("fps", M.fps);
    jnum("mbps", O.mbps);
    jnum("delay_ms", O.delay);
    jnum("busy", O.busy);
    M.s = cs_start(&d, t.ip, &cfg, err, sizeof err);
    step(M.s != NULL, "mirroring receiver launched and the OFFER answered");
    if (!M.s) { LOG("  %s", err); jraw("pass", "false"); cc_dev_close(&d); return 1; }
    LOG("  ANSWER: %.1500s", cs_answer(M.s));
    jraw("answer", cs_answer(M.s));
    if (audio && !cs_has(M.s, CS_AUDIO)) LOG("  the receiver did not take the sound stream");
    M.venc = cc_venc_new(O.codec, M.w, M.h, M.fps, (int)(O.mbps * 1e6) - (audio ? 128000 : 0), on_video, NULL, err, sizeof err);
    if (!M.venc) { LOG("video encoder: %s", err); cs_stop(M.s); cc_dev_close(&d); return 1; }
    LOG("  video encoder: %s", cc_venc_describe(M.venc));
    if (cs_has(M.s, CS_AUDIO)) {
        M.aenc = cc_aenc_new(O.audio, 48000, 2, cfg.audio_bitrate, on_audio, NULL, err, sizeof err);
        if (!M.aenc) LOG("sound encoder: %s (no sound)", err);
    }
    if (strcmp(O.source, "screen") == 0) {
        if (start_screen() < 0) { atomic_store(&g_stop, 1); }
    } else {
        const void *k[] = { kCVPixelBufferPixelFormatTypeKey, kCVPixelBufferWidthKey, kCVPixelBufferHeightKey,
                            kCVPixelBufferIOSurfacePropertiesKey };
        int fmt = kCVPixelFormatType_32BGRA;
        CFNumberRef nf = CFNumberCreate(NULL, kCFNumberIntType, &fmt), nw = CFNumberCreate(NULL, kCFNumberIntType, &M.w),
                    nh = CFNumberCreate(NULL, kCFNumberIntType, &M.h);
        CFDictionaryRef io = CFDictionaryCreate(NULL, NULL, NULL, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
        const void *v[] = { nf, nw, nh, io };
        CFDictionaryRef attrs = CFDictionaryCreate(NULL, k, v, 4, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
        CVPixelBufferPoolCreate(NULL, NULL, attrs, &g_pool);
        CFRelease(attrs); CFRelease(io); CFRelease(nf); CFRelease(nw); CFRelease(nh);
        g_font = CTFontCreateWithName(CFSTR("Menlo"), M.h / 30.0, NULL);
        g_big = CTFontCreateWithName(CFSTR("Menlo-Bold"), M.h / 10.0, NULL);
        pthread_t pt;
        pthread_create(&pt, NULL, pattern_thread, NULL);
        pthread_detach(pt);
    }
    pthread_t et;
    pthread_create(&et, NULL, refresh_thread, NULL);

    // Report every 10 s.
    cs_stats prev = { 0 }, cur;
    double cpu0 = proc_cpu_s();
    unsigned long long hb0, ht0, hb1, ht1;
    host_ticks(&hb0, &ht0);
    long windows = 0, slow_windows = 0;
    double fps_min = 1e9, fps_sum = 0, cpu_sum = 0, host_sum = 0;
    uint64_t start = cs_now_us(), last = start;
    LOG("streaming for %d s (Ctrl-C ends). Look at the TV: steady bar, every box lit in turn, flash and beep together.", O.secs);
    while (!atomic_load(&g_stop) && cs_now_us() - start < (uint64_t)O.secs * 1000000ULL) {
        if (cc_dev_poll(&d, 1000) < 0) { LOG("the connection to the Chromecast closed: %s", d.err); g_pass = 0; break; }
        if (d.app_closed) { LOG("the mirroring receiver was closed on the TV (another sender took over?)"); g_pass = 0; break; }
        uint64_t now = cs_now_us();
        if (now - last < 10000000ULL) continue;
        double secs = (now - last) / 1e6;
        last = now;
        cs_get_stats(M.s, &cur);
        double cpu1 = proc_cpu_s();
        host_ticks(&hb1, &ht1);
        double cpu = (cpu1 - cpu0) / secs * 100, host = ht1 > ht0 ? (double)(hb1 - hb0) / (double)(ht1 - ht0) * 100 : 0;
        cpu0 = cpu1; hb0 = hb1; ht0 = ht1;
        cs_stream_stats *v = &cur.s[CS_VIDEO], *pv = &prev.s[CS_VIDEO], *a = &cur.s[CS_AUDIO], *pa = &prev.s[CS_AUDIO];
        double fps = (v->frames - pv->frames) / secs, played = (v->played - pv->played) / secs;
        double mbit = (v->bytes - pv->bytes + a->bytes - pa->bytes) * 8 / secs / 1e6;
        long vlate = v->late - pv->late, alate = a->late - pa->late;
        LOG("%4.0f s: sent %.1f fps, TV played %.1f fps, %.2f Mbit/s, retransmits %ld, dropped %ld, in flight %d, "
            "rtt %d ms, TV delay %d ms, late video %ld (max %d ms) / sound %ld, PLI %ld, CPU %.0f%% (Mac %.0f%%), "
            "rtcp %ld%s",
            (now - start) / 1e6, fps, played, mbit, (v->retransmits - pv->retransmits) + (a->retransmits - pa->retransmits),
            (v->dropped - pv->dropped), v->in_flight, cur.rtt_ms, v->receiver_delay_ms, vlate, v->late_max_ms, alate,
            cur.plis - prev.plis, cpu, host, cur.rtcp_in - prev.rtcp_in, cur.rtcp_bad ? " (some unreadable)" : "");
        windows++;
        fps_sum += fps;
        if (fps < fps_min) fps_min = fps;
        if (fps < M.fps * 0.9) slow_windows++;
        cpu_sum += cpu;
        host_sum += host;
        prev = cur;
    }
    atomic_store(&g_stop, 1);
    pthread_join(et, NULL);
    if (g_screen) {
        dispatch_semaphore_t sem = dispatch_semaphore_create(0);
        [g_screen.stream stopCaptureWithCompletionHandler:^(NSError *e) { (void)e; dispatch_semaphore_signal(sem); }];
        dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC));
    }
    cs_get_stats(M.s, &cur);
    cs_stream_stats *v = &cur.s[CS_VIDEO], *a = &cur.s[CS_AUDIO];
    double run = (cs_now_us() - start) / 1e6;
    LOG("— summary over %.0f s —", run);
    LOG("video: %ld frames sent (%.1f fps), %ld dropped before sending, %ld acknowledged, TV played %ld, late %ld "
        "(%.2f%%, avg %.0f ms, max %d ms), resent %ld packets on NACK, %ld kickstarts",
        v->frames, v->frames / run, v->dropped, v->acked, v->played, v->late, v->played ? 100.0 * v->late / v->played : 0,
        v->late ? v->late_sum_ms / v->late : 0, v->late_max_ms, v->retransmits, v->kickstarts);
    LOG("sound: %ld frames, TV played %ld, late %ld, retransmitted %ld, re-anchored %ld", a->frames, a->played, a->late,
        a->retransmits, M.a_reanchors);
    LOG("network: rtt %d ms, PLIs %ld, key frames asked %ld, RTCP packets %ld (%ld unreadable)", cur.rtt_ms, cur.plis,
        cur.key_requests, cur.rtcp_in, cur.rtcp_bad);
    if (windows) LOG("10 s windows: %ld, slower than 90%% of %d fps: %ld (average %.1f, lowest %.1f fps); CPU this process "
                     "%.0f%%, Mac %.0f%%",
                     windows, M.fps, slow_windows, fps_sum / windows, fps_min, cpu_sum / windows, host_sum / windows);
    double late_pct = v->played ? 100.0 * v->late / v->played : 100;
    int steady = windows > 0 && slow_windows == 0 && v->dropped <= v->frames / 100 && late_pct < 1.0 && v->played > 0;
    step(steady, "steady frame rate, under 1% dropped and under 1% played late (the TV's own log)");
    LOG("(sound in sync is the owner's check: the flash and the beep together on the TV)");
    jnum("seconds", run);
    jnum("video_frames", v->frames);
    jnum("video_fps", v->frames / run);
    jnum("video_dropped", v->dropped);
    jnum("video_played", v->played);
    jnum("video_late", v->late);
    jnum("video_late_pct", late_pct);
    jnum("video_late_max_ms", v->late_max_ms);
    jnum("retransmits", v->retransmits + a->retransmits);
    jnum("audio_frames", a->frames);
    jnum("audio_played", a->played);
    jnum("audio_late", a->late);
    jnum("rtt_ms", cur.rtt_ms);
    jnum("plis", cur.plis);
    jnum("fps_min_10s", windows ? fps_min : 0);
    jnum("cpu_pct", windows ? cpu_sum / windows : 0);
    jnum("mac_cpu_pct", windows ? host_sum / windows : 0);
    jraw("pass", g_pass ? "true" : "false");
    cs_stop(M.s);
    cc_venc_free(M.venc);
    cc_aenc_free(M.aenc);
    cc_dev_close(&d);
    return g_pass ? 0 : 1;
}

// ---------------------------------------------------------------------------------------------- main

int main(int argc, char **argv) {
    @autoreleasepool {
        if (argc < 2) usage();
        O.cmd = argv[1];
        const char *logfile = NULL;
        for (int i = 2; i < argc; i++) {
            const char *a = argv[i];
#define ARG() (i + 1 < argc ? argv[++i] : (usage(), ""))
            if (!strcmp(a, "--device")) O.device = ARG();
            else if (!strcmp(a, "--ip")) O.ip = ARG();
            else if (!strcmp(a, "--log")) logfile = ARG();
            else if (!strcmp(a, "--json")) O.json = ARG();
            else if (!strcmp(a, "--trace")) g_trace = 1;
            else if (!strcmp(a, "--sub")) O.sub = ARG();
            else if (!strcmp(a, "--ctype")) O.ctype = ARG();
            else if (!strcmp(a, "--hold")) O.hold = atoi(ARG());
            else if (!strcmp(a, "--start")) O.start = atof(ARG());
            else if (!strcmp(a, "--source")) O.source = ARG();
            else if (!strcmp(a, "--audio")) O.audio = ARG();
            else if (!strcmp(a, "--codec")) O.codec = ARG();
            else if (!strcmp(a, "--size")) O.size = atoi(ARG());
            else if (!strcmp(a, "--fps")) O.fps = atoi(ARG());
            else if (!strcmp(a, "--mbps")) O.mbps = atof(ARG());
            else if (!strcmp(a, "--delay")) O.delay = atoi(ARG());
            else if (!strcmp(a, "--secs")) O.secs = atoi(ARG());
            else if (!strcmp(a, "--no-hack")) O.hack = 0;
            else if (!strcmp(a, "--busy")) O.busy = 1;
            else if (a[0] != '-' && !O.file) O.file = a;
            else usage();
        }
        if (O.size != 720 && O.size != 1080 && O.size != 480) usage();
        if (O.fps < 1 || O.fps > 60) usage();
        if (logfile) g_log = fopen(logfile, "a");
        cc_trace = trace;
        signal(SIGINT, on_sigint);
        signal(SIGPIPE, SIG_IGN);
        cj_out_init(&g_jo, g_json, sizeof g_json);
        cj_raw(&g_jo, "{");
        jstr("command", O.cmd);
        int rc;
        if (!strcmp(O.cmd, "list")) rc = cmd_list();
        else if (!strcmp(O.cmd, "play")) rc = cmd_play();
        else if (!strcmp(O.cmd, "mirror")) rc = cmd_mirror();
        else usage(), rc = 2;
        json_write();
        LOG("%s", rc == 0 ? "RESULT: PASS" : "RESULT: FAIL");
        if (g_log) fclose(g_log);
        return rc;
    }
}
