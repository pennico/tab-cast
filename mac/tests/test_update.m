// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for the pure parts of the updater (src/update.m): version order, picking the release, SHA256SUMS lines.

#import "../src/update.h"
#include <stdio.h>

static int failures;
#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c); failures++; } } while (0)

static NSDictionary *asset(NSString *name, long size) {
    return @{ @"name": name, @"size": @(size),
              @"browser_download_url": [@"https://github.com/pennico/tab-cast/releases/download/x/" stringByAppendingString:name] };
}

static NSDictionary *release(NSString *tag, BOOL draft, BOOL pre, NSArray *assets) {
    return @{ @"tag_name": tag, @"draft": @(draft), @"prerelease": @(pre), @"body": [@"notes " stringByAppendingString:tag],
              @"html_url": [@"https://github.com/pennico/tab-cast/releases/tag/" stringByAppendingString:tag], @"assets": assets };
}

int main(void) {
    @autoreleasepool {
        CHECK(TCCompareVersions(@"0.7.0", @"0.7.1") == NSOrderedAscending);
        CHECK(TCCompareVersions(@"0.10.0", @"0.9.9") == NSOrderedDescending);
        CHECK(TCCompareVersions(@"0.7", @"0.7.0") == NSOrderedSame);
        CHECK(TCCompareVersions(@"1.0.0.1", @"1.0.0") == NSOrderedDescending);

        NSDictionary *sums = asset(@"SHA256SUMS", 89);
        NSArray *list = @[
            release(@"mac-v0.9.0", YES, NO, @[ asset(@"tab-cast-mac-0.9.0.zip", 400000), sums ]),   // draft
            release(@"mac-v0.8.1", NO, YES, @[ asset(@"tab-cast-mac-0.8.1.zip", 400000), sums ]),   // pre-release
            release(@"mac-v0.8.0", NO, NO, @[ asset(@"tab-cast-mac-0.8.0.zip", 400000) ]),          // no SHA256SUMS
            release(@"v0.7.2", NO, NO, @[ asset(@"tab-cast-0.7.2.apk", 9000000), sums ]),           // Android only
            release(@"mac-v0.7.1", NO, NO, @[ asset(@"INSTALL-mac.txt", 2900), asset(@"tab-cast-mac-0.7.1.zip", 404924), sums ]),
            release(@"v0.6.0", NO, NO, @[ asset(@"tab-cast-mac-0.6.0.zip", 380000), sums ]),
            release(@"mac-v0.7.10", NO, NO, @[ asset(@"tab-cast-mac-0.7.10.zip.sig", 10), sums ]),  // not the zip's name
        ];
        TCUpdate *u = TCPickUpdate(list, @"0.7.0");
        CHECK(u != nil);
        CHECK([u.version isEqualToString:@"0.7.1"]);
        CHECK([u.tag isEqualToString:@"mac-v0.7.1"]);
        CHECK([u.zipName isEqualToString:@"tab-cast-mac-0.7.1.zip"]);
        CHECK(u.zipSize == 404924);
        CHECK([u.sums.lastPathComponent isEqualToString:@"SHA256SUMS"]);
        CHECK([u.page.absoluteString hasSuffix:@"/mac-v0.7.1"]);
        CHECK(TCPickUpdate(list, @"0.7.1") == nil);
        CHECK(TCPickUpdate(list, @"0.8.0") == nil);
        CHECK([TCPickUpdate(list, @"0.5.0").version isEqualToString:@"0.7.1"]);

        // Not https, or not a list at all.
        NSDictionary *plain = @{ @"name": @"tab-cast-mac-0.9.9.zip", @"size": @1, @"browser_download_url": @"http://example.com/a.zip" };
        CHECK(TCPickUpdate(@[ release(@"mac-v0.9.9", NO, NO, @[ plain, sums ]) ], @"0.7.0") == nil);
        CHECK(TCPickUpdate(@{ @"message": @"API rate limit exceeded" }, @"0.7.0") == nil);
        CHECK(TCPickUpdate(@[ @"x", @1, [NSNull null] ], @"0.7.0") == nil);

        NSString *hex = @"06696f8935a51cc3349a6630a1808b01d8988375b99666ef1085119878886080";
        NSString *text = [NSString stringWithFormat:@"%@  tab-cast-0.7.1.apk\n%@  tab-cast-mac-0.7.1.zip\n", [hex stringByReplacingOccurrencesOfString:@"0" withString:@"1"], hex.uppercaseString];
        CHECK([TCSumFor(text, @"tab-cast-mac-0.7.1.zip") isEqualToString:hex]);
        CHECK([TCSumFor([hex stringByAppendingString:@" *tab-cast-mac-0.7.1.zip"], @"tab-cast-mac-0.7.1.zip") isEqualToString:hex]);
        CHECK(TCSumFor(text, @"tab-cast-mac-0.7.zip") == nil);
        CHECK(TCSumFor(@"abc  tab-cast-mac-0.7.1.zip", @"tab-cast-mac-0.7.1.zip") == nil);
        CHECK(TCSumFor([[hex substringToIndex:63] stringByAppendingString:@"g  tab-cast-mac-0.7.1.zip"], @"tab-cast-mac-0.7.1.zip") == nil);
    }
    if (failures) { fprintf(stderr, "test_update: %d failed\n", failures); return 1; }
    printf("test_update: all passed\n");
    return 0;
}
