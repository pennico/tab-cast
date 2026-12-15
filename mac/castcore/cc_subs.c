// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_subs.h"

#include <ctype.h>
#include <stdlib.h>
#include <string.h>

static int valid_utf8(const unsigned char *s, size_t n) {
    size_t i = 0;
    while (i < n) {
        unsigned char c = s[i];
        int k = c < 0x80 ? 0 : (c >> 5) == 6 ? 1 : (c >> 4) == 14 ? 2 : (c >> 3) == 30 ? 3 : -1;
        if (k < 0 || i + (size_t)k >= n + (k ? 0 : 1)) return 0;
        for (int j = 1; j <= k; j++)
            if (i + (size_t)j >= n || (s[i + (size_t)j] & 0xC0) != 0x80) return 0;
        i += (size_t)k + 1;
    }
    return 1;
}

// Latin-1 / Windows-1252 to UTF-8 (the 0x80-0x9F range as Latin-1 controls is not worth a table here: they become '?').
static char *latin1_to_utf8(const unsigned char *s, size_t n, size_t *out) {
    char *o = malloc(n * 2 + 1);
    if (!o) return NULL;
    size_t k = 0;
    for (size_t i = 0; i < n; i++) {
        unsigned char c = s[i];
        if (c < 0x80) o[k++] = (char)c;
        else if (c < 0xA0) o[k++] = '?';
        else { o[k++] = (char)(0xC0 | (c >> 6)); o[k++] = (char)(0x80 | (c & 0x3F)); }
    }
    o[k] = 0;
    *out = k;
    return o;
}

// "hh:mm:ss,mmm --> hh:mm:ss,mmm" (hours may have 1-3 digits, some files use '.' already)
static int is_timing(const char *l, size_t n) {
    const char *arrow = NULL;
    for (size_t i = 0; i + 3 <= n; i++)
        if (memcmp(l + i, "-->", 3) == 0) { arrow = l + i; break; }
    if (!arrow) return 0;
    return isdigit((unsigned char)l[0]) != 0;
}

char *cc_subs_to_vtt(const char *in, size_t len, size_t *out_len) {
    if (!in) return NULL;
    const unsigned char *s = (const unsigned char *)in;
    if (len >= 3 && s[0] == 0xEF && s[1] == 0xBB && s[2] == 0xBF) { s += 3; len -= 3; }
    size_t ulen = len;
    char *u = NULL;
    if (valid_utf8(s, len)) {
        u = malloc(len + 1);
        if (!u) return NULL;
        memcpy(u, s, len);
        u[len] = 0;
    } else {
        u = latin1_to_utf8(s, len, &ulen);
        if (!u) return NULL;
    }
    // Normalize line ends to \n.
    size_t w = 0;
    for (size_t i = 0; i < ulen; i++) {
        if (u[i] == '\r') { if (i + 1 < ulen && u[i + 1] == '\n') continue; u[w++] = '\n'; }
        else if (u[i] == 0) u[w++] = ' ';
        else u[w++] = u[i];
    }
    u[w] = 0;
    ulen = w;
    if (ulen >= 6 && strncmp(u, "WEBVTT", 6) == 0) {
        *out_len = ulen;
        return u;
    }
    int timings = 0;
    char *o = malloc(ulen + 16);
    if (!o) { free(u); return NULL; }
    size_t k = 0;
    memcpy(o, "WEBVTT\n\n", 8);
    k = 8;
    size_t i = 0;
    while (i < ulen) {
        size_t e = i;
        while (e < ulen && u[e] != '\n') e++;
        size_t ll = e - i;
        if (is_timing(u + i, ll)) {
            timings++;
            for (size_t j = 0; j < ll; j++) {
                char c = u[i + j];
                // the millisecond comma sits between two digits in a timestamp
                if (c == ',' && j > 0 && j + 1 < ll && isdigit((unsigned char)u[i + j - 1]) &&
                    isdigit((unsigned char)u[i + j + 1]))
                    c = '.';
                o[k++] = c;
            }
        } else {
            memcpy(o + k, u + i, ll);
            k += ll;
        }
        if (e < ulen) o[k++] = '\n';
        i = e + 1;
    }
    o[k] = 0;
    free(u);
    if (!timings) { free(o); return NULL; }
    *out_len = k;
    return o;
}
