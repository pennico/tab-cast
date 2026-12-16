// SPDX-License-Identifier: GPL-3.0-or-later
// Fuzz target for the parsers that read what the Chromecast sends: JSON, the CASTV2 envelope, Cast RTCP, Cast RTP,
// Range headers and subtitle files. Works as a libFuzzer target (LLVMFuzzerTestOneInput); with -DFUZZ_STANDALONE it
// has its own small mutation loop (Apple's clang has no libFuzzer runtime), run under ASan/UBSan by `make fuzz`.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "../cc_fileserve.h"
#include "../cc_json.h"
#include "../cc_proto.h"
#include "../cc_rtp.h"
#include "../cc_subs.h"

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size);

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 1) return 0;
    uint8_t which = data[0] % 6;
    data++;
    size--;
    switch (which) {
    case 0: {
        static cj_tok t[512];
        cj_doc d;
        if (cj_parse(&d, (const char *)data, size, t, 512) > 0) {
            char buf[64];
            double v;
            for (int i = 0; i < d.n; i++) {
                cj_str(&d, i, buf, sizeof buf);
                cj_num(&d, i, &v);
                cj_key(&d, i, "type");
                cj_at(&d, i, 1);
            }
            cj_path(&d, 0, "status.0.media.duration");
        }
        break;
    }
    case 1: {
        cc_msg m;
        if (cc_msg_decode(data, size, &m) == 0 && m.payload_len) {
            volatile uint8_t x = m.payload[m.payload_len - 1];
            (void)x;
        }
        break;
    }
    case 2: {
        static cs_rtcp_in in;
        uint32_t r = cs_rtcp_sender(data, size);
        cs_rtcp_parse(data, size, r, 1000, &in);
        break;
    }
    case 3: {
        cs_rtp h;
        cs_rtp_read(data, size, &h);
        break;
    }
    case 4: {
        char h[256];
        size_t n = size < sizeof h - 1 ? size : sizeof h - 1;
        memcpy(h, data, n);
        h[n] = 0;
        long long a, b;
        if (cc_parse_range(h, 1000000, &a, &b) == 1 && (a < 0 || b >= 1000000 || a > b)) abort();
        break;
    }
    case 5: {
        size_t n;
        static const char *names[] = {NULL, "a.srt", "a.vtt", "a.ass", "a.sub", "a.smi", "a.txt"};
        cc_subs_info info;
        char *v = cc_subs_convert(names[size % 7], (const char *)data, size, &n, &info);
        if (v && (strlen(v) != n || info.cues <= 0)) abort();
        free(v);
        break;
    }
    }
    return 0;
}

#ifdef FUZZ_STANDALONE
#define SEED(x) { x, sizeof(x) - 1 }
static const struct { const char *s; size_t n; } seeds[] = {
    SEED("\x00{\"type\":\"RECEIVER_STATUS\",\"status\":{\"applications\":[{\"appId\":\"CC1AD845\",\"transportId\":\"web-1\"}],"
    "\"volume\":{\"level\":0.4,\"muted\":false}},\"requestId\":3}"),
    SEED("\x00{\"type\":\"ANSWER\",\"seqNum\":5,\"result\":\"ok\",\"answer\":{\"udpPort\":2344,\"sendIndexes\":[0,1],"
    "\"ssrcs\":[1,2],\"constraints\":{\"video\":{\"maxDimensions\":{\"width\":1920,\"height\":1080}}}}}"),
    SEED("\x01\x08\x00\x12\x08sender-0\x1a\x0areceiver-0\x22\x05urn:x\x28\x00\x32\x0f{\"type\":\"PING\"}"),
    SEED("\x02\x81\xc9\x00\x07\x00\x00\x03\xe8\x00\x00\x03\xe8\x0c\x00\x00\x05\x00\x01\x00\x20\x00\x00\x00\x21\xaa\xbb\xcc"
    "\xdd\x00\x01\x00\x00\x8f\xce\x00\x05\x00\x00\x03\xe8\x00\x00\x03\xe8" "CAST\x0a\x01\x01\x90\x0c\x00\x03\x05"),
    SEED("\x03\x80\x60\x00\x01\x00\x00\x00\x02\x00\x00\x00\x03\xc1\x05\x00\x00\x00\x02\x05\x04\x02\x01\x90" "abc"),
    SEED("\x04" "bytes=100-200"),
    SEED("\x05" "1\r\n00:00:01,000 --> 00:00:02,000\r\nHi\r\n"),
    SEED("\x05" "WEBVTT\n\n00:01.000 --> 00:02.000\n<i>Hi</i> & <b>you</b>\n"),
    SEED("\x05" "[Script Info]\n[Events]\nFormat: Layer, Start, End, Style, Text\nDialogue: 0,0:00:01.00,0:00:02.00,D,{\\i1}a\\Nb\n"),
    SEED("\x05" "{1}{1}25\n{25}{75}Hello|world\n{100}{150}{y:i}Leaning\n"),
    SEED("\x05" "[10][30]One|/Two\n[40][]Three\n"),
    SEED("\x05" "00:00:01.00,00:00:03.50\nOne[br]Two\n\n0:00:04.000,0:00:05.000\nThree\n"),
    SEED("\x05" "<SAMI><BODY><SYNC Start=1000><P Class=E>A &amp; b<br>c<P Class=D>x\n<SYNC Start=3000><P Class=E>&#246;&nbsp;\n</BODY>"),
    SEED("\x05" "<tt xmlns=\"x\"><body><p begin=\"1s\">a</p></body></tt>"),
    SEED("\x05" "\xff\xfe" "0\x00:\x000\x000\x00:\x000\x001\x00 \x00-\x00-\x00>\x00 \x000\x00:\x000\x002\x00\n\x00x\x00"),
};

int main(int argc, char **argv) {
    int secs = argc > 1 ? atoi(argv[1]) : 60;
    srand((unsigned)time(NULL));
    uint8_t buf[4096];
    long runs = 0;
    time_t end = time(NULL) + secs;
    size_t nseeds = sizeof seeds / sizeof *seeds;
    while (time(NULL) < end) {
        for (int i = 0; i < 1000; i++, runs++) {
            size_t pick = (size_t)rand() % nseeds;
            const char *s = seeds[pick].s;
            size_t n = seeds[pick].n;
            if (n > sizeof buf) n = sizeof buf;
            memcpy(buf, s, n);
            int muts = 1 + rand() % 8;
            for (int m = 0; m < muts; m++) {
                int op = rand() % 4;
                size_t pos = n > 1 ? 1 + (size_t)rand() % (n - 1) : 1;
                if (op == 0 && n > 1) buf[pos] = (uint8_t)rand();
                else if (op == 1 && n > 2) n = pos;                                            // truncate
                else if (op == 2 && n + 1 < sizeof buf) { memmove(buf + pos + 1, buf + pos, n - pos); buf[pos] = (uint8_t)rand(); n++; }
                else if (op == 3 && n > 1) buf[pos] ^= (uint8_t)(1 << (rand() % 8));
            }
            LLVMFuzzerTestOneInput(buf, n);
        }
    }
    printf("fuzz: %ld runs in %d s, no crash\n", runs, secs);
    return 0;
}
#endif
