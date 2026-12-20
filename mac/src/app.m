// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: a menu-bar app for Tab Cast TV and for Chromecasts without Google TV.
//   Send this tab to the TV   the TV's own browser opens the page and plays its video (the Mac does nothing more)
//   Cast a window / the whole screen / the TV as a second screen   the picture and sound go to the TV (engine.m)
// The TV is either Tab Cast TV, reached by its address (shown on its start screen) and paired once with the code it
// shows, or a Chromecast found on the Wi-Fi (chromecast.m: its built-in receivers, no app of ours on it).

#import <AppKit/AppKit.h>
#import "engine.h"
#import "macos.h"
#import "check.h"
#import "chromecast.h"
#import "filecast.h"
#import "update.h"
#import <MediaPlayer/MediaPlayer.h>
#include "link.h"

static NSString *const kHost = @"tvHost", *const kTvName = @"tvName", *const kQuality = @"quality",
                *const kMute = @"muteMac", *const kScreenOn = @"screenOn";
// The chosen TV: "tv" (Tab Cast TV at kHost) or "cast" (the Chromecast below, found again by its id).
static NSString *const kTarget = @"target", *const kCastId = @"castId", *const kCastName = @"castName",
                *const kCastModel = @"castModel", *const kCastIp = @"castIp", *const kCastPort = @"castPort";

@interface TCApp : NSObject <NSApplicationDelegate, NSMenuDelegate>
@end

@implementation TCApp {
    NSStatusItem *_item;
    TCEngine *_engine;
    TcLink *_link;
    TCCastFinder *_finder;
    TCCastLink *_cast;          // the Chromecast session while casting to one
    TCFileCast *_file;          // a film playing on the Chromecast
    NSString *_status;          // the last status line while casting, or a note
    NSArray<SCWindow *> *_windows;
    BOOL _resolving;            // yt-dlp is looking at a link
    TCUpdater *_updater;        // updates from the GitHub releases (update.m)
    BOOL _updating;             // an update is downloading
}

- (void)applicationDidFinishLaunching:(NSNotification *)n {
    (void)n;
    [NSUserDefaults.standardUserDefaults registerDefaults:@{ kQuality: @0, kMute: @YES, kScreenOn: @YES }];
    _engine = [TCEngine new];
    __weak TCApp *weak = self;
    _engine.onStatus = ^(NSString *line) { TCApp *s = weak; if (s) s->_status = line; };
    _engine.onEnded = ^(NSString *why) { [weak castEnded:why]; };
    _finder = [TCCastFinder new];
    [_finder refreshIfOlderThan:0];
    _item = [NSStatusBar.systemStatusBar statusItemWithLength:NSVariableStatusItemLength];
    [self setIcon:NO];
    NSMenu *m = [NSMenu new];
    m.delegate = self;
    _item.menu = m;
    // For tests and support: `open -n "Tab Cast.app" --args -castOnLaunch screen` (or second, or a file's full path)
    // casts to the chosen TV after a few seconds, without the menu. Not remembered.
    NSApp.servicesProvider = self;
    NSUpdateDynamicServices();
    _updater = [TCUpdater new];
    [_updater startDailyChecks];
    // For tests: `-updateOnLaunch check` logs what a check finds; `-updateOnLaunch install` also installs it without
    // asking (the same checks as from the menu) and restarts. Not remembered.
    NSString *upd = [NSUserDefaults.standardUserDefaults volatileDomainForName:NSArgumentDomain][@"updateOnLaunch"];
    if ([upd isEqualToString:@"check"] || [upd isEqualToString:@"install"])
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
            [self->_updater checkNow:^(TCUpdate *u, NSString *e) {
                NSLog(@"update check: %@", e ?: u ? [NSString stringWithFormat:@"%@ at %@", u.version, u.zip] : @"up to date");
                if (u && [upd isEqualToString:@"install"]) [self installUpdate:u];
            }];
        });
    NSString *auto_ = [NSUserDefaults.standardUserDefaults volatileDomainForName:NSArgumentDomain][@"castOnLaunch"];
    if ([auto_ hasPrefix:@"http://"] || [auto_ hasPrefix:@"https://"])
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{ [self sendLink:auto_ title:nil]; });
    else if ([auto_ hasPrefix:@"/"])
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{ [self playFile:[NSURL fileURLWithPath:auto_]]; });
    else if ([auto_ isEqualToString:@"screen"] || [auto_ isEqualToString:@"second"])
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
            [self startCast:[auto_ isEqualToString:@"screen"] ? TCModeScreen : TCModeSecondScreen window:nil];
        });
}

- (void)setIcon:(BOOL)casting {
    // The menu-bar glyph of the Tab Cast icon (a screen with a play triangle, as Tab Cast TV's), filled while casting.
    NSImage *img = [NSImage imageWithSystemSymbolName:casting ? @"play.tv.fill" : @"play.tv" accessibilityDescription:@"Tab Cast"];
    if (!img)
        img = [NSImage imageWithSystemSymbolName:casting ? @"tv.fill" : @"tv" accessibilityDescription:@"Tab Cast"];
    img.template = YES;
    _item.button.image = img;
}

// ---------------------------------------------------------------------------- the menu

- (NSMenuItem *)add:(NSMenu *)m title:(NSString *)t action:(SEL)a {
    NSMenuItem *i = [m addItemWithTitle:t action:a keyEquivalent:@""];
    i.target = self;
    return i;
}

- (void)note:(NSMenu *)m text:(NSString *)t {
    NSMenuItem *i = [m addItemWithTitle:t action:nil keyEquivalent:@""];
    i.enabled = NO;
}

/** The chosen TV is a Chromecast. */
- (BOOL)onCast { return [[NSUserDefaults.standardUserDefaults stringForKey:kTarget] isEqualToString:@"cast"] &&
                        [NSUserDefaults.standardUserDefaults stringForKey:kCastId] != nil; }

/** Some TV is chosen (a Chromecast, or Tab Cast TV with an address). */
- (BOOL)haveTv { return [self onCast] || [NSUserDefaults.standardUserDefaults stringForKey:kHost] != nil; }

