// SPDX-License-Identifier: GPL-3.0-or-later
// Subtitle files to WebVTT (see cc_subs.h). Everything works on spans (pointer + length) of one decoded copy of the
// file; no parser reads past its span.
#include "cc_subs.h"

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

const char *const cc_subs_extensions[] = {"srt", "vtt", "ass", "ssa", "ttml", "dfxp", "sub", "sbv",
                                          "smi", "sami", "mpl", "txt", NULL};

#define MICRODVD_FPS 23.976

// ------------------------------------------------------------------------------------------------ growing buffer

typedef struct {
    char *p;
    size_t n, cap;
    int oom;
} sbuf;

static void sb_add(sbuf *b, const char *s, size_t n) {
    if (b->oom || n == 0) return;
    if (b->n + n + 1 > b->cap) {
        size_t c = b->cap ? b->cap : 256;
        while (c < b->n + n + 1) c *= 2;
        char *q = realloc(b->p, c);
        if (!q) { b->oom = 1; return; }
        b->p = q;
        b->cap = c;
    }
    memcpy(b->p + b->n, s, n);
    b->n += n;
    b->p[b->n] = 0;
}
static void sb_str(sbuf *b, const char *s) { sb_add(b, s, strlen(s)); }
static void sb_ch(sbuf *b, char c) { sb_add(b, &c, 1); }

static void sb_cp(sbuf *b, uint32_t cp) {  // a code point as UTF-8
    char u[4];
    if (cp < 0x80) { u[0] = (char)cp; sb_add(b, u, 1); }
    else if (cp < 0x800) { u[0] = (char)(0xC0 | (cp >> 6)); u[1] = (char)(0x80 | (cp & 0x3F)); sb_add(b, u, 2); }
    else if (cp < 0x10000) {
        u[0] = (char)(0xE0 | (cp >> 12)); u[1] = (char)(0x80 | ((cp >> 6) & 0x3F)); u[2] = (char)(0x80 | (cp & 0x3F));
        sb_add(b, u, 3);
    } else {
        u[0] = (char)(0xF0 | (cp >> 18)); u[1] = (char)(0x80 | ((cp >> 12) & 0x3F));
        u[2] = (char)(0x80 | ((cp >> 6) & 0x3F)); u[3] = (char)(0x80 | (cp & 0x3F));
        sb_add(b, u, 4);
    }
}

// ------------------------------------------------------------------------------------------------ decoding

static int valid_utf8(const unsigned char *s, size_t n) {
    size_t i = 0;
    while (i < n) {
        unsigned char c = s[i];
        size_t k = c < 0x80 ? 0 : (c & 0xE0) == 0xC0 ? 1 : (c & 0xF0) == 0xE0 ? 2 : (c & 0xF8) == 0xF0 ? 3 : 9;
        if (k == 9 || k > n - i - 1) return 0;
        for (size_t j = 1; j <= k; j++)
            if ((s[i + j] & 0xC0) != 0x80) return 0;
        i += k + 1;
    }
    return 1;
}

// Windows-1252's 0x80-0x9F (0 = unused there: shown as U+FFFD).
static const uint16_t cp1252[32] = {
    0x20AC, 0, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0, 0x017D, 0,
    0, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0, 0x017E, 0x0178};

// The file as UTF-8 with \n line ends, no NUL bytes and no BOM.
static int decode(const unsigned char *s, size_t n, sbuf *out, const char **charset) {
    sbuf raw = {0};
    if (n >= 2 && ((s[0] == 0xFF && s[1] == 0xFE) || (s[0] == 0xFE && s[1] == 0xFF))) {
        int le = s[0] == 0xFF;
        *charset = le ? "UTF-16LE" : "UTF-16BE";
        for (size_t i = 2; i + 1 < n; i += 2) {
            uint32_t u = le ? (uint32_t)(s[i] | s[i + 1] << 8) : (uint32_t)(s[i] << 8 | s[i + 1]);
            if (u >= 0xD800 && u < 0xDC00 && i + 3 < n) {
                uint32_t v = le ? (uint32_t)(s[i + 2] | s[i + 3] << 8) : (uint32_t)(s[i + 2] << 8 | s[i + 3]);
                if (v >= 0xDC00 && v < 0xE000) { u = 0x10000 + ((u - 0xD800) << 10) + (v - 0xDC00); i += 2; }
                else u = 0xFFFD;
            } else if (u >= 0xD800 && u < 0xE000) u = 0xFFFD;
            sb_cp(&raw, u);
        }
    } else {
        if (n >= 3 && s[0] == 0xEF && s[1] == 0xBB && s[2] == 0xBF) { s += 3; n -= 3; }
        if (valid_utf8(s, n)) { *charset = "UTF-8"; sb_add(&raw, (const char *)s, n); }
        else {
            *charset = "Windows-1252";
            for (size_t i = 0; i < n; i++) {
                if (s[i] < 0x80) sb_ch(&raw, (char)s[i]);
                else if (s[i] < 0xA0) sb_cp(&raw, cp1252[s[i] - 0x80] ? cp1252[s[i] - 0x80] : 0xFFFD);
                else sb_cp(&raw, s[i]);
            }
        }
    }
    if (raw.oom) { free(raw.p); return -1; }
    const char *r = raw.p ? raw.p : "";
    size_t rn = raw.n, i = 0;
    if (rn >= 3 && !memcmp(r, "\xEF\xBB\xBF", 3)) i = 3;  // a BOM inside UTF-16
    for (; i < rn; i++) {
        char c = r[i];
        if (c == '\r') { if (i + 1 < rn && r[i + 1] == '\n') continue; c = '\n'; }
        else if (c == 0) c = ' ';
        sb_ch(out, c);
    }
    free(raw.p);
    if (!out->p && !out->oom) { out->p = calloc(1, 1); out->cap = 1; }
    return out->oom || !out->p ? -1 : 0;
}

