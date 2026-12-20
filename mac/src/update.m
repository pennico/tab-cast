// SPDX-License-Identifier: GPL-3.0-or-later
// Tab Cast for Mac: updates from the GitHub releases (update.h).

#import "update.h"
#import <Security/Security.h>
#import <CommonCrypto/CommonDigest.h>

static NSString *const kReleases = @"https://api.github.com/repos/pennico/tab-cast/releases?per_page=30";
static NSString *const kCheckUpdates = @"checkUpdates", *const kLastCheck = @"lastUpdateCheck";
static const long long kMaxZip = 64LL << 20;    // the app is about 0.4 MB zipped: anything this big is not it

@implementation TCUpdate
@end

// ---------------------------------------------------------------------------- the pure parts (tests/test_update.m)

NSComparisonResult TCCompareVersions(NSString *a, NSString *b) {
    NSArray<NSString *> *x = [a componentsSeparatedByString:@"."], *y = [b componentsSeparatedByString:@"."];
    for (NSUInteger i = 0; i < MAX(x.count, y.count); i++) {
        long p = i < x.count ? x[i].integerValue : 0, q = i < y.count ? y[i].integerValue : 0;
        if (p != q) return p < q ? NSOrderedAscending : NSOrderedDescending;
    }
    return NSOrderedSame;
}

/** "tab-cast-mac-0.7.1.zip" → "0.7.1"; nil for anything else. */
static NSString *macZipVersion(NSString *name) {
    static NSRegularExpression *re;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ re = [NSRegularExpression regularExpressionWithPattern:@"^tab-cast-mac-([0-9]+(\\.[0-9]+){1,3})\\.zip$" options:0 error:NULL]; });
    NSTextCheckingResult *m = [re firstMatchInString:name options:0 range:NSMakeRange(0, name.length)];
    return m ? [name substringWithRange:[m rangeAtIndex:1]] : nil;
}

static NSString *str(id o) { return [o isKindOfClass:NSString.class] ? o : nil; }
static NSURL *httpsURL(id o) {
    NSURL *u = str(o) ? [NSURL URLWithString:o] : nil;
    return [u.scheme isEqualToString:@"https"] ? u : nil;
}

TCUpdate *TCPickUpdate(id releases, NSString *current) {
    if (![releases isKindOfClass:NSArray.class]) return nil;
    TCUpdate *best = nil;
    for (NSDictionary *r in releases) {
        if (![r isKindOfClass:NSDictionary.class] || [r[@"draft"] boolValue] || [r[@"prerelease"] boolValue]) continue;
        NSArray *assets = [r[@"assets"] isKindOfClass:NSArray.class] ? r[@"assets"] : @[];
        NSDictionary *zip = nil, *sums = nil;
        NSString *version = nil;
        for (NSDictionary *a in assets) {
            if (![a isKindOfClass:NSDictionary.class]) continue;
            NSString *name = str(a[@"name"]);
            if ([name isEqualToString:@"SHA256SUMS"]) sums = a;
            else if (name && macZipVersion(name)) { zip = a; version = macZipVersion(name); }
        }
        if (!zip || !sums || !httpsURL(zip[@"browser_download_url"]) || !httpsURL(sums[@"browser_download_url"])) continue;
        if (TCCompareVersions(version, current) != NSOrderedDescending) continue;
        if (best && TCCompareVersions(version, best.version) != NSOrderedDescending) continue;
        best = [TCUpdate new];
        best.version = version;
        best.tag = str(r[@"tag_name"]) ?: @"";
        best.notes = str(r[@"body"]) ?: @"";
        best.page = httpsURL(r[@"html_url"]);
        best.zip = httpsURL(zip[@"browser_download_url"]);
        best.sums = httpsURL(sums[@"browser_download_url"]);
        best.zipName = zip[@"name"];
        best.zipSize = [zip[@"size"] longLongValue];
    }
    return best;
}

