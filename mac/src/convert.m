// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: ffprobe and live conversion (see convert.h).

#import "convert.h"
#include <signal.h>

static const double kSeg = 4.0;    // seconds per segment
static const int kAhead = 40;      // ffmpeg pauses this many segments ahead of the TV (2:40)
static const int kResume = 20;     // and goes on below this many
static const int kKeepBehind = 30; // segments kept behind the TV (2:00), for a short seek back

NSString *TCToolPath(NSString *name) {
    NSMutableArray *dirs = [@[ @"/opt/homebrew/bin", @"/usr/local/bin" ] mutableCopy];
    [dirs addObjectsFromArray:[NSProcessInfo.processInfo.environment[@"PATH"] componentsSeparatedByString:@":"] ?: @[]];
    for (NSString *d in dirs) {
        NSString *p = [d stringByAppendingPathComponent:name];
        if (d.length && [NSFileManager.defaultManager isExecutableFileAtPath:p]) return p;
    }
    return nil;
}

/** Runs a tool and returns its standard output (nil on failure or after `seconds`). */
static NSData *run(NSString *tool, NSArray *args, double seconds) {
    NSTask *t = [NSTask new];
    t.executableURL = [NSURL fileURLWithPath:tool];
    t.arguments = args;
    NSPipe *out = [NSPipe pipe];
    t.standardOutput = out;
    t.standardError = [NSFileHandle fileHandleWithNullDevice];
    t.standardInput = [NSFileHandle fileHandleWithNullDevice];
    if (![t launchAndReturnError:NULL]) return nil;
    __block NSData *data = nil;
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        data = [out.fileHandleForReading readDataToEndOfFile];
        dispatch_semaphore_signal(done);
    });
    if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(seconds * NSEC_PER_SEC)))) {
        [t terminate];
        return nil;
    }
    [t waitUntilExit];
    return t.terminationStatus == 0 ? data : nil;
}

@implementation TCInnerSubtitle
@end

@implementation TCMediaInfo

static NSString *str(id x) { return [x isKindOfClass:NSString.class] ? x : [x isKindOfClass:NSNumber.class] ? [x stringValue] : nil; }