// ------------------------------------------------------------------------------------------------ spans

typedef struct {
    const char *p;
    size_t n;
} span;

static int is_sp(char c) { return c == ' ' || c == '\t' || c == '\n' || c == '\f' || c == '\v'; }
static int is_dig(char c) { return c >= '0' && c <= '9'; }
static char lower(char c) { return c >= 'A' && c <= 'Z' ? (char)(c + 32) : c; }

static span trim(span s) {
    while (s.n && is_sp(s.p[0])) { s.p++; s.n--; }
    while (s.n && is_sp(s.p[s.n - 1])) s.n--;
    return s;
}
static int blank(span s) { return trim(s).n == 0; }
static int starts(span s, const char *w) { size_t k = strlen(w); return s.n >= k && !memcmp(s.p, w, k); }
static int starts_ci(span s, const char *w) {
    size_t k = strlen(w);
    if (s.n < k) return 0;
    for (size_t i = 0; i < k; i++) if (lower(s.p[i]) != lower(w[i])) return 0;
    return 1;
}
// Position of w (case-insensitive when ci) in s from `from`, or -1.
static long find(span s, size_t from, const char *w, int ci) {
    size_t k = strlen(w);
    for (size_t i = from; k <= s.n && i + k <= s.n; i++) {
        size_t j = 0;
        while (j < k && (ci ? lower(s.p[i + j]) == lower(w[j]) : s.p[i + j] == w[j])) j++;
        if (j == k) return (long)i;
    }
    return -1;
}
static span sub(span s, size_t a, size_t b) {  // [a, b) clamped
    if (b > s.n) b = s.n;
    if (a > b) a = b;
    return (span){s.p + a, b - a};
}

typedef struct {
    span *l;
    size_t n;
} lines;

static int split_lines(span t, lines *out) {
    size_t cnt = 1;
    for (size_t i = 0; i < t.n; i++) cnt += t.p[i] == '\n';
    out->l = malloc(cnt * sizeof(span));
    if (!out->l) return -1;
    out->n = 0;
    size_t a = 0;
    for (size_t i = 0; i <= t.n; i++)
        if (i == t.n || t.p[i] == '\n') { out->l[out->n++] = (span){t.p + a, i - a}; a = i + 1; }
    return 0;
}

// ------------------------------------------------------------------------------------------------ times

// Digits [i, i+max) at most; their value in *v, how many in the return.
static size_t digits(span s, size_t i, size_t max, long long *v) {
    size_t k = 0;
    *v = 0;
    while (i + k < s.n && k < max && is_dig(s.p[i + k])) { *v = *v * 10 + (s.p[i + k] - '0'); k++; }
    return k;
}

// The SubRip time at s[i]: (h{1,2}:)?m{1,2}:ss([,.]f{1,3})?. Its milliseconds; the end in *end. -1: none.
static long long srt_time(span s, size_t i, size_t *end) {
    long long a, b, c = 0, f = 0;
    size_t k = digits(s, i, 2, &a);
    if (!k || i + k >= s.n || s.p[i + k] != ':') return -1;
    size_t j = i + k + 1;
    size_t k2 = digits(s, j, 2, &b);
    if (!k2) return -1;
    long long ms;
    // Three parts when "b:" is followed by two digits.
    if (j + k2 < s.n && s.p[j + k2] == ':' && digits(s, j + k2 + 1, 3, &c) == 2) {
        ms = (a * 3600 + b * 60 + c) * 1000;
        j = j + k2 + 3;
    } else {
        if (k2 != 2) return -1;
        ms = (a * 60 + b) * 1000;
        j += 2;
    }
    if (j + 1 < s.n && (s.p[j] == ',' || s.p[j] == '.') && is_dig(s.p[j + 1])) {
        size_t kf = digits(s, j + 1, 3, &f);
        for (size_t z = kf; z < 3; z++) f *= 10;
        j += 1 + kf;
    }
    *end = j;
    return ms + f;
}

// A SubRip timing line "start --> end" at the line's start; 1 with both times.
static int srt_timing(span l, long long *a, long long *b) {
    size_t i = 0, e;
    while (i < l.n && is_sp(l.p[i])) i++;
    if ((*a = srt_time(l, i, &e)) < 0) return 0;
    i = e;
    while (i < l.n && is_sp(l.p[i])) i++;
    if (i + 3 > l.n || memcmp(l.p + i, "-->", 3)) return 0;
    i += 3;
    while (i < l.n && is_sp(l.p[i])) i++;
    return (*b = srt_time(l, i, &e)) >= 0;
}

