// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: Chromecasts (see chromecast.h).

#import "chromecast.h"
#include <pthread.h>
#include <stdatomic.h>
#include "cc_discover.h"

@implementation TCCastDevice
@end

// ---------------------------------------------------------------------------- finding them

static NSArray<TCCastDevice *> *discover(double seconds) {
    cc_device found[CC_MAX_DEVICES];
    char err[200];
    int n = cc_discover(found, CC_MAX_DEVICES, (int)(seconds * 1000), err, sizeof err);
    NSMutableArray *out = [NSMutableArray array];
    for (int i = 0; i < n; i++) {
        if (!found[i].ip[0] || !found[i].port) continue;
        TCCastDevice *d = [TCCastDevice new];
        d.name = found[i].name[0] ? @(found[i].name) : @(found[i].instance);
        d.model = @(found[i].model);
        d.ident = found[i].id[0] ? @(found[i].id) : @(found[i].instance);
        d.ip = @(found[i].ip);
        d.port = found[i].port;
        if (d.name && d.ident && d.ip) [out addObject:d];
    }
    if (n < 0) NSLog(@"Tab Cast: can't look for Chromecasts: %s", err);
    [out sortUsingComparator:^NSComparisonResult(TCCastDevice *a, TCCastDevice *b) { return [a.name localizedStandardCompare:b.name]; }];
    return out;
}

@implementation TCCastFinder {
    dispatch_queue_t _q;
    CFTimeInterval _last;
}

- (instancetype)init {
    if ((self = [super init])) {
        _q = dispatch_queue_create("tabcast.find", DISPATCH_QUEUE_SERIAL);
        _devices = @[];
        _last = -1e9;
    }
    return self;
}

static CFTimeInterval nowSeconds(void) { return (double)clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1e9; }

- (void)refreshIfOlderThan:(NSTimeInterval)age {
    if (_searching || nowSeconds() - _last < age) return;
    _searching = YES;
    dispatch_async(_q, ^{
        NSArray *list = discover(3);
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_devices = list;
            self->_searching = NO;
            self->_last = nowSeconds();
            if (self.onChange) self.onChange();
        });
    });
}

- (TCCastDevice *)find:(NSString *)ident seconds:(double)seconds {
    __block NSArray *list = nil;
    dispatch_sync(_q, ^{ list = discover(seconds); });
    for (TCCastDevice *d in list) if ([d.ident isEqualToString:ident]) return d;
    return nil;
}

@end

// ---------------------------------------------------------------------------- one session

@implementation TCCastLink {
    cc_dev _dev;
    pthread_mutex_t _mu;     // _dev is used by the watcher and by the caller's requests
    pthread_t _watcher;
    _Atomic int _stop;
    BOOL _watching;
    cs_sender *_mirror;
    BOOL _appActive;          // our receiver app runs (mirroring or media): its closing means a takeover
    _Atomic int _lostSent;
}

+ (instancetype)open:(TCCastDevice *)device error:(NSString **)error {
    TCCastLink *l = [TCCastLink new];
    l->_device = device;
    pthread_mutex_init(&l->_mu, NULL);
    char err[300];
    if (cc_dev_open(&l->_dev, device.ip.UTF8String, device.port, err, sizeof err) != 0 || cc_dev_get_status(&l->_dev) != 0) {
        if (error) *error = [NSString stringWithFormat:@"Can't reach %@ (%s)", device.name, err[0] ? err : l->_dev.err];
        cc_dev_close(&l->_dev);
        return nil;
    }
    l->_watching = pthread_create(&l->_watcher, NULL, watch, (__bridge void *)l) == 0;
    return l;
}

- (void)lost:(NSString *)why {
    if (atomic_exchange(&_lostSent, 1)) return;
    NSLog(@"Tab Cast: Chromecast session lost: %@", why);
    dispatch_async(dispatch_get_main_queue(), ^{ if (self.onLost) self.onLost(why); });
}

/** Reads what the Chromecast says between requests; notices when our app or the connection is gone. */
static void *watch(void *ctx) {
    TCCastLink *l = (__bridge TCCastLink *)ctx;
    long seen = 0;
    while (!atomic_load(&l->_stop)) {
        pthread_mutex_lock(&l->_mu);
        int r = cc_dev_poll(&l->_dev, 100);
        BOOL closed = l->_appActive && l->_dev.app_closed;
        long updates = l->_dev.media_updates;
        pthread_mutex_unlock(&l->_mu);
        if (r < 0) { [l lost:[NSString stringWithFormat:@"%@ went away", l->_device.name]]; break; }
        if (closed) { [l lost:[NSString stringWithFormat:@"Another device took over %@", l->_device.name]]; break; }
        if (updates != seen) {
            seen = updates;
            TCMediaNow now = [l mediaNow];
            dispatch_async(dispatch_get_main_queue(), ^{ if (l.onMedia && !atomic_load(&l->_stop)) l.onMedia(now); });
        }
        usleep(20000);  // lets a request in between
    }
    return NULL;
}