+ (instancetype)probe:(NSURL *)file error:(NSString **)error {
    NSString *ffprobe = TCToolPath(@"ffprobe");
    if (!ffprobe) { if (error) *error = @"ffprobe isn't installed"; return nil; }
    NSData *d = run(ffprobe, @[ @"-v", @"error", @"-print_format", @"json", @"-show_format", @"-show_streams", file.path ], 20);
    NSDictionary *j = d ? [NSJSONSerialization JSONObjectWithData:d options:0 error:NULL] : nil;
    if (![j isKindOfClass:NSDictionary.class]) { if (error) *error = @"ffprobe can't read the file"; return nil; }
    TCMediaInfo *m = [TCMediaInfo new];
    NSDictionary *fmt = [j[@"format"] isKindOfClass:NSDictionary.class] ? j[@"format"] : @{};
    m.duration = str(fmt[@"duration"]).doubleValue;
    NSString *container = str(fmt[@"format_name"]) ?: @"";
    NSString *ext = file.pathExtension.lowercaseString;
    NSDictionary *video = nil, *audio = nil;
    NSMutableArray *subs = [NSMutableArray array];
    NSArray *streams = [j[@"streams"] isKindOfClass:NSArray.class] ? j[@"streams"] : @[];
    for (NSDictionary *s in streams) {
        if (![s isKindOfClass:NSDictionary.class]) continue;
        NSDictionary *disp = [s[@"disposition"] isKindOfClass:NSDictionary.class] ? s[@"disposition"] : @{};
        NSDictionary *tags = [s[@"tags"] isKindOfClass:NSDictionary.class] ? s[@"tags"] : @{};
        NSString *type = str(s[@"codec_type"]), *codec = str(s[@"codec_name"]) ?: @"";
        if ([type isEqualToString:@"video"] && !video && ![str(disp[@"attached_pic"]) isEqualToString:@"1"]) video = s;
        else if ([type isEqualToString:@"audio"] && (!audio || [str(disp[@"default"]) isEqualToString:@"1"])) {
            if (!audio || ![str(audio[@"disposition"][@"default"]) isEqualToString:@"1"]) audio = s;
        } else if ([type isEqualToString:@"subtitle"] &&
                   [@[ @"subrip", @"ass", @"ssa", @"mov_text", @"webvtt", @"text" ] containsObject:codec]) {
            TCInnerSubtitle *t = [TCInnerSubtitle new];
            t.index = str(s[@"index"]).intValue;
            NSString *lang = str(tags[@"language"]), *title = str(tags[@"title"]);
            NSString *name = lang.length ? ([NSLocale.currentLocale localizedStringForLanguageCode:lang] ?: lang) : nil;
            if (title.length && name) name = [NSString stringWithFormat:@"%@ (%@)", name, title];
            else if (title.length) name = title;
            if ([str(disp[@"forced"]) isEqualToString:@"1"]) name = [NSString stringWithFormat:@"%@ (forced)", name ?: @"Subtitles"];
            t.label = name ?: [NSString stringWithFormat:@"Track %d", t.index];
            [subs addObject:t];
        }
    }
    m.subtitles = subs;
    m.hasVideo = video != nil;
    m.width = str(video[@"width"]).intValue;
    m.height = str(video[@"height"]).intValue;
    NSArray *rate = [str(video[@"avg_frame_rate"]) ?: @"" componentsSeparatedByString:@"/"];
    if (rate.count == 2 && [rate[1] doubleValue] > 0) m.fps = [rate[0] doubleValue] / [rate[1] doubleValue];

    // What a Chromecast (2nd gen and up) plays as it is.
    NSMutableArray *why = [NSMutableArray array];
    BOOL mp4 = [container containsString:@"mp4"] || [container containsString:@"mov"];
    BOOL webm = [container containsString:@"webm"] && [ext isEqualToString:@"webm"];
    NSString *vc = str(video[@"codec_name"]) ?: @"", *ac = str(audio[@"codec_name"]) ?: @"";
    NSString *pix = str(video[@"pix_fmt"]) ?: @"", *profile = str(video[@"profile"]) ?: @"";
    int level = str(video[@"level"]).intValue;
    if (video) {
        if (mp4 && [vc isEqualToString:@"h264"]) {
            if (![pix isEqualToString:@"yuv420p"] && ![pix isEqualToString:@"yuvj420p"]) [why addObject:@"10-bit or 4:2:2 video"];
            else if ([profile containsString:@"10"] || [profile containsString:@"4:"]) [why addObject:@"10-bit or 4:2:2 video"];
            if (m.width > 1920 || m.height > 1088) [why addObject:@"video bigger than 1080p"];
            if (level > 42) [why addObject:[NSString stringWithFormat:@"H.264 level %.1f", level / 10.0]];
            else if (m.fps > 31 && m.height > 720) [why addObject:[NSString stringWithFormat:@"%.0f fps video", m.fps]];
        } else if (!(webm && [vc isEqualToString:@"vp8"])) {
            NSDictionary *names = @{ @"hevc": @"HEVC", @"vp9": @"VP9", @"av1": @"AV1", @"mpeg4": @"MPEG-4", @"mpeg2video": @"MPEG-2",
                                     @"h264": @"H.264", @"msmpeg4v3": @"DivX", @"wmv3": @"WMV", @"vc1": @"VC-1" };
            [why addObject:[NSString stringWithFormat:@"%@ video", names[vc] ?: vc.uppercaseString]];
        }
    }
    if (audio) {
        NSSet *ok = mp4 ? [NSSet setWithArray:@[ @"aac", @"mp3" ]] : webm ? [NSSet setWithArray:@[ @"opus", @"vorbis" ]] : nil;
        if (!video && !mp4 && !webm) {
            // a sound file
            NSDictionary *plain = @{ @"mp3": @[ @"mp3", @"audio/mpeg" ], @"flac": @[ @"flac", @"audio/flac" ], @"wav": @[ @"pcm_s16le", @"audio/wav" ],
                                     @"ogg": @[ @"vorbis", @"audio/ogg" ], @"aac": @[ @"aac", @"audio/aac" ] };
            for (NSString *f in plain) if ([container containsString:f] && [ac hasPrefix:plain[f][0]] && !m.directType) m.directType = plain[f][1];
            if ([container containsString:@"ogg"] && [ac isEqualToString:@"opus"]) m.directType = @"audio/ogg";
            if (!m.directType) [why addObject:[NSString stringWithFormat:@"%@ sound", ac.uppercaseString]];
        } else if (![ok containsObject:ac]) {
            NSDictionary *names = @{ @"ac3": @"AC3", @"eac3": @"E-AC3", @"dts": @"DTS", @"truehd": @"TrueHD", @"alac": @"ALAC" };
            [why addObject:[NSString stringWithFormat:@"%@ sound", names[ac] ?: [ac hasPrefix:@"pcm"] ? @"PCM" : ac.uppercaseString]];
        }
    }
    if (!video && !audio) { if (error) *error = @"There is no picture or sound in this file"; return nil; }
    if ((video || mp4 || webm) && !mp4 && !webm) [why insertObject:[NSString stringWithFormat:@"a .%@ file", ext] atIndex:0];
    m.why = [why componentsJoinedByString:@", "];
    m.direct = why.count == 0;
    if (m.direct && !m.directType) m.directType = webm ? (video ? @"video/webm" : @"audio/webm") : video ? @"video/mp4" : @"audio/mp4";
    return m;
}