// h{1,2}:mm:ss[.,]f{1,3} exactly, at i; the end in *end.
static long long full_time(span s, size_t i, size_t *end) {
    long long h, m, sec, f;
    size_t k = digits(s, i, 2, &h);
    if (!k || i + k >= s.n || s.p[i + k] != ':') return -1;
    i += k + 1;
    if (digits(s, i, 2, &m) != 2 || i + 2 >= s.n || s.p[i + 2] != ':') return -1;
    i += 3;
    if (digits(s, i, 2, &sec) != 2 || i + 2 >= s.n || (s.p[i + 2] != '.' && s.p[i + 2] != ',')) return -1;
    i += 3;
    size_t kf = digits(s, i, 3, &f);
    if (!kf) return -1;
    for (size_t z = kf; z < 3; z++) f *= 10;
    *end = i + kf;
    return ((h * 60 + m) * 60 + sec) * 1000 + f;
}

// SubViewer / SBV: "start,end" alone on its line.
static int comma_timing(span l, long long *a, long long *b) {
    size_t i = 0, e;
    while (i < l.n && is_sp(l.p[i])) i++;
    if ((*a = full_time(l, i, &e)) < 0) return 0;
    i = e;
    while (i < l.n && is_sp(l.p[i])) i++;
    if (i >= l.n || l.p[i] != ',') return 0;
    i++;
    while (i < l.n && is_sp(l.p[i])) i++;
    if ((*b = full_time(l, i, &e)) < 0) return 0;
    for (i = e; i < l.n; i++) if (!is_sp(l.p[i])) return 0;
    return 1;
}

// {start}{end}text (MicroDVD, open='{') or [start][end]text (MPL2, open='['); end may be empty (-1).
static int bracket_line(span l, char open, long long *a, long long *b, span *text) {
    char close = open == '{' ? '}' : ']';
    size_t i = 0, k;
    if (l.n < 4 || l.p[0] != open) return 0;
    if (!(k = digits(l, 1, 9, a)) || 1 + k >= l.n || l.p[1 + k] != close) return 0;
    i = 2 + k;
    if (i >= l.n || l.p[i] != open) return 0;
    k = digits(l, i + 1, 9, b);
    if (i + 1 + k >= l.n || l.p[i + 1 + k] != close) return 0;
    if (!k) *b = -1;
    *text = sub(l, i + 2 + k, l.n);
    return 1;
}

// ------------------------------------------------------------------------------------------------ cues

typedef struct {
    long long s, e;
    size_t off, len;  // in the cue text buffer
} cue;

typedef struct {
    cue *c;
    size_t n, cap;
    sbuf text;
    int oom;
} cues;

static void add_cue(cues *q, long long s, long long e, const char *t, size_t n) {
    if (q->oom) return;
    if (q->n == q->cap) {
        size_t c = q->cap ? q->cap * 2 : 64;
        cue *x = realloc(q->c, c * sizeof(cue));
        if (!x) { q->oom = 1; return; }
        q->c = x;
        q->cap = c;
    }
    size_t off = q->text.n;
    sb_add(&q->text, t, n);
    if (q->text.oom) { q->oom = 1; return; }
    q->c[q->n++] = (cue){s, e, off, n};
}

// A cue's text from lines kept in a scratch buffer, one per line, trailing spaces gone.
static void add_text_line(sbuf *b, span l) {
    while (l.n && is_sp(l.p[l.n - 1])) l.n--;
    if (b->n) sb_ch(b, '\n');
    sb_add(b, l.p, l.n);
}

static int by_start(const void *x, const void *y) {
    const cue *a = x, *b = y;
    return a->s < b->s ? -1 : a->s > b->s ? 1 : (a->off < b->off ? -1 : a->off > b->off);
}

// ------------------------------------------------------------------------------------------------ parsers

static void parse_srt(lines *L, cues *q) {
    long long s = -1, e = -1;
    int open = 0;
    sbuf body = {0};
    for (size_t i = 0; i < L->n; i++) {
        span l = L->l[i];
        long long a, b;
        if (srt_timing(l, &a, &b)) {
            if (s >= 0 && body.n) add_cue(q, s, e, body.p, body.n);
            body.n = 0;
            s = a; e = b; open = 1;
            continue;
        }
        if (blank(l)) { open = 0; continue; }
        // A cue number: a line of digits right before a timing line.
        span t = trim(l);
        int num = t.n > 0;
        for (size_t k = 0; k < t.n; k++) if (!is_dig(t.p[k])) num = 0;
        if (num && i + 1 < L->n && srt_timing(L->l[i + 1], &a, &b)) continue;
        if (open) add_text_line(&body, l);
    }
    if (s >= 0 && body.n) add_cue(q, s, e, body.p, body.n);
    if (body.oom) q->oom = 1;
    free(body.p);
}

// Removes {...} blocks; '|' becomes a new line; each line trimmed.
static void braces_and_bars(span t, sbuf *o) {
    sbuf line = {0};
    int depth = 0;
    for (size_t i = 0; i <= t.n; i++) {
        char c = i < t.n ? t.p[i] : '|';
        if (c == '{') { depth = 1; continue; }
        if (depth) { if (c == '}') depth = 0; if (i < t.n) continue; }
        if (c == '|') {
            span x = trim((span){line.p ? line.p : "", line.n});
            if (o->n || x.n) { if (o->n) sb_ch(o, '\n'); sb_add(o, x.p, x.n); }
            line.n = 0;
        } else sb_ch(&line, c);
    }
    free(line.p);
}

