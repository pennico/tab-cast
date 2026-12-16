// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: the link relay. ffmpeg reads a web video (from yt-dlp) through it, on 127.0.0.1 only, so that
// what a site needs (its headers, its cookies) is sent the way a browser would and no further:
//   - cookies go only to the domains they were set for (an in-memory cookie store, nothing from the browser);
//   - Authorization and every other header that isn't plain browser furniture (User-Agent, Accept, Accept-Language,
//     Referer, Origin, Sec-Fetch-Mode) go only where the cookies go (with no cookies: only to the video's own host),
//     and only over HTTPS when the video came over HTTPS; a redirect to another site loses them;
//   - a site that throttles long downloads (yt-dlp says so: http_chunk_size) is read in pieces of that size;
//   - HLS playlists are rewritten so that their segments, keys and variants come through the relay too.
// No per-site rules.

#import <Foundation/Foundation.h>

@interface TCRelay : NSObject
+ (instancetype)start:(NSString **)error;
/** The local URL for a web address, with the headers and the cookies (yt-dlp's "cookies" string) it needs. */
- (NSString *)localFor:(NSURL *)url headers:(NSDictionary<NSString *, NSString *> *)headers cookies:(NSString *)cookies;
/** The same, fetched from the site in pieces of `chunk` bytes (yt-dlp's http_chunk_size: some sites throttle one
 *  long download) and handed on as one. 0 = in one go. */
- (NSString *)localFor:(NSURL *)url headers:(NSDictionary<NSString *, NSString *> *)headers cookies:(NSString *)cookies chunk:(long long)chunk;
/** hls: the address is an HLS playlist (yt-dlp's protocol m3u8), whatever its name. */
- (NSString *)localFor:(NSURL *)url headers:(NSDictionary<NSString *, NSString *> *)headers cookies:(NSString *)cookies chunk:(long long)chunk
                   hls:(BOOL)hls;
- (void)stop;
@end

/** For tests: would a header go to this host? (scope: cookie domains, or the origin host when there are none). */
BOOL TCRelayInScope(NSString *host, NSString *scheme, NSArray<NSString *> *scope, NSString *originScheme);
/** For tests: the cookies of yt-dlp's "cookies" string ("a=1; Domain=.x.com; Path=/; Secure; b=2; ..."). */
NSArray<NSHTTPCookie *> *TCRelayCookies(NSString *cookies, NSURL *url);
/** For tests: rewrites an HLS playlist; map(absoluteURL, isPlaylist) gives each reference's local URL. */
NSString *TCRelayRewrite(NSString *playlist, NSURL *base, NSString *(^map)(NSURL *url, BOOL playlist));
