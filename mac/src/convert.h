// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: what a file holds (ffprobe), and live conversion (ffmpeg) of the films a Chromecast can't play
// as they are: MKV/AVI, HEVC, 10-bit or 4K video, AC3/DTS sound. ffmpeg and ffprobe come from Homebrew and are
// optional: without them the files a Chromecast plays directly still work.
//
// The conversion is HLS on a fixed 4-second grid: the playlist lists the whole film at once (so the TV shows its
// length and can seek anywhere), ffmpeg (VideoToolbox H.264, AAC) makes the segments just ahead of what the TV asks
// for, a request far from what is made restarts ffmpeg at that segment, and old segments are deleted as it plays.

#import <Foundation/Foundation.h>

/** ffmpeg, ffprobe, yt-dlp: Homebrew's (Apple silicon or Intel) or one on the PATH; nil when not installed. */
NSString *TCToolPath(NSString *name);

/** A text subtitle stream inside a film. */
@interface TCInnerSubtitle : NSObject
@property(nonatomic) int index;                   // the stream's index in the file
@property(nonatomic, copy) NSString *label;       // "English", "English (Forced)", "Track 3"
@property(nonatomic, copy) NSString *url, *ext, *lang; // subtitles of a web video (yt-dlp), instead of a stream index
@property(nonatomic) BOOL hls;                    // ... given as an HLS playlist of WebVTT pieces
@end

@interface TCMediaInfo : NSObject
@property(nonatomic) double duration;
@property(nonatomic) BOOL hasVideo;
@property(nonatomic) int width, height;
@property(nonatomic) double fps;
/** Plays on a Chromecast as it is: with this content type. */
@property(nonatomic) BOOL direct;
@property(nonatomic, copy) NSString *directType;
/** Why it is converted ("HEVC video, DTS sound"). */
@property(nonatomic, copy) NSString *why;
@property(nonatomic, copy) NSArray<TCInnerSubtitle *> *subtitles;
/** Asks ffprobe (a few seconds at most). nil when ffprobe isn't installed or can't read the file (error says). */
+ (instancetype)probe:(NSURL *)file error:(NSString **)error;
@end

@interface TCConversion : NSObject
/** Makes the work folder and the playlist and starts ffmpeg at the beginning. nil with a plain reason. */
+ (instancetype)start:(NSURL *)file info:(TCMediaInfo *)info error:(NSString **)error;
/** The same from one or two inputs (files or URLs; with two, the picture comes from the first and the sound from the
 *  second). hls: the inputs are HLS playlists. With no duration (a live stream) the playlist is ffmpeg's own, a
 *  moving window, and there is no seeking. */
+ (instancetype)startInputs:(NSArray<NSString *> *)inputs hls:(BOOL)hls info:(TCMediaInfo *)info error:(NSString **)error;
@property(nonatomic, readonly) BOOL live;
/** The folder the file server serves (index.m3u8 and the segments). */
@property(nonatomic, readonly) NSString *dir;
/** For cc_fs_add_dir: blocks until file is made (0) or it can't be (-1). Any thread. */
- (int)ready:(const char *)file;
/** Why the conversion failed (ffmpeg's last words), or nil. */
@property(nonatomic, readonly) NSString *failure;
/** Ends ffmpeg and deletes the folder. */
- (void)stop;
@end

/** Writes a subtitle stream of a film as WebVTT (ffmpeg, in the background); done(path or nil) on the main thread. */
void TCExtractSubtitle(NSURL *film, int streamIndex, void (^done)(NSString *vttPath));
/** The same from any input ffmpeg reads (an HLS subtitle playlist through the relay: hls), its first subtitle stream. */
void TCExtractSubtitleFrom(NSString *input, BOOL hls, void (^done)(NSString *vttPath));