- (cs_sender *)startMirroring:(const cs_config *)cfg error:(NSString **)error {
    [self stopMirroring];
    char err[300] = "";
    pthread_mutex_lock(&_mu);
    cs_sender *s = cs_start(&_dev, _device.ip.UTF8String, cfg, err, sizeof err);
    _mirror = s;
    _appActive = s != NULL;
    pthread_mutex_unlock(&_mu);
    if (!s && error) *error = [NSString stringWithFormat:@"%@ didn't start mirroring (%s)", _device.name, err];
    if (s) NSLog(@"Tab Cast: Chromecast ANSWER %s", cs_answer(s));
    return s;
}

- (void)stopMirroring {
    pthread_mutex_lock(&_mu);
    cs_sender *s = _mirror;
    _mirror = NULL;
    if (s) { _appActive = NO; cs_stop(s); }  // also stops the receiver app
    pthread_mutex_unlock(&_mu);
}

- (NSString *)localAddress {
    char ip[64] = "";
    pthread_mutex_lock(&_mu);
    if (_dev.ch) cc_chan_local_ip(_dev.ch, ip, sizeof ip);
    pthread_mutex_unlock(&_mu);
    return ip[0] ? @(ip) : nil;
}

- (BOOL)load:(const cc_load *)load error:(NSString **)error {
    [self stopMirroring];
    pthread_mutex_lock(&_mu);
    _appActive = NO;
    BOOL ok = cc_dev_launch(&_dev, CC_APP_DEFAULT_MEDIA, 20000) == 0;
    if (ok) {
        _appActive = YES;
        ok = cc_media_load(&_dev, load, 20000) == 0;
    }
    NSString *why = ok ? nil : [NSString stringWithFormat:@"%@ didn't take the film (%s)", _device.name, _dev.err[0] ? _dev.err : "no answer"];
    pthread_mutex_unlock(&_mu);
    if (!ok && error) *error = why;
    return ok;
}

- (void)media:(const char *)command {
    pthread_mutex_lock(&_mu);
    cc_media_cmd(&_dev, command);
    pthread_mutex_unlock(&_mu);
}

- (void)seek:(double)seconds {
    pthread_mutex_lock(&_mu);
    cc_media_seek(&_dev, seconds < 0 ? 0 : seconds);
    pthread_mutex_unlock(&_mu);
}

- (void)subtitles:(BOOL)on {
    pthread_mutex_lock(&_mu);
    cc_media_subtitles(&_dev, on);
    pthread_mutex_unlock(&_mu);
}

- (void)setVolume:(double)level {
    pthread_mutex_lock(&_mu);
    cc_dev_set_volume(&_dev, level < 0 ? 0 : level > 1 ? 1 : level);
    pthread_mutex_unlock(&_mu);
}

- (void)setMuted:(BOOL)muted {
    pthread_mutex_lock(&_mu);
    cc_dev_set_muted(&_dev, muted);
    pthread_mutex_unlock(&_mu);
}

- (TCMediaNow)mediaNow {
    TCMediaNow n = {0};
    pthread_mutex_lock(&_mu);
    snprintf(n.state, sizeof n.state, "%s", _dev.player_state);
    snprintf(n.idle, sizeof n.idle, "%s", _dev.idle_reason);
    n.position = cc_media_position(&_dev);
    n.duration = _dev.duration;
    n.volume = _dev.volume;
    n.muted = _dev.muted;
    n.subtitles = _dev.active_tracks > 0;
    n.updates = _dev.media_updates;
    pthread_mutex_unlock(&_mu);
    return n;
}

- (void)stopApp {
    [self stopMirroring];
    pthread_mutex_lock(&_mu);
    _appActive = NO;
    if (_dev.connected_app) cc_dev_stop_app(&_dev);
    pthread_mutex_unlock(&_mu);
}

- (void)close {
    [self stopMirroring];
    atomic_store(&_lostSent, 1);  // closed on purpose: no "lost"
    atomic_store(&_stop, 1);
    if (_watching) { pthread_join(_watcher, NULL); _watching = NO; }
    pthread_mutex_lock(&_mu);
    cc_dev_close(&_dev);
    pthread_mutex_unlock(&_mu);
}

- (void)dealloc {
    [self close];
    pthread_mutex_destroy(&_mu);
}

@end
