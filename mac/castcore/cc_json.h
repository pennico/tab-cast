// SPDX-License-Identifier: GPL-3.0-or-later
//
// A small JSON reader and writer for the Cast messages. The reader tokenizes into a caller-supplied array (no
// allocation), checks the whole grammar and every bound, and limits nesting. Values are looked up by key or index and
// copied out on request. Input comes from the network (the Chromecast), so nothing here trusts it.

#ifndef CC_JSON_H
#define CC_JSON_H

#include <stddef.h>
#include <stdint.h>

enum { CJ_NONE = 0, CJ_OBJ, CJ_ARR, CJ_STR, CJ_NUM, CJ_TRUE, CJ_FALSE, CJ_NULL };

typedef struct {
    uint8_t type;
    int start, end;  // byte range in the text (strings: without the quotes)
    int next;        // index of the first token after this one's subtree
    int count;       // objects: number of keys; arrays: number of items
} cj_tok;

typedef struct {
    const char *s;
    size_t len;
    cj_tok *t;
    int n;
} cj_doc;

#define CJ_MAX_DEPTH 32

// Parses `len` bytes of `s` (one JSON value, optional white space around it) into at most `max` tokens.
// Returns the number of tokens, or -1 when the text is not valid JSON or needs more tokens.
int cj_parse(cj_doc *d, const char *s, size_t len, cj_tok *toks, int max);

// Lookups return a token index, or -1. Every lookup takes -1 as "not found" and passes it on, so chains are safe.
int cj_key(const cj_doc *d, int obj, const char *key);
int cj_at(const cj_doc *d, int arr, int i);
// A dotted path, numbers for array items: "status.0.media.duration".
int cj_path(const cj_doc *d, int from, const char *path);
int cj_count(const cj_doc *d, int i);
int cj_type(const cj_doc *d, int i);

// Copies a string value, unescaped, into out (always terminated). Returns its length, or -1 when the token is not a
// string, is not valid, or does not fit.
int cj_str(const cj_doc *d, int i, char *out, size_t cap);
int cj_streq(const cj_doc *d, int i, const char *lit);
// Numbers: 0 on success.
int cj_num(const cj_doc *d, int i, double *out);
int cj_int(const cj_doc *d, int i, long long *out);
int cj_bool(const cj_doc *d, int i, int *out);

// Writer: a fixed buffer that remembers whether it overflowed.
typedef struct {
    char *buf;
    size_t cap, len;
    int overflow;
} cj_out;

void cj_out_init(cj_out *o, char *buf, size_t cap);
void cj_raw(cj_out *o, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
// Appends s as a quoted, escaped JSON string.
void cj_qstr(cj_out *o, const char *s);

#endif