static double parse_microdvd(lines *L, cues *q) {
    double fps = MICRODVD_FPS;
    size_t n = 0;
    for (size_t i = 0; i < L->n; i++) {
        span l = trim(L->l[i]);
        if (!l.n) continue;
        size_t idx = n++;
        long long a, b;
        span body;
        if (!bracket_line(l, '{', &a, &b, &body)) continue;
        if (idx == 0) {  // {1}{1}25: the frame rate
            span v = trim(body);
            char tmp[32];
            if (v.n && v.n < sizeof tmp) {
                memcpy(tmp, v.p, v.n);
                tmp[v.n] = 0;
                char *endp;
                double f = strtod(tmp, &endp);
                if (*endp == 0 && f >= 5 && f <= 120) { fps = f; continue; }
            }
        }
        int italic = 0;
        for (long p = find(body, 0, "{", 0); p >= 0; p = find(body, (size_t)p + 1, "{", 0)) {
            span x = sub(body, (size_t)p + 1, body.n);
            long close = find(x, 0, "}", 0);
            if (close < 0) break;
            span tag = sub(x, 0, (size_t)close);
            if (tag.n >= 2 && lower(tag.p[0]) == 'y' && tag.p[1] == ':' && find(tag, 2, "i", 0) >= 0) italic = 1;
        }
        sbuf t = {0};
        braces_and_bars(body, &t);
        span tt = trim((span){t.p ? t.p : "", t.n});
        if (tt.n) {
            long long sm = (long long)((double)a * 1000 / fps);
            long long em = b >= 0 ? (long long)((double)b * 1000 / fps) : sm + 3000;
            if (italic) {
                sbuf it = {0};
                sb_str(&it, "<i>"); sb_add(&it, tt.p, tt.n); sb_str(&it, "</i>");
                if (!it.oom) add_cue(q, sm, em, it.p, it.n); else q->oom = 1;
                free(it.p);
            } else add_cue(q, sm, em, tt.p, tt.n);
        }
        if (t.oom) q->oom = 1;
        free(t.p);
    }
    return fps;
}

static void parse_mpl2(lines *L, cues *q) {
    for (size_t i = 0; i < L->n; i++) {
        long long a, b;
        span body;
        if (!bracket_line(trim(L->l[i]), '[', &a, &b, &body)) continue;
        long long s = a * 100, e = b >= 0 ? b * 100 : s + 3000;
        sbuf t = {0};
        size_t st = 0;
        for (size_t k = 0; k <= body.n; k++) {
            if (k < body.n && body.p[k] != '|') continue;
            span x = trim(sub(body, st, k));
            if (t.n) sb_ch(&t, '\n');
            if (x.n && x.p[0] == '/') { x = trim(sub(x, 1, x.n)); sb_str(&t, "<i>"); sb_add(&t, x.p, x.n); sb_str(&t, "</i>"); }
            else sb_add(&t, x.p, x.n);
            st = k + 1;
        }
        span tt = trim((span){t.p ? t.p : "", t.n});
        if (tt.n) add_cue(q, s, e, tt.p, tt.n);
        if (t.oom) q->oom = 1;
        free(t.p);
    }
}

static void parse_comma_times(lines *L, cues *q) {
    size_t i = 0;
    while (i < L->n) {
        long long a, b;
        int ok = comma_timing(L->l[i], &a, &b);
        i++;
        if (!ok) continue;
        sbuf t = {0};
        long long x, y;
        while (i < L->n && !blank(L->l[i]) && !comma_timing(L->l[i], &x, &y)) {
            span l = trim(L->l[i]);
            // [br] = a new line
            if (t.n) sb_ch(&t, '\n');
            for (size_t k = 0; k < l.n; k++) {
                if (starts_ci(sub(l, k, l.n), "[br]")) { sb_ch(&t, '\n'); k += 3; }
                else sb_ch(&t, l.p[k]);
            }
            i++;
        }
        span tt = trim((span){t.p ? t.p : "", t.n});
        if (tt.n) add_cue(q, a, b, tt.p, tt.n);
        if (t.oom) q->oom = 1;
        free(t.p);
    }
}

// HTML to text: <br> is a new line, tags other than i/b/u go, entities decoded, spaces collapsed, empty lines gone.
static int letter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

