// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: Cast a File (see filecast.h).

#import "filecast.h"
#import "relay.h"
#include "cc_fileserve.h"
#include "cc_subs.h"

NSString *TCClock(double s) {
    if (!(s >= 0)) s = 0;
    long t = (long)s;
    return t >= 3600 ? [NSString stringWithFormat:@"%ld:%02ld:%02ld", t / 3600, t / 60 % 60, t % 60]
                     : [NSString stringWithFormat:@"%ld:%02ld", t / 60, t % 60];
}

NSString *TCDirectContentType(NSURL *file, NSString **why) {
    // What a Chromecast plays as it is: MP4/MOV with H.264 and AAC/MP3, WebM with VP8 and Vorbis/Opus, and sound
    // files. Anything else (MKV, AVI, HEVC, AC3/DTS sound) is converted on the Mac first.
    NSDictionary *types = @{
        @"mp4": @"video/mp4", @"m4v": @"video/mp4", @"mov": @"video/mp4", @"webm": @"video/webm",
        @"mp3": @"audio/mpeg", @"m4a": @"audio/mp4", @"aac": @"audio/aac", @"flac": @"audio/flac",
        @"wav": @"audio/wav", @"ogg": @"audio/ogg", @"oga": @"audio/ogg", @"opus": @"audio/ogg",
    };
    NSString *t = types[file.pathExtension.lowercaseString];
    if (!t && why) *why = [NSString stringWithFormat:@"A Chromecast can't play .%@ files as they are", file.pathExtension.lowercaseString];
    return t;
}

NSArray<NSURL *> *TCSubtitlesNextTo(NSURL *film) {
    NSString *dir = film.URLByDeletingLastPathComponent.path, *base = film.URLByDeletingPathExtension.lastPathComponent;
    NSArray *names = [NSFileManager.defaultManager contentsOfDirectoryAtPath:dir error:NULL] ?: @[];
    NSMutableArray *found = [NSMutableArray array];
    for (int e = 0; cc_subs_extensions[e]; e++) {
        NSString *ext = @(cc_subs_extensions[e]);
        for (NSString *n in [names sortedArrayUsingSelector:@selector(localizedStandardCompare:)]) {
            if ([n.pathExtension caseInsensitiveCompare:ext] != NSOrderedSame) continue;
            NSString *stem = n.stringByDeletingPathExtension;
            // "Film.srt" first, then "Film.da.srt", "Film - English.srt" and the like.
            if ([stem isEqualToString:base] || ([stem hasPrefix:base] && stem.length > base.length &&
                                                 [@". _-" containsString:[stem substringWithRange:NSMakeRange(base.length, 1)]]))
                [found addObject:[NSURL fileURLWithPath:[dir stringByAppendingPathComponent:n]]];
        }
    }
    [found sortWithOptions:NSSortStable usingComparator:^NSComparisonResult(NSURL *a, NSURL *b) {
        BOOL x = [a.URLByDeletingPathExtension.lastPathComponent isEqualToString:base], y = [b.URLByDeletingPathExtension.lastPathComponent isEqualToString:base];
        return x == y ? NSOrderedSame : x ? NSOrderedAscending : NSOrderedDescending;
    }];
    return found;
}

/** The language in "Film.da.srt" ("da"), else this Mac's language. */
static NSString *languageOf(NSURL *subs) {
    NSString *mid = subs.URLByDeletingPathExtension.pathExtension.lowercaseString;
    if (mid.length >= 2 && mid.length <= 3 && [mid rangeOfCharacterFromSet:NSCharacterSet.lowercaseLetterCharacterSet.invertedSet].location == NSNotFound)
        return mid;
    return [NSLocale.currentLocale objectForKey:NSLocaleLanguageCode] ?: @"en";
}

static void logRequest(const char *method, const char *path, const char *range, int status) {
    // The path holds the random token: only its file part goes in the log.
    const char *name = strrchr(path, '/');
    NSLog(@"Tab Cast: the Chromecast fetched %s …%s%s%s → %d", method, name ? name : path, range[0] ? " " : "", range, status);
}

static int conversionReady(void *ctx, const char *file) { return [(__bridge TCConversion *)ctx ready:file]; }

@implementation TCFileCast {
    TCCastLink *_link;
    cc_fs *_fs;
    TCConversion *_conv;
    TCRelay *_relay;
    NSDictionary *_webHeaders;
    NSString *_type, *_url, *_subUrl, *_subType, *_subLang;
}