@end

// ------------------------------------------------------------------------------------------------ conversion

@implementation TCConversion {
    NSArray<NSString *> *_inputs;
    BOOL _hls;
    TCMediaInfo *_info;
    int _count;               // segments in the film
    NSCondition *_cond;       // guards everything below
    NSTask *_task;
    int _runStart;            // the first segment of ffmpeg's current run
    int _produced;            // the last segment made in this run (runStart - 1 before the first)
    int _wanted;              // the last segment the TV asked for
    BOOL _paused, _stopped, _restarting;
    NSString *_failure;
    NSTimer *_tick;
    dispatch_source_t _watch;
}

+ (instancetype)start:(NSURL *)file info:(TCMediaInfo *)info error:(NSString **)error {
    return [self startInputs:@[ file.path ] hls:NO info:info error:error];
}

+ (instancetype)startInputs:(NSArray<NSString *> *)inputs hls:(BOOL)hls info:(TCMediaInfo *)info error:(NSString **)error {
    if (!TCToolPath(@"ffmpeg")) { *error = @"ffmpeg isn't installed"; return nil; }
    if (!inputs.count || inputs.count > 2) { *error = @"Nothing to convert"; return nil; }
    TCConversion *c = [TCConversion new];
    c->_inputs = [inputs copy];
    c->_hls = hls;
    c->_info = info;
    c->_live = !(info.duration > 0);
    c->_count = c->_live ? INT_MAX : (int)ceil(info.duration / kSeg - 1e-6);
    c->_cond = [NSCondition new];
    c->_dir = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSString stringWithFormat:@"tabcast-%@", NSUUID.UUID.UUIDString]];
    if (![NSFileManager.defaultManager createDirectoryAtPath:c->_dir withIntermediateDirectories:YES
                                               attributes:@{ NSFilePosixPermissions: @0700 } error:NULL]) {
        *error = @"Can't make a work folder";
        return nil;
    }
    // The whole film at once, so the TV knows its length and can seek anywhere.
    if (!c->_live) {
    NSMutableString *pl = [NSMutableString stringWithFormat:@"#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:%d\n"
                                                             @"#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n", (int)kSeg + 1];
    for (int k = 0; k < c->_count; k++) {
        double d = k == c->_count - 1 ? info.duration - k * kSeg : kSeg;
        [pl appendFormat:@"#EXTINF:%.3f,\nseg%05d.ts\n", d > 0.001 ? d : 0.001, k];
    }
    [pl appendString:@"#EXT-X-ENDLIST\n"];
    if (![pl writeToFile:[c->_dir stringByAppendingPathComponent:@"index.m3u8"] atomically:YES encoding:NSUTF8StringEncoding error:NULL]) {
        *error = @"Can't write the playlist";
        [c stop];
        return nil;
    }
    }
    [c->_cond lock];
    c->_wanted = 0;
    [c runFrom:0];
    [c->_cond unlock];
    // Watch the segments: how far ffmpeg is, pause it when far ahead, delete old ones.
    c->_watch = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_global_queue(QOS_CLASS_UTILITY, 0));
    dispatch_source_set_timer(c->_watch, DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC, 50 * NSEC_PER_MSEC);
    __weak TCConversion *weak = c;
    dispatch_source_set_event_handler(c->_watch, ^{ [weak watch]; });
    dispatch_resume(c->_watch);
    NSLog(@"Tab Cast: converting %@ (%@): %@", inputs.count == 1 && ![inputs[0] containsString:@"://"] ? inputs[0].lastPathComponent : @"a web video",
          info.why, c->_live ? @"live" : [NSString stringWithFormat:@"%d segments", c->_count]);
    return c;
}

