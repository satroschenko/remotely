#!/usr/bin/env python3
"""Compare the archive sources of past programmes: Zala's recording (TVOD), timeshift DASH, timeshift HLS.

For each: length against the guide, start, failed segments, repeated sound. HLS is asked from the very server
that gave the DASH answer and checked where DASH repeats (repeats sit at different places on other servers).
Live requests with the owner's account (../.env, never printed); run only when needed. Needs ffmpeg.

Usage: python3 -I tools/archive_check.py CHANNEL[,CHANNEL...] HOURS_AGO [MINUTES_OF_SOUND, default 20, 0 = all]
CHANNEL is the portal's number (usermixno); ОНТ is 2.
"""
import concurrent.futures as cf, datetime as dt, hashlib, http.cookiejar, json, os, re, struct, subprocess, sys, time
import urllib.error, urllib.parse, urllib.request, xml.etree.ElementTree as ET
from urllib.parse import quote as q, urljoin, urlparse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
NS = '{urn:mpeg:dash:schema:mpd:2011}'
UTC = dt.timezone.utc
AST = dt.datetime(2017, 2, 22, 16, tzinfo=UTC).timestamp()
T = '&TerminalFlag=16&TerminalOsType=2&iscors=1'
op = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

def raw(url, data=None):
    """Final address and body. Network trouble is tried again; an HTTP error is the server's answer."""
    for i in range(4):
        try:
            with op.open(url, data=urllib.parse.urlencode(data).encode() if data else None, timeout=20) as r: return r.geturl(), r.read()
        except urllib.error.HTTPError: raise
        except OSError:
            if i == 3: raise
            time.sleep(1 + i)

def text(url, data=None): return raw(url, data)[1].decode('utf-8', 'replace').strip()
def js(url, data=None): return json.loads(text(url, data))

def login():
    env = dict(l.strip().split('=', 1) for l in open(os.path.join(ROOT, '.env')) if '=' in l)
    u, now = q(env['login']), str(int(time.time() * 1000))
    d = js(f"https://tv.zala.by:443/iptvepg/datasource/mobilelogin.jsp?Action=Login&UserID={u}{T}&timestamp={now}")
    epg, enc = f"https://{d['serdomain']}:{d['serhttpsport']}", d.get('EncryToken') or now
    ds = f"{epg}/iptvepg/datasource"
    a = js(f"{ds}/getauthenticator.jsp?encrytoken={enc}&userid={u}&iemg={d.get('iemg','')}&authStr={q(d.get('AuthStr',''))}&emgInfo={q(d.get('EmgInfo',''))}&userpwd={q(env['pass'])}&EpgServer={epg}&stbid=zxyzxy&mac=000000000000{T}&timestamp={now}")
    t = js(f"{ds}/mobilegetusertoken.jsp?EncryToken={enc}&UserID={u}&EpgServer={epg}&clientId=zxyzxy&Authenticator={a['authenticator']}{T}&timestamp={now}")
    if t['ReturnCode'] != '0': sys.exit(f"login refused: {t['ReturnCode']}")  # no second try: it may lock the account
    p = js(f"{ds}/mobileportalauth.jsp?UserID={u}&UserToken={t['UserToken']}&STBID=zxyzxy{T}&timestamp={now}")
    fr = p['StypeUrl'] if 'frame' in p['StypeUrl'] else 'frame' + p['StypeUrl']
    text(f"{epg}/iptvepg/{fr}/frameset_builder.html?islogin=1&userToken={t['UserToken']}&lan=ru")
    return epg, f"{epg}/iptvepg/{fr}"

def boxes(b, a, e):
    while a + 8 <= e:
        n, k = struct.unpack('>I4s', b[a:a + 8])
        if n < 8: return
        yield k, a, a + 8, a + n
        a += n

