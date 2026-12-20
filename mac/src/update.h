// SPDX-License-Identifier: GPL-3.0-or-later
//
// Tab Cast for Mac: updates from the project's GitHub releases. A release carries the Mac app as
// tab-cast-mac-<version>.zip next to SHA256SUMS. The newest such zip in a published (not draft, not pre-release)
// release is the update. Before it replaces the running app, its checksum must match SHA256SUMS and the unzipped app
// must meet the running app's own code-signing requirement (same bundle id, same certificate). The second check keeps
// the Screen Recording and other permissions, because macOS ties them to that requirement. A copy signed ad hoc (built
// without the signing certificate) can't make that check: it only opens the release page.

#import <Foundation/Foundation.h>

@interface TCUpdate : NSObject
@property(nonatomic, copy) NSString *version;   // e.g. 0.7.1
@property(nonatomic, copy) NSString *tag;       // e.g. mac-v0.7.1
@property(nonatomic, copy) NSString *notes;     // the release text (Markdown), may be empty
@property(nonatomic) NSURL *page, *zip, *sums;
@property(nonatomic, copy) NSString *zipName;
@property(nonatomic) long long zipSize;
@end

/** Compares dotted version numbers (0.7.0 < 0.7.1 < 0.10.0; a missing part counts as 0). */
NSComparisonResult TCCompareVersions(NSString *a, NSString *b);

/** The newest Mac app newer than `current` in a GitHub releases list (the API's JSON array), or nil. */
TCUpdate *TCPickUpdate(id releases, NSString *current);

/** The SHA-256 (lower-case hex) that a SHA256SUMS text gives for `name`, or nil. */
NSString *TCSumFor(NSString *sums, NSString *name);

@interface TCUpdater : NSObject
/** Set by a check that found a newer version; nil otherwise. */
@property(nonatomic, readonly) TCUpdate *available;
/** Called on the main thread when `available` changes. */
@property(nonatomic, copy) void (^onChange)(void);

/** Checks once a day (first a minute after launch) unless the user default checkUpdates is NO. Main thread. */
- (void)startDailyChecks;
/** Checks now. done (main thread): the update or nil (this is the newest), or a plain reason it failed. */
- (void)checkNow:(void (^)(TCUpdate *update, NSString *error))done;
/** nil when this copy can replace itself, else why not (ad hoc signature, read-only folder, App Translocation). */
- (NSString *)whyCantInstall;
/** Downloads, checks and puts the new app in place of this one. done (main thread): nil = in place, the caller
 *  relaunches with -relaunch; else a plain reason, and the running app is untouched. */
- (void)install:(TCUpdate *)u done:(void (^)(NSString *error))done;
/** Opens this app again once this process has ended. Call, then terminate. */
- (void)relaunchAfterExit;
@end
