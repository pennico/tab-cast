// SPDX-License-Identifier: GPL-3.0-or-later
// Screenshots of Tab Cast TV's web remote (tv/src/main/assets/remote/index.html) against a mocked TV API, as an
// iPhone (390x844, light and dark) and a Mac (1280x800) show it: unpaired, paired with a page, banners, the
// bookmarklet's "Open … on the TV?" page, a film from the tablet (Sound/Subtitles, an unplayable track greyed out),
// a mirrored screen and the "This TV" card. Checks what each state must show and prints FAIL lines (exit 1).
// Output: out/remote-*.png. Usage: ./run.sh --remote-shot (after setup.sh), or node remote-shot.mjs. Uses
// out/start-full-dark-1024x768.png from shot.mjs as the page picture when it is there, else a grey one.
import { chromium } from 'playwright';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const html = fs.readFileSync(process.env.REMOTE_HTML || path.join(here, '../tv/src/main/assets/remote/index.html')); // REMOTE_HTML: another copy
fs.mkdirSync(path.join(here, 'out'), { recursive: true });
const picFile = path.join(here, 'out/start-full-dark-1024x768.png'); // from shot.mjs; a grey picture without it
const pic = fs.existsSync(picFile) ? fs.readFileSync(picFile)
  : Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgYAAAAAMAAWgmWQ0AAAAASUVORK5CYII=', 'base64');