- (NSString *)seg:(int)k { return [_dir stringByAppendingPathComponent:[NSString stringWithFormat:@"seg%05d.ts", k]]; }
- (BOOL)have:(int)k { return [NSFileManager.defaultManager fileExistsAtPath:[self seg:k]]; }

/** Starts ffmpeg at segment k (lock held). */
- (void)runFrom:(int)k {
    while (_task) [self endTask]; // another request may have started one while this waited
    _runStart = k;
    _produced = k - 1;
    _paused = NO;
    double at = k * kSeg;
    NSMutableArray *a = [@[ @"-nostdin", @"-hide_banner", @"-loglevel", @"error" ] mutableCopy];
    for (NSUInteger i = 0; i < _inputs.count; i++) {
        if (_info.hasVideo && i == 0) [a addObjectsFromArray:@[ @"-hwaccel", @"videotoolbox" ]];
        if ([_inputs[i] containsString:@"://"])
            [a addObjectsFromArray:@[ @"-reconnect", @"1", @"-reconnect_streamed", @"1", @"-reconnect_on_network_error", @"1", @"-rw_timeout", @"30000000" ]];
        if (_hls) [a addObjectsFromArray:@[ @"-extension_picky", @"0", @"-allowed_extensions", @"ALL" ]];
        if (at > 0) [a addObjectsFromArray:@[ @"-ss", [NSString stringWithFormat:@"%.3f", at] ]];
        [a addObjectsFromArray:@[ @"-i", _inputs[i] ]];
    }
    NSString *audioFrom = _inputs.count == 2 ? @"1:a:0" : @"0:a:0?";
    if (_info.hasVideo) {
        // ≤1080p, 8-bit 4:2:0, a key frame at every segment start (so the segments fall on the 4 s grid).
        NSMutableArray *vf = [NSMutableArray array];
        if (_info.width > 1920 || _info.height > 1080)
            [vf addObject:@"scale=w='min(1920,iw)':h='min(1080,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2"];
        [vf addObject:@"format=yuv420p"];
        int bitrate = _info.height > 720 || _info.height == 0 ? 7000000 : 4000000;
        [a addObjectsFromArray:@[ @"-map", @"0:v:0", @"-vf", [vf componentsJoinedByString:@","], @"-fpsmax", @"30", @"-c:v", @"h264_videotoolbox", @"-a53cc", @"0",
                                  @"-profile:v", @"high", @"-b:v", [NSString stringWithFormat:@"%d", bitrate],
                                  @"-force_key_frames", [NSString stringWithFormat:@"expr:gte(t,n_forced*%g)", kSeg] ]];
    }
    [a addObjectsFromArray:@[ @"-map", audioFrom, @"-c:a", @"aac", @"-b:a", @"192k", @"-ac", @"2", @"-ar", @"48000",
                              @"-sn", @"-dn", @"-output_ts_offset", [NSString stringWithFormat:@"%.3f", at],
                              @"-f", @"hls", @"-hls_time", [NSString stringWithFormat:@"%g", kSeg],
                              @"-hls_list_size", _live ? @"8" : @"0", @"-hls_flags", _live ? @"temp_file+delete_segments" : @"temp_file",
                              @"-hls_segment_type", @"mpegts", @"-start_number", [NSString stringWithFormat:@"%d", k],
                              @"-hls_segment_filename", [_dir stringByAppendingPathComponent:@"seg%05d.ts"],
                              [_dir stringByAppendingPathComponent:_live ? @"index.m3u8" : @"ffmpeg.m3u8"] ]];
    NSTask *t = [NSTask new];
    t.executableURL = [NSURL fileURLWithPath:TCToolPath(@"ffmpeg")];
    t.arguments = a;
    NSString *logPath = [_dir stringByAppendingPathComponent:@"ffmpeg.log"];
    [NSFileManager.defaultManager createFileAtPath:logPath contents:nil attributes:nil];
    t.standardError = [NSFileHandle fileHandleForWritingAtPath:logPath];
    t.standardOutput = [NSFileHandle fileHandleWithNullDevice];
    t.standardInput = [NSFileHandle fileHandleWithNullDevice];
    __weak TCConversion *weak = self;
    t.terminationHandler = ^(NSTask *x) { [weak ended:x]; };
    NSError *e = nil;
    if (![t launchAndReturnError:&e]) { _failure = [NSString stringWithFormat:@"ffmpeg didn't start (%@)", e.localizedDescription]; [_cond broadcast]; return; }
    _task = t;
    NSLog(@"Tab Cast: ffmpeg from %.0f s (segment %d)", at, k);
}