- (TCCastDevice *)savedCast {
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    TCCastDevice *c = [TCCastDevice new];
    c.ident = [d stringForKey:kCastId]; c.name = [d stringForKey:kCastName] ?: @"Chromecast";
    c.model = [d stringForKey:kCastModel] ?: @""; c.ip = [d stringForKey:kCastIp] ?: @"";
    c.port = (int)[d integerForKey:kCastPort] ?: 8009;
    return c;
}

- (void)saveCast:(TCCastDevice *)c {
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    [d setObject:c.ident forKey:kCastId]; [d setObject:c.name forKey:kCastName]; [d setObject:c.model ?: @"" forKey:kCastModel];
    [d setObject:c.ip forKey:kCastIp]; [d setInteger:c.port forKey:kCastPort];
}

/** "Choose the TV": the Chromecasts on this Wi-Fi and Tab Cast TV. */
- (NSMenu *)tvChoiceMenu {
    NSMenu *sub = [NSMenu new];
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    BOOL cast = [self onCast];
    NSString *chosenId = cast ? [d stringForKey:kCastId] : nil;
    BOOL listedChosen = NO;
    for (TCCastDevice *c in _finder.devices) {
        NSMenuItem *i = [self add:sub title:[NSString stringWithFormat:@"%@ · %@", c.name, c.model.length ? c.model : @"Chromecast"] action:@selector(chooseCast:)];
        i.representedObject = c;
        if ([c.ident isEqualToString:chosenId]) { i.state = NSControlStateValueOn; listedChosen = YES; }
    }
    if (chosenId && !listedChosen) {
        TCCastDevice *c = [self savedCast];
        NSMenuItem *i = [self add:sub title:[NSString stringWithFormat:@"%@ (not seen on this Wi-Fi now)", c.name] action:@selector(chooseCast:)];
        i.representedObject = c;
        i.state = NSControlStateValueOn;
    }
    if (_finder.searching) [self note:sub text:@"Looking for Chromecasts…"];
    else if (!_finder.devices.count) [self note:sub text:@"No Chromecast found on this Wi-Fi"];
    [sub addItem:NSMenuItem.separatorItem];
    NSString *host = [d stringForKey:kHost];
    if (host) {
        NSMenuItem *t = [self add:sub title:[NSString stringWithFormat:@"%@ (%@)", [d stringForKey:kTvName] ?: @"Tab Cast TV", host] action:@selector(chooseTabCastTv:)];
        t.state = cast ? NSControlStateValueOff : NSControlStateValueOn;
    }
    [self add:sub title:host ? @"Change the Tab Cast TV's Address…" : @"Add a Tab Cast TV by Address…" action:@selector(chooseTv:)];
    return sub;
}