NSString *TCSumFor(NSString *sums, NSString *name) {
    for (NSString *line in [sums componentsSeparatedByCharactersInSet:NSCharacterSet.newlineCharacterSet]) {
        // "<64 hex>  <name>" (or " *<name>" in binary mode)
        NSArray<NSString *> *p = [[line stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet]
                                  componentsSeparatedByCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        p = [p filteredArrayUsingPredicate:[NSPredicate predicateWithFormat:@"length > 0"]];
        if (p.count != 2) continue;
        NSString *file = [p[1] hasPrefix:@"*"] ? [p[1] substringFromIndex:1] : p[1];
        if (![file isEqualToString:name] || p[0].length != 64) continue;
        NSString *hex = p[0].lowercaseString;
        if ([hex rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"].invertedSet].location != NSNotFound) continue;
        return hex;
    }
    return nil;
}

// ---------------------------------------------------------------------------- the updater

static NSString *fileSHA256(NSURL *file) {
    NSFileHandle *h = [NSFileHandle fileHandleForReadingFromURL:file error:NULL];
    if (!h) return nil;
    CC_SHA256_CTX c;
    CC_SHA256_Init(&c);
    for (;;) {
        @autoreleasepool {
            NSData *d = [h readDataUpToLength:1 << 20 error:NULL];
            if (!d.length) break;
            CC_SHA256_Update(&c, d.bytes, (CC_LONG)d.length);
        }
    }
    [h closeFile];
    unsigned char md[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256_Final(md, &c);
    NSMutableString *s = [NSMutableString string];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) [s appendFormat:@"%02x", md[i]];
    return s;
}

/** The running app's designated requirement, or nil (and *adhoc) when it has no certificate to pin. */
static SecRequirementRef copyOwnRequirement(BOOL *adhoc) {
    *adhoc = YES;
    SecCodeRef self_ = NULL;
    SecStaticCodeRef st = NULL;
    SecRequirementRef req = NULL;
    CFDictionaryRef info = NULL;
    if (SecCodeCopySelf(kSecCSDefaultFlags, &self_) != errSecSuccess) return NULL;
    if (SecCodeCopyStaticCode(self_, kSecCSDefaultFlags, &st) == errSecSuccess &&
        SecCodeCopySigningInformation(st, kSecCSSigningInformation, &info) == errSecSuccess) {
        NSDictionary *d = (__bridge NSDictionary *)info;
        NSArray *certs = d[(__bridge NSString *)kSecCodeInfoCertificates];
        uint32_t flags = [d[(__bridge NSString *)kSecCodeInfoFlags] unsignedIntValue];
        *adhoc = !certs.count || (flags & kSecCodeSignatureAdhoc);
        if (!*adhoc && SecCodeCopyDesignatedRequirement(st, kSecCSDefaultFlags, &req) != errSecSuccess) req = NULL;
    }
    if (info) CFRelease(info);
    if (st) CFRelease(st);
    CFRelease(self_);
    return req;
}

static int run(NSString *tool, NSArray<NSString *> *args) {
    NSTask *t = [NSTask new];
    t.executableURL = [NSURL fileURLWithPath:tool];
    t.arguments = args;
    t.standardOutput = t.standardError = NSFileHandle.fileHandleWithNullDevice;
    if (![t launchAndReturnError:NULL]) return -1;
    [t waitUntilExit];
    return t.terminationStatus;
}

@implementation TCUpdater {
    NSURLSession *_session;
    NSTimer *_timer;
    BOOL _checking;
}

- (instancetype)init {
    if ((self = [super init])) {
        NSURLSessionConfiguration *c = NSURLSessionConfiguration.ephemeralSessionConfiguration;
        c.timeoutIntervalForRequest = 30;
        c.timeoutIntervalForResource = 300;
        NSString *v = NSBundle.mainBundle.infoDictionary[@"CFBundleShortVersionString"] ?: @"0";
        c.HTTPAdditionalHeaders = @{ @"User-Agent": [@"TabCast-Mac/" stringByAppendingString:v] };
        _session = [NSURLSession sessionWithConfiguration:c];
        [NSUserDefaults.standardUserDefaults registerDefaults:@{ kCheckUpdates: @YES }];
    }
    return self;
}

- (NSString *)currentVersion { return NSBundle.mainBundle.infoDictionary[@"CFBundleShortVersionString"] ?: @"0"; }

- (void)startDailyChecks {
    // Hourly ticks that check when the last good check is a day old: a sleeping Mac doesn't lose a day.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 60 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{ [self tick]; });
    _timer = [NSTimer scheduledTimerWithTimeInterval:3600 target:self selector:@selector(tick) userInfo:nil repeats:YES];
    _timer.tolerance = 300;
}

- (void)tick {
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    if (![d boolForKey:kCheckUpdates]) return;
    NSDate *last = [d objectForKey:kLastCheck];
    if ([last isKindOfClass:NSDate.class] && -last.timeIntervalSinceNow < 23 * 3600) return;
    [self checkNow:^(TCUpdate *u, NSString *e) { (void)u; (void)e; }]; // quiet: the menu shows what it found
}

- (void)checkNow:(void (^)(TCUpdate *, NSString *))done {
    if (_checking) { done(nil, @"A check is already running."); return; }
    _checking = YES;
    NSMutableURLRequest *rq = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:kReleases]];
    [rq setValue:@"application/vnd.github+json" forHTTPHeaderField:@"Accept"];
    NSString *current = [self currentVersion];
    [[_session dataTaskWithRequest:rq completionHandler:^(NSData *data, NSURLResponse *resp, NSError *err) {
        NSInteger code = [resp isKindOfClass:NSHTTPURLResponse.class] ? ((NSHTTPURLResponse *)resp).statusCode : 0;
        id json = data && code == 200 ? [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL] : nil;
        NSString *why = err ? err.localizedDescription
                      : code != 200 ? [NSString stringWithFormat:@"GitHub answered %ld.", (long)code]
                      : ![json isKindOfClass:NSArray.class] ? @"GitHub's answer was not a list of releases." : nil;
        TCUpdate *u = why ? nil : TCPickUpdate(json, current);
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_checking = NO;
            if (!why) {
                [NSUserDefaults.standardUserDefaults setObject:[NSDate date] forKey:kLastCheck];
                BOOL changed = (u == nil) != (self->_available == nil) || (u && ![u.version isEqualToString:self->_available.version]);
                self->_available = u;
                if (changed && self.onChange) self.onChange();
            }
            done(u, why);
        });
    }] resume];
}

