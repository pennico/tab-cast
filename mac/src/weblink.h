// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: a web page's video for a Chromecast, found by yt-dlp (optional, from Homebrew). The Mac then
// converts it live (convert.m) through the relay (relay.m): web videos come in too many shapes (separate picture and
// sound, HLS without CORS, headers a site wants) for a Chromecast to fetch them itself.

#import <Foundation/Foundation.h>
#import "convert.h"

@interface TCWebVideo : NSObject
@property(nonatomic, copy) NSString *title;
/** 1 (picture and sound together) or 2 (picture, then sound): each { url, http_headers, cookies, protocol, chunk }. */
@property(nonatomic, copy) NSArray<NSDictionary *> *formats;
@property(nonatomic) BOOL hls;
/** Not to be fetched before this (yt-dlp's available_at: some sites hand out addresses that work a few seconds later). */
@property(nonatomic) double availableAt;
@property(nonatomic) TCMediaInfo *info;   // duration 0 for a live stream
@property(nonatomic, copy) NSArray<TCInnerSubtitle *> *subtitles;
/** Asks yt-dlp (in the background, up to a minute); done on the main thread with the video or a plain reason. */
+ (void)resolve:(NSString *)link done:(void (^)(TCWebVideo *video, NSString *error))done;
@end