- (void)menuNeedsUpdate:(NSMenu *)m {
    [m removeAllItems];
    [_finder refreshIfOlderThan:20]; // for the next time the menu opens
    if (_updating) [self note:m text:@"Downloading the update…"];
    else if (_updater.available) [self add:m title:[NSString stringWithFormat:@"Update to Tab Cast %@…", _updater.available.version] action:@selector(offerUpdate:)];
    if (_updating || _updater.available) [m addItem:NSMenuItem.separatorItem];
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    NSString *host = [d stringForKey:kHost];
    BOOL cast = [self onCast];
    if (cast) [self note:m text:[NSString stringWithFormat:@"TV: %@ (Chromecast)", [d stringForKey:kCastName]]];
    else [self note:m text:host ? [NSString stringWithFormat:@"TV: %@ (%@)", [d stringForKey:kTvName] ?: @"Tab Cast TV", host] : @"No TV yet"];
    NSMenuItem *choose = [self add:m title:@"Choose the TV" action:nil];
    choose.submenu = [self tvChoiceMenu];
    if (![self haveTv]) {
        [m addItem:NSMenuItem.separatorItem];
        [self add:m title:@"Check This Mac for Casting…" action:@selector(checkMac:)];
        [self add:m title:@"Check for Updates…" action:@selector(checkForUpdates:)].enabled = !_updating;
        [self add:m title:@"Quit Tab Cast" action:@selector(quit:)];
        return;
    }
    [m addItem:NSMenuItem.separatorItem];

    {
        // A Tab Cast TV opens the page itself; a Chromecast gets the page's video (yt-dlp, converted on this Mac).
        NSString *why = nil;
        NSDictionary *tab = TCFrontTab(&why);
        NSMenuItem *send = [self add:m title:@"Send This Tab to the TV" action:@selector(sendTab:)];
        send.representedObject = tab;
        send.enabled = tab != nil && !_resolving;
        [self note:m text:tab ? [NSString stringWithFormat:@"   %@ — %@", tab[@"browser"], [self shorten:tab[@"title"] ?: tab[@"url"]]]
                              : [NSString stringWithFormat:@"   %@", why]];
        NSMenuItem *link = [self add:m title:@"Send a Link…" action:@selector(sendALink:)];
        link.enabled = !_resolving;
        if (_resolving) [self note:m text:@"   Looking for the video on the page…"];
        [m addItem:NSMenuItem.separatorItem];
    }

    if (_file) {
        [self note:m text:[NSString stringWithFormat:@"%@ on %@", [self shorten:_file.title], [d stringForKey:kCastName]]];
        [self note:m text:[@"   " stringByAppendingString:_file.statusLine]];
        if (_status.length) [self note:m text:[@"   " stringByAppendingString:_status]];
        [self add:m title:_file.paused ? @"Play" : @"Pause" action:@selector(filePlayPause:)];
        [self add:m title:@"Back 10 Seconds" action:@selector(fileBack:)];
        [self add:m title:@"Forward 30 Seconds" action:@selector(fileForward:)];
        if (!_file.live) [self add:m title:@"Go To…" action:@selector(fileGoTo:)];
        NSMenuItem *subs = [self add:m title:@"Subtitles" action:nil];
        subs.submenu = [NSMenu new];
        NSMenuItem *off = [self add:subs.submenu title:@"None" action:@selector(fileSubtitles:)];
        off.state = _file.subtitleFile ? NSControlStateValueOff : NSControlStateValueOn;
        NSMutableArray *choices = [_file.subtitleChoices mutableCopy];
        if (_file.subtitleFile && !_file.innerSubtitle && ![choices containsObject:_file.subtitleFile]) [choices addObject:_file.subtitleFile];
        for (TCInnerSubtitle *t in _file.innerSubtitles) {
            NSMutableString *label = [NSMutableString stringWithFormat:t.url ? @"%@ (from the page)" : @"%@ (in the film)", t.label];
            NSMenuItem *x = [self add:subs.submenu title:label action:@selector(fileInnerSubtitles:)];
            x.representedObject = t;
            x.state = t == _file.innerSubtitle ? NSControlStateValueOn : NSControlStateValueOff;
        }
        for (NSURL *u in choices) {
            NSMenuItem *x = [self add:subs.submenu title:u.lastPathComponent action:@selector(fileSubtitles:)];
            x.representedObject = u;
            x.state = [u isEqual:_file.subtitleFile] ? NSControlStateValueOn : NSControlStateValueOff;
        }
        [subs.submenu addItem:NSMenuItem.separatorItem];
        [self add:subs.submenu title:@"Choose a Subtitle File…" action:@selector(fileChooseSubtitles:)];
        [self addVolume:m];
        [self add:m title:@"Stop Playing" action:@selector(stopCast:)];
    } else if (_engine.casting) {
        [self note:m text:_status ?: [NSString stringWithFormat:@"Casting %@", _engine.what]];
        if (_engine.tvDisplay) {
            NSMenuItem *mv = [self add:m title:@"Move a Window to the TV" action:nil];
            mv.submenu = [self windowMenu:@selector(moveWindow:) excludingDisplay:_engine.tvDisplay];
        }
        if (_cast) [self addVolume:m];
        [self add:m title:@"Stop Casting" action:@selector(stopCast:)];
    } else {
        if (_status.length) [self note:m text:_status];
        NSMenuItem *win = [self add:m title:@"Cast a Window" action:nil];
        win.submenu = [self windowMenu:@selector(castWindow:) excludingDisplay:0];
        [self add:m title:@"Cast the Whole Screen" action:@selector(castScreen:)];
        [self add:m title:@"Use the TV as a Second Screen" action:@selector(castSecond:)];
        if (cast) [self add:m title:@"Cast a File…" action:@selector(castFile:)];
    }
    [m addItem:NSMenuItem.separatorItem];

    NSMenuItem *mute = [self add:m title:@"Mute the Cast Sound on This Mac" action:@selector(toggleMute:)];
    mute.state = [d boolForKey:kMute] ? NSControlStateValueOn : NSControlStateValueOff;
    NSMenuItem *screen = [self add:m title:@"Keep This Mac's Screen On" action:@selector(toggleScreen:)];
    screen.state = [d boolForKey:kScreenOn] ? NSControlStateValueOn : NSControlStateValueOff;
    NSMenuItem *q = [self add:m title:@"Quality" action:nil];
    q.submenu = [NSMenu new];
    NSArray *names = cast ? @[ @"Film (1080p, 30 fps, 0.4 s behind)", @"Smooth (1080p, 30 fps, 0.2 s behind)", @"Light (720p, 30 fps, 0.1 s behind)" ]
                          : @[ @"Film (1080p, 60 fps)", @"Smooth (1080p, 30 fps)", @"Light (720p, 30 fps)" ];
    for (NSInteger i = 0; i < 3; i++) {
        NSMenuItem *x = [self add:q.submenu title:names[(NSUInteger)i] action:@selector(setQuality:)];
        x.tag = i;
        x.state = [d integerForKey:kQuality] == i ? NSControlStateValueOn : NSControlStateValueOff;
    }
    if (!cast) {
        NSMenuItem *tv = [self add:m title:@"Tab Cast TV" action:nil];
        tv.submenu = [NSMenu new];
        [self add:tv.submenu title:@"Pair Again" action:@selector(forgetPairing:)];
        [self add:tv.submenu title:@"Save the TV's Log to Downloads" action:@selector(tvReport:)];
    }
    [m addItem:NSMenuItem.separatorItem];
    NSMenuItem *check = [self add:m title:@"Check This Mac for Casting…" action:@selector(checkMac:)];
    check.enabled = !_engine.casting && !_file; // the test uses the video encoder
    [self add:m title:@"Check for Updates…" action:@selector(checkForUpdates:)].enabled = !_updating;
    [self add:m title:@"Quit Tab Cast" action:@selector(quit:)];
}

- (NSString *)shorten:(NSString *)s { return s.length > 60 ? [[s substringToIndex:59] stringByAppendingString:@"…"] : s; }

- (NSMenu *)windowMenu:(SEL)action excludingDisplay:(CGDirectDisplayID)display {
    NSMenu *sub = [NSMenu new];
    NSString *why = nil;
    _windows = [TCEngine castableWindowsError:&why] ?: @[];
    if (!_windows.count) { [self note:sub text:why ?: @"No windows"]; return sub; }
    CGRect tv = display ? CGDisplayBounds(display) : CGRectNull;
    for (SCWindow *w in _windows) {
        if (display && CGRectContainsPoint(tv, CGPointMake(CGRectGetMidX(w.frame), CGRectGetMidY(w.frame)))) continue;
        NSString *t = w.title.length ? [NSString stringWithFormat:@"%@ — %@", w.owningApplication.applicationName, [self shorten:w.title]]
                                     : w.owningApplication.applicationName;
        NSMenuItem *i = [self add:sub title:t action:action];
        i.representedObject = w;
        NSRunningApplication *app = [NSRunningApplication runningApplicationWithProcessIdentifier:w.owningApplication.processID];
        NSImage *icon = [app.icon copy];
        icon.size = NSMakeSize(16, 16);
        i.image = icon;
    }
    return sub;
}

// ---------------------------------------------------------------------------- the TV link

- (void)alert:(NSString *)title text:(NSString *)text {
    [NSApp activateIgnoringOtherApps:YES];
    NSAlert *a = [NSAlert new];
    a.messageText = title;
    a.informativeText = text ?: @"";
    [a runModal];
}