+ (instancetype)play:(NSURL *)file on:(TCCastLink *)link subtitles:(NSURL *)subtitles error:(NSString **)error {
    NSString *why = nil, *probeWhy = nil;
    TCMediaInfo *info = [TCMediaInfo probe:file error:&probeWhy];
    NSString *type = nil;
    BOOL convert = NO;
    if (info.direct) type = info.directType;
    else if (info) {
        if (!TCToolPath(@"ffmpeg")) {
            *error = [NSString stringWithFormat:@"\"%@\" has to be converted for a Chromecast (%@). Install ffmpeg with Homebrew "
                                                @"(brew install ffmpeg) and try again: Tab Cast then converts it while it plays.",
                                                file.lastPathComponent, info.why];
            return nil;
        }
        convert = YES;
        type = @"application/x-mpegURL";
    } else if (!TCToolPath(@"ffprobe") && !(type = TCDirectContentType(file, &why))) {
        *error = [NSString stringWithFormat:@"%@. Install ffmpeg with Homebrew (brew install ffmpeg): Tab Cast then converts it while it plays.", why];
        return nil;
    } else if (!type) {
        *error = probeWhy ?: @"This file can't be read";
        return nil;
    }
    NSString *ip = link.localAddress;
    if (!ip) { *error = @"This Mac's address on the Wi-Fi is unknown"; return nil; }
    TCFileCast *c = [TCFileCast new];
    c->_link = link;
    c->_file = file;
    c->_type = type;
    c->_title = file.URLByDeletingPathExtension.lastPathComponent;
    c->_subtitleChoices = TCSubtitlesNextTo(file);
    c->_innerSubtitles = info.subtitles ?: @[];
    char err[200], path[512];
    cc_fs_log = logRequest;
    c->_fs = cc_fs_start(0, err, sizeof err);
    if (!c->_fs) { *error = [NSString stringWithFormat:@"Can't serve the file (%s)", err]; return nil; }
    if (convert) {
        c->_conv = [TCConversion start:file info:info error:&why];
        if (!c->_conv) { [c abandon]; *error = why; return nil; }
        c->_converting = YES;
        c->_convertWhy = info.why;
        if (cc_fs_add_dir(c->_fs, "film", c->_conv.dir.fileSystemRepresentation, conversionReady, (__bridge void *)c->_conv, path, sizeof path) != 0) {
            [c abandon];
            *error = @"Can't serve the converted film";
            return nil;
        }
        c->_url = [NSString stringWithFormat:@"http://%@:%d%s/index.m3u8", ip, cc_fs_port(c->_fs), path];
    } else {
        if (cc_fs_add_file(c->_fs, file.path.fileSystemRepresentation, type.UTF8String, path, sizeof path) != 0) {
            [c abandon];
            *error = @"Can't read the file";
            return nil;
        }
        c->_url = [NSString stringWithFormat:@"http://%@:%d%s", ip, cc_fs_port(c->_fs), path];
    }
    if (subtitles && ![c serveSubtitles:subtitles error:&why]) NSLog(@"Tab Cast: subtitles left out: %@", why);
    if (![c loadAt:0 error:error]) { [c abandon]; return nil; }
    NSLog(@"Tab Cast: playing %@ (%@%@) on %@%@", c->_title, type, convert ? [@", converted: " stringByAppendingString:info.why] : @"", link.device.name,
          c->_subtitleFile ? [NSString stringWithFormat:@" with %@", c->_subtitleFile.lastPathComponent] : @"");
    return c;
}

