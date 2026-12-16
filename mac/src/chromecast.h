// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: Chromecasts without Google TV as a target, through castcore (plain C, ../castcore). They run no
// app of ours, so the Mac uses the receivers built into every Chromecast: the mirroring receiver (Cast Streaming) for
// a window or a screen, and the Default Media Receiver for files and links.

#import <Foundation/Foundation.h>
#include "cc_stream.h"

/** What the Default Media Receiver is doing (a copy). */
typedef struct {
    char state[32];       // "PLAYING", "PAUSED", "BUFFERING", "IDLE", "" before the first status
    char idle[64];        // why IDLE: "FINISHED", "ERROR", "CANCELLED", "INTERRUPTED"
    double position, duration, volume;
    int muted, subtitles; // subtitles: a text track is on
    long updates;         // counts media status messages
} TCMediaNow;

/** A Chromecast found on the network. */
@interface TCCastDevice : NSObject
@property(nonatomic, copy) NSString *name, *model, *ident, *ip;
@property(nonatomic) int port;
@end

/** Looks for Chromecasts in the background (mDNS, a few seconds). */
@interface TCCastFinder : NSObject
/** What the last search found, by name. */
@property(nonatomic, readonly) NSArray<TCCastDevice *> *devices;
@property(nonatomic, readonly) BOOL searching;
/** Called on the main thread when a search finished. */
@property(nonatomic, copy) void (^onChange)(void);
/** Starts a search unless one ran in the last `age` seconds. */
- (void)refreshIfOlderThan:(NSTimeInterval)age;
/** Searches now (blocking, up to `seconds`) for the device with this id; nil when it isn't there. */
- (TCCastDevice *)find:(NSString *)ident seconds:(double)seconds;
@end

/**
 * One CASTV2 session with a Chromecast. A watcher thread reads what the Chromecast says and notices when the session
 * is gone (the dongle went away, or another phone or computer took it over). Thread-safe.
 */
@interface TCCastLink : NSObject
/** Connects (blocking, a few seconds). nil with a plain reason. */
+ (instancetype)open:(TCCastDevice *)device error:(NSString **)error;
@property(nonatomic, readonly) TCCastDevice *device;
/** The session ended by itself: why, on the main thread (once). */
@property(nonatomic, copy) void (^onLost)(NSString *why);

/** Launches the mirroring receiver and negotiates the streams (blocking). NULL with a plain reason. */
- (cs_sender *)startMirroring:(const cs_config *)cfg error:(NSString **)error;
/** Stops the streams and the receiver app. */
- (void)stopMirroring;
/** This Mac's address as the Chromecast sees it (for the file server's URLs). */
- (NSString *)localAddress;

/** Starts the Default Media Receiver (or joins it) and loads a film (blocking). NO with a plain reason. */
- (BOOL)load:(const cc_load *)load error:(NSString **)error;
/** "PLAY", "PAUSE", "STOP". */
- (void)media:(const char *)command;
- (void)seek:(double)seconds;
- (void)subtitles:(BOOL)on;
- (void)setVolume:(double)level;
- (void)setMuted:(BOOL)muted;
- (TCMediaNow)mediaNow;
/** Something changed in the media status (main thread). */
@property(nonatomic, copy) void (^onMedia)(TCMediaNow now);
/** Stops the receiver app (the media or the mirroring) without closing the session. */
- (void)stopApp;

/** Closes the session (stops what runs first). */
- (void)close;
@end