- (NSString *)ask:(NSString *)title text:(NSString *)text value:(NSString *)value {
    [NSApp activateIgnoringOtherApps:YES];
    NSAlert *a = [NSAlert new];
    a.messageText = title;
    a.informativeText = text;
    [a addButtonWithTitle:@"OK"];
    [a addButtonWithTitle:@"Cancel"];
    NSTextField *f = [[NSTextField alloc] initWithFrame:NSMakeRect(0, 0, 240, 24)];
    f.stringValue = value ?: @"";
    a.accessoryView = f;
    a.window.initialFirstResponder = f;
    if ([a runModal] != NSAlertFirstButtonReturn) return nil;
    return [f.stringValue stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
}

static void onLinkMessage(int type, int flags, const uint8_t *p, uint32_t len, void *ctx) {
    (void)flags;
    TCApp *app = (__bridge TCApp *)ctx;
    if (type == TC_KEYFRAME) [app->_engine keyFrameWanted];
    else if (type == TC_REPORT) {
        NSData *d = [NSData dataWithBytes:p length:len];
        dispatch_async(dispatch_get_main_queue(), ^{ [app saveReport:d]; });
    }
}

/** A paired link to the TV, or nil after telling the user why. Pairs with the TV's code when needed. */
- (TcLink *)connect {
    if (_link && tc_alive(_link)) return _link;
    if (_link) { tc_close(_link); _link = NULL; }
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    NSString *host = [d stringForKey:kHost];
    if (!host) { [self chooseTv:nil]; host = [d stringForKey:kHost]; if (!host) return NULL; }
    NSString *name = [NSHost currentHost].localizedName ?: @"Mac";
    NSString *app = [NSString stringWithFormat:@"Tab Cast for Mac %@", NSBundle.mainBundle.infoDictionary[@"CFBundleShortVersionString"]];
    char err[300];
    TcLink *l = tc_connect(host.UTF8String, TC_PORT, name.UTF8String, app.UTF8String, TCTokenFor(host).UTF8String, 4000, err, sizeof err);
    if (!l) { [self alert:@"Can't reach the TV" text:[NSString stringWithFormat:@"%s.", err]]; return NULL; }
    const char *tvName = tc_hello(l, "name");
    if (tvName) [d setObject:[NSString stringWithUTF8String:tvName] forKey:kTvName];
    const char *paired = tc_hello(l, "paired");
    if (!paired || strcmp(paired, "true")) {
        // The TV shows a code; keep the link alive (the TV closes a silent one after 10 s) while it is typed.
        __block BOOL typing = YES;
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            while (typing) {
                uint8_t b[8]; uint64_t t = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
                for (int i = 0; i < 8; i++) b[i] = (uint8_t)(t >> (56 - 8 * i));
                tc_send(l, TC_PING, 0, 0, b, 8);
                [NSThread sleepForTimeInterval:2];
            }
        });
        NSString *code = [self ask:@"Pair with the TV"
                              text:@"Type the 6-digit code the TV shows. No code on the TV? Press \"Pair a device\" on Tab Cast TV's start screen."
                             value:@""];
        char tok[200];
        BOOL ok = code.length && tc_pair(l, code.UTF8String, name.UTF8String, 10000, tok, sizeof tok, err, sizeof err);
        typing = NO;
        if (!ok) { tc_close(l); if (code.length) [self alert:@"Not paired" text:[NSString stringWithFormat:@"%s.", err]]; return NULL; }
        TCSetToken(host, [NSString stringWithUTF8String:tok]);
    }
    tc_start_reader(l, onLinkMessage, (__bridge void *)self);
    _link = l;
    return l;
}

- (void)closeLink { if (_link) { tc_close(_link); _link = NULL; } }

// ---------------------------------------------------------------------------- actions

- (void)sendTab:(NSMenuItem *)i {
    NSDictionary *tab = i.representedObject;
    if (tab) [self sendLink:tab[@"url"] title:tab[@"title"]];
}