- (NSString *)whyCantInstall {
    NSURL *app = NSBundle.mainBundle.bundleURL;
    if ([app.path containsString:@"/AppTranslocation/"])
        return @"macOS runs this copy of Tab Cast from a temporary place, because it hasn't been moved since it was "
                "downloaded. Quit Tab Cast, move it into Applications, open it from there and update again.";
    BOOL adhoc = YES;
    SecRequirementRef req = copyOwnRequirement(&adhoc);
    if (req) CFRelease(req);
    if (adhoc || !req)
        return @"This copy of Tab Cast was built without a signing certificate, so it can't check that the download "
                "comes from the same place. Download the new version from the release page instead.";
    NSFileManager *fm = NSFileManager.defaultManager;
    NSString *dir = app.URLByDeletingLastPathComponent.path;
    if (![fm isWritableFileAtPath:dir] || ![fm isWritableFileAtPath:app.path])
        return [NSString stringWithFormat:@"Tab Cast can't replace itself in %@ (no permission to write there). "
                                           "Download the new version from the release page instead.", dir];
    return nil;
}

- (void)install:(TCUpdate *)u done:(void (^)(NSString *))done {
    void (^fail)(NSString *) = ^(NSString *why) { dispatch_async(dispatch_get_main_queue(), ^{ done(why); }); };
    NSString *why = [self whyCantInstall];
    if (why) { done(why); return; }
    if (u.zipSize <= 0 || u.zipSize > kMaxZip) { done(@"The release's zip has an unexpected size."); return; }
    [[_session dataTaskWithURL:u.sums completionHandler:^(NSData *sd, NSURLResponse *sr, NSError *se) {
        NSInteger scode = [sr isKindOfClass:NSHTTPURLResponse.class] ? ((NSHTTPURLResponse *)sr).statusCode : 0;
        NSString *sums = sd && scode == 200 && sd.length < 65536 ? [[NSString alloc] initWithData:sd encoding:NSUTF8StringEncoding] : nil;
        NSString *want = sums ? TCSumFor(sums, u.zipName) : nil;
        if (!want) { fail(se ? se.localizedDescription : @"The release's SHA256SUMS has no line for the zip."); return; }
        [[self->_session downloadTaskWithURL:u.zip completionHandler:^(NSURL *tmp, NSURLResponse *zr, NSError *ze) {
            NSInteger zcode = [zr isKindOfClass:NSHTTPURLResponse.class] ? ((NSHTTPURLResponse *)zr).statusCode : 0;
            if (!tmp || zcode != 200) { fail(ze ? ze.localizedDescription : [NSString stringWithFormat:@"The download failed (%ld).", (long)zcode]); return; }
            // The temporary file goes away when this handler returns: check and unpack it here, off the main thread.
            fail([self putInPlace:tmp update:u sha256:want]);
        }] resume];
    }] resume];
}