/** Ends the running ffmpeg (lock held). */
- (void)endTask {
    NSTask *t = _task;
    _task = nil;
    if (!t) return;
    _restarting = YES;
    kill(t.processIdentifier, SIGCONT);
    [t terminate];
    [_cond unlock];
    [t waitUntilExit];
    [_cond lock];
    _restarting = NO;
}

- (void)ended:(NSTask *)t {
    [_cond lock];
    if (t == _task) {
        _task = nil;
        if (t.terminationStatus != 0 && !_stopped) {
            NSString *log = [NSString stringWithContentsOfFile:[_dir stringByAppendingPathComponent:@"ffmpeg.log"] encoding:NSUTF8StringEncoding error:NULL];
            NSString *last = [[log stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]
                                 componentsSeparatedByString:@"\n"].lastObject;
            _failure = [NSString stringWithFormat:@"ffmpeg stopped: %@", last.length ? last : @"no reason given"];
            NSLog(@"Tab Cast: %@", _failure);
        }
        [_cond broadcast];
    }
    [_cond unlock];
}

- (void)watch {
    [_cond lock];
    if (_stopped) { [_cond unlock]; return; }
    if (_live) { [_cond broadcast]; [_cond unlock]; return; }
    while (_produced + 1 < _count && [self have:_produced + 1]) _produced++;
    if (_task) {
        if (!_paused && _produced > _wanted + kAhead) { kill(_task.processIdentifier, SIGSTOP); _paused = YES; }
        else if (_paused && _produced < _wanted + kResume) { kill(_task.processIdentifier, SIGCONT); _paused = NO; }
    }
    for (int k = _wanted - kKeepBehind - 20; k < _wanted - kKeepBehind; k++)
        if (k >= 0) [NSFileManager.defaultManager removeItemAtPath:[self seg:k] error:NULL];
    [_cond broadcast];
    [_cond unlock];
}

