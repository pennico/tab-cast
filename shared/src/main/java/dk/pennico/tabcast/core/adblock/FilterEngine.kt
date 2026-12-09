// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core.adblock

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Ad/tracker filter engine for the standard list syntax (EasyList, EasyPrivacy, uBlock Origin, Peter Lowe's; what
 * Brave's adblock-rust reads), compiled into primitive arrays so 150k rules take a few MB and match in microseconds.
 *
 * Network rules: `||host^`, `|start`, `end|`, `*`, `^`, `@@` exceptions, options for request types, first/third
 * party, `domain=`/`from=`, `important`, `match-case`, `badfilter`, `generichide`/`elemhide` and `document` exceptions
 * (page-level), `document` blocks (navigation to ad/malware pages). `redirect=`/`redirect-rule=` with a simple
 * resource (empty script, text, CSS, JSON or frame, a transparent GIF or PNG) answer that neutral resource
 * ([Redirect]); those naming a script shim or a media stub (google-ima.js, noopmp4-1s, …) need code this engine
 * doesn't ship and are skipped. Rules this engine can't apply faithfully (regex patterns, `csp`, `removeparam`,
 * `denyallow`, `popup`, …) are skipped and counted, never half-applied.
 *
 * Context: `domain=` and first/third party look at the top page. An exception also applies when they match the frame
 * that made the request (an embedded player), so list exceptions for players work; blocks keep the top page only.
 *
 * Element hiding: `domain##selector`, `##selector`, `#@#` exceptions; selectors that need a script (uBO procedural
 * operators, scriptlets, `:style`, HTML filters) are skipped. Generic selectors are indexed by their leading class or
 * id, so a page only gets the ones whose class/id it really has (uBO's approach), plus the few "highly generic" ones.
 *
 * Immutable after [Builder.build]: safe to use from WebView's network threads.
 */
class FilterEngine internal constructor(
    private val pool: ByteArray,
    private val block: NetIndex,
    private val allow: NetIndex,
    private val cos: Cosmetic,
    private val domPool: LongArray,
    val info: Map<String, String>,
) {
    enum class Level { OFF, STANDARD, AGGRESSIVE;
        val label get() = name.lowercase()
        companion object { fun of(s: String?): Level? = entries.firstOrNull { it.label == s?.lowercase() } }
    }

    /**
     * One request: its URL, the type (see [T]), the page it belongs to and, when known, the frame that made it (its
     * Referer). The frame only widens exceptions (see the class comment).
     *
     * It carries the matching budgets: each pass over the rules ([check]'s blocks and its exceptions, [redirectFor])
     * has its own ([STEP_BUDGET], [EXCEPTION_BUDGET], [REDIRECT_BUDGET]), so one request costs at most their sum
     * however long its URL is, and a long URL that uses up the block pass still leaves the exceptions their own.
     * Use a Request from one thread at a time.
     */
    class Request(val url: String, val type: Int, pageUrl: String, frameUrl: String? = null) {
        /** Matching steps the current pass may still take. */
        internal var stepsLeft: Long = STEP_BUDGET
        /** The current pass ran out of steps: a rule of it may have been left unchecked. */
        internal var stopped: Boolean = false
        /** Matching steps taken over all passes (tests). */
        internal var stepsUsed: Long = 0
        /** Some pass ran out of steps (see [check] for what that changes). */
        var gaveUp: Boolean = false
            internal set
        val lower: String = url.lowercase()
        internal val hostStart: Int
        internal val hostEnd: Int
        val host: String
        val pageHost: String
        val thirdParty: Boolean
        internal val pageSuffixes: LongArray
        /** The requesting frame's host when it differs from the page's, else null. */
        val frameHost: String?
        internal val frameThirdParty: Boolean
        internal val frameSuffixes: LongArray?
        init {
            val r = Domains.hostRange(lower)
            hostStart = r.first; hostEnd = r.last + 1
            host = lower.substring(hostStart, hostEnd)
            pageHost = hostOf(pageUrl)
            thirdParty = pageHost.isNotEmpty() && Domains.site(host) != Domains.site(pageHost)
            pageSuffixes = suffixes(pageHost)
            frameHost = frameUrl?.let { hostOf(it) }?.takeIf { it.isNotEmpty() && it != pageHost }
            frameThirdParty = frameHost != null && Domains.site(host) != Domains.site(frameHost)
            frameSuffixes = frameHost?.let { suffixes(it) }
        }

        /** Starts a pass over the rules with [budget] steps. */
        internal fun pass(budget: Long) { stepsLeft = budget; stopped = false }

        private fun hostOf(u: String): String { val pr = Domains.hostRange(u); return u.substring(pr.first, pr.last + 1).lowercase() }
        private fun suffixes(h: String) = Domains.suffixStarts(h).map { Domains.hash(h, it) }.toLongArray()
    }

    enum class Verdict { NONE, BLOCK, ALLOW }

    /**
     * Should this request be blocked at [level]? Standard blocks cross-site requests only, like Brave's default.
     *
     * A long crafted URL can use up a pass's steps. In the block pass that only ends the search for an `important`
     * rule: a block rule already found (a host-list rule is found first, with the whole budget) stays found. The
     * exceptions then get their own budget; when that runs out the answer is [Verdict.NONE], so a stop never blocks a
     * request an unchecked exception might allow.
     */
    fun check(r: Request, level: Level): Verdict {
        if (level == Level.OFF) return Verdict.NONE
        if (level == Level.STANDARD && !r.thirdParty) return Verdict.NONE
        r.pass(STEP_BUDGET)
        val b = find(block, r, exception = false, want = { block.flags[it] and F_REDIRECT_ONLY == 0 })
        if (b < 0) return Verdict.NONE
        if (block.flags[b] and F_IMPORTANT != 0) return Verdict.BLOCK
        r.pass(EXCEPTION_BUDGET)
        val a = find(allow, r, exception = true)
        return when {
            a >= 0 -> Verdict.ALLOW
            r.stopped -> Verdict.NONE
            else -> Verdict.BLOCK
        }
    }

    /**
     * For a request [check] blocked: the neutral resource a `redirect=`/`redirect-rule=` rule asks to answer instead of
     * an error (an empty script, a transparent GIF, …), or null for a plain block. It has its own budget and looks at
     * redirect rules only; when the budget runs out, the block stays a plain block.
     */
    fun redirectFor(r: Request): Redirect? {
        r.pass(REDIRECT_BUDGET)
        val id = find(block, r, exception = false, want = { block.flags[it] and F_RESOURCE != 0 })
        return if (id < 0) null else Redirect.ofFlags(block.flags[id])
    }

    /** Page-level exceptions of a page URL: [PAGE_ALLOWED] (no blocking at all), [PAGE_GENERICHIDE], [PAGE_ELEMHIDE]. */
    fun pageFlags(pageUrl: String): Int {
        val r = Request(pageUrl, T.DOCUMENT, pageUrl)
        var out = 0
        find(allow, r, exception = true, typeCheck = false, onMatch = { id ->
            val f = allow.flags[id]
            if (f and T.DOCUMENT != 0) out = out or PAGE_ALLOWED
            if (f and F_GENERICHIDE != 0) out = out or PAGE_GENERICHIDE
            if (f and F_ELEMHIDE != 0) out = out or PAGE_ELEMHIDE
            false // keep looking
        })
        return out
    }

    /**
     * A navigation to a known ad/malware page (`$document` block rules), e.g. a pop-under. Budgets as in [check]: a
     * block found stays found, and the navigation goes ahead only when an exception allows it or the exception pass ran
     * out of steps.
     */
    fun blocksDocument(url: String, fromPage: String): Boolean {
        val r = Request(url, T.DOCUMENT, fromPage)
        r.pass(STEP_BUDGET)
        val b = find(block, r, exception = false, want = { id -> block.flags[id] and T.DOCUMENT != 0 && block.flags[id] and F_REDIRECT_ONLY == 0 })
        if (b < 0) return false
        if (block.flags[b] and F_IMPORTANT != 0) return true
        r.pass(EXCEPTION_BUDGET)
        val a = find(allow, r, exception = true, want = { id -> allow.flags[id] and T.DOCUMENT != 0 })
        return a < 0 && !r.stopped
    }

    /** Is the host (or a parent) on a host list as a plain `||host^` rule (the Cast list hides those). */
    fun blockedHost(host: String): Boolean {
        val h = host.lowercase()
        for (s in Domains.suffixStarts(h)) {
            var id = block.lookupHost(Domains.hash(h, s))
            while (id >= 0) {
                val f = block.flags[id]
                if (f and (F_FIRST or F_THIRD or F_REDIRECT_ONLY) == 0 && block.domRef[id] < 0 && f and T.DEFAULT == T.DEFAULT) return true
                id = block.next[id]
            }
        }
        return false
    }

    // ------------------------------------------------------------------------------------------- element hiding

    /** Site-specific selectors for a frame's host (minus its exceptions), and at Aggressive the highly generic ones. */
    fun specificSelectors(host: String, level: Level, pageFlags: Int = 0): List<String> {
        if (level == Level.OFF || pageFlags and (PAGE_ALLOWED or PAGE_ELEMHIDE) != 0) return emptyList()
        val h = host.lowercase()
        val starts = Domains.suffixStarts(h)
        val suffixes = LongArray(starts.size) { Domains.hash(h, starts[it]) }
        val except = exceptionsFor(suffixes)
        val out = LinkedHashSet<String>()
        for (sx in suffixes) cos.specific.forEach(sx) { id ->
            if (domainsAllow(cos.selDom[id], suffixes)) selector(id).let { if (it !in except) out += it }
        }
        if (level == Level.AGGRESSIVE && pageFlags and PAGE_GENERICHIDE == 0) {
            for (id in cos.complex) if (domainsAllow(cos.selDom[id], suffixes)) selector(id).let { if (it !in except) out += it }
        }
        return out.toList()
    }

    /** Generic selectors (Aggressive) whose leading class/id is among [keys] (".class" / "#id" found on the page). */
    fun genericSelectors(host: String, keys: Collection<String>, level: Level, pageFlags: Int = 0): List<String> {
        if (level != Level.AGGRESSIVE || pageFlags and (PAGE_ALLOWED or PAGE_ELEMHIDE or PAGE_GENERICHIDE) != 0) return emptyList()
        val h = host.lowercase()
        val starts = Domains.suffixStarts(h)
        val suffixes = LongArray(starts.size) { Domains.hash(h, starts[it]) }
        val except = exceptionsFor(suffixes)
        val out = LinkedHashSet<String>()
        for (k in keys) cos.keyed.forEach(Domains.hash32(k)) { id ->
            if (domainsAllow(cos.selDom[id], suffixes)) selector(id).let { if (it !in except) out += it }
        }
        return out.toList()
    }

    private fun exceptionsFor(suffixes: LongArray): Set<String> {
        val out = HashSet<String>()
        for (sx in suffixes) cos.exceptions.forEach(sx) { out += selector(it) }
        return out
    }

    private fun selector(id: Int) = String(pool, cos.selOff[id], cos.selLen[id], Charsets.UTF_8)

    /** Every network pattern (block and allow) as pool, offset, length, flags: tests run matchers over them. */
    internal fun forEachPattern(f: (ByteArray, Int, Int, Int) -> Unit) {
        for (idx in listOf(block, allow)) for (id in idx.flags.indices) if (idx.patLen[id] >= 0) f(pool, idx.patOff[id], idx.patLen[id], idx.flags[id])
    }

    /** Bytes held by the engine's arrays (what the matcher costs in memory, without object headers). */
    fun memoryBytes(): Long = pool.size.toLong() + block.bytes() + allow.bytes() + cos.bytes() + domPool.size * 8L

    // ---------------------------------------------------------------------------------------------- matching

    /**
     * First filter of [idx] that [want] takes (a check of its flags, done before matching, so the rules it leaves out
     * cost no steps), that matches [r] and that [onMatch] accepts, or -1. Important block filters are returned first.
     * [exception]: [idx] holds exceptions (they also match on the requesting frame and on any type the request may
     * be). Stops early when the pass's budget runs out ([Request.stopped]), with what it found so far.
     */
    private inline fun find(
        idx: NetIndex, r: Request, exception: Boolean, typeCheck: Boolean = true,
        want: (Int) -> Boolean = { true }, onMatch: (Int) -> Boolean = { true },
    ): Int {
        var found = -1
        // 1. plain host rules, via the request host and its parents
        val host = r.host
        for (s in Domains.suffixStarts(host)) {
            var id = idx.lookupHost(Domains.hash(host, s))
            while (id >= 0) {
                if (r.stopped) return found
                if (want(id) && matches(idx, id, r, typeCheck, exception) && onMatch(id)) {
                    if (idx.flags[id] and F_IMPORTANT != 0) return id
                    if (found < 0) found = id
                }
                id = idx.next[id]
            }
        }
        // 2. pattern rules, via the URL's tokens (each token's rules once, however often the URL repeats it)
        val u = r.lower
        var seen: SlotSet? = null
        var i = 0
        while (i < u.length) {
            if (!tokenChar(u[i])) { i++; continue }
            val a = i
            while (i < u.length && tokenChar(u[i])) i++
            if (i - a < 2) continue
            val slot = idx.tokenSlot(Domains.hash32(u, a, i))
            if (slot < 0) continue
            if (!(seen ?: SlotSet().also { seen = it }).add(slot)) continue
            val end = idx.tokStart[slot] + idx.tokCount[slot]
            for (k in idx.tokStart[slot] until end) {
                if (r.stopped) return found
                val id = idx.tokIds[k]
                if (want(id) && matches(idx, id, r, typeCheck, exception) && onMatch(id)) {
                    if (idx.flags[id] and F_IMPORTANT != 0) return id
                    if (found < 0) found = id
                }
            }
        }
        // 3. the few rules without a usable token
        for (id in idx.untok) {
            if (r.stopped) return found
            if (want(id) && matches(idx, id, r, typeCheck, exception) && onMatch(id)) {
                if (idx.flags[id] and F_IMPORTANT != 0) return id
                if (found < 0) found = id
            }
        }
        return found
    }

    private fun matches(idx: NetIndex, id: Int, r: Request, typeCheck: Boolean, exception: Boolean): Boolean {
        // every rule looked at costs a step, also one its type or domains rule out
        r.stepsLeft -= Pattern.RULE
        r.stepsUsed += Pattern.RULE
        if (r.stepsLeft < 0) { r.stopped = true; r.gaveUp = true; return false }
        val f = idx.flags[id]
        if (typeCheck && !typeOk(f, r.type, exception)) return false
        val ref = idx.domRef[id]
        if (!(partyOk(f, r.thirdParty) && domainsAllow(ref, r.pageSuffixes))) {
            // an exception also applies when the requesting frame (an embedded player) is its context
            val fs = r.frameSuffixes
            if (!exception || fs == null || !(partyOk(f, r.frameThirdParty) && domainsAllow(ref, fs))) return false
        }
        val len = idx.patLen[id]
        if (len < 0) return true // plain host rule: the host lookup was the match
        val text = if (f and F_MATCH_CASE != 0) r.url else r.lower
        val res = Pattern.scan(pool, idx.patOff[id], len, f, text, r.hostStart, r.hostEnd, r.stepsLeft)
        r.stepsLeft -= res ushr 2
        r.stepsUsed += res ushr 2
        if (res and 3L == Pattern.GAVE_UP) { r.stopped = true; r.gaveUp = true; return false }
        return res and 3L == Pattern.MATCH
    }

    private fun partyOk(f: Int, thirdParty: Boolean) =
        !(f and F_THIRD != 0 && !thirdParty) && !(f and F_FIRST != 0 && thirdParty)

    /**
     * Type check. A request that may be a media element's load or a player's XHR/fetch ([T.MEDIA_OR_XHR]) is blocked
     * only by a rule that covers both, so `$media` rules for ad videos don't hit a player's own segments; an
     * exception applies when it covers either.
     */
    private fun typeOk(f: Int, t: Int, exception: Boolean) =
        if (!exception && t and T.MEDIA_OR_XHR == T.MEDIA_OR_XHR) f and t == t else f and t != 0

    /** `domain=` check: the most specific listed parent of the page decides; with no listed parent, includes must be absent. */
    private fun domainsAllow(ref: Int, pageSuffixes: LongArray): Boolean {
        if (ref < 0) return true
        val n = domPool[ref].toInt()
        var hasInclude = false
        for (k in 1..n) if (domPool[ref + k] and 1L == 0L) { hasInclude = true; break }
        for (h in pageSuffixes) {
            val key = h and 1L.inv()
            for (k in 1..n) {
                val e = domPool[ref + k]
                if (e and 1L.inv() == key) return e and 1L == 0L
            }
        }
        return !hasInclude
    }

    companion object {
        // flags: bits 0-11 request types (T), then:
        /** A `redirect-rule`: answers its resource when another rule blocks the request, never blocks by itself. */
        const val F_REDIRECT_ONLY = 1 shl 12
        const val F_IMPORTANT = 1 shl 13
        const val F_THIRD = 1 shl 14
        const val F_FIRST = 1 shl 15
        const val F_MATCH_CASE = 1 shl 16
        const val F_ANCHOR_HOST = 1 shl 17
        const val F_ANCHOR_START = 1 shl 18
        const val F_ANCHOR_END = 1 shl 19
        const val F_GENERICHIDE = 1 shl 20
        const val F_ELEMHIDE = 1 shl 21
        /** Bits 22-25: the [Redirect] resource of a redirect rule (its ordinal + 1), 0 for none. */
        internal const val RESOURCE_SHIFT = 22
        const val F_RESOURCE = 0xF shl RESOURCE_SHIFT

        /**
         * Matching steps of a request's block pass (see [Pattern.scan]; a few ms on a phone-class core). Everyday URLs
         * take a small part of it; only long crafted ones get near it.
         */
        const val STEP_BUDGET = 1L shl 26
        /** Steps of the exception pass: its own, so a block pass that ran out leaves the exceptions theirs. */
        const val EXCEPTION_BUDGET = STEP_BUDGET / 4
        /** Steps of [redirectFor]'s pass (it matches redirect rules only, so it rarely needs many). */
        const val REDIRECT_BUDGET = STEP_BUDGET / 4

        const val PAGE_ALLOWED = 1
        const val PAGE_GENERICHIDE = 2
        const val PAGE_ELEMHIDE = 4

        internal fun tokenChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c == '%'

        private const val MAGIC = 0x54434142 // "TCAB"
        private const val VERSION = 2

        fun read(inp: DataInputStream): FilterEngine {
            if (inp.readInt() != MAGIC || inp.readInt() != VERSION) throw IOException("not a Tab Cast filter cache (or an old one)")
            val info = (0 until inp.readInt()).associate { inp.readUTF() to inp.readUTF() }
            val pool = inp.readBytes()
            val block = NetIndex.read(inp)
            val allow = NetIndex.read(inp)
            val cos = Cosmetic.read(inp)
            val dom = inp.readLongs()
            return FilterEngine(pool, block, allow, cos, dom, info)
        }
    }

    fun write(out: DataOutputStream) {
        out.writeInt(MAGIC); out.writeInt(VERSION)
        out.writeInt(info.size)
        for ((k, v) in info) { out.writeUTF(k); out.writeUTF(v.take(2000)) }
        out.writeBytes(pool)
        block.write(out)
        allow.write(out)
        cos.write(out)
        out.writeLongs(domPool)
    }
}

/** Request types (bit masks), as the list options name them. */
object T {
    const val SCRIPT = 1; const val IMAGE = 2; const val STYLESHEET = 4; const val XHR = 8; const val SUBDOCUMENT = 16
    const val MEDIA = 32; const val FONT = 64; const val OBJECT = 128; const val PING = 256; const val WEBSOCKET = 512
    const val OTHER = 1024; const val DOCUMENT = 2048
    /** Every type but the page itself: what a rule without type options applies to. */
    const val DEFAULT = 2047
    const val ALL = 4095
    /** A request whose type can't be told from its URL and headers: the usual script/XHR/beacon kinds. */
    const val UNKNOWN = SCRIPT or XHR or OTHER or PING
    /**
     * A media file (by its extension or a byte range) with no sign of a media element loading it: a `<video>`'s own
     * load, or a player (hls.js, Shaka, dash.js) fetching segments and playlists by XHR/fetch, as most players do.
     */
    const val MEDIA_OR_XHR = MEDIA or XHR

    /** The type of a WebView request from its URL and headers (WebView doesn't say). */
    fun of(url: String, headers: Map<String, String>?, mainFrame: Boolean): Int {
        if (mainFrame) return DOCUMENT
        if (url.startsWith("ws:") || url.startsWith("wss:")) return WEBSOCKET
        var end = url.length
        for (i in url.indices) if (url[i] == '?' || url[i] == '#') { end = i; break }
        val slash = url.lastIndexOf('/', end - 1)
        val dot = url.lastIndexOf('.', end - 1)
        if (dot > slash && end - dot <= 6) {
            when (url.substring(dot + 1, end).lowercase()) {
                "js", "mjs" -> return SCRIPT
                "css" -> return STYLESHEET
                "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> return IMAGE
                "woff", "woff2", "ttf", "otf", "eot" -> return FONT
                "mp4", "webm", "m3u8", "mpd", "ts", "m4s", "mp3", "aac", "m4a", "ogg", "m4v", "mov" ->
                    return if (mediaElement(headers)) MEDIA else MEDIA_OR_XHR
                "html", "htm" -> return SUBDOCUMENT
            }
        }
        var accept: String? = null
        var range = false
        headers?.forEach { (k, v) ->
            if (k.equals("Accept", true)) accept = v.lowercase()
            if (k.equals("Range", true)) range = true
        }
        val a = accept
        val ranged = if (mediaElement(headers)) MEDIA else MEDIA_OR_XHR
        return when {
            a == null -> if (range) ranged else UNKNOWN
            a.startsWith("text/css") -> STYLESHEET
            a.startsWith("image/") -> IMAGE
            a.startsWith("text/html") -> SUBDOCUMENT
            a.startsWith("video/") || a.startsWith("audio/") -> MEDIA
            range -> ranged
            a.startsWith("application/json") || a.contains("javascript") && !a.startsWith("*/*") -> XHR or SCRIPT
            else -> UNKNOWN
        }
    }

    /**
     * Signs that a media element (not a script) loads it: Chromium's media loader asks for an open byte range
     * ("bytes=0-", "bytes=65536-"); players asking by XHR/fetch send no range or a closed one ("bytes=0-1327").
     */
    private fun mediaElement(headers: Map<String, String>?): Boolean {
        headers ?: return false
        for ((k, v) in headers) {
            if (k.equals("Accept", true)) { val a = v.trimStart().lowercase(); if (a.startsWith("video/") || a.startsWith("audio/")) return true }
            if (k.equals("Range", true)) {
                val r = v.trim().lowercase()
                if (r.startsWith("bytes=") && r.endsWith("-") && r.length > 7 && r.substring(6, r.length - 1).all { it.isDigit() }) return true
            }
        }
        return false
    }
}

private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/**
 * The neutral resources a `redirect=`/`redirect-rule=` rule may answer with: uBlock Origin's simple ones (and their
 * names and aliases there), built in. Rules naming anything else (script shims, media stubs) are skipped.
 */
enum class Redirect(val mime: String, private val body: ByteArray, vararg val names: String) {
    NOOP_JS("application/javascript", ByteArray(0), "noopjs", "noop.js", "abp-resource:blank-js"),
    NOOP_TEXT("text/plain", ByteArray(0), "nooptext", "noop.txt", "abp-resource:blank-text"),
    NOOP_CSS("text/css", ByteArray(0), "noopcss", "noop.css", "abp-resource:blank-css"),
    NOOP_JSON("application/json", "{}".toByteArray(), "noopjson", "noop.json"),
    NOOP_FRAME("text/html", "<!DOCTYPE html><html><head></head><body></body></html>".toByteArray(), "noopframe", "noop.html",
        "abp-resource:blank-html"),
    GIF_1X1("image/gif", hex("47494638396101000100800000000000ffffff21f90401000000002c000000000100010000020144003b"),
        "1x1.gif", "1x1-transparent.gif", "abp-resource:1x1-transparent-gif"),
    PNG_2X2("image/png", hex("89504e470d0a1a0a0000000d494844520000000200000002080600000072b60d240000000b4944415478da636040070000120001e4558de70000000049454e44ae426082"),
        "2x2.png", "2x2-transparent.png", "abp-resource:2x2-transparent-png"),
    PNG_3X2("image/png", hex("89504e470d0a1a0a0000000d49484452000000030000000208060000009d74661a0000000b4944415478da6360c00500001a00012f9897a60000000049454e44ae426082"),
        "3x2.png", "3x2-transparent.png", "abp-resource:3x2-transparent-png"),
    PNG_32X32("image/png", hex("89504e470d0a1a0a0000000d4948445200000020000000200806000000737a7af40000001a4944415478daedc101010000008220ffaf6e484001000000ef0610200001c9b5c3b10000000049454e44ae426082"),
        "32x32.png", "32x32-transparent.png", "abp-resource:32x32-transparent-png");

    /** The charset for WebView's response: text resources are UTF-8, images have none. */
    val encoding: String? get() = if (mime.startsWith("image/")) null else "utf-8"
    val size: Int get() = body.size
    fun open(): java.io.InputStream = java.io.ByteArrayInputStream(body)

    internal val flag: Int get() = (ordinal + 1) shl FilterEngine.RESOURCE_SHIFT

    companion object {
        private val byName = entries.flatMap { r -> r.names.map { it to r } }.toMap()

        /** The resource of a `redirect=` value (uBO's ":priority" suffix ignored), or null when it isn't built in. */
        fun of(value: String): Redirect? = value.trim().lowercase().let { byName[it] ?: byName[it.substringBefore(':')] }

        internal fun ofFlags(f: Int): Redirect? = ((f and FilterEngine.F_RESOURCE) ushr FilterEngine.RESOURCE_SHIFT).let { if (it == 0) null else entries[it - 1] }
    }
}

/**
 * ABP pattern matching over the pattern pool: `*` any run, `^` a separator or the end, anchors from the flags.
 *
 * Linear: the parts between stars are matched left to right, each at its first place after the previous one. That
 * is enough because every part but the pattern's last character takes a fixed number of characters, so an earlier
 * place never leaves less to match. Every character looked at costs steps; past the given budget the scan gives up
 * ([GAVE_UP]), and the other rules of the same pass share what is left of its budget ([FilterEngine.STEP_BUDGET]).
 */
internal object Pattern {
    private fun sep(c: Char) = !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

    /** Does the pattern match, with no step limit to speak of (tests and tools). */
    fun matches(p: ByteArray, o: Int, n: Int, flags: Int, s: String, hostStart: Int, hostEnd: Int): Boolean =
        scan(p, o, n, flags, s, hostStart, hostEnd, Long.MAX_VALUE / 8) and 3L == MATCH

    const val NO_MATCH = 0L
    const val MATCH = 1L
    const val GAVE_UP = 2L

    /**
     * Steps, roughly in time: a character skipped over while looking for where a part may start (a fast string search)
     * costs [SKIP], a character compared [COMPARE], a rule looked at [RULE].
     */
    const val SKIP = 1L
    const val COMPARE = 8L
    const val RULE = 64L

    /**
     * [MATCH], [NO_MATCH] or [GAVE_UP] in the low 2 bits, the steps taken above them: every character of the URL
     * looked at counts, also while looking for where a part may start.
     */
    fun scan(p: ByteArray, o: Int, n: Int, flags: Int, s: String, hostStart: Int, hostEnd: Int, maxSteps: Long): Long {
        if (n == 0) return MATCH
        val end = o + n
        val first = star(p, o, end)
        val anchorEnd = flags and FilterEngine.F_ANCHOR_END != 0
        var steps = 0L
        // 1. the part before the first star, where the anchors allow
        val c0 = p[o].toInt().toChar()
        var pos: Int
        var limit: Int
        val anchorHost = flags and FilterEngine.F_ANCHOR_HOST != 0
        val anchorStart = flags and FilterEngine.F_ANCHOR_START != 0
        when {
            anchorHost -> { pos = hostStart; limit = hostEnd - 1 }
            anchorStart -> { pos = 0; limit = 0 }
            else -> { pos = 0; limit = s.length }
        }
        // an unanchored part starting with a plain character: jump to its next place (the skipped characters count)
        val jump = !anchorHost && !anchorStart && first != o && c0 != '^'
        var at = -1
        while (pos <= limit) {
            if (jump) {
                val nx = s.indexOf(c0, pos)
                steps += ((if (nx < 0) s.length else nx) - pos).toLong() * SKIP
                if (nx < 0) break
                pos = nx
            }
            steps += COMPARE
            if (steps > maxSteps) return steps shl 2 or GAVE_UP
            val okStart = when {
                anchorHost -> pos == hostStart || s[pos - 1] == '.'
                else -> true // the jump found c0 there, or the part starts with '^' or a star
            }
            if (okStart) {
                steps += (first - o).toLong() * COMPARE
                if (steps > maxSteps) return steps shl 2 or GAVE_UP
                val e = seg(p, o, first, end, s, pos)
                if (e >= 0) {
                    if (first == end) { if (!anchorEnd || e == s.length) return steps shl 2 or MATCH }
                    else { at = e; break } // the earliest place is the best one (see the class comment)
                }
            }
            pos++
        }
        if (at < 0) return steps shl 2 or NO_MATCH
        // 2. each following part at its first place after the previous one; the last one may have to end the URL
        var i = first
        while (true) {
            var a = i + 1
            while (a < end && p[a] == '*'.code.toByte()) a++
            if (a >= end) return steps shl 2 or MATCH // a trailing star takes the rest
            val b = star(p, a, end)
            val last = b == end
            val c = p[a].toInt().toChar()
            var q = at
            var found = -1
            while (q <= s.length) {
                if (c != '^') {
                    val nx = s.indexOf(c, q)
                    steps += ((if (nx < 0) s.length else nx) - q).toLong() * SKIP
                    if (nx < 0) break
                    q = nx
                }
                steps += (b - a).toLong() * COMPARE
                if (steps > maxSteps) return steps shl 2 or GAVE_UP
                val e = seg(p, a, b, end, s, q)
                if (e >= 0 && (!last || !anchorEnd || e == s.length)) { found = e; break }
                q++
            }
            if (steps > maxSteps) return steps shl 2 or GAVE_UP
            if (found < 0) return steps shl 2 or NO_MATCH
            if (last) return steps shl 2 or MATCH
            at = found
            i = b
        }
    }

    private fun star(p: ByteArray, from: Int, end: Int): Int {
        for (i in from until end) if (p[i] == '*'.code.toByte()) return i
        return end
    }

    /** Matches the star-free segment p[a, b) at s[pos]: the end index, or -1. */
    private fun seg(p: ByteArray, a: Int, b: Int, end: Int, s: String, pos: Int): Int {
        var i = pos
        for (k in a until b) {
            val c = p[k].toInt().toChar()
            if (c == '^') {
                if (i == s.length) { if (k == end - 1) return i else return -1 }
                if (!sep(s[i])) return -1
                i++
            } else {
                if (i >= s.length || s[i] != c) return -1
                i++
            }
        }
        return i
    }
}

/** A small set of token slots (non-negative ints), growing with the URL's distinct tokens. */
internal class SlotSet {
    private var keys = IntArray(32) // slot + 1, 0 = empty
    private var n = 0

    /** Adds [slot]; false if it was there. */
    fun add(slot: Int): Boolean {
        if (2 * (n + 1) > keys.size) grow()
        if (!put(keys, slot + 1)) return false
        n++
        return true
    }

    private fun put(t: IntArray, k: Int): Boolean {
        val mask = t.size - 1
        var i = (k * -0x61c88647 ushr 7) and mask
        while (true) {
            val e = t[i]
            if (e == 0) { t[i] = k; return true }
            if (e == k) return false
            i = (i + 1) and mask
        }
    }

    private fun grow() {
        val t = IntArray(keys.size * 2)
        for (k in keys) if (k != 0) put(t, k)
        keys = t
    }
}

/** One side (block or allow) of the network rules. */
internal class NetIndex(
    val flags: IntArray, val patOff: IntArray, val patLen: IntArray, val domRef: IntArray, val next: IntArray,
    val hostKeys: LongArray, val hostHead: IntArray,
    val tokKeys: IntArray, val tokStart: IntArray, val tokCount: IntArray, val tokIds: IntArray,
    val untok: IntArray,
) {
    fun lookupHost(h: Long): Int {
        val mask = hostKeys.size - 1
        var i = (h xor (h ushr 29)).toInt() and mask
        while (true) {
            val k = hostKeys[i]
            if (k == 0L) return -1
            if (k == h) return hostHead[i]
            i = (i + 1) and mask
        }
    }

    fun tokenSlot(h: Int): Int {
        val mask = tokKeys.size - 1
        var i = (h xor (h ushr 15)) and mask
        while (true) {
            val k = tokKeys[i]
            if (k == 0) return -1
            if (k == h) return i
            i = (i + 1) and mask
        }
    }

    fun bytes(): Long = 4L * (flags.size + patOff.size + patLen.size + domRef.size + next.size + hostHead.size +
        tokKeys.size + tokStart.size + tokCount.size + tokIds.size + untok.size) + 8L * hostKeys.size

    fun write(o: DataOutputStream) {
        for (a in listOf(flags, patOff, patLen, domRef, next)) o.writeInts(a)
        o.writeLongs(hostKeys); o.writeInts(hostHead)
        for (a in listOf(tokKeys, tokStart, tokCount, tokIds, untok)) o.writeInts(a)
    }

    companion object {
        fun read(i: DataInputStream) = NetIndex(i.readInts(), i.readInts(), i.readInts(), i.readInts(), i.readInts(),
            i.readLongs(), i.readInts(), i.readInts(), i.readInts(), i.readInts(), i.readInts(), i.readInts())
    }
}

/** A long -> [ids] multimap (host hash -> selector ids) or int -> [ids] (key hash -> selector ids), CSR layout. */
internal class Multi(val keys: LongArray, val start: IntArray, val count: IntArray, val ids: IntArray) {
    inline fun forEach(key: Long, f: (Int) -> Unit) {
        if (keys.isEmpty()) return
        val mask = keys.size - 1
        var i = (key xor (key ushr 29)).toInt() and mask
        while (true) {
            val k = keys[i]
            if (k == 0L) return
            if (k == key) { for (j in start[i] until start[i] + count[i]) f(ids[j]); return }
            i = (i + 1) and mask
        }
    }
    inline fun forEach(key: Int, f: (Int) -> Unit) = forEach(key.toLong() and 0xffffffffL or 0x100000000L, f)

    fun bytes() = keys.size * 8L + 4L * (start.size + count.size + ids.size)
    fun write(o: DataOutputStream) { o.writeLongs(keys); o.writeInts(start); o.writeInts(count); o.writeInts(ids) }

    companion object {
        fun read(i: DataInputStream) = Multi(i.readLongs(), i.readInts(), i.readInts(), i.readInts())

        fun build(map: Map<Long, List<Int>>): Multi {
            var cap = 16
            while (cap < map.size * 2) cap = cap shl 1
            val keys = LongArray(cap); val start = IntArray(cap); val count = IntArray(cap)
            val ids = IntArray(map.values.sumOf { it.size })
            var n = 0
            for ((k, v) in map) {
                var i = (k xor (k ushr 29)).toInt() and (cap - 1)
                while (keys[i] != 0L) i = (i + 1) and (cap - 1)
                keys[i] = k; start[i] = n; count[i] = v.size
                for (x in v) ids[n++] = x
            }
            return Multi(keys, start, count, ids)
        }
    }
}

/** Element-hiding rules. */
internal class Cosmetic(
    val selOff: IntArray, val selLen: IntArray, val selDom: IntArray,
    val specific: Multi, val exceptions: Multi, val keyed: Multi, val complex: IntArray,
) {
    fun bytes() = 4L * (selOff.size + selLen.size + selDom.size + complex.size) + specific.bytes() + exceptions.bytes() + keyed.bytes()
    fun write(o: DataOutputStream) {
        o.writeInts(selOff); o.writeInts(selLen); o.writeInts(selDom)
        specific.write(o); exceptions.write(o); keyed.write(o); o.writeInts(complex)
    }
    companion object {
        fun read(i: DataInputStream) = Cosmetic(i.readInts(), i.readInts(), i.readInts(), Multi.read(i), Multi.read(i), Multi.read(i), i.readInts())
    }
}

internal fun DataOutputStream.writeInts(a: IntArray) { writeInt(a.size); val b = java.nio.ByteBuffer.allocate(a.size * 4); b.asIntBuffer().put(a); write(b.array()) }
internal fun DataOutputStream.writeLongs(a: LongArray) { writeInt(a.size); val b = java.nio.ByteBuffer.allocate(a.size * 8); b.asLongBuffer().put(a); write(b.array()) }
internal fun DataOutputStream.writeBytes(a: ByteArray) { writeInt(a.size); write(a) }
internal fun DataInputStream.readInts(): IntArray { val n = readInt(); val b = ByteArray(n * 4); readFully(b); return IntArray(n).also { java.nio.ByteBuffer.wrap(b).asIntBuffer().get(it) } }
internal fun DataInputStream.readLongs(): LongArray { val n = readInt(); val b = ByteArray(n * 8); readFully(b); return LongArray(n).also { java.nio.ByteBuffer.wrap(b).asLongBuffer().get(it) } }
internal fun DataInputStream.readBytes(): ByteArray { val n = readInt(); return ByteArray(n).also { readFully(it) } }
