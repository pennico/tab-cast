// SPDX-License-Identifier: GPL-3.0-or-later
//
// Subtitle files for the Default Media Receiver, which reads WebVTT only. This first version converts SubRip (.srt):
// byte-order mark and CR/LF line ends removed, the WEBVTT header added, the comma in "00:01:02,345" made a dot.
// Text that is not UTF-8 is read as Latin-1 (Windows-1252 subtitles are common). WebVTT input passes through.

#ifndef CC_SUBS_H
#define CC_SUBS_H

#include <stddef.h>

// Returns a malloc'd, NUL-terminated WebVTT text (its length in *out_len), or NULL when the input is not SubRip or
// WebVTT.
char *cc_subs_to_vtt(const char *in, size_t len, size_t *out_len);

#endif
