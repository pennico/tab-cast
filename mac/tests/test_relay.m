// SPDX-License-Identifier: GPL-3.0-or-later
// Tests of the link relay's rules: where a site's secret headers may go, cookies from yt-dlp, playlist rewriting.

#import "../src/relay.h"
#include <stdio.h>

static int checks, failed;
#define CHECK(x) do { checks++; if (!(x)) { failed++; fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #x); } } while (0)

int main(void) {
    @autoreleasepool {
        // Scope: a domain cookie covers the domain and its subdomains, nothing else; a host covers only itself.
        NSArray *scope = @[ @".video.example" ];
        CHECK(TCRelayInScope(@"video.example", @"https", scope, @"https"));
        CHECK(TCRelayInScope(@"cdn1.video.example", @"https", scope, @"https"));
        CHECK(TCRelayInScope(@"CDN1.Video.Example", @"https", scope, @"https"));
        CHECK(!TCRelayInScope(@"evilvideo.example", @"https", scope, @"https"));
        CHECK(!TCRelayInScope(@"video.example.evil", @"https", scope, @"https"));
        CHECK(!TCRelayInScope(@"other.example", @"https", scope, @"https"));
        CHECK(!TCRelayInScope(@"video.example", @"http", scope, @"https"));   // no downgrade to plain HTTP
        CHECK(TCRelayInScope(@"video.example", @"http", scope, @"http"));
        NSArray *host = @[ @"media.example" ];
        CHECK(TCRelayInScope(@"media.example", @"https", host, @"https"));
        CHECK(!TCRelayInScope(@"x.media.example", @"https", host, @"https"));
        CHECK(!TCRelayInScope(@"", @"https", host, @"https"));
        CHECK(!TCRelayInScope(@"example", @"https", @[ @"." ], @"https"));

        // yt-dlp's cookies string.
        NSURL *u = [NSURL URLWithString:@"https://cdn.video.example/v.mp4"];
        NSArray<NSHTTPCookie *> *c = TCRelayCookies(@"sid=abc=1; Domain=.video.example; Path=/; Secure; Expires=4102444800; lang=da; Path=/v", u);
        CHECK(c.count == 2);
        if (c.count == 2) {
            CHECK([c[0].name isEqualToString:@"sid"] && [c[0].value isEqualToString:@"abc=1"]);
            CHECK([c[0].domain isEqualToString:@".video.example"] && c[0].isSecure);
            CHECK([c[1].name isEqualToString:@"lang"] && [c[1].domain isEqualToString:@"cdn.video.example"] && [c[1].path isEqualToString:@"/v"]);
        }
        CHECK(TCRelayCookies(@"", u).count == 0);
        CHECK(TCRelayCookies(@"; ; Domain=x", u).count == 0);

        // Playlists: every reference (lines and URI="…"), relative to the playlist; variants marked as playlists.
        NSString *master = @"#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio/en.m3u8\"\n"
                           @"#EXT-X-STREAM-INF:BANDWIDTH=1\nhi/index.m3u8?t=1\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.example/k\"\n"
                           @"seg1.ts\r\nftp://x/y.ts\n";
        NSMutableArray *seen = [NSMutableArray array];
        NSString *out = TCRelayRewrite(master, [NSURL URLWithString:@"https://h.example/p/master.m3u8"], ^NSString *(NSURL *x, BOOL pl) {
            [seen addObject:[NSString stringWithFormat:@"%@%@", pl ? @"P " : @"", x.absoluteString]];
            return [NSString stringWithFormat:@"L%lu", (unsigned long)seen.count];
        });
        CHECK(seen.count == 4);
        if (seen.count == 4) {
            CHECK([seen[0] isEqualToString:@"P https://h.example/p/audio/en.m3u8"]);
            CHECK([seen[1] isEqualToString:@"P https://h.example/p/hi/index.m3u8?t=1"]);
            CHECK([seen[2] isEqualToString:@"https://keys.example/k"]);
            CHECK([seen[3] isEqualToString:@"https://h.example/p/seg1.ts"]);
        }
        CHECK([out containsString:@"URI=\"L1\""] && [out containsString:@"\nL2\n"] && [out containsString:@"URI=\"L3\""]);
        CHECK(![out containsString:@"ftp://"] && ![out containsString:@"h.example"]);
    }
    printf("relay tests: %d checks, %d failed\n", checks, failed);
    return failed != 0;
}
