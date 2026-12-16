// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: "Cast a File…" to a Chromecast. The Mac serves the film over HTTP (castcore's cc_fileserve,
// with Range for seeking) and the Chromecast's Default Media Receiver plays it, so the Mac must stay awake while it
// plays. Subtitle files next to the film (or chosen) are converted to WebVTT (cc_subs) and served beside it.

#import <Foundation/Foundation.h>
#import "chromecast.h"
#import "convert.h"
#import "weblink.h"

@interface TCFileCast : NSObject

/** Plays file on the Chromecast (blocking, a few seconds). subtitles: a file, or nil for none. nil with a plain reason. */
+ (instancetype)play:(NSURL *)file on:(TCCastLink *)link subtitles:(NSURL *)subtitles error:(NSString **)error;
/** A web page's video (yt-dlp found it): converted live on this Mac, read through the relay. */
+ (instancetype)playWeb:(TCWebVideo *)video on:(TCCastLink *)link error:(NSString **)error;
/** A web video: no sidecar files, and Go To only when it isn't live. */
@property(nonatomic, readonly) BOOL web, live;

@property(nonatomic, readonly) NSString *title;
@property(nonatomic, readonly) NSURL *file, *subtitleFile;
/** Subtitle files next to the film, best first. */
@property(nonatomic, readonly) NSArray<NSURL *> *subtitleChoices;
/** Text subtitles inside the film (when ffprobe is there), and the one in use. */
@property(nonatomic, readonly) NSArray<TCInnerSubtitle *> *innerSubtitles;
@property(nonatomic, readonly) TCInnerSubtitle *innerSubtitle;
/** Converted live on this Mac (ffmpeg), and why. */
@property(nonatomic, readonly) BOOL converting;
@property(nonatomic, readonly) NSString *convertWhy, *conversionFailure;

/** "Playing · 12:03 / 1:45:00" */
- (NSString *)statusLine;
- (BOOL)paused;
- (void)playPause;
- (void)skip:(double)seconds;
- (void)seekTo:(double)seconds;
- (double)duration;
/** Another subtitle file (nil: none); the film is loaded again where it is. NO with a plain reason. */
- (BOOL)useSubtitles:(NSURL *)file error:(NSString **)error;
/** Subtitles from inside the film: extracted in the background, then the film is loaded again where it is. */
- (void)useInnerSubtitle:(TCInnerSubtitle *)s done:(void (^)(NSString *error))done;
/** Stops the film on the TV and the file server. */
- (void)stop;
/** The session is gone: only the file server stops. */
- (void)abandon;

@end

/** The content type the Chromecast plays this file as, or nil (why: it needs converting first). */
NSString *TCDirectContentType(NSURL *file, NSString **why);
/** Subtitle files next to a film ("Film.srt", "Film.da.srt", "Film.en.ass", …), best first. */
NSArray<NSURL *> *TCSubtitlesNextTo(NSURL *film);
/** "1:05:03" or "5:03". */
NSString *TCClock(double seconds);