def frames(b):
    """Hashes of the sound frames in an fMP4 segment."""
    out, u32 = [], lambda p: int.from_bytes(b[p:p + 4], 'big')
    for k, moof, h, e in boxes(b, 0, len(b)):
        if k != b'moof': continue
        for k2, _, h2, e2 in boxes(b, h, e):
            if k2 != b'traf': continue
            size = 0
            for k3, _, p, _ in boxes(b, h2, e2):
                fl, x = int.from_bytes(b[p + 1:p + 4], 'big'), p + 4
                if k3 == b'tfhd':
                    x += 4 + 8 * bool(fl & 1) + 4 * bool(fl & 2) + 4 * bool(fl & 8)
                    if fl & 16: size = u32(x)
                elif k3 == b'trun':
                    n = u32(x); pos = moof + (u32(x + 4) if fl & 1 else 0)
                    x += 4 + 4 * bool(fl & 1) + 4 * bool(fl & 4)
                    for _ in range(n):
                        x += 4 * bool(fl & 0x100); s = size
                        if fl & 0x200: s = u32(x); x += 4
                        x += 4 * bool(fl & 0x400) + 4 * bool(fl & 0x800)
                        out.append(hashlib.md5(b[pos:pos + s]).hexdigest()); pos += s
    return out

def ts_frames(b):
    o = subprocess.run(['ffmpeg', '-v', 'error', '-i', 'pipe:0', '-map', '0:a:0', '-c', 'copy', '-f', 'framemd5', 'pipe:1'], input=b, capture_output=True).stdout.decode()
    return [l.split(',')[-1].strip() for l in o.splitlines() if l and l[0] != '#']

def repeats(a, b):
    """b plays a again. Silence (few different frames) does not count."""
    return bool(a and b) and len(set(b)) > 20 and len(set(a) & set(b)) > .5 * len(set(b))

def audio(url, mpd):
    r = ET.fromstring(mpd)
    for a in r.iter(NS + 'AdaptationSet'):
        rep = a.find(NS + 'Representation')
        if 'audio' not in (rep.get('mimeType') or ''): continue
        tpl, out, t = a.find(NS + 'SegmentTemplate'), [], 0
        k = int(tpl.get('timescale', 1))
        for s in tpl.iter(NS + 'S'):
            t = int(s.get('t', t))
            for _ in range(int(s.get('r', 0)) + 1): out.append((t, int(s.get('d')) / k)); t += int(s.get('d'))
        media = urljoin(urljoin(url, r.findtext(NS + 'BaseURL') or ''), tpl.get('media').replace('$RepresentationID$', rep.get('id')))
        return media, [(t, t / k, d) for t, d in out]
    raise ValueError('no audio')

def listen(pool, media, segs):
    def one(s):
        try: return frames(raw(media.replace('$Time$', str(s[0])))[1])
        except (OSError, ValueError): return None
    got = list(pool.map(one, segs))
    return [i for i in range(1, len(got)) if repeats(got[i - 1], got[i])], sum(g is None for g in got)