static void html_text(span h, sbuf *o) {
    sbuf t = {0};
    int no_gt = 0;  // a search found no '>': none further on either
    for (size_t i = 0; i < h.n;) {
        char c = h.p[i];
        if (c == '<') {
            span r = sub(h, i + 1, h.n);
            size_t sl = r.n && r.p[0] == '/';
            long close = -1;
            if (!no_gt && r.n > sl && (letter(r.p[sl]) || r.p[0] == '!')) {
                close = find(h, i, ">", 0);
                if (close < 0) no_gt = 1;
            }
            if (close < 0) { sb_ch(&t, c); i++; continue; }  // not a tag: "a < b"
            span name = sub(h, i + 1 + sl, (size_t)close);
            size_t k = 0;
            while (k < name.n && letter(name.p[k])) k++;
            if (k == 2 && starts_ci(name, "br")) sb_ch(&t, '\n');
            else if (k == 1 && (lower(name.p[0]) == 'i' || lower(name.p[0]) == 'b' || lower(name.p[0]) == 'u') &&
                     (k == name.n || name.p[k] == ' ' || name.p[k] == '/'))
                sb_add(&t, h.p + i, (size_t)close - i + 1);
            i = (size_t)close + 1;
            continue;
        }
        if (c == '&') {
            span r = sub(h, i, h.n);
            static const struct { const char *e; uint32_t cp; } ents[] = {
                {"&nbsp;", ' '}, {"&lt;", '<'}, {"&gt;", '>'}, {"&quot;", '"'}, {"&#39;", '\''}, {"&amp;", '&'}};
            int done = 0;
            for (size_t e = 0; e < sizeof ents / sizeof ents[0] && !done; e++)
                if (starts_ci(r, ents[e].e)) { sb_cp(&t, ents[e].cp); i += strlen(ents[e].e); done = 1; }
            if (!done && r.n > 3 && r.p[1] == '#') {
                long long v;
                size_t k = digits(r, 2, 7, &v);
                if (k && 2 + k < r.n && r.p[2 + k] == ';') {
                    sb_cp(&t, v > 0 && v < 0x110000 && !(v >= 0xD800 && v < 0xE000) ? (uint32_t)v : 0xFFFD);
                    i += 3 + k;
                    done = 1;
                }
            }
            if (!done) { sb_ch(&t, c); i++; }
            continue;
        }
        sb_ch(&t, c);
        i++;
    }
    // Lines: spaces collapsed, trimmed, empty ones dropped.
    span all = {t.p ? t.p : "", t.n};
    size_t st = 0;
    for (size_t k = 0; k <= all.n; k++) {
        if (k < all.n && all.p[k] != '\n') continue;
        span l = trim(sub(all, st, k));
        if (l.n) {
            if (o->n) sb_ch(o, '\n');
            int sp = 0;
            for (size_t z = 0; z < l.n; z++) {
                if (is_sp(l.p[z])) { if (!sp) sb_ch(o, ' '); sp = 1; }
                else { sb_ch(o, l.p[z]); sp = 0; }
            }
        }
        st = k + 1;
    }
    if (t.oom) o->oom = 1;
    free(t.p);
}

// SAMI: <SYNC Start=ms> blocks; a block ends where the next begins; an empty one clears the screen. With several
// languages (P classes), the first one used.
static void parse_sami(span text, cues *q) {
    long b = find(text, 0, "<body", 1);
    span body = text;
    if (b >= 0) {
        long gt = find(text, (size_t)b, ">", 0);
        if (gt >= 0) body = sub(text, (size_t)gt + 1, text.n);
    }
    // the syncs
    size_t cap = 0, n = 0;
    struct sy { long long start; size_t tag, after; } *sy = NULL;
    for (long p = find(body, 0, "<sync", 1), gt = 0; p >= 0; p = find(body, (size_t)gt + 1, "<sync", 1)) {
        gt = find(body, (size_t)p, ">", 0);
        if (gt < 0) break;
        span tag = sub(body, (size_t)p, (size_t)gt);
        long st = find(tag, 0, "start", 1);
        if (st < 0) continue;
        size_t i = (size_t)st + 5;
        while (i < tag.n && is_sp(tag.p[i])) i++;
        if (i >= tag.n || tag.p[i] != '=') continue;
        i++;
        while (i < tag.n && (is_sp(tag.p[i]) || tag.p[i] == '"' || tag.p[i] == '\'')) i++;
        long long v;
        if (!digits(tag, i, 12, &v)) continue;
        if (n == cap) {
            cap = cap ? cap * 2 : 64;
            struct sy *x = realloc(sy, cap * sizeof *sy);
            if (!x) { q->oom = 1; free(sy); return; }
            sy = x;
        }
        sy[n++] = (struct sy){v, (size_t)p, (size_t)gt + 1};
    }
    // the first P class
    char cls[64] = "";
    for (long p = find(body, 0, "<p", 1); p >= 0 && !cls[0]; p = find(body, (size_t)p + 1, "<p", 1)) {
        span r = sub(body, (size_t)p + 2, body.n);
        if (!r.n || !(is_sp(r.p[0]) || r.p[0] == '>')) continue;
        long gt = find(r, 0, ">", 0);
        if (gt < 0) break;
        span tag = sub(r, 0, (size_t)gt);
        long c = find(tag, 0, "class", 1);
        if (c < 0) continue;
        size_t i = (size_t)c + 5;
        while (i < tag.n && (is_sp(tag.p[i]) || tag.p[i] == '=' || tag.p[i] == '"' || tag.p[i] == '\'')) i++;
        size_t k = 0;
        while (i + k < tag.n && k + 1 < sizeof cls &&
               ((tag.p[i + k] >= 'a' && tag.p[i + k] <= 'z') || (tag.p[i + k] >= 'A' && tag.p[i + k] <= 'Z') ||
                is_dig(tag.p[i + k]) || tag.p[i + k] == '_' || tag.p[i + k] == '-')) {
            cls[k] = tag.p[i + k];
            k++;
        }
        cls[k] = 0;
    }
    for (size_t i = 0; i < n; i++) {
        span html = sub(body, sy[i].after, i + 1 < n ? sy[i + 1].tag : body.n);
        // Several languages in this block: only the part in the first language's <P>.
        if (cls[0]) {
            int ps = 0;
            for (long p = find(html, 0, "<p", 1); p >= 0; p = find(html, (size_t)p + 1, "<p", 1)) {
                span r = sub(html, (size_t)p + 2, html.n);
                if (r.n && (is_sp(r.p[0]) || r.p[0] == '>')) ps++;
            }
            if (ps > 1) {
                for (long p = find(html, 0, "<p", 1), gt = 0; p >= 0; p = find(html, (size_t)gt + 1, "<p", 1)) {
                    gt = find(html, (size_t)p, ">", 0);
                    if (gt < 0) break;
                    span tag = sub(html, (size_t)p, (size_t)gt);
                    long c = find(tag, 0, cls, 1);
                    if (c < 0) continue;
                    long next = find(html, (size_t)gt + 1, "<p", 1);
                    html = sub(html, (size_t)gt + 1, next < 0 ? html.n : (size_t)next);
                    break;
                }
            }
        }
        sbuf t = {0};
        html_text(html, &t);
        if (t.n) {
            long long end = i + 1 < n ? sy[i + 1].start : sy[i].start + 4000;
            if (end > sy[i].start) add_cue(q, sy[i].start, end, t.p, t.n);
        }
        if (t.oom) q->oom = 1;
        free(t.p);
    }
    free(sy);
}

