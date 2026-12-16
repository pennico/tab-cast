// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: a web page's video through yt-dlp (see weblink.h).

#import "weblink.h"

// Formats ffmpeg can read from a URL (no DASH/f4m/ISM fragment lists), best up to 1080p, H.264 and AAC first.
static NSString *const kFormat = @"bv*[vcodec!=none][protocol!*=dash][protocol!*=f4m][protocol!*=ism]+ba[protocol!*=dash][protocol!*=f4m][protocol!*=ism]"
                                 @"/b[protocol!*=dash][protocol!*=f4m][protocol!*=ism]";
static NSString *const kSort = @"res:1080,fps:30,vcodec:h264,acodec:aac";

static id field(NSDictionary *d, NSString *k, Class c) { id x = d[k]; return [x isKindOfClass:c] ? x : nil; }

@implementation TCWebVideo

+ (void)resolve:(NSString *)link done:(void (^)(TCWebVideo *, NSString *))done {
    NSString *ytdlp = TCToolPath(@"yt-dlp");
    NSURL *u = [NSURL URLWithString:link];
    if (!u || !([u.scheme isEqualToString:@"http"] || [u.scheme isEqualToString:@"https"])) { done(nil, @"That isn't a web address (http or https)."); return; }
    if (!ytdlp || !TCToolPath(@"ffmpeg")) {
        done(nil, @"Sending a web page's video to a Chromecast needs yt-dlp and ffmpeg from Homebrew: brew install yt-dlp ffmpeg");
        return;
    }
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSTask *t = [NSTask new];
        t.executableURL = [NSURL fileURLWithPath:ytdlp];
        t.arguments = @[ @"--ignore-config", @"--dump-single-json", @"--no-playlist", @"--no-warnings", @"--no-progress",
                         @"-f", kFormat, @"-S", kSort, @"--", link ];
        NSMutableDictionary *env = [NSProcessInfo.processInfo.environment mutableCopy];
        env[@"PATH"] = [NSString stringWithFormat:@"/opt/homebrew/bin:/usr/local/bin:%@", env[@"PATH"] ?: @"/usr/bin:/bin"]; // its JS runtime
        t.environment = env;
        NSPipe *out = [NSPipe pipe], *err = [NSPipe pipe];
        t.standardOutput = out;
        t.standardError = err;
        t.standardInput = [NSFileHandle fileHandleWithNullDevice];
        __block NSData *o = nil, *e = nil;
        NSError *le = nil;
        if (![t launchAndReturnError:&le]) {
            dispatch_async(dispatch_get_main_queue(), ^{ done(nil, [NSString stringWithFormat:@"yt-dlp didn't start (%@)", le.localizedDescription]); });
            return;
        }
        dispatch_group_t g = dispatch_group_create();
        dispatch_group_async(g, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ o = [out.fileHandleForReading readDataToEndOfFile]; });
        dispatch_group_async(g, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ e = [err.fileHandleForReading readDataToEndOfFile]; });
        if (dispatch_group_wait(g, dispatch_time(DISPATCH_TIME_NOW, 90 * NSEC_PER_SEC))) {
            [t terminate];
            dispatch_async(dispatch_get_main_queue(), ^{ done(nil, @"yt-dlp took too long to look at the page."); });
            return;
        }
        [t waitUntilExit];
        NSString *why = nil;
        TCWebVideo *v = t.terminationStatus == 0 ? [self from:o why:&why] : nil;
        // Wait as yt-dlp's own downloader does, at most half a minute.
        double wait = v.availableAt - NSDate.date.timeIntervalSince1970;
        if (wait > 0) usleep((useconds_t)(MIN(wait + 0.3, 30) * 1e6));
        if (!v && !why) {
            NSString *text = [[NSString alloc] initWithData:e ?: [NSData data] encoding:NSUTF8StringEncoding] ?: @"";
            NSString *last = nil;
            for (NSString *l in [text componentsSeparatedByString:@"\n"]) if ([l hasPrefix:@"ERROR:"]) last = l;
            // "ERROR: [site] id: reason" → "reason"
            NSRange r = [last rangeOfString:@"]"];
            if (r.location != NSNotFound) {
                last = [last substringFromIndex:NSMaxRange(r)];
                NSRange c = [last rangeOfString:@": "];
                if (c.location != NSNotFound && c.location < 40) last = [last substringFromIndex:NSMaxRange(c)];
            }
            last = [last stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
            if (last.length > 300) last = [[last substringToIndex:300] stringByAppendingString:@"…"];
            why = [NSString stringWithFormat:@"yt-dlp found no video on that page%@", last.length ? [@": " stringByAppendingString:last] : @"."];
        }
        dispatch_async(dispatch_get_main_queue(), ^{ done(v, why); });
    });
}

