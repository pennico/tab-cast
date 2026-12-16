// SPDX-License-Identifier: GPL-3.0-or-later
//
// Subtitle files for the Default Media Receiver, which shows WebVTT and TTML text tracks. The C twin of the tablet's
// link/Subtitles.kt: the file is read in whatever encoding it has (UTF-8 with or without BOM, UTF-16 with BOM, else
// Windows-1252) and the format comes from the content (a .txt or a mislabelled file still works), else from the name.
// WebVTT and TTML go to the TV as they are; SubRip (also the loose variants: '.' before the milliseconds, no cue
// numbers), SSA/ASS, MicroDVD and SubViewer (both often ".sub"), YouTube's SBV, SAMI (".smi") and MPL2 become WebVTT.
// Picture subtitles (VobSub, PGS) can't be sent as files.

#ifndef CC_SUBS_H
#define CC_SUBS_H

#include <stddef.h>

#define CC_SUBS_MAX_BYTES (8u << 20)

typedef struct {
    const char *mime;     // "text/vtt" or "application/ttml+xml"
    const char *charset;  // what the file was written in: "UTF-8", "UTF-16LE", "UTF-16BE", "Windows-1252"
    char source[48];      // the format it was, for the log ("SubRip", "MicroDVD, 23.976 fps", ...)
    int cues;
} cc_subs_info;

// Names looked for next to a film, best first ("txt" last: often not subtitles). NULL-terminated.
extern const char *const cc_subs_extensions[];

// name: the file's name (only its extension is used, when the content doesn't tell), or NULL. Returns a malloc'd,
// NUL-terminated UTF-8 text (its length in *out_len) and fills info, or NULL when it isn't a subtitle file we can use
// (too big, a picture format, or no cue in it).
char *cc_subs_convert(const char *name, const char *in, size_t len, size_t *out_len, cc_subs_info *info);

// The same, WebVTT only (NULL for TTML too).
char *cc_subs_to_vtt(const char *in, size_t len, size_t *out_len);

#endif