// SSA/ASS: the [Events] Format line names the fields; Dialogue lines carry them, Text last (it may hold commas).
static void parse_ssa(lines *L, cues *q) {
    int fs = 1, fe = 2, ft = 9, nf = 10;  // the v4+ default: Layer, Start, End, Style, Name, ML, MR, MV, Effect, Text
    for (size_t i = 0; i < L->n; i++) {
        span l = trim(L->l[i]);
        if (starts_ci(l, "format:")) {
            span f = sub(l, 7, l.n);
            int k = 0, s = -1, e = -1, t = -1;
            size_t st = 0;
            for (size_t z = 0; z <= f.n; z++) {
                if (z < f.n && f.p[z] != ',') continue;
                span name = trim(sub(f, st, z));
                if (name.n == 5 && starts_ci(name, "start")) s = k;
                else if (name.n == 3 && starts_ci(name, "end")) e = k;
                else if (name.n == 4 && starts_ci(name, "text")) t = k;
                k++;
                st = z + 1;
            }
            if (s >= 0 && e >= 0 && t == k - 1) { fs = s; fe = e; ft = t; nf = k; }
            continue;
        }
        if (!starts_ci(l, "dialogue:")) continue;
        span d = sub(l, 9, l.n);
        long long a = -1, b = -1;
        span text = {0};
        int k = 0;
        size_t st = 0;
        for (size_t z = 0; z <= d.n && k < nf; z++) {
            if (k == ft) { text = sub(d, st, d.n); break; }
            if (z < d.n && d.p[z] != ',') continue;
            span v = trim(sub(d, st, z));
            size_t e;
            if (k == fs) a = srt_time(v, 0, &e);
            if (k == fe) b = srt_time(v, 0, &e);
            k++;
            st = z + 1;
        }
        if (a < 0 || b < 0 || !text.p) continue;
        if (find(text, 0, "\\p1", 0) >= 0) continue;  // a drawing, not text
        sbuf t = {0};
        int italic = 0;
        for (size_t z = 0; z < text.n; z++) {
            char c = text.p[z];
            if (c == '{') {
                long close = find(text, z, "}", 0);
                if (close < 0) break;
                span ov = sub(text, z, (size_t)close);
                if (find(ov, 0, "\\i1", 0) >= 0 && !italic) { sb_str(&t, "<i>"); italic = 1; }
                if (find(ov, 0, "\\i0", 0) >= 0 && italic) { sb_str(&t, "</i>"); italic = 0; }
                z = (size_t)close;
                continue;
            }
            if (c == '\\' && z + 1 < text.n && (text.p[z + 1] == 'N' || text.p[z + 1] == 'n')) { sb_ch(&t, '\n'); z++; continue; }
            if (c == '\\' && z + 1 < text.n && text.p[z + 1] == 'h') { sb_ch(&t, ' '); z++; continue; }
            sb_ch(&t, c);
        }
        if (italic) sb_str(&t, "</i>");
        span tt = trim((span){t.p ? t.p : "", t.n});
        if (tt.n && strcmp(tt.p, "<i></i>")) add_cue(q, a, b, tt.p, tt.n);
        if (t.oom) q->oom = 1;
        free(t.p);
    }
}

// ------------------------------------------------------------------------------------------------ output

static void clock_vtt(sbuf *o, long long ms) {
    char b[32];
    if (ms < 0) ms = 0;
    snprintf(b, sizeof b, "%02lld:%02lld:%02lld.%03lld", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000);
    sb_str(o, b);
}

