// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_json.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    const char *s;
    size_t len, pos;
    cj_tok *t;
    int n, max;
} parser;

static void ws(parser *p) {
    while (p->pos < p->len) {
        char c = p->s[p->pos];
        if (c != ' ' && c != '\t' && c != '\n' && c != '\r') break;
        p->pos++;
    }
}

static int add(parser *p, uint8_t type, size_t start) {
    if (p->n >= p->max) return -1;
    cj_tok *t = &p->t[p->n];
    t->type = type;
    t->start = (int)start;
    t->end = (int)start;
    t->next = p->n + 1;
    t->count = 0;
    return p->n++;
}

static int hexval(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int parse_string(parser *p) {
    // p->pos is at the opening quote
    size_t start = ++p->pos;
    while (p->pos < p->len) {
        unsigned char c = (unsigned char)p->s[p->pos];
        if (c == '"') {
            int i = add(p, CJ_STR, start);
            if (i < 0) return -1;
            p->t[i].end = (int)p->pos;
            p->pos++;
            return i;
        }
        if (c < 0x20) return -1;
        if (c == '\\') {
            if (++p->pos >= p->len) return -1;
            char e = p->s[p->pos];
            if (e == 'u') {
                if (p->pos + 4 >= p->len) return -1;
                for (int k = 1; k <= 4; k++)
                    if (hexval(p->s[p->pos + k]) < 0) return -1;
                p->pos += 4;
            } else if (!strchr("\"\\/bfnrt", e) || e == 0) {
                return -1;
            }
        }
        p->pos++;
    }
    return -1;
}

static int parse_number(parser *p) {
    size_t start = p->pos, i = p->pos;
    if (i < p->len && p->s[i] == '-') i++;
    if (i >= p->len) return -1;
    if (p->s[i] == '0') {
        i++;
    } else if (p->s[i] >= '1' && p->s[i] <= '9') {
        while (i < p->len && p->s[i] >= '0' && p->s[i] <= '9') i++;
    } else {
        return -1;
    }
    if (i < p->len && p->s[i] == '.') {
        i++;
        size_t d = i;
        while (i < p->len && p->s[i] >= '0' && p->s[i] <= '9') i++;
        if (i == d) return -1;
    }
    if (i < p->len && (p->s[i] == 'e' || p->s[i] == 'E')) {
        i++;
        if (i < p->len && (p->s[i] == '+' || p->s[i] == '-')) i++;
        size_t d = i;
        while (i < p->len && p->s[i] >= '0' && p->s[i] <= '9') i++;
        if (i == d) return -1;
    }
    int t = add(p, CJ_NUM, start);
    if (t < 0) return -1;
    p->t[t].end = (int)i;
    p->pos = i;
    return t;
}

static int parse_lit(parser *p, const char *lit, uint8_t type) {
    size_t l = strlen(lit);
    if (p->len - p->pos < l || memcmp(p->s + p->pos, lit, l) != 0) return -1;
    int t = add(p, type, p->pos);
    if (t < 0) return -1;
    p->pos += l;
    p->t[t].end = (int)p->pos;
    return t;
}

static int parse_value(parser *p, int depth);

static int parse_container(parser *p, int depth, int obj) {
    if (depth >= CJ_MAX_DEPTH) return -1;
    int me = add(p, obj ? CJ_OBJ : CJ_ARR, p->pos);
    if (me < 0) return -1;
    p->pos++;
    ws(p);
    char close = obj ? '}' : ']';
    if (p->pos < p->len && p->s[p->pos] == close) {
        p->pos++;
    } else {
        for (;;) {
            ws(p);
            if (obj) {
                if (p->pos >= p->len || p->s[p->pos] != '"') return -1;
                if (parse_string(p) < 0) return -1;
                ws(p);
                if (p->pos >= p->len || p->s[p->pos] != ':') return -1;
                p->pos++;
                ws(p);
            }
            if (parse_value(p, depth + 1) < 0) return -1;
            p->t[me].count++;
            ws(p);
            if (p->pos >= p->len) return -1;
            char c = p->s[p->pos++];
            if (c == ',') continue;
            if (c == close) break;
            return -1;
        }
    }
    p->t[me].end = (int)p->pos;
    p->t[me].next = p->n;
    return me;
}

static int parse_value(parser *p, int depth) {
    ws(p);
    if (p->pos >= p->len) return -1;
    char c = p->s[p->pos];
    switch (c) {
    case '{': return parse_container(p, depth, 1);
    case '[': return parse_container(p, depth, 0);
    case '"': return parse_string(p);
    case 't': return parse_lit(p, "true", CJ_TRUE);
    case 'f': return parse_lit(p, "false", CJ_FALSE);
    case 'n': return parse_lit(p, "null", CJ_NULL);
    default:
        if (c == '-' || (c >= '0' && c <= '9')) return parse_number(p);
        return -1;
    }
}

int cj_parse(cj_doc *d, const char *s, size_t len, cj_tok *toks, int max) {
    memset(d, 0, sizeof *d);
    if (!s || !toks || max <= 0 || len > 0x7fffffff) return -1;
    parser p = { s, len, 0, toks, 0, max };
    if (parse_value(&p, 0) < 0) return -1;
    ws(&p);
    if (p.pos != len) return -1;
    d->s = s;
    d->len = len;
    d->t = toks;
    d->n = p.n;
    return p.n;
}

static int valid(const cj_doc *d, int i) { return d && d->t && i >= 0 && i < d->n; }

int cj_type(const cj_doc *d, int i) { return valid(d, i) ? d->t[i].type : CJ_NONE; }
int cj_count(const cj_doc *d, int i) { return valid(d, i) ? d->t[i].count : 0; }

int cj_streq(const cj_doc *d, int i, const char *lit) {
    char buf[256];
    if (!lit || strlen(lit) >= sizeof buf) return 0;
    int n = cj_str(d, i, buf, sizeof buf);
    return n >= 0 && strcmp(buf, lit) == 0;
}

int cj_key(const cj_doc *d, int obj, const char *key) {
    if (!valid(d, obj) || d->t[obj].type != CJ_OBJ || !key) return -1;
    int k = obj + 1;
    for (int n = 0; n < d->t[obj].count; n++) {
        if (!valid(d, k) || !valid(d, k + 1)) return -1;
        if (cj_streq(d, k, key)) return k + 1;
        k = d->t[k + 1].next;
    }
    return -1;
}

int cj_at(const cj_doc *d, int arr, int idx) {
    if (!valid(d, arr) || d->t[arr].type != CJ_ARR || idx < 0 || idx >= d->t[arr].count) return -1;
    int k = arr + 1;
    for (int n = 0; n < idx; n++) {
        if (!valid(d, k)) return -1;
        k = d->t[k].next;
    }
    return valid(d, k) ? k : -1;
}

int cj_path(const cj_doc *d, int from, const char *path) {
    int cur = from;
    const char *p = path;
    while (cur >= 0 && p && *p) {
        const char *dot = strchr(p, '.');
        size_t l = dot ? (size_t)(dot - p) : strlen(p);
        char part[64];
        if (l == 0 || l >= sizeof part) return -1;
        memcpy(part, p, l);
        part[l] = 0;
        if (cj_type(d, cur) == CJ_ARR) {
            char *end;
            long v = strtol(part, &end, 10);
            if (*end || v < 0 || v > 0x7fffffff) return -1;
            cur = cj_at(d, cur, (int)v);
        } else {
            cur = cj_key(d, cur, part);
        }
        p = dot ? dot + 1 : NULL;
    }
    return cur;
}

static int put_utf8(char *out, size_t cap, size_t *o, unsigned cp) {
    char b[4];
    int n;
    if (cp < 0x80) { b[0] = (char)cp; n = 1; }
    else if (cp < 0x800) { b[0] = (char)(0xC0 | (cp >> 6)); b[1] = (char)(0x80 | (cp & 0x3F)); n = 2; }
    else if (cp < 0x10000) {
        b[0] = (char)(0xE0 | (cp >> 12)); b[1] = (char)(0x80 | ((cp >> 6) & 0x3F)); b[2] = (char)(0x80 | (cp & 0x3F)); n = 3;
    } else {
        b[0] = (char)(0xF0 | (cp >> 18)); b[1] = (char)(0x80 | ((cp >> 12) & 0x3F));
        b[2] = (char)(0x80 | ((cp >> 6) & 0x3F)); b[3] = (char)(0x80 | (cp & 0x3F)); n = 4;
    }
    if (*o + (size_t)n >= cap) return -1;
    memcpy(out + *o, b, (size_t)n);
    *o += (size_t)n;
    return 0;
}

static unsigned hex4(const char *s) {
    return (unsigned)(hexval(s[0]) << 12 | hexval(s[1]) << 8 | hexval(s[2]) << 4 | hexval(s[3]));
}

int cj_str(const cj_doc *d, int i, char *out, size_t cap) {
    if (!out || cap == 0) return -1;
    out[0] = 0;
    if (!valid(d, i) || d->t[i].type != CJ_STR) return -1;
    const char *s = d->s;
    size_t o = 0;
    for (int k = d->t[i].start; k < d->t[i].end; k++) {
        char c = s[k];
        if (c != '\\') {
            if (o + 1 >= cap) { out[0] = 0; return -1; }
            out[o++] = c;
            continue;
        }
        if (++k >= d->t[i].end) { out[0] = 0; return -1; }
        char e = s[k];
        char r = 0;
        switch (e) {
        case '"': r = '"'; break;
        case '\\': r = '\\'; break;
        case '/': r = '/'; break;
        case 'b': r = '\b'; break;
        case 'f': r = '\f'; break;
        case 'n': r = '\n'; break;
        case 'r': r = '\r'; break;
        case 't': r = '\t'; break;
        case 'u': {
            if (k + 4 >= d->t[i].end) { out[0] = 0; return -1; }
            unsigned cp = hex4(s + k + 1);
            k += 4;
            if (cp >= 0xD800 && cp <= 0xDBFF && k + 6 < d->t[i].end && s[k + 1] == '\\' && s[k + 2] == 'u') {
                unsigned lo = hex4(s + k + 3);
                if (lo >= 0xDC00 && lo <= 0xDFFF) {
                    cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                    k += 6;
                } else {
                    cp = 0xFFFD;
                }
            } else if (cp >= 0xD800 && cp <= 0xDFFF) {
                cp = 0xFFFD;
            }
            if (cp == 0) cp = 0xFFFD;  // no NUL inside a C string
            if (put_utf8(out, cap, &o, cp) < 0) { out[0] = 0; return -1; }
            continue;
        }
        default: out[0] = 0; return -1;
        }
        if (o + 1 >= cap) { out[0] = 0; return -1; }
        out[o++] = r;
    }
    out[o] = 0;
    return (int)o;
}

int cj_num(const cj_doc *d, int i, double *out) {
    if (!valid(d, i) || d->t[i].type != CJ_NUM || !out) return -1;
    char buf[64];
    int l = d->t[i].end - d->t[i].start;
    if (l <= 0 || l >= (int)sizeof buf) return -1;
    memcpy(buf, d->s + d->t[i].start, (size_t)l);
    buf[l] = 0;
    char *end;
    *out = strtod(buf, &end);
    return *end ? -1 : 0;
}

int cj_int(const cj_doc *d, int i, long long *out) {
    double v;
    if (cj_num(d, i, &v) < 0 || !out) return -1;
    if (v < -9.0e15 || v > 9.0e15) return -1;
    *out = (long long)v;
    return 0;
}

int cj_bool(const cj_doc *d, int i, int *out) {
    if (!valid(d, i) || !out) return -1;
    if (d->t[i].type == CJ_TRUE) { *out = 1; return 0; }
    if (d->t[i].type == CJ_FALSE) { *out = 0; return 0; }
    return -1;
}

void cj_out_init(cj_out *o, char *buf, size_t cap) {
    o->buf = buf;
    o->cap = cap;
    o->len = 0;
    o->overflow = cap == 0;
    if (cap) buf[0] = 0;
}

void cj_raw(cj_out *o, const char *fmt, ...) {
    if (o->overflow) return;
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(o->buf + o->len, o->cap - o->len, fmt, ap);
    va_end(ap);
    if (n < 0 || (size_t)n >= o->cap - o->len) {
        o->overflow = 1;
        o->buf[o->len] = 0;
        return;
    }
    o->len += (size_t)n;
}

void cj_qstr(cj_out *o, const char *s) {
    cj_raw(o, "\"");
    for (const unsigned char *p = (const unsigned char *)(s ? s : ""); *p && !o->overflow; p++) {
        switch (*p) {
        case '"': cj_raw(o, "\\\""); break;
        case '\\': cj_raw(o, "\\\\"); break;
        case '\n': cj_raw(o, "\\n"); break;
        case '\r': cj_raw(o, "\\r"); break;
        case '\t': cj_raw(o, "\\t"); break;
        default:
            if (*p < 0x20) cj_raw(o, "\\u%04x", *p);
            else cj_raw(o, "%c", *p);
        }
    }
    cj_raw(o, "\"");
}