- (void)sendALink:(id)s {
    (void)s;
    NSString *clip = [NSPasteboard.generalPasteboard stringForType:NSPasteboardTypeString];
    clip = [clip stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    BOOL isLink = [clip hasPrefix:@"https://"] || [clip hasPrefix:@"http://"];
    NSString *t = [self ask:@"Send a Link to the TV"
                       text:[self onCast] ? @"A web page with a video (yt-dlp finds it and this Mac converts it for the Chromecast), or a video's own address."
                                          : @"A web page for the TV to open."
                      value:isLink && clip.length < 4000 ? clip : @""];
    t = [t stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (t.length) [self sendLink:t title:nil];
}

/** The Services menu's "Send to the TV with Tab Cast" (a selected link or address). */
- (void)sendLinkService:(NSPasteboard *)pb userData:(NSString *)data error:(NSString **)error {
    (void)data;
    NSURL *u = [NSURL URLFromPasteboard:pb];
    NSString *t = u.absoluteString ?: [[pb stringForType:NSPasteboardTypeString] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (!([t hasPrefix:@"https://"] || [t hasPrefix:@"http://"])) { if (error) *error = @"Not a web address"; return; }
    if (![self haveTv]) { [self alert:@"No TV yet" text:@"Choose the TV in Tab Cast's menu first."]; return; }
    [self sendLink:t title:nil];
}

- (void)sendLink:(NSString *)url title:(NSString *)title {
    if ([self onCast]) { [self sendWeb:url]; return; }
    if (_engine.casting) [self stopCast:nil];
    TcLink *l = [self connect];
    if (!l) return;
    title = title.length ? title : url;
    NSString *kv = [NSString stringWithFormat:@"url=%@\ntitle=%@", [url stringByReplacingOccurrencesOfString:@"\n" withString:@""],
                    [title stringByReplacingOccurrencesOfString:@"\n" withString:@" "]];
    tc_send_kv(l, 10 /* OPEN */, kv.UTF8String);
    _status = [NSString stringWithFormat:@"Sent to the TV: %@ (pause it on the Mac)", [self shorten:title]];
    // Give the TV back to the tablet: the page plays on without this link.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{ if (!self->_engine.casting) [self closeLink]; });
}

/** A session with the chosen Chromecast, or nil after telling the user why. Finds it again when its address changed. */
- (TCCastLink *)connectCast {
    if (_cast) return _cast;
    TCCastDevice *c = [self savedCast];
    NSString *err = nil;
    TCCastLink *l = c.ip.length ? [TCCastLink open:c error:&err] : nil;
    if (!l) {
        TCCastDevice *found = [_finder find:c.ident seconds:3];
        if (found) { [self saveCast:found]; l = [TCCastLink open:found error:&err]; }
        else err = [NSString stringWithFormat:@"%@ isn't on this Wi-Fi now. Is it plugged in, and is this Mac on the same Wi-Fi?", c.name];
    }
    if (!l) { [self alert:@"Can't reach the Chromecast" text:err]; return nil; }
    __weak TCApp *weak = self;
    l.onLost = ^(NSString *why) { [weak castLost:why]; };
    l.onMedia = ^(TCMediaNow now) { [weak mediaChanged:now]; };
    _cast = l;
    return l;
}

/** The Default Media Receiver's state changed: the film ended, or it couldn't play it. */
- (void)mediaChanged:(TCMediaNow)now {
    [self nowPlayingUpdate];
    if (!_file || strcmp(now.state, "IDLE")) return;
    NSString *title = _file.title;
    // FINISHED long before the end: the Chromecast gave up fetching the film (macOS's firewall question unanswered, or
    // the Mac unreachable from the TV's network).
    BOOL early = !_file.live && (now.duration <= 0 || now.position < now.duration - 10);
    NSString *failed = _file.conversionFailure;
    if (failed && (!strcmp(now.idle, "FINISHED") || !strcmp(now.idle, "ERROR")))
        [self fileEnded:nil alert:[NSString stringWithFormat:@"Converting \"%@\" failed: %@", title, failed]];
    else if (!strcmp(now.idle, "FINISHED") && early && _file.web)
        [self fileEnded:nil alert:[NSString stringWithFormat:@"The Chromecast stopped \"%@\" at %@: this Mac couldn't keep the video coming "
                                                              @"(the site stopped sending it, or the Mac is too far from the Wi-Fi).", title, TCClock(now.position)]];
    else if (!strcmp(now.idle, "FINISHED") && early)
        [self fileEnded:nil alert:[NSString stringWithFormat:@"The Chromecast stopped \"%@\" at %@: it couldn't fetch the film from this Mac. "
                                                              @"If macOS asked whether Tab Cast may accept incoming connections, allow it, then try again.",
                                                              title, TCClock(now.position)]];
    else if (!strcmp(now.idle, "FINISHED")) [self fileEnded:[NSString stringWithFormat:@"Finished: %@", [self shorten:title]] alert:nil];
    else if (!strcmp(now.idle, "ERROR"))
        [self fileEnded:nil alert:_file.conversionFailure
                                      ? [NSString stringWithFormat:@"Converting \"%@\" failed: %@", title, _file.conversionFailure]
                                      : [NSString stringWithFormat:@"The Chromecast couldn't play \"%@\". It plays MP4 files with H.264 "
                                                                   @"video and AAC or MP3 sound, and WebM with VP8.", title]];
    else if (!strcmp(now.idle, "CANCELLED")) [self fileEnded:@"Stopped on the TV" alert:nil];
}

- (void)fileEnded:(NSString *)status alert:(NSString *)text {
    [_file stop];
    _file = nil;
    [self castEnded:status];
    if (text) [self alert:@"Can't play the file" text:text];
}

- (void)closeCast { if (_cast) { [_cast close]; _cast = nil; } }

/** The Chromecast session ended by itself (another device took it over, or it went away). */
- (void)castLost:(NSString *)why {
    if (_engine.casting) [_engine stop];
    if (_file) { [_file abandon]; _file = nil; }
    [self castEnded:why];
}

- (void)startCast:(TCMode)mode window:(SCWindow *)w {
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    NSString *err = nil;
    if ([self onCast]) {
        TCCastLink *c = [self connectCast];
        if (!c) return;
        if (![_engine startOnCast:c mode:mode window:w quality:(TCQuality)[d integerForKey:kQuality] muteMac:[d boolForKey:kMute] error:&err]) {
            [self closeCast];
            [self alert:@"Can't cast" text:err];
            return;
        }
    } else {
        TcLink *l = [self connect];
        if (!l) return;
        const char *codecs = tc_hello(l, "codecs");
        if (![_engine startOn:l tvCodecs:codecs ? @(codecs) : @"" mode:mode window:w quality:(TCQuality)[d integerForKey:kQuality]
                      muteMac:[d boolForKey:kMute] error:&err]) {
            [self closeLink];
            [self alert:@"Can't cast" text:err];
            return;
        }
    }
    _status = nil;
    TCStayAwake(YES, [d boolForKey:kScreenOn]);
    [self setIcon:YES];
    if (mode == TCModeSecondScreen)
        [self alert:@"The TV is now a second screen"
               text:@"Use \"Move a Window to the TV\" in this menu to put a game or a video on it (or drag a window off the right edge of the screen). Your Mac's screen stays free."];
}

- (void)castWindow:(NSMenuItem *)i { [self startCast:TCModeWindow window:i.representedObject]; }
- (void)castScreen:(id)s { (void)s; [self startCast:TCModeScreen window:nil]; }
- (void)castSecond:(id)s { (void)s; [self startCast:TCModeSecondScreen window:nil]; }

- (void)castFile:(id)s {
    (void)s;
    [NSApp activateIgnoringOtherApps:YES];
    NSOpenPanel *p = [NSOpenPanel openPanel];
    p.message = @"Choose a film or a song to play on the Chromecast. Subtitle files next to it (same name) come along.";
    p.prompt = @"Play on the TV";
    if ([p runModal] != NSModalResponseOK || !p.URL) return;
    [self playFile:p.URL];
}

/** A web page's video on the Chromecast: yt-dlp finds it, the Mac converts it live. */
- (void)sendWeb:(NSString *)link {
    if (_resolving) return;
    _resolving = YES;
    _status = nil;
    __weak TCApp *weak = self;
    [TCWebVideo resolve:link done:^(TCWebVideo *v, NSString *why) {
        TCApp *me = weak;
        if (!me) return;
        me->_resolving = NO;
        if (!v) { [me alert:@"Can't send the link" text:why]; return; }
        if (me->_engine.casting || me->_file) [me stopCast:nil];
        TCCastLink *c = [me connectCast];
        if (!c) return;
        NSString *err = nil;
        TCFileCast *f = [TCFileCast playWeb:v on:c error:&err];
        if (!f) { [me closeCast]; [me alert:@"Can't play the video" text:err]; return; }
        me->_file = f;
        me->_status = nil;
        TCStayAwake(YES, NO); // the Mac converts it: it must not sleep, its screen may
        [me setIcon:YES];
        [me nowPlayingStart];
    }];
}

- (void)playFile:(NSURL *)url {
    if (_engine.casting || _file) [self stopCast:nil];
    TCCastLink *c = [self connectCast];
    if (!c) return;
    NSString *err = nil;
    NSURL *subs = TCSubtitlesNextTo(url).firstObject;
    TCFileCast *f = [TCFileCast play:url on:c subtitles:subs error:&err];
    if (!f) { [self closeCast]; [self alert:@"Can't play the file" text:err]; return; }
    _file = f;
    _status = nil;
    TCStayAwake(YES, NO); // the Mac serves the film: it must not sleep, its screen may
    [self setIcon:YES];
    [self nowPlayingStart];
}

- (void)filePlayPause:(id)s { (void)s; [_file playPause]; }
- (void)fileBack:(id)s { (void)s; [_file skip:-10]; }
- (void)fileForward:(id)s { (void)s; [_file skip:30]; }

- (void)fileGoTo:(id)s {
    (void)s;
    NSString *t = [self ask:@"Go to" text:[NSString stringWithFormat:@"A time in the film (it is %@ long), like 1:05:30 or 42:10.", TCClock(_file.duration)] value:@""];
    if (!t.length || !_file) return;
    double sec = 0;
    for (NSString *part in [t componentsSeparatedByString:@":"]) sec = sec * 60 + part.doubleValue;
    [_file seekTo:sec];
}

- (void)fileSubtitles:(NSMenuItem *)i {
    NSString *err = nil;
    if (_file && ![_file useSubtitles:i.representedObject error:&err]) [self alert:@"Can't use the subtitles" text:err];
}

- (void)fileInnerSubtitles:(NSMenuItem *)i {
    if (!_file) return;
    _status = @"Getting the subtitles out of the film…";
    __weak TCApp *weak = self;
    [_file useInnerSubtitle:i.representedObject done:^(NSString *error) {
        TCApp *me = weak;
        if (!me) return;
        me->_status = nil;
        if (error) [me alert:@"Can't use the subtitles" text:error];
    }];
}

- (void)fileChooseSubtitles:(id)s {
    (void)s;
    [NSApp activateIgnoringOtherApps:YES];
    NSOpenPanel *p = [NSOpenPanel openPanel];
    p.message = @"Choose a subtitle file (SubRip, WebVTT, SSA/ASS, MicroDVD, SubViewer, SAMI, MPL2 or TTML).";
    p.directoryURL = _file.file.URLByDeletingLastPathComponent;
    if ([p runModal] != NSModalResponseOK || !p.URL || !_file) return;
    NSString *err = nil;
    if (![_file useSubtitles:p.URL error:&err]) [self alert:@"Can't use the subtitles" text:err];
}

- (void)moveWindow:(NSMenuItem *)i {
    SCWindow *w = i.representedObject;
    NSString *why = nil;
    if (!TCMoveWindowToDisplay(w.owningApplication.processID, w.title, _engine.tvDisplay, &why)) [self alert:@"Can't move the window" text:why];
}

- (void)stopCast:(id)s {
    (void)s;
    [self nowPlayingStop];
    if (_file) { [_file stop]; _file = nil; }
    [_engine stop];
    [self closeLink];
    [self closeCast];
    TCStayAwake(NO, NO);
    [self setIcon:NO];
    _status = nil;
}

// ---------------------------------------------------------------------------- the TV's volume (Chromecast)

/** A slider for the Chromecast's own volume, and Mute. */
- (void)addVolume:(NSMenu *)m {
    if (!_cast) return;
    TCMediaNow n = _cast.mediaNow;
    NSView *v = [[NSView alloc] initWithFrame:NSMakeRect(0, 0, 250, 26)];
    NSTextField *label = [NSTextField labelWithString:@"TV volume"];
    label.frame = NSMakeRect(20, 4, 72, 18);
    label.font = [NSFont menuFontOfSize:0];
    NSSlider *sl = [NSSlider sliderWithValue:n.volume * 100 minValue:0 maxValue:100 target:self action:@selector(volumeSlid:)];
    sl.frame = NSMakeRect(94, 3, 140, 20);
    sl.continuous = NO;  // one request when let go
    [v addSubview:label];
    [v addSubview:sl];
    NSMenuItem *it = [NSMenuItem new];
    it.view = v;
    [m addItem:it];
    NSMenuItem *mute = [self add:m title:@"Mute the TV" action:@selector(tvMute:)];
    mute.state = n.muted ? NSControlStateValueOn : NSControlStateValueOff;
}

- (void)volumeSlid:(NSSlider *)s { [_cast setVolume:s.doubleValue / 100]; if (_cast.mediaNow.muted) [_cast setMuted:NO]; }
- (void)tvMute:(id)s { (void)s; [_cast setMuted:!_cast.mediaNow.muted]; }

// ---------------------------------------------------------------------------- media keys (a film on the Chromecast)

- (void)nowPlayingStart {
    MPRemoteCommandCenter *c = MPRemoteCommandCenter.sharedCommandCenter;
    __weak TCApp *weak = self;
    [c.togglePlayPauseCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        (void)e; TCApp *me = weak; if (!me->_file) return MPRemoteCommandHandlerStatusNoActionableNowPlayingItem;
        [me->_file playPause]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    [c.playCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        (void)e; TCApp *me = weak; if (!me->_file) return MPRemoteCommandHandlerStatusNoActionableNowPlayingItem;
        if (me->_file.paused) [me->_file playPause]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    [c.pauseCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        (void)e; TCApp *me = weak; if (!me->_file) return MPRemoteCommandHandlerStatusNoActionableNowPlayingItem;
        if (!me->_file.paused) [me->_file playPause]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    c.skipForwardCommand.preferredIntervals = @[ @30 ];
    c.skipBackwardCommand.preferredIntervals = @[ @10 ];
    [c.skipForwardCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        (void)e; TCApp *me = weak; if (!me->_file || me->_file.live) return MPRemoteCommandHandlerStatusCommandFailed;
        [me->_file skip:30]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    [c.skipBackwardCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        (void)e; TCApp *me = weak; if (!me->_file || me->_file.live) return MPRemoteCommandHandlerStatusCommandFailed;
        [me->_file skip:-10]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    [c.changePlaybackPositionCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *e) {
        TCApp *me = weak; if (!me->_file || me->_file.live) return MPRemoteCommandHandlerStatusCommandFailed;
        [me->_file seekTo:((MPChangePlaybackPositionCommandEvent *)e).positionTime]; return MPRemoteCommandHandlerStatusSuccess;
    }];
    [self nowPlayingUpdate];
}

- (void)nowPlayingUpdate {
    if (!_file || !_cast) return;
    TCMediaNow n = _cast.mediaNow;
    BOOL playing = !strcmp(n.state, "PLAYING") || !strcmp(n.state, "BUFFERING") || !n.state[0];
    NSMutableDictionary *info = [@{ MPMediaItemPropertyTitle: _file.title ?: @"",
                                    MPMediaItemPropertyArtist: [NSString stringWithFormat:@"on %@", _cast.device.name ?: @"the TV"],
                                    MPNowPlayingInfoPropertyPlaybackRate: @(playing ? 1.0 : 0.0),
                                    MPNowPlayingInfoPropertyElapsedPlaybackTime: @(n.position) } mutableCopy];
    if (n.duration > 0 && !_file.live) info[MPMediaItemPropertyPlaybackDuration] = @(n.duration);
    if (_file.live) info[MPNowPlayingInfoPropertyIsLiveStream] = @YES;
    MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = info;
    MPNowPlayingInfoCenter.defaultCenter.playbackState = playing ? MPNowPlayingPlaybackStatePlaying : MPNowPlayingPlaybackStatePaused;
}

- (void)nowPlayingStop {
    MPRemoteCommandCenter *c = MPRemoteCommandCenter.sharedCommandCenter;
    for (MPRemoteCommand *x in @[ c.togglePlayPauseCommand, c.playCommand, c.pauseCommand, c.skipForwardCommand, c.skipBackwardCommand,
                                  c.changePlaybackPositionCommand ])
        [x removeTarget:nil];
    MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = nil;
    MPNowPlayingInfoCenter.defaultCenter.playbackState = MPNowPlayingPlaybackStateStopped;
}

- (void)castEnded:(NSString *)why {
    [self nowPlayingStop];
    [self closeLink];
    [self closeCast];
    TCStayAwake(NO, NO);
    [self setIcon:NO];
    _status = why;
}

- (void)toggleMute:(id)s { (void)s; NSUserDefaults *d = NSUserDefaults.standardUserDefaults; [d setBool:![d boolForKey:kMute] forKey:kMute]; }
- (void)toggleScreen:(id)s { (void)s; NSUserDefaults *d = NSUserDefaults.standardUserDefaults; [d setBool:![d boolForKey:kScreenOn] forKey:kScreenOn]; }
- (void)setQuality:(NSMenuItem *)i { [NSUserDefaults.standardUserDefaults setInteger:i.tag forKey:kQuality]; }

- (void)chooseTv:(id)s {
    (void)s;
    NSUserDefaults *d = NSUserDefaults.standardUserDefaults;
    NSString *host = [self ask:@"The TV's address" text:@"Open Tab Cast TV: its start screen shows the address to type here. "
                                                         @"This Mac must be on the same Wi-Fi as the TV." value:[d stringForKey:kHost]];
    if (!host.length) return;
    for (NSString *scheme in @[ @"http://", @"https://" ]) // typed as the TV shows the web remote
        if ([host.lowercaseString hasPrefix:scheme]) host = [host substringFromIndex:scheme.length];
    host = [[host componentsSeparatedByString:@"/"].firstObject componentsSeparatedByString:@":"].firstObject; // the web remote's port isn't the link's
    if (_engine.casting) [self stopCast:nil];
    [self closeLink];
    [d setObject:host forKey:kHost];
    [d removeObjectForKey:kTvName];
    [d setObject:@"tv" forKey:kTarget];
}

- (void)chooseTabCastTv:(id)s {
    (void)s;
    if ([self onCast] && (_engine.casting || _file)) [self stopCast:nil];
    [NSUserDefaults.standardUserDefaults setObject:@"tv" forKey:kTarget];
}

- (void)chooseCast:(NSMenuItem *)i {
    TCCastDevice *c = i.representedObject;
    if (!c) return;
    BOOL same = [self onCast] && [c.ident isEqualToString:[NSUserDefaults.standardUserDefaults stringForKey:kCastId]];
    if (!same && (_engine.casting || _file)) [self stopCast:nil];
    if (!same) [self closeCast];
    [self saveCast:c];
    [NSUserDefaults.standardUserDefaults setObject:@"cast" forKey:kTarget];
}

- (void)forgetPairing:(id)s {
    (void)s;
    NSString *host = [NSUserDefaults.standardUserDefaults stringForKey:kHost];
    if (host) TCForgetToken(host);
    [self stopCast:nil];
}

- (void)tvReport:(id)s {
    (void)s;
    TcLink *l = [self connect];
    if (!l) return;
    tc_send_kv(l, TC_CMD, "c=report\nv=Tab Cast for Mac");
}

- (void)saveReport:(NSData *)d {
    NSDateFormatter *f = [NSDateFormatter new];
    f.dateFormat = @"yyyy-MM-dd HH.mm.ss";
    NSString *path = [NSString stringWithFormat:@"%@/Downloads/Tab Cast TV log %@.txt", NSHomeDirectory(), [f stringFromDate:[NSDate date]]];
    [d writeToFile:path atomically:YES];
    [[NSWorkspace sharedWorkspace] activateFileViewerSelectingURLs:@[ [NSURL fileURLWithPath:path] ]];
    if (!_engine.casting) [self closeLink];
}

/** "Check This Mac": the report goes to Downloads (to send it on); the alert says the main points. */
- (void)checkMac:(id)s {
    (void)s;
    NSMutableArray *casts = [NSMutableArray array];
    for (TCCastDevice *c in _finder.devices) if (c.ip.length) [casts addObject:@{ @"model": c.model ?: @"Chromecast", @"ip": c.ip, @"port": @(c.port) }];
    NSString *r = TCCheckThisMac(casts);
    NSDateFormatter *f = [NSDateFormatter new];
    f.dateFormat = @"yyyy-MM-dd HH.mm.ss";
    NSString *path = [NSString stringWithFormat:@"%@/Downloads/Tab Cast Mac check %@.txt", NSHomeDirectory(), [f stringFromDate:[NSDate date]]];
    [r writeToFile:path atomically:YES encoding:NSUTF8StringEncoding error:NULL];
    NSMutableArray *main = [NSMutableArray array];
    for (NSString *line in [r componentsSeparatedByString:@"\n"]) {
        NSString *t = [line stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
        if ([t hasPrefix:@"ffmpeg "] || [t hasPrefix:@"yt-dlp "]) [main addObject:t];
        if ([t hasPrefix:@"Model:"] || [t hasPrefix:@"Best quality:"] || [t hasPrefix:@"Mac silent while casting:"] || [t hasPrefix:@"Available:"])
            [main addObject:[t hasPrefix:@"Available:"] ? [@"Second screen " stringByAppendingString:[t lowercaseString]] : t];
    }
    [self alert:@"This Mac's check is in Downloads"
           text:[[main componentsJoinedByString:@"\n"] stringByAppendingString:@"\n\nSend the file in Downloads (\"Tab Cast Mac check …\") if someone asked for it."]];
    [[NSWorkspace sharedWorkspace] activateFileViewerSelectingURLs:@[ [NSURL fileURLWithPath:path] ]];
}

// ---------------------------------------------------------------------------- updates (update.m)

- (void)checkForUpdates:(id)s {
    (void)s;
    [_updater checkNow:^(TCUpdate *u, NSString *e) {
        if (e) [self alert:@"Tab Cast couldn't check for updates" text:e];
        else if (u) [self offerUpdate:nil];
        else [self alert:@"Tab Cast is up to date"
                    text:[NSString stringWithFormat:@"Version %@ is the newest.", NSBundle.mainBundle.infoDictionary[@"CFBundleShortVersionString"]]];
    }];
}

/** The release text, short and without Markdown's stars and link targets, for the alert. */
- (NSString *)plainNotes:(NSString *)md {
    NSString *s = [md stringByReplacingOccurrencesOfString:@"**" withString:@""];
    s = [s stringByReplacingOccurrencesOfString:@"\\[([^\\]]*)\\]\\([^)]*\\)" withString:@"$1" options:NSRegularExpressionSearch range:NSMakeRange(0, s.length)];
    s = [s stringByReplacingOccurrencesOfString:@"`" withString:@""];
    s = [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    return s.length > 700 ? [[s substringToIndex:699] stringByAppendingString:@"…"] : s;
}

- (void)offerUpdate:(id)s {
    (void)s;
    TCUpdate *u = _updater.available;
    if (!u || _updating) return;
    NSString *why = [_updater whyCantInstall];
    [NSApp activateIgnoringOtherApps:YES];
    NSAlert *a = [NSAlert new];
    a.messageText = [NSString stringWithFormat:@"Tab Cast %@ is available", u.version];
    NSMutableString *t = [NSMutableString stringWithFormat:@"You have %@.", NSBundle.mainBundle.infoDictionary[@"CFBundleShortVersionString"]];
    if (u.notes.length) [t appendFormat:@"\n\n%@", [self plainNotes:u.notes]];
    if (why) [t appendFormat:@"\n\n%@", why];
    else if (_engine.casting || _file) [t appendString:@"\n\nInstalling stops what is casting now."];
    a.informativeText = t;
    if (!why) [a addButtonWithTitle:@"Install and Restart"];
    [a addButtonWithTitle:@"Release Page"];
    [a addButtonWithTitle:@"Later"];
    NSModalResponse r = [a runModal];
    if (!why && r == NSAlertFirstButtonReturn) [self installUpdate:u];
    else if (r == (why ? NSAlertFirstButtonReturn : NSAlertSecondButtonReturn) && u.page) [NSWorkspace.sharedWorkspace openURL:u.page];
}

- (void)installUpdate:(TCUpdate *)u {
    if (_updating) return;
    _updating = YES;
    [_updater install:u done:^(NSString *e) {
        self->_updating = NO;
        if (e) {
            NSLog(@"update failed: %@", e);
            [self alert:[NSString stringWithFormat:@"Tab Cast %@ was not installed", u.version] text:e];
            return;
        }
        NSLog(@"update: %@ in place, restarting", u.version);
        [self stopCast:nil];
        [self->_updater relaunchAfterExit];
        [NSApp terminate:nil];
    }];
}

- (void)quit:(id)s { (void)s; [self stopCast:nil]; [NSApp terminate:nil]; }

- (void)applicationWillTerminate:(NSNotification *)n { (void)n; if (_file) { [_file stop]; _file = nil; } [_engine stop]; [self closeLink]; [self closeCast]; TCStayAwake(NO, NO); }

@end

int main(int argc, const char **argv) {
    (void)argc; (void)argv;
    @autoreleasepool {
        NSApplication *app = [NSApplication sharedApplication];
        app.activationPolicy = NSApplicationActivationPolicyAccessory; // menu bar only, no Dock icon
        TCApp *d = [TCApp new];
        app.delegate = d;
        [app run];
    }
    return 0;
}