// Cue text for WebVTT: i/b/u tags kept, other tags dropped, '<' and '&' escaped, "-->" broken, no blank lines.
static void vtt_text(sbuf *o, span t) {
    size_t st = 0;
    int first = 1, no_gt = 0;
    for (size_t k = 0; k <= t.n; k++) {
        if (k < t.n && t.p[k] != '\n') continue;
        span l = trim(sub(t, st, k));
        st = k + 1;
        if (!l.n) continue;
        if (!first) sb_ch(o, '\n');
        first = 0;
        for (size_t i = 0; i < l.n; i++) {
            char c = l.p[i];
            if (c == '<') {
                span r = sub(l, i + 1, l.n);
                int slash = r.n && r.p[0] == '/';
                span nm = sub(r, (size_t)slash, r.n);
                if (nm.n >= 2 && nm.p[1] == '>' && (lower(nm.p[0]) == 'i' || lower(nm.p[0]) == 'b' || lower(nm.p[0]) == 'u')) {
                    sb_ch(o, '<');
                    if (slash) sb_ch(o, '/');
                    sb_ch(o, lower(nm.p[0]));
                    sb_ch(o, '>');
                    i += 2 + (size_t)slash;
                    continue;
                }
                int tagish = nm.n && (letter(nm.p[0]) || nm.p[0] == '!');
                long gt = tagish && !no_gt ? find(r, 0, ">", 0) : -1;
                if (tagish && gt < 0) no_gt = 1;
                if (gt >= 0) { i += (size_t)gt + 1; continue; }  // <font color=...>
                sb_str(o, "&lt;");
                continue;
            }
            if (c == '&') { sb_str(o, "&amp;"); continue; }
            if (c == '-' && i + 2 < l.n && l.p[i + 1] == '-' && l.p[i + 2] == '>') { sb_str(o, "->"); i += 2; continue; }
            sb_ch(o, c);
        }
    }
}

static char *write_vtt(cues *q, size_t *out_len, int *count) {
    qsort(q->c, q->n, sizeof(cue), by_start);
    sbuf o = {0};
    sb_str(&o, "WEBVTT\n");
    int n = 0;
    for (size_t i = 0; i < q->n; i++) {
        cue *c = &q->c[i];
        if (c->e <= c->s) continue;
        sbuf t = {0};
        vtt_text(&t, (span){q->text.p + c->off, c->len});
        if (t.n) {
            sb_ch(&o, '\n');
            clock_vtt(&o, c->s);
            sb_str(&o, " --> ");
            clock_vtt(&o, c->e);
            sb_ch(&o, '\n');
            sb_add(&o, t.p, t.n);
            sb_ch(&o, '\n');
            n++;
        }
        if (t.oom) o.oom = 1;
        free(t.p);
    }
    if (o.oom || !n) { free(o.p); return NULL; }
    *out_len = o.n;
    *count = n;
    return o.p;
}

// ------------------------------------------------------------------------------------------------ detection

enum kind { K_NONE, K_VTT, K_SSA, K_TTML, K_SRT, K_SAMI, K_MICRODVD, K_MPL2, K_SUBVIEWER };

static int contains_tt(span h) {  // <tt[\s>] or <x:tt[\s>]
    for (long p = find(h, 0, "<", 0); p >= 0; p = find(h, (size_t)p + 1, "<", 0)) {
        size_t i = (size_t)p + 1, k = 0;
        while (i + k < h.n && ((h.p[i + k] >= 'a' && h.p[i + k] <= 'z') || (h.p[i + k] >= 'A' && h.p[i + k] <= 'Z') ||
                               is_dig(h.p[i + k]) || h.p[i + k] == '_'))
            k++;
        size_t j = i;
        if (k && i + k < h.n && h.p[i + k] == ':') j = i + k + 1;
        if (j + 2 < h.n && h.p[j] == 't' && h.p[j + 1] == 't' && (is_sp(h.p[j + 2]) || h.p[j + 2] == '>')) return 1;
    }
    return 0;
}

static enum kind kind_of(const char *name, span text) {
    span h = text;
    while (h.n && is_sp(h.p[0])) { h.p++; h.n--; }
    if (h.n > 4000) h.n = 4000;
    span first = {0};
    lines L = {0};
    if (split_lines(h, &L)) return K_NONE;
    size_t nl = L.n < 200 ? L.n : 200;
    for (size_t i = 0; i < L.n; i++) if (!blank(L.l[i])) { first = trim(L.l[i]); break; }
    long long a, b;
    span t;
    enum kind k = K_NONE;
    if (starts(h, "WEBVTT")) k = K_VTT;
    else if (starts_ci(h, "[Script Info]") || find(h, 0, "[V4+ Styles]", 0) >= 0 || find(h, 0, "[V4 Styles]", 0) >= 0) k = K_SSA;
    else if (contains_tt(h)) k = K_TTML;
    else {
        for (long p = find(h, 0, "<sami", 1); p >= 0 && !k; p = find(h, (size_t)p + 1, "<sami", 1))
            if ((size_t)p + 5 < h.n && (is_sp(h.p[p + 5]) || h.p[p + 5] == '>')) k = K_SAMI;
    }
    if (!k && first.n && bracket_line(first, '{', &a, &b, &t)) k = K_MICRODVD;
    if (!k && first.n && bracket_line(first, '[', &a, &b, &t)) k = K_MPL2;
    for (size_t i = 0; i < nl && !k; i++) if (srt_timing(L.l[i], &a, &b)) k = K_SRT;
    for (size_t i = 0; i < nl && !k; i++) if (comma_timing(L.l[i], &a, &b)) k = K_SUBVIEWER;
    free(L.l);
    if (k || !name) return k;
    const char *dot = strrchr(name, '.');
    if (!dot) return K_NONE;
    char ext[8] = "";
    size_t n = strlen(dot + 1);
    if (n >= sizeof ext) return K_NONE;
    for (size_t i = 0; i <= n; i++) ext[i] = lower(dot[1 + i]);
    if (!strcmp(ext, "vtt")) return K_VTT;
    if (!strcmp(ext, "ass") || !strcmp(ext, "ssa")) return K_SSA;
    return K_NONE;
}