def main():
    numbers, hours, minutes = sys.argv[1].split(','), float(sys.argv[2]), float(sys.argv[3]) if len(sys.argv) > 3 else 20
    epg, F = login()
    chans = {str(c.get('usermixno')): c for c in js(f"{F}/action/sdk_getchannellist.jsp?columncode=0803")['data']}
    pool, P = cf.ThreadPoolExecutor(6), lambda x: dt.datetime.strptime(x, '%Y.%m.%d %H:%M:%S').replace(tzinfo=UTC)
    f = lambda x: q(x.strftime('%Y.%m.%d %H:%M:%S'))
    at = dt.datetime.now(UTC) - dt.timedelta(hours=hours)
    head = lambda url: urlparse(url).hostname.split('.')[0]
    for n in numbers:
        c = chans[n]
        try:
            e = js(f"{epg}/iptvepg/frame1258/sdk_getprevuellist.jsp?channelcode={c['channelcode']}&utcbegintime={f(at)}&utcendtime={f(at + dt.timedelta(hours=2))}")['data']
            pr = max((p for p in e if P(p['utcendtime']) < dt.datetime.now(UTC)), key=lambda p: P(p['utcendtime']) - P(p['utcbegintime']))
            start, end = P(pr['utcbegintime']), P(pr['utcendtime']); want = (end - start).total_seconds()
            print(f"{n} {c['channelname']}: {start:%d.%m %H:%M} UTC, {want / 60:.0f} min", flush=True)
            cut = lambda segs: [s for i, s in enumerate(segs) if not minutes or s[1] - segs[0][1] < minutes * 60]
        except Exception as x: print(n, 'guide', type(x).__name__); continue
        try:
            au = text(f"{F}/action/get_authTvodresult.jsp?columnid={c['columncode']}&channelid={c['channelcode']}&contentcode={pr['prevuecode']}&mixno={n}&leefocus=0")
            aid = re.search(r'authid:"([^"]*)"', au).group(1)
            pg = text(f"{F}/channel_tvod_play.jsp?authid={aid}&contentcode={pr['prevuecode']}&channelcode={c['channelcode']}&columncode={c['columncode']}&definition={c['definition']}&leefocus=0&jitpdrmType=NO")
            url, m = raw(re.search(r'var tvodPlayUrl = "([^"]+)"', pg).group(1))
            media, segs = audio(url, m); rep, bad = listen(pool, media, cut(segs))
            print(f"  TVOD {head(url)}: length {sum(s[2] for s in segs) - want:+.0f} s, heard {len(cut(segs))}, failed {bad}, repeats at {[round(segs[i][1] - segs[0][1]) for i in rep]}", flush=True)
        except Exception as x: print('  TVOD', type(x).__name__, str(x)[:80])
        try:
            live = js(f"{F}/action/sdk_getbatchtvplayurl.jsp", {'channelcodes': c['channelcode'], 'columncodes': c['columncode'], 'channelnostr': c['mixno'], 'definition': str(c['definition']), 'jitpdrmType': '', 'isSpecial': '0', 'profile': ''})['data'][0]['playurl']
            url, m = raw(live.replace('live_hls.zte.com', 'tstv_hls.zte.com') + f"&playseek={start:%Y%m%d%H%M%S}-")
            media, segs = audio(url, m); t0 = start.timestamp() - AST
            inside = [s for s in cut(segs) if s[1] < end.timestamp() - AST]; rep, bad = listen(pool, media, inside)
            print(f"  DASH {head(url)}: starts {segs[0][1] - t0:+.0f} s, holds {sum(s[2] for s in segs) / 60:.0f} min, heard {len(inside)}, failed {bad}, repeats at {[round(inside[i][1] - t0) for i in rep]}", flush=True)
            hurl, m = raw(url.replace('manifest.mpd', 'index.m3u8'))
            lst, pl = raw(urljoin(hurl, next(l for l in m.decode().splitlines() if l and l[0] != '#')))
            hs, when, dur = [], None, 0
            for l in pl.decode().splitlines():
                if l.startswith('#EXT-X-PROGRAM-DATE-TIME:'): when = dt.datetime.fromisoformat(re.sub(r'([+-]\d\d)(\d\d)$', r'\1:\2', l.split(':', 1)[1].replace('Z', '+00:00'))).timestamp()
                elif l.startswith('#EXTINF:'): dur = float(l[8:].split(',')[0])
                elif l and l[0] != '#': hs.append((when, dur, urljoin(lst, l))); when = when + dur if when else None
            # Around each DASH repeat: the segment before, there, after; without repeats, the first minute.
            near = sorted({j for i in rep for w in [inside[i][1] + AST] for j, h in enumerate(hs) if h[0] and abs(h[0] - w) < 1.6 * h[1]}) or list(range(min(10, len(hs))))
            def sound(j):
                try: return ts_frames(raw(hs[j][2])[1])
                except OSError: return None
            s = dict(zip(near, pool.map(sound, near)))
            hr = [j for j in near if j - 1 in s and repeats(s[j - 1], s[j])]
            print(f"  HLS  {head(lst)}: starts {hs[0][0] - start.timestamp() if hs[0][0] else float('nan'):+.0f} s, holds {sum(h[1] for h in hs) / 60:.0f} min, heard {len(near)} at the DASH repeats: {bool(rep)}, silent/failed {sum(not v for v in s.values())}, repeats at {[round(hs[j][0] - start.timestamp()) if hs[j][0] else j for j in hr]}", flush=True)
        except Exception as x: print('  TIMESHIFT', type(x).__name__, str(x)[:80])

if __name__ == "__main__": main()