- (int)ready:(const char *)file {
    if (_live) return [self readyLive:file];
    if (!strcmp(file, "index.m3u8")) return 0;
    int k = -1;
    char tail[8] = "";
    if (sscanf(file, "seg%5d.%3s", &k, tail) != 2 || strcmp(tail, "ts") || k < 0 || k >= _count ||
        strcmp(file, [NSString stringWithFormat:@"seg%05d.ts", k].UTF8String))
        return -1;
    [_cond lock];
    _wanted = k;
    if (_paused && _task && _produced < k + kResume) { kill(_task.processIdentifier, SIGCONT); _paused = NO; }
    NSDate *until = [NSDate dateWithTimeIntervalSinceNow:45];
    while (![self have:k] && !_stopped && [until timeIntervalSinceNow] > 0) {
        // Not made and not coming soon (a seek, or ffmpeg ended): start it again there.
        if (!_restarting && (!_task || k < _runStart || k > _produced + 6)) {
            if (_failure && !_task && k == _runStart) break; // it failed right here
            _failure = nil;
            [self runFrom:k];
        }
        if (_failure) break;
        [_cond waitUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.25]];
    }
    BOOL ok = [self have:k];
    [_cond unlock];
    return ok ? 0 : -1;
}

/** A live stream: ffmpeg's own playlist and segments, once they are there. */
- (int)readyLive:(const char *)file {
    int k;
    char tail[8] = "";
    BOOL list = !strcmp(file, "index.m3u8");
    if (!list && (sscanf(file, "seg%5d.%3s", &k, tail) != 2 || strcmp(tail, "ts"))) return -1;
    NSString *path = [_dir stringByAppendingPathComponent:@(file)];
    [_cond lock];
    NSDate *until = [NSDate dateWithTimeIntervalSinceNow:45];
    while (![NSFileManager.defaultManager fileExistsAtPath:path] && !_stopped && !_failure && [until timeIntervalSinceNow] > 0)
        [_cond waitUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.25]];
    BOOL ok = [NSFileManager.defaultManager fileExistsAtPath:path];
    [_cond unlock];
    return ok ? 0 : -1;
}

- (NSString *)failure {
    [_cond lock];
    NSString *f = _failure;
    [_cond unlock];
    return f;
}

- (void)stop {
    if (_watch) { dispatch_source_cancel(_watch); _watch = nil; }
    [_cond lock];
    _stopped = YES;
    [self endTask];
    [_cond broadcast];
    [_cond unlock];
    if (_dir) [NSFileManager.defaultManager removeItemAtPath:_dir error:NULL];
}

- (void)dealloc { [self stop]; }

@end

static void extract(NSArray *input, NSString *map, void (^done)(NSString *vttPath)) {
    NSString *ffmpeg = TCToolPath(@"ffmpeg");
    if (!ffmpeg) { done(nil); return; }
    NSString *out = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSString stringWithFormat:@"tabcast-sub-%@.vtt", NSUUID.UUID.UUIDString]];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSMutableArray *a = [@[ @"-nostdin", @"-v", @"error" ] mutableCopy];
        [a addObjectsFromArray:input];
        [a addObjectsFromArray:@[ @"-map", map, @"-f", @"webvtt", @"-y", out ]];
        NSData *r = run(ffmpeg, a, 300);
        BOOL ok = r && [NSFileManager.defaultManager fileExistsAtPath:out];
        dispatch_async(dispatch_get_main_queue(), ^{ done(ok ? out : nil); });
    });
}

void TCExtractSubtitle(NSURL *film, int streamIndex, void (^done)(NSString *vttPath)) {
    extract(@[ @"-i", film.path ], [NSString stringWithFormat:@"0:%d", streamIndex], done);
}

void TCExtractSubtitleFrom(NSString *input, BOOL hls, void (^done)(NSString *vttPath)) {
    extract(hls ? @[ @"-extension_picky", @"0", @"-allowed_extensions", @"ALL", @"-i", input ] : @[ @"-i", input ], @"0:s:0", done);
}
