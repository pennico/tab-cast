// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: the link relay (see relay.h).

#import "relay.h"
#include "cc_fileserve.h"
#include <stdatomic.h>

static NSSet *plainHeaders(void) {
    static NSSet *s;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ s = [NSSet setWithArray:@[ @"user-agent", @"accept", @"accept-language", @"referer", @"origin", @"sec-fetch-mode" ]]; });
    return s;
}

BOOL TCRelayInScope(NSString *host, NSString *scheme, NSArray<NSString *> *scope, NSString *originScheme) {
    host = host.lowercaseString;
    if (!host.length) return NO;
    if ([originScheme caseInsensitiveCompare:@"https"] == NSOrderedSame && [scheme caseInsensitiveCompare:@"https"] != NSOrderedSame) return NO;
    for (NSString *raw in scope) {
        NSString *d = raw.lowercaseString;
        if ([d hasPrefix:@"."]) {  // a domain cookie: the domain and its subdomains
            NSString *bare = [d substringFromIndex:1];
            if (bare.length && ([host isEqualToString:bare] || [host hasSuffix:d])) return YES;
        } else if ([host isEqualToString:d]) {
            return YES;
        }
    }
    return NO;
}

NSArray<NSHTTPCookie *> *TCRelayCookies(NSString *cookies, NSURL *url) {
    NSMutableArray *out = [NSMutableArray array];
    __block NSMutableDictionary *cur = nil;
    void (^flush)(void) = ^{
        if (!cur) return;
        if (!cur[NSHTTPCookieDomain]) cur[NSHTTPCookieDomain] = url.host ?: @"";
        if (!cur[NSHTTPCookiePath]) cur[NSHTTPCookiePath] = @"/";
        NSHTTPCookie *c = [NSHTTPCookie cookieWithProperties:cur];
        if (c) [out addObject:c];
    };
    for (NSString *part in [cookies componentsSeparatedByString:@";"]) {
        NSString *p = [part stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        if (!p.length) continue;
        NSRange eq = [p rangeOfString:@"="];
        NSString *k = eq.location == NSNotFound ? p : [p substringToIndex:eq.location];
        NSString *v = eq.location == NSNotFound ? @"" : [p substringFromIndex:eq.location + 1];
        NSString *lk = k.lowercaseString;
        if (cur && [lk isEqualToString:@"domain"]) cur[NSHTTPCookieDomain] = v;
        else if (cur && [lk isEqualToString:@"path"]) cur[NSHTTPCookiePath] = v;
        else if (cur && [lk isEqualToString:@"secure"]) cur[NSHTTPCookieSecure] = @"TRUE";
        else if (cur && [lk isEqualToString:@"expires"]) {
            double t = v.doubleValue;
            if (t > 0) cur[NSHTTPCookieExpires] = [NSDate dateWithTimeIntervalSince1970:t];
        } else if (cur && [lk isEqualToString:@"version"]) cur[NSHTTPCookieVersion] = v;
        else if ([@[ @"domain", @"path", @"secure", @"expires", @"version", @"max-age", @"httponly", @"samesite" ] containsObject:lk]) continue;
        else if (eq.location != NSNotFound && k.length) {
            flush();
            cur = [@{ NSHTTPCookieName: k, NSHTTPCookieValue: v } mutableCopy];
        }
    }
    flush();
    return out;
}

static NSString *quotedUri(NSString *line, NSURL *base, NSString *(^map)(NSURL *, BOOL), BOOL playlist) {
    NSMutableString *out = [NSMutableString string];
    NSUInteger at = 0;
    for (;;) {
        NSRange r = [line rangeOfString:@"URI=\"" options:0 range:NSMakeRange(at, line.length - at)];
        if (r.location == NSNotFound) break;
        NSUInteger start = NSMaxRange(r);
        NSRange end = [line rangeOfString:@"\"" options:0 range:NSMakeRange(start, line.length - start)];
        if (end.location == NSNotFound) break;
        [out appendString:[line substringWithRange:NSMakeRange(at, start - at)]];
        NSString *uri = [line substringWithRange:NSMakeRange(start, end.location - start)];
        NSURL *abs = [NSURL URLWithString:uri relativeToURL:base].absoluteURL;
        NSString *local = abs && ([abs.scheme isEqualToString:@"http"] || [abs.scheme isEqualToString:@"https"]) ? map(abs, playlist) : nil;
        [out appendString:local ?: uri];
        at = end.location;
    }
    [out appendString:[line substringFromIndex:at]];
    return out;
}

NSString *TCRelayRewrite(NSString *playlist, NSURL *base, NSString *(^map)(NSURL *url, BOOL playlist)) {
    NSMutableString *out = [NSMutableString string];
    BOOL nextIsPlaylist = NO;
    for (NSString *raw in [playlist componentsSeparatedByCharactersInSet:NSCharacterSet.newlineCharacterSet]) {
        NSString *line = [raw stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        if (!line.length) continue;
        if ([line hasPrefix:@"#"]) {
            if ([line hasPrefix:@"#EXT-X-STREAM-INF"]) nextIsPlaylist = YES;
            BOOL listAttr = [line hasPrefix:@"#EXT-X-MEDIA:"] || [line hasPrefix:@"#EXT-X-I-FRAME-STREAM-INF"];
            [out appendString:[line containsString:@"URI=\""] ? quotedUri(line, base, map, listAttr) : line];
        } else {
            NSURL *abs = [NSURL URLWithString:line relativeToURL:base].absoluteURL;
            NSString *local = abs && ([abs.scheme isEqualToString:@"http"] || [abs.scheme isEqualToString:@"https"]) ? map(abs, nextIsPlaylist) : nil;
            [out appendString:local ?: @"#"]; // a reference the relay won't follow is dropped
            nextIsPlaylist = NO;
        }
        [out appendString:@"\n"];
    }
    return out;
}

// ------------------------------------------------------------------------------------------------ the relay

@interface TCRelayProfile : NSObject
@property(nonatomic, copy) NSDictionary *plain, *secret;
@property(nonatomic, copy) NSArray<NSString *> *scope;
@property(nonatomic, copy) NSString *originScheme;
@property(nonatomic) long long chunk;
@end
@implementation TCRelayProfile
@end

@interface TCRelayEntry : NSObject
@property(nonatomic) NSURL *url;
@property(nonatomic) TCRelayProfile *profile;
@end
@implementation TCRelayEntry
@end

/** One request in flight: the session's delegate fills it, the server's connection thread drains it. */
@interface TCRelayFetch : NSObject {
@public
    NSCondition *cond;
    NSHTTPURLResponse *response;
    NSMutableData *buf;
    NSError *error;
    BOOL done, suspended;
    TCRelayProfile *profile;
    NSString *range;
}
@end
@implementation TCRelayFetch
@end

static int handle(void *ctx, const char *method, const char *file, const char *range, int sock);

@interface TCRelay () <NSURLSessionDataDelegate>
@end

@implementation TCRelay {
    cc_fs *_fs;
    NSString *_base;
    NSURLSession *_session;
    NSMutableDictionary<NSNumber *, TCRelayEntry *> *_entries;
    NSMutableDictionary<NSString *, NSNumber *> *_ids;
    NSMutableDictionary<NSNumber *, TCRelayFetch *> *_fetches; // by task id
    int _next;
}

+ (instancetype)start:(NSString **)error {
    TCRelay *r = [TCRelay new];
    char err[200], path[512];
    r->_fs = cc_fs_start_local(0, err, sizeof err);
    if (!r->_fs) { *error = [NSString stringWithFormat:@"Can't start the relay (%s)", err]; return nil; }
    if (cc_fs_add_handler(r->_fs, "r", handle, (__bridge void *)r, path, sizeof path) != 0) {
        cc_fs_stop(r->_fs);
        *error = @"Can't start the relay";
        return nil;
    }
    r->_base = [NSString stringWithFormat:@"http://127.0.0.1:%d%s/", cc_fs_port(r->_fs), path];
    NSURLSessionConfiguration *cfg = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    cfg.HTTPCookieAcceptPolicy = NSHTTPCookieAcceptPolicyAlways;
    cfg.timeoutIntervalForRequest = 30;
    cfg.URLCache = nil;
    cfg.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
    NSOperationQueue *q = [NSOperationQueue new];
    q.maxConcurrentOperationCount = 1;
    r->_session = [NSURLSession sessionWithConfiguration:cfg delegate:r delegateQueue:q];
    r->_entries = [NSMutableDictionary dictionary];
    r->_ids = [NSMutableDictionary dictionary];
    r->_fetches = [NSMutableDictionary dictionary];
    return r;
}

- (NSString *)localFor:(NSURL *)url headers:(NSDictionary *)headers cookies:(NSString *)cookies {
    return [self localFor:url headers:headers cookies:cookies chunk:0];
}

- (NSString *)localFor:(NSURL *)url headers:(NSDictionary *)headers cookies:(NSString *)cookies chunk:(long long)chunk {
    return [self localFor:url headers:headers cookies:cookies chunk:chunk hls:NO];
}

- (NSString *)localFor:(NSURL *)url headers:(NSDictionary *)headers cookies:(NSString *)cookies chunk:(long long)chunk hls:(BOOL)hls {
    TCRelayProfile *p = [TCRelayProfile new];
    p.chunk = chunk >= (256 << 10) ? chunk : 0;
    NSMutableDictionary *plain = [NSMutableDictionary dictionary], *secret = [NSMutableDictionary dictionary];
    for (NSString *k in headers) {
        if (![headers[k] isKindOfClass:NSString.class]) continue;
        NSString *lk = k.lowercaseString;
        if ([lk isEqualToString:@"cookie"] || [lk isEqualToString:@"host"] || [lk isEqualToString:@"range"] ||
            [lk isEqualToString:@"accept-encoding"] || [lk isEqualToString:@"connection"] || [lk isEqualToString:@"content-length"])
            continue;
        ([plainHeaders() containsObject:lk] ? plain : secret)[k] = headers[k];
    }
    NSArray *jar = cookies.length ? TCRelayCookies(cookies, url) : @[];
    NSMutableArray *scope = [NSMutableArray array];
    for (NSHTTPCookie *c in jar) {
        [_session.configuration.HTTPCookieStorage setCookie:c];
        if (![scope containsObject:c.domain]) [scope addObject:c.domain];
    }
    if (!scope.count && url.host) [scope addObject:url.host];
    p.plain = plain;
    p.secret = secret;
    p.scope = scope;
    p.originScheme = url.scheme;
    if (secret.count) NSLog(@"Tab Cast relay: %lu header(s) only for %@", (unsigned long)secret.count, [scope componentsJoinedByString:@", "]);
    return [self local:url profile:p playlist:hls || [url.pathExtension.lowercaseString isEqualToString:@"m3u8"]];
}

- (NSString *)local:(NSURL *)url profile:(TCRelayProfile *)p playlist:(BOOL)playlist {
    @synchronized(self) {
        NSString *key = url.absoluteString;
        NSNumber *n = _ids[key];
        if (!n) {
            n = @(_next++);
            TCRelayEntry *e = [TCRelayEntry new];
            e.url = url;
            e.profile = p;
            _entries[n] = e;
            _ids[key] = n;
        }
        NSString *ext = url.pathExtension.lowercaseString;
        NSCharacterSet *bad = [NSCharacterSet characterSetWithCharactersInString:@"abcdefghijklmnopqrstuvwxyz0123456789"].invertedSet;
        if (playlist) ext = @"m3u8";
        else if (!ext.length || ext.length > 5 || [ext rangeOfCharacterFromSet:bad].location != NSNotFound) ext = @"ts";
        return [NSString stringWithFormat:@"%@%@.%@", _base, n, ext];
    }
}

- (NSMutableURLRequest *)requestFor:(NSURL *)url profile:(TCRelayProfile *)p range:(NSString *)range method:(NSString *)method {
    NSMutableURLRequest *q = [NSMutableURLRequest requestWithURL:url];
    q.HTTPMethod = method;
    for (NSString *k in p.plain) [q setValue:p.plain[k] forHTTPHeaderField:k];
    if (TCRelayInScope(url.host, url.scheme, p.scope, p.originScheme))
        for (NSString *k in p.secret) [q setValue:p.secret[k] forHTTPHeaderField:k];
    [q setValue:@"identity" forHTTPHeaderField:@"Accept-Encoding"];
    if (range.length) [q setValue:range forHTTPHeaderField:@"Range"];
    return q;
}

// --- the session's delegate (one serial queue)

- (TCRelayFetch *)fetchOf:(NSURLSessionTask *)t {
    @synchronized(self) { return _fetches[@(t.taskIdentifier)]; }
}

- (void)URLSession:(NSURLSession *)s task:(NSURLSessionTask *)task willPerformHTTPRedirection:(NSHTTPURLResponse *)r
        newRequest:(NSURLRequest *)req completionHandler:(void (^)(NSURLRequest *))done {
    TCRelayFetch *f = [self fetchOf:task];
    NSString *scheme = req.URL.scheme.lowercaseString;
    if (!f || !([scheme isEqualToString:@"http"] || [scheme isEqualToString:@"https"])) { done(nil); return; }
    // Built again from the profile, so the secret headers follow the scope rule and not the old request.
    done([self requestFor:req.URL profile:f->profile range:f->range method:req.HTTPMethod ?: @"GET"]);
}

- (void)URLSession:(NSURLSession *)s dataTask:(NSURLSessionDataTask *)t didReceiveResponse:(NSURLResponse *)r
 completionHandler:(void (^)(NSURLSessionResponseDisposition))done {
    TCRelayFetch *f = [self fetchOf:t];
    if (!f) { done(NSURLSessionResponseCancel); return; }
    [f->cond lock];
    f->response = [r isKindOfClass:NSHTTPURLResponse.class] ? (NSHTTPURLResponse *)r : nil;
    [f->cond broadcast];
    [f->cond unlock];
    done(NSURLSessionResponseAllow);
}

- (void)URLSession:(NSURLSession *)s dataTask:(NSURLSessionDataTask *)t didReceiveData:(NSData *)d {
    TCRelayFetch *f = [self fetchOf:t];
    if (!f) return;
    [f->cond lock];
    [f->buf appendData:d];
    // ffmpeg reads slowly (or is paused): stop reading from the site until it catches up.
    if (f->buf.length > 8 << 20 && !f->suspended) { f->suspended = YES; [t suspend]; }
    [f->cond broadcast];
    [f->cond unlock];
}

- (void)URLSession:(NSURLSession *)s task:(NSURLSessionTask *)t didCompleteWithError:(NSError *)e {
    TCRelayFetch *f = [self fetchOf:t];
    if (!f) return;
    [f->cond lock];
    f->error = e;
    f->done = YES;
    [f->cond broadcast];
    [f->cond unlock];
}

// --- the server side (a cc_fs connection thread)

static void reply(int sock, int code, const char *text) {
    char h[256];
    int n = snprintf(h, sizeof h, "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", code, text);
    cc_fs_send(sock, h, (size_t)n);
}

/** Starts a request to the site and waits for its answer (response nil: it failed). */
- (TCRelayFetch *)begin:(TCRelayEntry *)e range:(NSString *)range head:(BOOL)head task:(NSURLSessionDataTask **)task {
    TCRelayFetch *f = [TCRelayFetch new];
    f->cond = [NSCondition new];
    f->buf = [NSMutableData data];
    f->profile = e.profile;
    f->range = range;
    NSURLSessionDataTask *t = [_session dataTaskWithRequest:[self requestFor:e.url profile:e.profile range:range method:head ? @"HEAD" : @"GET"]];
    @synchronized(self) { _fetches[@(t.taskIdentifier)] = f; }
    [t resume];
    [f->cond lock];
    while (!f->response && !f->done) [f->cond wait];
    [f->cond unlock];
    *task = t;
    return f;
}

- (void)end:(NSURLSessionDataTask *)t {
    [t cancel];
    @synchronized(self) { [_fetches removeObjectForKey:@(t.taskIdentifier)]; }
}

/** Hands the body on as it comes: the bytes sent, or -1 when the reader went away. */
- (long long)drain:(TCRelayFetch *)f task:(NSURLSessionDataTask *)t sock:(int)sock {
    long long sent = 0;
    for (;;) {
        [f->cond lock];
        while (!f->buf.length && !f->done) [f->cond wait];
        NSData *chunk = f->buf.length ? [f->buf copy] : nil;
        [f->buf setLength:0];
        BOOL end = f->done;
        if (f->suspended) { f->suspended = NO; [t resume]; }
        [f->cond unlock];
        if (chunk) {
            if (cc_fs_send(sock, chunk.bytes, chunk.length) < 0) return -1;
            sent += (long long)chunk.length;
        } else if (end) {
            return sent;
        }
    }
}

static NSString *header(NSHTTPURLResponse *r, NSString *k) {
    NSString *v = r.allHeaderFields[k];
    return v && [v rangeOfCharacterFromSet:NSCharacterSet.newlineCharacterSet].location == NSNotFound ? v : nil;
}

- (int)serve:(const char *)file method:(const char *)method range:(const char *)range sock:(int)sock {
    int n = -1;
    char ext[8];
    if (sscanf(file, "%d.%7s", &n, ext) != 2 || n < 0) { reply(sock, 404, "Not Found"); return 0; }
    TCRelayEntry *e;
    @synchronized(self) { e = _entries[@(n)]; }
    if (!e || (strcmp(method, "GET") && strcmp(method, "HEAD"))) { reply(sock, 404, "Not Found"); return 0; }
    BOOL head = !strcmp(method, "HEAD");
    long long a = 0, b = -1;
    BOOL ranged = range[0] != 0;
    // Pieces only for "bytes=a-" and "bytes=a-b" (what ffmpeg asks); anything else in one go.
    if (e.profile.chunk && !head && strcmp(ext, "m3u8") != 0 &&
        (!ranged || sscanf(range, "bytes=%lld-%lld", &a, &b) >= 1) && a >= 0 && (b < 0 || b >= a)) {
        [self serveChunked:e from:a to:b ranged:ranged sock:sock];
        return 0;
    }
    // A playlist is always fetched whole and rewritten (a 200 answers "bytes=0-" too).
    BOOL wantList = !strcmp(ext, "m3u8");
    NSURLSessionDataTask *t = nil;
    TCRelayFetch *f = [self begin:e range:ranged && !wantList ? @(range) : nil head:head task:&t];
    NSHTTPURLResponse *r = f->response;
    if (!r) {
        NSLog(@"Tab Cast relay: %@ for #%d", f->error.localizedDescription ?: @"no answer", n);
        reply(sock, 502, "Bad Gateway");
    } else {
        NSString *type = header(r, @"Content-Type") ?: @"application/octet-stream";
        BOOL playlist = !head && r.statusCode == 200 &&
                        (wantList || [type.lowercaseString containsString:@"mpegurl"] || [r.URL.pathExtension.lowercaseString isEqualToString:@"m3u8"]);
        if (playlist) {
            [self sendPlaylist:f from:r.URL sock:sock];
        } else {
            NSInteger code = r.statusCode;
            NSMutableString *h = [NSMutableString stringWithFormat:@"HTTP/1.1 %ld %@\r\nContent-Type: %@\r\nConnection: close\r\n", (long)code,
                                                                   [NSHTTPURLResponse localizedStringForStatusCode:code], type];
            for (NSString *k in @[ @"Content-Length", @"Content-Range", @"Accept-Ranges" ])
                if (header(r, k)) [h appendFormat:@"%@: %@\r\n", k, header(r, k)];
            [h appendString:@"\r\n"];
            if (cc_fs_send(sock, h.UTF8String, strlen(h.UTF8String)) == 0 && !head) [self drain:f task:t sock:sock];
        }
    }
    [self end:t];
    return 0;
}

/** Bytes a..b (b < 0: to the end) from the site in pieces, to the reader as one answer. */
- (void)serveChunked:(TCRelayEntry *)e from:(long long)a to:(long long)b ranged:(BOOL)ranged sock:(int)sock {
    long long chunk = e.profile.chunk, pos = a, total = -1;
    BOOL started = NO;
    for (;;) {
        long long end = pos + chunk - 1;
        if (b >= 0 && end > b) end = b;
        if (total >= 0 && end > total - 1) end = total - 1;
        NSURLSessionDataTask *t = nil;
        TCRelayFetch *f = [self begin:e range:[NSString stringWithFormat:@"bytes=%lld-%lld", pos, end] head:NO task:&t];
        NSHTTPURLResponse *r = f->response;
        long long x = -1, y = -1, all = -1;
        NSString *cr = header(r, @"Content-Range");
        BOOL piece = r.statusCode == 206 && cr && sscanf(cr.UTF8String, "bytes %lld-%lld/%lld", &x, &y, &all) == 3 && x == pos && all > 0;
        if (!piece) {
            NSLog(@"Tab Cast relay: the site answered %ld%@ (bytes %lld-%lld)", (long)r.statusCode,
                  f->error ? [@", " stringByAppendingString:f->error.localizedDescription] : @"", pos, end);
            if (!started) {
                // The site doesn't do ranges (or failed): hand on what it said, as it is.
                if (!r) reply(sock, 502, "Bad Gateway");
                else if (r.statusCode == 200 && a == 0) {
                    NSMutableString *h = [NSMutableString stringWithFormat:@"HTTP/1.1 200 OK\r\nContent-Type: %@\r\nConnection: close\r\n",
                                                                           header(r, @"Content-Type") ?: @"application/octet-stream"];
                    if (header(r, @"Content-Length")) [h appendFormat:@"Content-Length: %@\r\n", header(r, @"Content-Length")];
                    [h appendString:@"\r\n"];
                    if (cc_fs_send(sock, h.UTF8String, strlen(h.UTF8String)) == 0) [self drain:f task:t sock:sock];
                } else {
                    reply(sock, (int)r.statusCode, "Error");
                }
            }
            [self end:t];
            return;  // mid-way: the reader sees a short answer and asks again from there
        }
        if (!started) {
            total = all;
            if (pos >= total) { reply(sock, 416, "Range Not Satisfiable"); [self end:t]; return; }
            long long last = b >= 0 && b < total - 1 ? b : total - 1;
            NSString *h = ranged ? [NSString stringWithFormat:@"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes %lld-%lld/%lld\r\n", a, last, total]
                                 : @"HTTP/1.1 200 OK\r\n";
            h = [h stringByAppendingFormat:@"Content-Type: %@\r\nContent-Length: %lld\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
                                           header(r, @"Content-Type") ?: @"application/octet-stream", last - a + 1];
            if (cc_fs_send(sock, h.UTF8String, strlen(h.UTF8String)) < 0) { [self end:t]; return; }
            started = YES;
        }
        long long got = [self drain:f task:t sock:sock];
        BOOL failed = f->error != nil;
        [self end:t];
        if (got <= 0 || failed) return;
        pos += got;
        if ((b >= 0 && pos > b) || pos >= total) return;
    }
}

- (void)sendPlaylist:(TCRelayFetch *)f from:(NSURL *)base sock:(int)sock {
    [f->cond lock];
    while (!f->done && f->buf.length < (16 << 20)) [f->cond wait];
    NSData *d = f->done && !f->error ? [f->buf copy] : nil;
    [f->cond unlock];
    NSString *text = d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : nil;
    if (![text hasPrefix:@"#EXTM3U"]) { reply(sock, 502, "Bad Gateway"); return; }
    TCRelayProfile *p = f->profile;
    NSString *out = TCRelayRewrite(text, base, ^NSString *(NSURL *u, BOOL pl) { return [self local:u profile:p playlist:pl]; });
    NSData *body = [out dataUsingEncoding:NSUTF8StringEncoding];
    NSString *h = [NSString stringWithFormat:@"HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: %lu\r\n"
                                             @"Connection: close\r\n\r\n", (unsigned long)body.length];
    if (cc_fs_send(sock, h.UTF8String, strlen(h.UTF8String)) == 0) cc_fs_send(sock, body.bytes, body.length);
}

- (void)stop {
    [_session invalidateAndCancel];
    if (_fs) { cc_fs_stop(_fs); _fs = NULL; }
}

- (void)dealloc { [self stop]; }

@end

static int handle(void *ctx, const char *method, const char *file, const char *range, int sock) {
    @autoreleasepool {
        return [(__bridge TCRelay *)ctx serve:file method:method range:range sock:sock];
    }
}