+ (instancetype)playWeb:(TCWebVideo *)v on:(TCCastLink *)link error:(NSString **)error {
    NSString *ip = link.localAddress, *why = nil;
    if (!ip) { *error = @"This Mac's address on the Wi-Fi is unknown"; return nil; }
    TCFileCast *c = [TCFileCast new];
    c->_link = link;
    c->_web = YES;
    c->_title = v.title;
    c->_type = @"application/x-mpegURL";
    c->_subtitleChoices = @[];
    c->_innerSubtitles = v.subtitles;
    c->_relay = [TCRelay start:&why];
    if (!c->_relay) { *error = why; return nil; }
    NSMutableArray *inputs = [NSMutableArray array];
    for (NSDictionary *f in v.formats) {
        NSURL *u = [NSURL URLWithString:f[@"url"]];
        if (!u) { [c abandon]; *error = @"yt-dlp gave an address that isn't one"; return nil; }
        [inputs addObject:[c->_relay localFor:u headers:f[@"http_headers"] cookies:f[@"cookies"] chunk:[f[@"chunk"] longLongValue]
                                         hls:[f[@"protocol"] containsString:@"m3u8"]]];
    }
    // Subtitles get only the plain browser headers (they may come from another host).
    NSMutableDictionary *plain = [NSMutableDictionary dictionary];
    NSDictionary *h0 = v.formats[0][@"http_headers"];
    for (NSString *k in h0)
        if ([@[ @"user-agent", @"accept-language", @"referer", @"origin" ] containsObject:k.lowercaseString]) plain[k] = h0[k];
    c->_webHeaders = plain;
    char err[200], path[512];
    cc_fs_log = logRequest;
    c->_fs = cc_fs_start(0, err, sizeof err);
    if (!c->_fs) { [c abandon]; *error = [NSString stringWithFormat:@"Can't serve the video (%s)", err]; return nil; }
    c->_conv = [TCConversion startInputs:inputs hls:v.hls info:v.info error:&why];
    if (!c->_conv) { [c abandon]; *error = why; return nil; }
    c->_converting = YES;
    c->_convertWhy = v.info.why;
    c->_live = c->_conv.live;
    if (cc_fs_add_dir(c->_fs, "video", c->_conv.dir.fileSystemRepresentation, conversionReady, (__bridge void *)c->_conv, path, sizeof path) != 0) {
        [c abandon];
        *error = @"Can't serve the converted video";
        return nil;
    }
    c->_url = [NSString stringWithFormat:@"http://%@:%d%s/index.m3u8", ip, cc_fs_port(c->_fs), path];
    if (![c loadAt:0 error:error]) { [c abandon]; return nil; }
    NSLog(@"Tab Cast: playing a web video (%@, %lu stream(s)%@) on %@", c->_live ? @"live" : TCClock(v.info.duration),
          (unsigned long)v.formats.count, v.hls ? @", HLS" : @"", link.device.name);
    return c;
}

- (BOOL)serveSubtitles:(NSURL *)file error:(NSString **)error {
    NSData *raw = [NSData dataWithContentsOfURL:file options:NSDataReadingMappedIfSafe error:NULL];
    if (!raw) { *error = @"can't read it"; return NO; }
    size_t n = 0;
    cc_subs_info info;
    char *text = cc_subs_convert(file.lastPathComponent.UTF8String, raw.bytes, raw.length, &n, &info);
    if (!text) { *error = @"no subtitles in it that a Chromecast can show"; return NO; }
    char path[512];
    BOOL vtt = !strcmp(info.mime, "text/vtt");
    int r = cc_fs_add_data(_fs, vtt ? "subtitles.vtt" : "subtitles.ttml", text, n,
                           vtt ? "text/vtt; charset=utf-8" : "application/ttml+xml; charset=utf-8", path, sizeof path);
    free(text);
    if (r != 0) { *error = @"can't serve it"; return NO; }
    _subUrl = [NSString stringWithFormat:@"http://%@:%d%s", _link.localAddress, cc_fs_port(_fs), path];
    _subType = @(info.mime);
    _subLang = languageOf(file);
    _subtitleFile = file;
    NSLog(@"Tab Cast: subtitles %@: %s, %s, %d cues", file.lastPathComponent, info.source, info.charset, info.cues);
    return YES;
}

- (BOOL)loadAt:(double)start error:(NSString **)error {
    cc_load l = {
        .url = _url.UTF8String, .content_type = _type.UTF8String, .title = _title.UTF8String, .start = start,
        .subtitle_url = _subUrl.UTF8String, .subtitle_type = _subType.UTF8String, .subtitle_lang = _subLang.UTF8String,
        .hls_segment_format = _conv ? "ts" : NULL, .hls_video_segment_format = _conv ? "mpeg2_ts" : NULL,
        .live = _conv.live,
    };
    return [_link load:&l error:error];
}

- (NSString *)statusLine {
    TCMediaNow n = _link.mediaNow;
    NSString *state = !strcmp(n.state, "PLAYING") ? @"Playing" : !strcmp(n.state, "PAUSED") ? @"Paused"
                    : !strcmp(n.state, "BUFFERING") ? @"Loading" : !strcmp(n.state, "IDLE") ? @"Stopped" : @"Starting";
    NSString *f = _conv.failure;
    if (f) return [@"Conversion failed: " stringByAppendingString:f];
    NSString *line = n.duration <= 0 ? state : [NSString stringWithFormat:@"%@ · %@ / %@", state, TCClock(n.position), TCClock(n.duration)];
    if (_live) return [@"Live · converted on this Mac · " stringByAppendingString:state];
    return _conv ? [@"Converted on this Mac · " stringByAppendingString:line] : line;
}