const base = {
  url: 'https://www.ted.com/talks/a_talk_about_something_long', title: 'A talk about something long enough to wrap on a phone',
  mode: 'page', playing: 'true', pos: '125.4', dur: '1012.0', vol: '0.7', caught: '3', loading: 'false',
  ads: 'standard', adsglobal: 'standard', adssite: '', adsblocked: '23', adssuggest: 'false',
};
const states = {
  idle: { mode: 'idle', vol: '0.7', ads: 'standard', adsglobal: 'standard', adsready: 'true' },
  unpaired: null,
  page: base,
  banners: { ...base, adssuggest: 'true', blocked: 'https://pop.example-ads.net/land', playing: 'false' },
  player: { ...base, mode: 'player', video: 'HLS · 1080p · 16:52 · ▶ playing · cdn.ted.com' },
  open: base,
  film: { mode: 'player', kind: 'file', title: 'Some Film (2001).mkv', playing: 'true', pos: '2390.0', dur: '7200.0', vol: '1.0',
    caught: '0', heldto: '3100', complete: 'false', waiting: 'false', ads: 'standard', adsglobal: 'standard', adssite: '', url: '',
    atracks: 'English · 5.1|Italian · stereo|Director (DTS: can\'t play here)', atrack: '1',
    stracks: 'Italian|English (vobsub: can\'t play here)|Subtitles (from the tablet)', strack: '2' },
  mirror: { mode: 'mirror', playing: 'false', vol: '1.0', caught: '0', ads: 'standard', adsglobal: 'standard', adssite: '', url: 'about:blank', title: 'about:blank' },
  settings: { mode: 'idle', vol: '0.7', ads: 'standard', adsglobal: 'standard', adsready: 'true' },
};
const failures = [];
const expect = (ok, what) => { if (!ok) failures.push(what); };
/** What a state must (not) show; runs in the page. */
const look = () => {
  const vis = (s) => { const e = document.querySelector(s); return !!e && e.offsetParent !== null; };
  const opts = (s) => [...document.querySelectorAll(s + ' option')].map((o) => ({ t: o.textContent, d: o.disabled, sel: o.selected }));
  return { mode: document.querySelector('#mode').textContent, note: document.querySelector('#picNote').textContent,
    pageGrid: vis('#pageGrid'), stop: vis('#stopRow'), stopText: document.querySelector('#stopBtn')?.textContent,
    tracks: vis('#trackBox'), seek: vis('#seekRow'), sound: opts('#soundSel'), subs: opts('#subsSel'), hint: vis('#trackHint'),
    update: vis('#checkUpdates'), forget: vis('#forgetLogins'), tapHint: vis('#tapHint') };
};
const browser = await chromium.launch();
for (const [name, st] of Object.entries(states)) {
  for (const [scheme, w, h, mobile] of [['light', 390, 844, true], ['dark', 390, 844, true], ['light', 1280, 800, false]]) {
    const ctx = await browser.newContext({ viewport: { width: w, height: h }, deviceScaleFactor: 2, colorScheme: scheme, hasTouch: mobile, isMobile: mobile });
    const page = await ctx.newPage();
    await page.route('http://tv.test/**', async (route) => {
      const u = new URL(route.request().url());
      if (!u.pathname.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'text/html', body: html });
      if (u.pathname === '/api/state') return st ? route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify({ tv: 'Living room TV', device: 'iPhone', status: st, mirror: name === 'mirror' ? 'tablet' : '',
          caught: ['HLS · 1080p · 16:52 · ▶ playing · cdn.ted.com', 'MP4 · 720p · 16:52 · download.ted.com', 'MP4 · 360p · ads.example ad?'] }) })
        : route.fulfill({ status: 401, contentType: 'application/json', body: '{"ok":false}' });
      if (u.pathname === '/api/start') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({
        sites: [{ title: 'DR TV', url: 'https://www.dr.dk/drtv' }, { title: 'RaiPlay', url: 'https://www.raiplay.it/' }, { title: 'YouTube', url: 'https://m.youtube.com/' }, { title: 'Arte', url: 'https://www.arte.tv/' }],
        recent: [{ title: 'hls.js demo page', url: 'https://hlsjs.video-dev.org/demo/' }, { title: 'Big Buck Bunny', url: 'https://archive.org/details/BigBuckBunny_124' }],
        tests: [{ title: 'HLS stream (hls.js demo)', url: 'x' }, { title: 'MP4 file (archive.org)', url: 'x' }, { title: 'PeerTube video', url: 'x' }, { title: 'TED talk', url: 'x' }] }) });
      if (u.pathname === '/api/preview.jpg') return route.fulfill({ status: 200, contentType: 'image/png', body: pic });
      if (u.pathname === '/api/devices') return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify([{ id: 'a', name: 'iPhone', kind: 'web', lastSeen: 1794700000000, you: true }, { id: 'b', name: 'samsung SM-T715', kind: 'tablet', lastSeen: 1794690000000 }]) });
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{"ok":true}' });
    });
    const url = name === 'open' ? 'http://tv.test/open?url=' + encodeURIComponent('https://www.dr.dk/nyheder/x') : 'http://tv.test/';
    await page.goto(url);
    await page.waitForTimeout(1200);
    if (name === 'banners') { await page.click('#adsBtn'); await page.click('#videosBtn'); }
    if (name === 'settings' && await page.$('#tvSettings summary')) await page.click('#tvSettings summary');
    const v = await page.evaluate(look);
    const tag = `${name} ${scheme} ${w}`;
    if (name === 'film') {
      expect(!v.pageGrid && v.stop && v.stopText === 'Stop the film', `${tag}: page buttons hidden, one Stop (${JSON.stringify(v)})`);
      expect(v.tracks && v.seek, `${tag}: Sound/Subtitles and the seek bar shown`);
      expect(v.sound.length === 3 && v.sound[2]?.d && !v.sound[0].d && v.sound[1].sel, `${tag}: sound tracks, DTS greyed out, Italian chosen ${JSON.stringify(v.sound)}`);
      expect(v.subs[0]?.t === 'Off' && v.subs.length === 4 && v.subs[2]?.d && v.subs[3]?.sel, `${tag}: subtitles Off + 3, VobSub greyed out, the file chosen ${JSON.stringify(v.subs)}`);
      expect(v.hint, `${tag}: the greyed-out hint`);
    }
    if (name === 'mirror') {
      expect(v.mode.startsWith("Showing the tablet's screen") && v.note === "The tablet's screen is on the TV", `${tag}: mirror label "${v.mode}" / "${v.note}"`);
      expect(!v.pageGrid && v.stop && v.stopText === 'Stop mirroring' && !v.seek && !v.tracks && !v.tapHint, `${tag}: only volume and Stop (${JSON.stringify(v)})`);
      expect(!/ads/.test(v.mode), `${tag}: no ad-blocking line while mirroring`);
    }
    if (name === 'page') expect(v.pageGrid && !v.stop && !v.tracks, `${tag}: the page buttons`);
    if (name === 'settings' || name === 'idle') expect(v.update && v.forget || name === 'idle', `${tag}: Check for updates and Forget logins in "This TV"`);
    const file = `remote-${name}-${scheme}-${w}.png`;
    await page.screenshot({ path: path.join(here, 'out', file), fullPage: true });
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    console.log(file, overflow ? 'HORIZONTAL OVERFLOW' : 'ok');
    await ctx.close();
  }
}
await browser.close();
if (failures.length) { failures.forEach((f) => console.log('FAIL ' + f)); process.exit(1); }
console.log('all web remote checks passed');
