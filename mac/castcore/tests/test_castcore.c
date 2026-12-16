// SPDX-License-Identifier: GPL-3.0-or-later
// Host tests for castcore's pure parts (built with address and undefined-behaviour sanitizers by `make test`).
#include <CommonCrypto/CommonCryptor.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "../cc_fileserve.h"
#include "../cc_json.h"
#include "../cc_proto.h"
#include "../cc_rtp.h"
#include "../cc_subs.h"

static int fails, checks;
#define CHECK(c)                                                              \
    do {                                                                      \
        checks++;                                                             \
        if (!(c)) { fails++; fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static void test_json(void) {
    cj_tok t[64];
    cj_doc d;
    const char *s = "{\"type\":\"RECEIVER_STATUS\",\"requestId\":12,\"status\":{\"volume\":{\"level\":0.5,"
                    "\"muted\":false},\"applications\":[{\"appId\":\"CC1AD845\",\"transportId\":\"web-5\","
                    "\"displayName\":\"Default Media Receiver\\u00e9\\n\"}]}}";
    CHECK(cj_parse(&d, s, strlen(s), t, 64) > 0);
    char buf[64];
    CHECK(cj_streq(&d, cj_key(&d, 0, "type"), "RECEIVER_STATUS"));
    long long id;
    CHECK(cj_int(&d, cj_key(&d, 0, "requestId"), &id) == 0 && id == 12);
    double v;
    CHECK(cj_num(&d, cj_path(&d, 0, "status.volume.level"), &v) == 0 && v == 0.5);
    int b = 1;
    CHECK(cj_bool(&d, cj_path(&d, 0, "status.volume.muted"), &b) == 0 && b == 0);
    CHECK(cj_str(&d, cj_path(&d, 0, "status.applications.0.transportId"), buf, sizeof buf) == 5 && !strcmp(buf, "web-5"));
    CHECK(cj_str(&d, cj_path(&d, 0, "status.applications.0.displayName"), buf, sizeof buf) > 0 &&
          !strcmp(buf, "Default Media Receiver\xc3\xa9\n"));
    CHECK(cj_path(&d, 0, "status.applications.1") < 0);
    CHECK(cj_path(&d, 0, "nope.x.y") < 0);
    CHECK(cj_str(&d, cj_path(&d, 0, "status.applications.0.transportId"), buf, 3) < 0);  // does not fit
    // surrogate pair
    const char *s2 = "[\"\\ud83d\\ude00\", 1e3, -0.5, true, null, {}, []]";
    CHECK(cj_parse(&d, s2, strlen(s2), t, 64) == 8);
    CHECK(cj_str(&d, cj_at(&d, 0, 0), buf, sizeof buf) == 4 && !memcmp(buf, "\xf0\x9f\x98\x80", 4));
    CHECK(cj_num(&d, cj_at(&d, 0, 1), &v) == 0 && v == 1000);
    CHECK(cj_count(&d, 0) == 7);
    // invalid
    const char *bad[] = { "", "{", "{\"a\"}", "{\"a\":}", "[1,]", "01", "\"\\x\"", "\"a", "[1 2]", "tru", "{\"a\":1}x",
                          "\"\x01\"", "-", "1.", "1e", "[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[1]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]" };
    for (size_t i = 0; i < sizeof bad / sizeof *bad; i++) CHECK(cj_parse(&d, bad[i], strlen(bad[i]), t, 64) < 0);
    // too few tokens
    CHECK(cj_parse(&d, "[1,2,3]", 7, t, 3) < 0);
    // writer
    char out[32];
    cj_out o;
    cj_out_init(&o, out, sizeof out);
    cj_qstr(&o, "a\"b\\c\n\x01");
    CHECK(!o.overflow && !strcmp(out, "\"a\\\"b\\\\c\\n\\u0001\""));
    cj_out_init(&o, out, 8);
    cj_raw(&o, "%s", "123456789");
    CHECK(o.overflow && out[0] == 0);
}

static void test_proto(void) {
    uint8_t buf[512];
    const char *json = "{\"type\":\"PING\"}";
    size_t n = cc_msg_encode(buf, sizeof buf, "sender-0", "receiver-0", "urn:x-cast:com.google.cast.tp.heartbeat",
                             json, strlen(json));
    CHECK(n > 4);
    uint32_t len = (uint32_t)buf[0] << 24 | buf[1] << 16 | buf[2] << 8 | buf[3];
    CHECK(len == n - 4);
    cc_msg m;
    CHECK(cc_msg_decode(buf + 4, len, &m) == 0);
    CHECK(!strcmp(m.src, "sender-0") && !strcmp(m.dst, "receiver-0"));
    CHECK(!strcmp(m.ns, "urn:x-cast:com.google.cast.tp.heartbeat"));
    CHECK(m.payload_len == strlen(json) && !memcmp(m.payload, json, m.payload_len) && !m.binary);
    // truncated / garbage
    // A cut at a field boundary can still be a valid (shorter) message; it must never point past the cut.
    for (size_t cut = 0; cut < len; cut++)
        if (cc_msg_decode(buf + 4, cut, &m) == 0) CHECK(m.payload_len == 0 || m.payload + m.payload_len <= buf + 4 + cut);
    uint8_t g[] = { 0x12, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F };  // field 2, huge length
    CHECK(cc_msg_decode(g, sizeof g, &m) < 0);
    uint8_t z[] = { 0x00 };  // field 0
    CHECK(cc_msg_decode(z, 1, &m) < 0);
    CHECK(cc_msg_encode(buf, 16, "s", "d", "n", json, strlen(json)) == 0);  // does not fit
}

static void test_rtp(void) {
    uint8_t pkt[1500], pl[100];
    for (int i = 0; i < 100; i++) pl[i] = (uint8_t)i;
    cs_rtp h = { .payload_type = 96, .marker = 1, .seq = 65535, .rtp_ts = 0x12345678, .ssrc = 77, .key = 1,
                 .frame_id = 200, .packet_id = 0, .max_packet_id = 3, .ref_frame_id = 200, .playout_delay_ms = 400 };
    size_t n = cs_rtp_write(pkt, sizeof pkt, &h, pl, 100);
    CHECK(n == 12 + 7 + 4 + 100);
    cs_rtp r;
    int off = cs_rtp_read(pkt, n, &r);
    CHECK(off == 23 && r.marker && r.payload_type == 96 && r.seq == 65535 && r.rtp_ts == 0x12345678 && r.ssrc == 77 &&
          r.key && r.frame_id == 200 && r.max_packet_id == 3 && r.ref_frame_id == 200 && r.playout_delay_ms == 400);
    CHECK(!memcmp(pkt + off, pl, 100));
    h.packet_id = 1;  // the extension only goes into packet 0
    CHECK(cs_rtp_write(pkt, sizeof pkt, &h, pl, 100) == 119);
    CHECK(cs_rtp_write(pkt, 50, &h, pl, 100) == 0);

    uint8_t sr[64];
    CHECK(cs_rtcp_sr(sr, sizeof sr, 5, 0x0102030405060708ULL, 9, 10, 11) == 28);
    CHECK(sr[0] == 0x80 && sr[1] == 200 && sr[3] == 6 && sr[11] == 4 && sr[15] == 8 && sr[19] == 9);

    CHECK(cs_expand_le(300, 0x2C) == 300);
    CHECK(cs_expand_le(300, 0x2D) == 45);
    CHECK(cs_expand_le(0, 0xFF) == -1);
    CHECK(cs_expand_gt(300, 0x2D) == 301);
    CHECK(cs_expand_gt(300, 0x2C) == 556);
    CHECK(cs_expand_gt(-1, 0x00) == 0);
}

static size_t put32(uint8_t *p, uint32_t v) { p[0] = v >> 24; p[1] = v >> 16; p[2] = v >> 8; p[3] = v; return 4; }

static void test_rtcp(void) {
    uint8_t b[256];
    size_t k = 0;
    // RR with one block about sender 1000
    b[k++] = 0x81; b[k++] = 201; b[k++] = 0; b[k++] = 7;
    k += put32(b + k, 2000);
    k += put32(b + k, 1000);
    b[k++] = 12; b[k++] = 0; b[k++] = 0; b[k++] = 5;
    k += put32(b + k, 0x10020);
    k += put32(b + k, 33);
    k += put32(b + k, 0xAABBCCDD);
    k += put32(b + k, 0x00010000);
    // Cast feedback: checkpoint 10, 2 loss fields, delay 400, then CST2
    size_t fb = k;
    b[k++] = 0x8F; b[k++] = 206; b[k++] = 0; b[k++] = 0;
    k += put32(b + k, 2000);
    k += put32(b + k, 1000);
    k += put32(b + k, 0x43415354);
    b[k++] = 10; b[k++] = 2; b[k++] = 0x01; b[k++] = 0x90;
    b[k++] = 12; b[k++] = 0; b[k++] = 3; b[k++] = 0x05;   // frame 12: packets 3, 4, 6
    b[k++] = 13; b[k++] = 0xFF; b[k++] = 0xFF; b[k++] = 0; // frame 13: all lost
    k += put32(b + k, 0x43535432);
    b[k++] = 1; b[k++] = 2; b[k++] = 0x03; b[k++] = 0x00;  // frames 12, 13 received
    b[fb + 3] = (uint8_t)((k - fb) / 4 - 1);
    // PLI
    b[k++] = 0x81; b[k++] = 206; b[k++] = 0; b[k++] = 2;
    k += put32(b + k, 2000);
    k += put32(b + k, 1000);
    // XR with RRTR
    b[k++] = 0x80; b[k++] = 207; b[k++] = 0; b[k++] = 4;
    k += put32(b + k, 2000);
    b[k++] = 4; b[k++] = 0; b[k++] = 0; b[k++] = 2;
    k += put32(b + k, 0x11111111);
    k += put32(b + k, 0x22222222);
    // receiver log: one frame, two events
    b[k++] = 0x82; b[k++] = 204; b[k++] = 0; b[k++] = 6;
    k += put32(b + k, 2000);
    k += put32(b + k, 0x43415354);
    k += put32(b + k, 9000);
    k += put32(b + k, 0x01000010);  // 2 events
    b[k++] = 0xFF; b[k++] = 0xF6; b[k++] = 0xC0; b[k++] = 0x05;  // render, -10 ms
    b[k++] = 0x00; b[k++] = 0x28; b[k++] = 0xC0; b[k++] = 0x06;  // render, +40 ms

    static cs_rtcp_in in;
    CHECK(cs_rtcp_sender(b, k) == 2000);
    CHECK(cs_rtcp_parse(b, k, 2000, 1000, &in) == 0);
    CHECK(!in.bad);
    CHECK(in.has_report && in.fraction_lost == 12 && in.cumulative_lost == 5 && in.lsr == 0xAABBCCDD && in.dlsr == 0x10000);
    CHECK(in.has_feedback && in.checkpoint == 10 && in.playout_delay_ms == 400);
    CHECK(in.n_nacks == 4);
    CHECK(in.nacks[0].frame == 12 && in.nacks[0].packet == 3);
    CHECK(in.nacks[1].packet == 4 && in.nacks[2].packet == 6);
    CHECK(in.nacks[3].frame == 13 && in.nacks[3].packet == CS_ALL_PACKETS_LOST);
    CHECK(in.n_acks == 2 && in.acks[0] == 12 && in.acks[1] == 13);
    CHECK(in.pli);
    CHECK(in.has_rrtr && in.rrtr_ntp == 0x1111111122222222ULL);
    CHECK(in.n_log == 2 && in.log[0].type == 12 && in.log[0].delay_ms == -10 && in.log[1].delay_ms == 40 &&
          in.log[0].rtp_ts == 9000);
    // the same packet for another stream: nothing applies
    CHECK(cs_rtcp_parse(b, k, 2001, 1000, &in) == 0 && !in.has_feedback && !in.pli && !in.has_report);
    // every truncation is rejected or partial, never read past the end
    for (size_t cut = 1; cut < k; cut++) cs_rtcp_parse(b, cut, 2000, 1000, &in);
    b[0] = 0xA1;  // padding bit
    CHECK(cs_rtcp_parse(b, k, 2000, 1000, &in) < 0);
}

static void test_range(void) {
    long long a, b;
    CHECK(cc_parse_range("bytes=0-", 1000, &a, &b) == 1 && a == 0 && b == 999);
    CHECK(cc_parse_range("bytes=100-199", 1000, &a, &b) == 1 && a == 100 && b == 199);
    CHECK(cc_parse_range("bytes=900-5000", 1000, &a, &b) == 1 && b == 999);
    CHECK(cc_parse_range("bytes=-100", 1000, &a, &b) == 1 && a == 900 && b == 999);
    CHECK(cc_parse_range("bytes=-5000", 1000, &a, &b) == 1 && a == 0);
    CHECK(cc_parse_range("bytes=1000-", 1000, &a, &b) == -1);
    CHECK(cc_parse_range("bytes=5-1", 1000, &a, &b) == 0);
    CHECK(cc_parse_range("bytes=0-1,5-6", 1000, &a, &b) == 0);
    CHECK(cc_parse_range("items=0-1", 1000, &a, &b) == 0);
    CHECK(cc_parse_range("", 1000, &a, &b) == 0);
    CHECK(cc_parse_range("bytes=x", 1000, &a, &b) == 0);
    CHECK(cc_fs_plain_name("seg00012.ts") && cc_fs_plain_name("index.m3u8") && cc_fs_plain_name("a-b_c.vtt"));
    CHECK(!cc_fs_plain_name("") && !cc_fs_plain_name(".hidden") && !cc_fs_plain_name("..") && !cc_fs_plain_name("a/b"));
    CHECK(!cc_fs_plain_name("../etc") && !cc_fs_plain_name("a%2fb") && !cc_fs_plain_name("a b") && !cc_fs_plain_name(NULL));
}

// Converts and checks the whole result (and the source/charset/cue count when given).
static void subs_is(int line, const char *name, const char *in, size_t len, const char *want, const char *source,
                    const char *charset, int cues) {
    size_t n = 0;
    cc_subs_info info;
    char *v = cc_subs_convert(name, in, len, &n, &info);
    checks++;
    int ok = v && strlen(v) == n && (!want || !strcmp(v, want)) && (!source || !strcmp(info.source, source)) &&
             (!charset || !strcmp(info.charset, charset)) && (cues < 0 || info.cues == cues);
    if (!ok) {
        fails++;
        fprintf(stderr, "%s:%d: subtitles: got %s [%s, %s, %d]\n", __FILE__, line, v ? v : "(null)", info.source,
                info.charset ? info.charset : "-", info.cues);
    }
    free(v);
}
#define SUBS(name, text, want, source, charset, cues) subs_is(__LINE__, name, text, strlen(text), want, source, charset, cues)

static void test_subs(void) {
    // the tablet's SubtitlesTest, with WebVTT out
    const char *srt = "1\r\n00:00:01,000 --> 00:00:03,000\r\nHvad s\xC3\xA5, S\xC3\xB8ren? \xC3\x86rlig talt\xE2\x80\xA6\r\n\r\n"
                      "2\r\n00:00:04,000 --> 00:00:05,500\r\n\xC3\x87" "a va, gar\xC3\xA7on?\r\n";
    const char *srt_vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHvad s\xC3\xA5, S\xC3\xB8ren? \xC3\x86rlig talt\xE2\x80\xA6\n\n"
                          "00:00:04.000 --> 00:00:05.500\n\xC3\x87" "a va, gar\xC3\xA7on?\n";
    SUBS("Film.srt", srt, srt_vtt, "SubRip", "UTF-8", 2);
    char bom[512];
    snprintf(bom, sizeof bom, "\xEF\xBB\xBF%s", srt);
    SUBS("Film.srt", bom, srt_vtt, "SubRip", "UTF-8", 2);
    // Windows-1252 (and Latin-1): the same text in one byte per letter
    const char *w1252 = "1\r\n00:00:01,000 --> 00:00:03,000\r\nHvad s\xE5, S\xF8ren? \xC6rlig talt\x85\r\n\r\n"
                        "2\r\n00:00:04,000 --> 00:00:05,500\r\n\xC7" "a va, gar\xE7on?\r\n";
    SUBS("Film.da.srt", w1252, srt_vtt, "SubRip", "Windows-1252", 2);
    // UTF-16 with a BOM, both byte orders (and a character outside the BMP)
    {
        const char *t = "00:00:01,000 --> 00:00:02,000\nS\xC3\xB8ren \xF0\x9F\x98\x80\n";
        unsigned char le[256], be[256];
        size_t k = 2;
        le[0] = 0xFF; le[1] = 0xFE; be[0] = 0xFE; be[1] = 0xFF;
        for (const unsigned char *p = (const unsigned char *)t; *p;) {
            unsigned cp, extra = *p < 0x80 ? 0 : *p < 0xE0 ? 1 : *p < 0xF0 ? 2 : 3;
            cp = extra == 0 ? *p : extra == 1 ? *p & 0x1F : extra == 2 ? *p & 0x0F : *p & 0x07;
            for (unsigned j = 1; j <= extra; j++) cp = cp << 6 | (p[j] & 0x3F);
            p += extra + 1;
            unsigned u[2], nu = 1;
            if (cp >= 0x10000) { u[0] = 0xD800 + ((cp - 0x10000) >> 10); u[1] = 0xDC00 + ((cp - 0x10000) & 0x3FF); nu = 2; }
            else u[0] = cp;
            for (unsigned j = 0; j < nu; j++) {
                le[k] = (unsigned char)u[j]; le[k + 1] = (unsigned char)(u[j] >> 8);
                be[k] = (unsigned char)(u[j] >> 8); be[k + 1] = (unsigned char)u[j];
                k += 2;
            }
        }
        const char *want = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nS\xC3\xB8ren \xF0\x9F\x98\x80\n";
        subs_is(__LINE__, "x.srt", (const char *)le, k, want, "SubRip", "UTF-16LE", 1);
        subs_is(__LINE__, "x.srt", (const char *)be, k, want, "SubRip", "UTF-16BE", 1);
        subs_is(__LINE__, "x.srt", (const char *)le, k - 1, NULL, "SubRip", "UTF-16LE", 1);  // an odd byte at the end
    }
    // the format comes from the content, then the name
    SUBS("a.txt", "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n", "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n", "WebVTT", NULL, 1);
    SUBS("a.vtt", "\n\nWEBVTT\n\n00:01.000 --> 00:02.000\nHi\n", "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n", "WebVTT", NULL, 1);
    SUBS("a.vtt", srt, srt_vtt, "SubRip", NULL, 2);
    SUBS("a.ass", "[Script Info]\nTitle: x\n\n[Events]\nFormat: Layer, Start, End, Style, Text\n"
                  "Dialogue: 0,0:00:01.00,0:00:02.00,Default,Hej, du\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHej, du\n", "SSA/ASS", NULL, 1);
    // not subtitles
    size_t n;
    CHECK(cc_subs_convert("a.srt", "", 0, &n, NULL) == NULL);
    CHECK(cc_subs_convert("a.srt", "just some text", 14, &n, NULL) == NULL);
    CHECK(cc_subs_to_vtt("just text", 9, &n) == NULL);
    // SubRip variants
    SUBS("a.srt", "1\n00:00:01.000 --> 00:00:03.000\nDot\n\n2\n00:00:04.5 --> 00:00:05.25\nTwo\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nDot\n\n00:00:04.500 --> 00:00:05.250\nTwo\n", NULL, NULL, 2);
    SUBS("a.srt", "00:00:01,000 --> 00:00:03,000\nNo index\n\n00:00:04,000 --> 00:00:05,000\nTwo\nlines\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nNo index\n\n00:00:04.000 --> 00:00:05.000\nTwo\nlines\n", NULL, NULL, 2);
    SUBS("a.srt", "7\n00:00:01,000 --> 00:00:02,000 X1:10 X2:20\n42\n", "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n42\n", NULL, NULL, 1);
    SUBS("a.srt", "5\r\n0:00:01.5 --> 0:00:02.75\r\nOne\r\n\r\n00:00:03,000 --> 00:00:04,000\r\nTwo\r\n\r\n"
                  "9\r\n01:05.000 --> 01:06.000\r\nThree\r\n",
         "WEBVTT\n\n00:00:01.500 --> 00:00:02.750\nOne\n\n00:00:03.000 --> 00:00:04.000\nTwo\n\n"
         "00:01:05.000 --> 00:01:06.000\nThree\n", NULL, NULL, 3);
    // cue text made safe for WebVTT: i/b/u kept, <font> dropped, '<' and '&' escaped, "-->" broken, sorted by start
    SUBS("a.srt", "2\n00:00:05,000 --> 00:00:06,000\n<font color=\"red\">Red</font> <I>it</I> & a < b --> c\n\n"
                  "1\n00:00:01,000 --> 00:00:02,000\nFirst\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nFirst\n\n00:00:05.000 --> 00:00:06.000\nRed <i>it</i> &amp; a &lt; b -> c\n",
         NULL, NULL, 2);
    // MicroDVD
    SUBS("Film.sub", "{1}{1}25\n{25}{75}Hello|world\n{100}{150}{y:i}Leaning\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello\nworld\n\n00:00:04.000 --> 00:00:06.000\n<i>Leaning</i>\n",
         "MicroDVD, 25 fps", NULL, 2);
    SUBS("Film.sub", "{0}{24}One\n", "WEBVTT\n\n00:00:00.000 --> 00:00:01.001\nOne\n", "MicroDVD, 23.976 fps", NULL, 1);
    // SubViewer and SBV
    SUBS("a.sub", "[INFORMATION]\n[TITLE]x\n[END INFORMATION]\n[SUBTITLE]\n00:00:01.00,00:00:03.50\nOne[br]Two\n\n"
                  "00:00:04.00,00:00:05.00\nThree\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.500\nOne\nTwo\n\n00:00:04.000 --> 00:00:05.000\nThree\n", "SubViewer", NULL, 2);
    SUBS("a.sbv", "0:00:01.000,0:00:02.500\nHi there\n\n0:00:03.000,0:00:04.000\nBye\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHi there\n\n00:00:03.000 --> 00:00:04.000\nBye\n", "SBV", NULL, 2);
    // SAMI: the first language only; an empty block clears
    SUBS("a.smi",
         "<SAMI><HEAD><STYLE>.ENCC {Name: English;} .DACC {Name: Dansk;}</STYLE></HEAD><BODY>\n"
         "<SYNC Start=1000><P Class=ENCC>Hello &amp; welcome<br>to the film\n<P Class=DACC>Hej og velkommen\n"
         "<SYNC Start=3000><P Class=ENCC>&nbsp;\n<SYNC Start=4000><P Class=ENCC><i>S\xC3\xB8ren</i> says hi\n</BODY></SAMI>",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello &amp; welcome\nto the film\n\n"
         "00:00:04.000 --> 00:00:08.000\n<i>S\xC3\xB8ren</i> says hi\n", "SAMI", NULL, 2);
    // MPL2
    SUBS("a.txt", "[10][30]One|/Two\n[40][]Three\n",
         "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nOne\n<i>Two</i>\n\n00:00:04.000 --> 00:00:07.000\nThree\n", "MPL2", NULL, 2);
    // TTML as it is
    {
        const char *ttml = "<?xml version=\"1.0\"?>\n<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>"
                           "<p begin=\"00:00:01.000\" end=\"00:00:02.000\">One</p><p begin=\"00:00:03.000\" "
                           "end=\"00:00:04.000\">Two</p></div></body></tt>\n";
        size_t tn;
        cc_subs_info info;
        char *v = cc_subs_convert("a.dfxp", ttml, strlen(ttml), &tn, &info);
        CHECK(v && !strcmp(v, ttml) && !strcmp(info.mime, "application/ttml+xml") && info.cues == 2);
        free(v);
        CHECK(cc_subs_to_vtt(ttml, strlen(ttml), &tn) == NULL);
    }
    // SSA: override tags, \N, italics, drawings skipped, the default v4+ field order without a Format line
    SUBS("a.ass", "[Script Info]\n[Events]\n"
                  "Dialogue: 0,0:00:02.50,0:00:04.00,Default,,0,0,0,,{\\an8}Top\\Nline, with comma\n"
                  "Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,{\\i1}Slanted{\\i0} plain\n"
                  "Dialogue: 0,0:00:07.00,0:00:08.00,Default,,0,0,0,,{\\p1}m 0 0 l 100 0\n",
         "WEBVTT\n\n00:00:02.500 --> 00:00:04.000\nTop\nline, with comma\n\n00:00:05.000 --> 00:00:06.000\n<i>Slanted</i> plain\n",
         "SSA/ASS", NULL, 2);
    // picture subtitles are no text files
    const char *idx = "# VobSub index file, v7 (do not modify this line!)\nsize: 720x576\n";
    CHECK(cc_subs_convert("a.idx", idx, strlen(idx), &n, NULL) == NULL);
    unsigned char vob[2048];
    for (int i = 0; i < 2048; i++) vob[i] = (unsigned char)(0xBA + i);
    CHECK(cc_subs_convert("a.sub", (const char *)vob, sizeof vob, &n, NULL) == NULL);
    // big inputs stay linear: 4 MB of '<' (and of "<a") without '>' must not take long
    {
        size_t big = 4u << 20;
        char *x = malloc(big + 64);
        if (x) {
            memcpy(x, "00:00:01,000 --> 00:00:02,000\n", 30);
            for (size_t i = 30; i < big; i++) x[i] = (i & 1) ? '<' : 'a';
            clock_t t0 = clock();
            char *v = cc_subs_convert("a.srt", x, big, &n, NULL);
            free(v);
            memcpy(x, "<SAMI><BODY><SYNC Start=1><P Class=A>", 37);
            for (size_t i = 37; i < big; i++) x[i] = "<p "[i % 3];
            v = cc_subs_convert("a.smi", x, big, &n, NULL);
            free(v);
            CHECK((double)(clock() - t0) / CLOCKS_PER_SEC < 10);
            free(x);
        }
    }
}

// The Cast Streaming nonce: AES-CTR with IV = aesIvMask XOR (frame id, big-endian, in bytes 8..11).
static void test_crypto(void) {
    uint8_t key[16], iv[16], plain[40], out[40], ks[16], nonce[16];
    for (int i = 0; i < 16; i++) { key[i] = (uint8_t)i; iv[i] = (uint8_t)(0xF0 + i); }
    for (int i = 8; i < 16; i++) iv[i] = 0xFF;
    iv[8] ^= 1; iv[9] ^= 2; iv[10] ^= 3; iv[11] ^= 4;  // so the nonce's low 64 bits are all ones: block 1 must carry
    for (int i = 0; i < 40; i++) plain[i] = (uint8_t)(i * 7);
    uint32_t frame = 0x01020304;
    memcpy(nonce, iv, 16);
    nonce[8] ^= 1; nonce[9] ^= 2; nonce[10] ^= 3; nonce[11] ^= 4;
    size_t moved;
    CHECK(cs_frame_crypt(key, iv, frame, plain, 40, out) == 0);
    // block 0 by hand: E(key, nonce) XOR plain
    CCCrypt(kCCEncrypt, kCCAlgorithmAES, kCCOptionECBMode, key, 16, NULL, nonce, 16, ks, 16, &moved);
    int ok = 1;
    for (int i = 0; i < 16; i++) ok &= out[i] == (plain[i] ^ ks[i]);
    CHECK(ok);
    // block 1: the counter is the whole 128-bit block, big-endian, plus one
    for (int i = 15; i >= 0; i--)
        if (++nonce[i]) break;
    CCCrypt(kCCEncrypt, kCCAlgorithmAES, kCCOptionECBMode, key, 16, NULL, nonce, 16, ks, 16, &moved);
    ok = 1;
    for (int i = 0; i < 16; i++) ok &= out[16 + i] == (plain[16 + i] ^ ks[i]);
    CHECK(ok);
    // symmetric, and in place
    uint8_t back[40];
    memcpy(back, out, 40);
    CHECK(cs_frame_crypt(key, iv, frame, back, 40, back) == 0 && !memcmp(back, plain, 40));
    // a big frame: several ECB chunks
    size_t big = 100000;
    uint8_t *p1 = malloc(big), *p2 = malloc(big);
    for (size_t i = 0; i < big; i++) p1[i] = (uint8_t)(i * 31);
    CHECK(cs_frame_crypt(key, iv, 7, p1, big, p2) == 0 && cs_frame_crypt(key, iv, 7, p2, big, p2) == 0 &&
          !memcmp(p1, p2, big));
    free(p1);
    free(p2);
}

int main(void) {
    test_json();
    test_proto();
    test_rtp();
    test_rtcp();
    test_range();
    test_subs();
    test_crypto();
    printf("castcore tests: %d checks, %d failed\n", checks, fails);
    return fails ? 1 : 0;
}