/** Checks the downloaded zip and swaps the app. nil = done. */
- (NSString *)putInPlace:(NSURL *)zip update:(TCUpdate *)u sha256:(NSString *)want {
    NSFileManager *fm = NSFileManager.defaultManager;
    NSNumber *size = [fm attributesOfItemAtPath:zip.path error:NULL][NSFileSize];
    if (size.longLongValue > kMaxZip) return @"The download is larger than expected.";
    if (![fileSHA256(zip) isEqualToString:want]) return @"The download doesn't match the release's SHA256SUMS.";

    NSURL *app = NSBundle.mainBundle.bundleURL;
    // A folder on the same disk as the app, so the swap is a rename.
    NSURL *stage = [fm URLForDirectory:NSItemReplacementDirectory inDomain:NSUserDomainMask appropriateForURL:app create:YES error:NULL];
    if (!stage) return @"Tab Cast can't make a temporary folder next to itself.";
    NSString *why = [self checkAndSwap:zip stage:stage version:u.version];
    [fm removeItemAtURL:stage error:NULL];
    return why;
}

- (NSString *)checkAndSwap:(NSURL *)zip stage:(NSURL *)stage version:(NSString *)version {
    NSFileManager *fm = NSFileManager.defaultManager;
    if (run(@"/usr/bin/ditto", @[ @"-x", @"-k", zip.path, stage.path ]) != 0) return @"The zip can't be unpacked.";
    NSArray<NSString *> *inside = [fm contentsOfDirectoryAtPath:stage.path error:NULL];
    NSArray<NSString *> *apps = [inside filteredArrayUsingPredicate:[NSPredicate predicateWithFormat:@"SELF ENDSWITH '.app'"]];
    if (apps.count != 1) return @"The zip doesn't hold one app.";
    NSURL *fresh = [stage URLByAppendingPathComponent:apps[0] isDirectory:YES];

    NSDictionary *plist = [NSDictionary dictionaryWithContentsOfURL:[fresh URLByAppendingPathComponent:@"Contents/Info.plist"]];
    if (![plist[@"CFBundleIdentifier"] isEqual:NSBundle.mainBundle.bundleIdentifier]) return @"The zip holds a different app.";
    if (![plist[@"CFBundleShortVersionString"] isEqual:version]) return @"The app in the zip has a different version than the release says.";

    BOOL adhoc = YES;
    SecRequirementRef req = copyOwnRequirement(&adhoc);
    if (!req) return @"Tab Cast can't read its own signature.";
    SecStaticCodeRef code = NULL;
    OSStatus st = SecStaticCodeCreateWithPath((__bridge CFURLRef)fresh, kSecCSDefaultFlags, &code);
    if (st == errSecSuccess)
        st = SecStaticCodeCheckValidity(code, kSecCSCheckAllArchitectures | kSecCSStrictValidate | kSecCSCheckNestedCode, req);
    if (code) CFRelease(code);
    CFRelease(req);
    if (st != errSecSuccess)
        return [NSString stringWithFormat:@"The new app isn't signed like this one (error %d), so it was not installed.", (int)st];

    // Downloaded by the app itself, it carries no quarantine flag; clear one anyway so the restart isn't blocked.
    run(@"/usr/bin/xattr", @[ @"-dr", @"com.apple.quarantine", fresh.path ]);
    NSError *e = nil;
    if (![fm replaceItemAtURL:NSBundle.mainBundle.bundleURL withItemAtURL:fresh backupItemName:nil options:0 resultingItemURL:NULL error:&e])
        return [@"The new app couldn't be put in place: " stringByAppendingString:e.localizedDescription ?: @"unknown error"];
    return nil;
}

- (void)relaunchAfterExit {
    NSTask *t = [NSTask new];
    t.executableURL = [NSURL fileURLWithPath:@"/bin/sh"];
    t.arguments = @[ @"-c", @"while /bin/kill -0 \"$1\" 2>/dev/null; do /bin/sleep 0.2; done; /usr/bin/open -n \"$2\"", @"sh",
                     [NSString stringWithFormat:@"%d", NSProcessInfo.processInfo.processIdentifier], NSBundle.mainBundle.bundlePath ];
    t.standardOutput = t.standardError = NSFileHandle.fileHandleWithNullDevice;
    [t launchAndReturnError:NULL];
}

@end