- (BOOL)paused { return !strcmp(_link.mediaNow.state, "PAUSED"); }
- (void)playPause { [_link media:self.paused ? "PLAY" : "PAUSE"]; }
- (double)duration { return _link.mediaNow.duration; }

- (void)skip:(double)seconds {
    TCMediaNow n = _link.mediaNow;
    double t = n.position + seconds;
    if (n.duration > 0 && t > n.duration - 1) t = n.duration - 1;
    [_link seek:t < 0 ? 0 : t];
}

- (void)seekTo:(double)seconds { [_link seek:seconds]; }

- (BOOL)useSubtitles:(NSURL *)file error:(NSString **)error {
    double at = _link.mediaNow.position;
    BOOL wasPaused = self.paused;
    NSString *why = nil;
    _innerSubtitle = nil;
    if (!file) { _subUrl = nil; _subType = nil; _subtitleFile = nil; }
    else if (![self serveSubtitles:file error:&why]) {
        if (error) *error = [NSString stringWithFormat:@"%@: %@", file.lastPathComponent, why];
        return NO;
    }
    if (![self loadAt:at error:error]) return NO;
    if (wasPaused) [_link media:"PAUSE"];
    return YES;
}

- (void)useInnerSubtitle:(TCInnerSubtitle *)s done:(void (^)(NSString *error))done {
    __weak TCFileCast *weak = self;
    if (s.url && s.hls) {
        NSURL *u = [NSURL URLWithString:s.url];
        NSString *local = u ? [_relay localFor:u headers:_webHeaders cookies:nil chunk:0 hls:YES] : nil;
        if (!local) { done(@"The page's subtitles have no usable address"); return; }
        TCExtractSubtitleFrom(local, YES, ^(NSString *vtt) {
            TCFileCast *me = weak;
            if (!me) return;
            if (!vtt) { done(@"ffmpeg couldn't read the page's subtitles"); return; }
            NSString *err = nil;
            BOOL ok = [me useSubtitles:[NSURL fileURLWithPath:vtt] error:&err];
            [NSFileManager.defaultManager removeItemAtPath:vtt error:NULL];
            if (ok) me->_innerSubtitle = s;
            done(ok ? nil : err);
        });
        return;
    }
    if (s.url) {
        NSURL *u = [NSURL URLWithString:s.url];
        NSString *local = u ? [_relay localFor:u headers:_webHeaders cookies:nil] : nil;
        NSString *dir = [NSTemporaryDirectory() stringByAppendingPathComponent:[@"tabcast-sub-" stringByAppendingString:NSUUID.UUID.UUIDString]];
        NSString *name = [NSString stringWithFormat:@"subtitles.%@.%@", s.lang.length ? s.lang : @"und", s.ext ?: @"vtt"];
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            NSData *d = local ? [NSData dataWithContentsOfURL:[NSURL URLWithString:local]] : nil;
            NSString *file = [dir stringByAppendingPathComponent:name];
            BOOL ok = d.length && [NSFileManager.defaultManager createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:NULL] &&
                      [d writeToFile:file atomically:NO];
            dispatch_async(dispatch_get_main_queue(), ^{
                TCFileCast *me = weak;
                NSString *err = ok ? nil : @"The page's subtitles couldn't be fetched";
                if (me && ok && [me useSubtitles:[NSURL fileURLWithPath:file] error:&err]) me->_innerSubtitle = s;
                [NSFileManager.defaultManager removeItemAtPath:dir error:NULL];
                if (me) done(err);
            });
        });
        return;
    }
    TCExtractSubtitle(_file, s.index, ^(NSString *vtt) {
        TCFileCast *me = weak;
        if (!me) return;
        if (!vtt) { done(@"ffmpeg couldn't read those subtitles"); return; }
        NSString *err = nil;
        BOOL ok = [me useSubtitles:[NSURL fileURLWithPath:vtt] error:&err];
        [NSFileManager.defaultManager removeItemAtPath:vtt error:NULL]; // served from memory
        if (ok) me->_innerSubtitle = s;
        done(ok ? nil : err);
    });
}

- (NSString *)conversionFailure { return _conv.failure; }

- (void)stop {
    [_link stopApp];
    [self abandon];
}

- (void)abandon {
    [_conv stop]; // first: a request waiting for a segment returns
    if (_fs) { cc_fs_stop(_fs); _fs = NULL; }
    _conv = nil;
    [_relay stop]; // after ffmpeg, which reads through it
    _relay = nil;
}

- (void)dealloc { [self abandon]; }

@end