+ (TCWebVideo *)from:(NSData *)json why:(NSString **)why {
    NSDictionary *j = json ? [NSJSONSerialization JSONObjectWithData:json options:0 error:NULL] : nil;
    if (![j isKindOfClass:NSDictionary.class]) return nil;
    NSArray *req = field(j, @"requested_formats", NSArray.class);
    NSMutableArray *formats = [NSMutableArray array];
    for (NSDictionary *f in req.count ? req : @[ j ]) {
        if (![f isKindOfClass:NSDictionary.class] || !field(f, @"url", NSString.class)) continue;
        NSMutableDictionary *x = [@{ @"url": f[@"url"] } mutableCopy];
        x[@"http_headers"] = field(f, @"http_headers", NSDictionary.class) ?: @{};
        x[@"cookies"] = field(f, @"cookies", NSString.class) ?: @"";
        x[@"protocol"] = field(f, @"protocol", NSString.class) ?: @"";
        x[@"vcodec"] = field(f, @"vcodec", NSString.class) ?: @"";
        x[@"height"] = field(f, @"height", NSNumber.class) ?: @0;
        x[@"width"] = field(f, @"width", NSNumber.class) ?: @0;
        x[@"chunk"] = field(field(f, @"downloader_options", NSDictionary.class), @"http_chunk_size", NSNumber.class) ?: @0;
        [formats addObject:x];
    }
    if (!formats.count || formats.count > 2) return nil;
    TCWebVideo *v = [TCWebVideo new];
    double at = [field(j, @"available_at", NSNumber.class) doubleValue];
    for (NSDictionary *f in req.count ? req : @[ j ])
        if ([f isKindOfClass:NSDictionary.class]) at = MAX(at, [field(f, @"available_at", NSNumber.class) doubleValue]);
    v.availableAt = at;
    v.title = field(j, @"title", NSString.class) ?: @"Web video";
    v.formats = formats;
    BOOL hls = NO;
    for (NSDictionary *f in formats) hls |= [f[@"protocol"] containsString:@"m3u8"];
    v.hls = hls;
    TCMediaInfo *m = [TCMediaInfo new];
    BOOL live = [field(j, @"is_live", NSNumber.class) boolValue];
    m.duration = live ? 0 : [field(j, @"duration", NSNumber.class) doubleValue];
    m.hasVideo = ![formats[0][@"vcodec"] isEqualToString:@"none"];
    m.width = [formats[0][@"width"] intValue];
    m.height = [formats[0][@"height"] intValue];
    m.why = live ? @"a live web video" : @"a web video";
    m.subtitles = @[];
    v.info = m;
    // Subtitles the page offers (not the automatic ones): per language WebVTT, else SubRip or TTML.
    NSMutableArray *subs = [NSMutableArray array];
    NSDictionary *all = field(j, @"subtitles", NSDictionary.class);
    for (NSString *lang in [all.allKeys sortedArrayUsingSelector:@selector(compare:)]) {
        NSArray *list = field(all, lang, NSArray.class);
        NSDictionary *pick = nil;
        for (NSString *want in @[ @"vtt", @"srt", @"ttml" ])
            for (NSDictionary *s in list)
                if (!pick && [s isKindOfClass:NSDictionary.class] && [field(s, @"ext", NSString.class) isEqualToString:want] && field(s, @"url", NSString.class)) pick = s;
        if (!pick || [lang isEqualToString:@"live_chat"]) continue;
        TCInnerSubtitle *t = [TCInnerSubtitle new];
        t.url = pick[@"url"];
        t.ext = pick[@"ext"];
        NSString *name = field(pick, @"name", NSString.class);
        NSString *base = [lang componentsSeparatedByString:@"-"].firstObject;
        t.label = name.length ? name : ([NSLocale.currentLocale localizedStringForLanguageCode:base] ?: lang);
        t.index = -1;
        t.hls = [field(pick, @"protocol", NSString.class) containsString:@"m3u8"];
        t.lang = base;
        [subs addObject:t];
    }
    v.subtitles = subs;
    return v;
}

@end