// ------------------------------------------------------------------------------------------------ the API

char *cc_subs_convert(const char *name, const char *in, size_t len, size_t *out_len, cc_subs_info *info) {
    cc_subs_info dummy;
    if (!info) info = &dummy;
    memset(info, 0, sizeof *info);
    if (!in || !len || len > CC_SUBS_MAX_BYTES || !out_len) return NULL;
    sbuf u = {0};
    if (decode((const unsigned char *)in, len, &u, &info->charset)) { free(u.p); return NULL; }
    span text = {u.p, u.n};
    enum kind k = kind_of(name, text);
    char *out = NULL;
    info->mime = "text/vtt";
    if (k == K_VTT || k == K_TTML) {
        while (text.n && is_sp(text.p[0])) { text.p++; text.n--; }
        // As they are; WebVTT gets its header when only the name said so.
        int n = 0;
        lines L = {0};
        if (!split_lines(text, &L)) {
            for (size_t i = 0; i < L.n; i++) {
                span l = L.l[i];
                if (k == K_VTT) {
                    size_t j = 0;
                    while (j < l.n && is_sp(l.p[j])) j++;
                    long long a, b;
                    if (srt_timing(sub(l, j, l.n), &a, &b)) n++;
                } else {
                    for (long p = find(l, 0, "<", 0); p >= 0; p = find(l, (size_t)p + 1, "<", 0)) {
                        span r = sub(l, (size_t)p + 1, l.n);
                        long c = find(r, 0, ":", 0);
                        span nm = r;
                        if (c >= 0 && c < 16) {
                            int word = 1;
                            for (long z = 0; z < c; z++) if (is_sp(r.p[z]) || r.p[z] == '>' || r.p[z] == '/') word = 0;
                            if (word) nm = sub(r, (size_t)c + 1, r.n);
                        }
                        if (nm.n >= 2 && nm.p[0] == 'p' && (is_sp(nm.p[1]) || nm.p[1] == '>')) n++;
                    }
                }
            }
            free(L.l);
        }
        if (n > 0) {
            sbuf o = {0};
            if (k == K_VTT && !starts(text, "WEBVTT")) sb_str(&o, "WEBVTT\n\n");
            sb_add(&o, text.p, text.n);
            if (!o.oom && o.p) { out = o.p; *out_len = o.n; } else free(o.p);
            info->cues = n;
            info->mime = k == K_VTT ? "text/vtt" : "application/ttml+xml";
            snprintf(info->source, sizeof info->source, "%s", k == K_VTT ? "WebVTT" : "TTML");
        }
        free(u.p);
        return out;
    }
    cues q = {0};
    lines L = {0};
    if (k != K_NONE && !split_lines(text, &L)) {
        switch (k) {
        case K_SRT: parse_srt(&L, &q); snprintf(info->source, sizeof info->source, "SubRip"); break;
        case K_SSA: parse_ssa(&L, &q); snprintf(info->source, sizeof info->source, "SSA/ASS"); break;
        case K_SAMI: parse_sami(text, &q); snprintf(info->source, sizeof info->source, "SAMI"); break;
        case K_MPL2: parse_mpl2(&L, &q); snprintf(info->source, sizeof info->source, "MPL2"); break;
        case K_MICRODVD: {
            double fps = parse_microdvd(&L, &q);
            if (fps == (long long)fps) snprintf(info->source, sizeof info->source, "MicroDVD, %lld fps", (long long)fps);
            else snprintf(info->source, sizeof info->source, "MicroDVD, %.3f fps", fps);
            break;
        }
        case K_SUBVIEWER: {
            parse_comma_times(&L, &q);
            int sv = find(text, 0, "[INFORMATION]", 0) >= 0 || find(text, 0, "[br]", 0) >= 0;
            snprintf(info->source, sizeof info->source, "%s", sv ? "SubViewer" : "SBV");
            break;
        }
        default: break;
        }
        if (!q.oom) out = write_vtt(&q, out_len, &info->cues);
    }
    free(L.l);
    free(q.c);
    free(q.text.p);
    free(u.p);
    return out;
}

char *cc_subs_to_vtt(const char *in, size_t len, size_t *out_len) {
    cc_subs_info info;
    char *v = cc_subs_convert(NULL, in, len, out_len, &info);
    if (v && strcmp(info.mime, "text/vtt")) { free(v); return NULL; }
    return v;
}
