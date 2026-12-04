"""EXZE — desktop media downloader. Backend + pywebview shell."""
import json, os, subprocess, sys, threading, time, uuid
from pathlib import Path
from urllib.parse import urlparse, parse_qs

APP_VERSION = "1.1.0"
HOME = Path.home() / ".exze"
HOME.mkdir(exist_ok=True)
ROOT = Path(getattr(sys, "_MEIPASS", Path(__file__).parent))  # works from source and inside the .exe

for _n in ("stdout", "stderr"):  # windowed .exe has no console streams
    if getattr(sys, _n) is None:
        setattr(sys, _n, open(os.devnull, "w"))
if os.name == "nt":  # stop ffmpeg from flashing console windows
    _P = subprocess.Popen

    class _NoWin(_P):
        def __init__(self, *a, **k):
            k["creationflags"] = k.get("creationflags", 0) | 0x08000000
            super().__init__(*a, **k)
    subprocess.Popen = _NoWin

ENGINE = HOME / "engine" / "yt_dlp.whl"      # updated yt-dlp wheel, loaded in preference to the bundled copy
ENGINE_META = HOME / "engine" / "engine.json"
try:
    if ENGINE.exists():
        if json.loads(ENGINE_META.read_text()).get("app") == APP_VERSION:
            sys.path.insert(0, str(ENGINE))
        else:  # new app build ships its own engine; drop the stale override
            ENGINE.unlink()
except Exception:
    pass

import webview
import yt_dlp
from yt_dlp.utils import DownloadCancelled, download_range_func

_ff = ROOT / "bin" / ("ffmpeg.exe" if os.name == "nt" else "ffmpeg")
FFMPEG = str(_ff.parent) if _ff.exists() else None  # else use PATH


def _stamp(s):
    s = int(s)
    h, m, x = s // 3600, s % 3600 // 60, s % 60
    return f"{h}h{m:02d}m{x:02d}s" if h else f"{m}m{x:02d}s"


DEFAULTS = {
    "folder": str(Path.home() / "Downloads" / "EXZE"),
    "subfolders": True, "template": "%(title)s",
    "theme": "liquid-dark", "concurrent": 2, "accent": "", "blur": 24, "hide_notice": False,
}

def _load(name, default):
    try:
        return json.loads((HOME / name).read_text("utf-8"))
    except Exception:
        return default

def _save(name, data):
    (HOME / name).write_text(json.dumps(data, indent=2), "utf-8")


HEIGHTS = (2160, 1440, 1080, 720, 480, 360, 240, 144)
BASE_KBPS = {2160: 6000, 1440: 3200, 1080: 1800, 720: 900, 480: 450, 360: 280, 240: 180, 144: 100}
LEVELS = {"light": (24, 1.4), "balanced": (28, 1.0), "max": (32, 0.7)}  # level: (x265 CRF, bitrate scale)


def _sz(f, dur):
    return f.get("filesize") or f.get("filesize_approx") or int((f.get("tbr") or 0) * 125 * dur)


class Api:
    def __init__(self):
        self._cfg = {**DEFAULTS, **_load("settings.json", {})}
        if self._cfg.get("accent") == "#7aa2ff":  # legacy default -> use theme colour
            self._cfg["accent"] = ""
        self._lib = _load("library.json", [])
        self._jobs = {}
        self._lock = threading.Lock()
        self._cv = threading.Condition()
        self._active = 0

    # ---------- settings ----------
    def get_settings(self):
        return self._cfg

    def save_settings(self, cfg):
        self._cfg.update(cfg)
        _save("settings.json", self._cfg)
        return self._cfg

    def pick_folder(self):
        d = getattr(webview, "FileDialog", None)
        mode = d.FOLDER if d else webview.FOLDER_DIALOG
        r = webview.windows[0].create_file_dialog(mode)
        return r[0] if r else None

    def app_info(self):
        return {"app": APP_VERSION, "ytdlp": yt_dlp.version.__version__,
                "updated": ".whl" in str(getattr(yt_dlp, "__file__", "")), "platform": "desktop", "compress": True}

    def update_ytdlp(self):
        """Download the newest yt-dlp wheel; it is loaded on the next start (no reinstall needed)."""
        import urllib.request
        try:
            req = urllib.request.Request("https://pypi.org/pypi/yt-dlp/json", headers={"User-Agent": "EXZE"})
            meta = json.load(urllib.request.urlopen(req, timeout=30))
            latest = meta["info"]["version"]
            if latest == yt_dlp.version.__version__:
                return {"ok": True, "msg": f"Already on the latest version ({latest})."}
            whl = next(u for u in meta["urls"] if u["packagetype"] == "bdist_wheel")
            ENGINE.parent.mkdir(exist_ok=True)
            tmp = ENGINE.with_suffix(".tmp")
            urllib.request.urlretrieve(whl["url"], tmp)
            os.replace(tmp, ENGINE)
            ENGINE_META.write_text(json.dumps({"app": APP_VERSION, "version": latest}))
            return {"ok": True, "msg": f"Downloaded yt-dlp {latest}. Restart EXZE to use it."}
        except Exception as e:
            return {"ok": False, "msg": f"Update failed: {e}"}

    # ---------- metadata ----------
    def fetch_info(self, url):
        try:
            with yt_dlp.YoutubeDL({"quiet": True, "noplaylist": True, "extract_flat": "in_playlist", "skip_download": True}) as y:
                info = y.extract_info(url.strip(), download=False)
        except Exception as e:
            return {"error": str(e).replace("ERROR: ", "")[:300]}
        if info.get("_type") == "playlist":
            return {"playlist": self._pl(info, url.strip())}
        lid = (parse_qs(urlparse(url).query).get("list") or [None])[0]
        pl_url = f"https://www.youtube.com/playlist?list={lid}" if lid and "youtu" in url and not lid.startswith("RD") else None
        dur = info.get("duration") or 0
        fm = info.get("formats") or []
        vids = [f for f in fm if f.get("vcodec") not in (None, "none")]
        aud = [f for f in fm if f.get("vcodec") == "none" and f.get("acodec") not in (None, "none")]
        abr = lambda f: f.get("abr") or f.get("tbr") or 0

        def best_aud(*exts):
            c = [f for f in aud if f.get("ext") in exts]
            return max(c, key=abr, default=None)
        a_m4a, a_opus = best_aud("m4a"), best_aud("webm", "opus")
        a_any = max(aud, key=abr, default=None)

        def codec_name(f):
            v = str(f.get("vcodec"))
            return "H.264" if v.startswith("avc") else "VP9" if v.startswith("vp") else "AV1" if v.startswith("av01") else v.split(".")[0]

        def vtile(mode, h, src, audio, container, level=None, crf=None, size=None, codec=None):
            combined = src.get("acodec") not in (None, "none")
            fmt = src["format_id"] if (combined or not audio) else f'{src["format_id"]}+{audio["format_id"]}'
            total = _sz(src, dur) + (0 if combined or not audio else _sz(audio, dur))
            name = {2160: "4K 2160p", 1440: "2K 1440p"}.get(h, f"{h}p")
            return {"id": f"{mode}-{h}-{level or 0}", "kind": "video", "mode": mode, "level": level, "height": h,
                    "label": name, "container": container, "codec": codec or codec_name(src), "fmt": fmt,
                    "size": size or total, "est": mode == "compressed", "duration": dur,
                    "compress": mode == "compressed", "crf": crf}

        video = []
        for h in HEIGHTS:
            c = [f for f in vids if h * .9 < (f.get("height") or 0) < h * 1.1]
            if not c:
                continue
            avc = [f for f in c if str(f.get("vcodec")).startswith("avc")]
            orig = max(avc or c, key=lambda f: f.get("tbr") or 0)
            o = vtile("original", h, orig, a_m4a or a_any, "MP4" if avc else "MKV")
            video.append(o)
            mod = [f for f in c if str(f.get("vcodec")).startswith(("vp", "av01"))]
            if mod:
                sm = min(mod, key=lambda f: _sz(f, dur))
                t = vtile("smaller", h, sm, a_opus or a_any, "MKV")
                if t["size"] and t["size"] < o["size"] * .95:
                    video.append(t)
            for lvl, (crf, scale) in LEVELS.items():
                est = int((BASE_KBPS[h] * scale + 96) * 125 * dur)
                est = min(est, int(o["size"] * .9)) if o["size"] else est
                video.append(vtile("compressed", h, orig, a_m4a or a_any, "MP4", lvl, crf, est, "H.265"))

        def at(id, group, label, br, codec, q, size, est=True):
            return {"id": id, "kind": "audio", "group": group, "label": label, "bitrate": br, "codec": codec,
                    "quality": q, "size": size, "est": est, "duration": dur}
        osz = lambda f: _sz(f, dur) if f else 0
        audio = [at(f"mp3-{k}", "MP3", "MP3", f"{k} kbps", "mp3", str(k), k * 125 * dur) for k in (320, 256, 192, 128, 96, 64)]
        audio += [at("m4a", "AAC / M4A", "M4A original", "best", "m4a", None, osz(a_m4a or a_any), False)]
        audio += [at(f"aac-{k}", "AAC / M4A", "AAC", f"{k} kbps", "m4a", str(k), k * 125 * dur) for k in (128, 64)]
        audio += [at("opus", "OPUS", "OPUS original", "best", "opus", None, osz(a_opus or a_any), False)]
        audio += [at(f"opus-{k}", "OPUS", "OPUS", f"{k} kbps", "opus", str(k), k * 125 * dur) for k in (96, 64, 48)]
        return {"url": url.strip(), "title": info.get("title"), "uploader": info.get("uploader") or info.get("channel"),
                "duration": dur, "thumb": info.get("thumbnail"), "video": video, "audio": audio, "playlist_url": pl_url}

    def fetch_playlist(self, url):
        try:
            with yt_dlp.YoutubeDL({"quiet": True, "extract_flat": "in_playlist", "skip_download": True}) as y:
                info = y.extract_info(url, download=False)
        except Exception as e:
            return {"error": str(e).replace("ERROR: ", "")[:300]}
        return {"playlist": self._pl(info, url)}

    def _pl(self, info, url):
        raw = list(info.get("entries") or [])
        es = []
        for i, e in enumerate(raw, 1):
            if not e:
                continue
            u = e.get("url") or e.get("webpage_url")
            if not u or e.get("title") in ("[Private video]", "[Deleted video]"):
                continue
            if not u.startswith("http") and e.get("id"):
                u = "https://www.youtube.com/watch?v=" + e["id"]
            th = (e.get("thumbnails") or [{}])[-1].get("url")
            es.append({"index": i, "url": u, "title": e.get("title") or u, "duration": e.get("duration") or 0, "thumb": th})
        return {"title": info.get("title") or "Playlist", "uploader": info.get("uploader") or info.get("channel"),
                "count": len(es), "total": len(raw), "entries": es, "url": url}

    # ---------- queue ----------
    def start_download(self, url, tile, title, thumb, opts=None):
        opts = opts or {}
        jid = uuid.uuid4().hex[:8]
        badge = (f'{tile["label"]} · {tile["container"]} · {tile["codec"]}' if tile["kind"] == "video"
                 else f'{tile["label"]} · {tile["bitrate"]}')
        sec = opts.get("section")
        if sec:
            sec = {"start": float(sec["start"]), "end": float(sec["end"]), "precise": bool(sec.get("precise", True))}
            if sec["start"] < 0 or sec["end"] <= sec["start"]:
                sec = None
            else:
                badge += f' · clip {_stamp(sec["start"])}-{_stamp(sec["end"])}'
        job = {"id": jid, "url": url, "tile": tile, "title": title, "thumb": thumb, "label": badge,
               "status": "queued", "pct": 0, "speed": 0, "eta": None, "error": None, "intent": None,
               "section": sec, "est": opts.get("est"), "subdir": opts.get("subdir"), "prefix": opts.get("prefix", "")}
        self._jobs[jid] = job
        self._spawn(job)
        return jid

    def start_playlist(self, entries, preset, opts):
        if preset["kind"] == "audio":
            q = preset.get("quality")
            tile = {"kind": "audio", "codec": preset["codec"], "quality": q,
                    "label": {"mp3": "MP3", "m4a": "AAC", "opus": "OPUS"}[preset["codec"]],
                    "bitrate": f"{q} kbps" if q else "best"}
        else:
            h, comp = int(preset["height"]), bool(preset.get("compress"))
            tile = {"kind": "video", "height": h, "container": "MP4", "label": f"{h}p",
                    "codec": "H.265" if comp else "H.264", "fmt": f"bv*[height<={h}]+ba/b[height<={h}]",
                    "sort": ["res", "vcodec:h264", "acodec:aac"], "compress": comp,
                    "crf": LEVELS.get(preset.get("level"), LEVELS["balanced"])[0] if comp else None}
        sub = None
        if opts.get("subfolder"):
            sub = yt_dlp.utils.sanitize_filename(opts.get("title") or "Playlist", restricted=False).replace("%", "%%")
        pad = int(opts.get("pad") or 2)
        for e in entries:
            prefix = f'{str(e["index"]).zfill(pad)} - ' if opts.get("numbering") else ""
            self.start_download(e["url"], tile, e["title"], e.get("thumb"), {"subdir": sub, "prefix": prefix})
        return len(entries)

    def _spawn(self, job):
        job.update(status="queued", intent=None, error=None)
        threading.Thread(target=self._run, args=(job,), daemon=True).start()

    def get_jobs(self):
        keys = ("id", "title", "thumb", "label", "status", "pct", "speed", "eta", "error")
        return [{k: j[k] for k in keys} for j in list(self._jobs.values())]

    def pause(self, jid):
        self._jobs[jid]["intent"] = "paused"

    def resume(self, jid):
        j = self._jobs.get(jid)
        if j and j["status"] in ("paused", "error"):
            self._spawn(j)

    def cancel(self, jid):
        j = self._jobs.get(jid)
        if not j:
            return
        if j["status"] in ("paused", "error"):
            self._jobs.pop(jid, None)
        else:
            j["intent"] = "cancel"

    def _acquire(self, job):
        with self._cv:
            while self._active >= max(1, int(self._cfg.get("concurrent", 2))) and not job["intent"]:
                self._cv.wait(0.5)
            if job["intent"]:
                raise DownloadCancelled()
            self._active += 1

    def _release(self):
        with self._cv:
            self._active -= 1
            self._cv.notify_all()

    def _run(self, job):
        try:
            self._acquire(job)
        except DownloadCancelled:
            if job["intent"] == "cancel":
                self._jobs.pop(job["id"], None)
            else:
                job["status"] = "paused"
            return
        try:
            self._download(job)
        finally:
            self._release()

    def _download(self, job):
        cfg, t, sec = self._cfg, job["tile"], job.get("section")
        base = Path(cfg["folder"]) / (("Video" if t["kind"] == "video" else "Audio") if cfg["subfolders"] else "")
        if job.get("subdir"):
            base = base / job["subdir"]
        name = job.get("prefix", "") + cfg["template"]
        if sec:
            name += f' [{_stamp(sec["start"])}-{_stamp(sec["end"])}]'

        def hook(d):
            if job["intent"]:
                raise DownloadCancelled()
            if d["status"] == "downloading":
                tot = d.get("total_bytes") or d.get("total_bytes_estimate") or job.get("est") or 0
                done = d.get("downloaded_bytes") or 0
                job.update(status="downloading", pct=min(100.0, round(done / tot * 100, 1)) if tot else 0,
                           speed=d.get("speed") or 0, eta=d.get("eta"))
            elif d["status"] == "finished":
                job.update(status="processing", pct=100, speed=0, eta=None)

        o = {"outtmpl": str(base / (name + ".%(ext)s")), "progress_hooks": [hook], "quiet": True,
             "noplaylist": True, "continuedl": True, "ffmpeg_location": FFMPEG, "writethumbnail": True,
             "postprocessors": [{"key": "FFmpegMetadata"}]}
        if t["kind"] == "video":
            o["format"] = t["fmt"]
            o["merge_output_format"] = t["container"].lower()
            if t.get("sort"):
                o["format_sort"] = t["sort"]
            if t["container"] == "MP4" and not t.get("compress"):
                o["postprocessors"].append({"key": "EmbedThumbnail"})
        else:
            o["format"] = "bestaudio/best"
            pp = {"key": "FFmpegExtractAudio", "preferredcodec": t["codec"]}
            if t.get("quality"):
                pp["preferredquality"] = t["quality"]
            o["postprocessors"] = [pp, {"key": "FFmpegMetadata"}]
            if t["codec"] != "opus":
                o["postprocessors"].append({"key": "EmbedThumbnail"})
        if sec:  # download only this part of the media
            o["download_ranges"] = download_range_func([], [(sec["start"], sec["end"])])
            o["force_keyframes_at_cuts"] = sec["precise"]
        try:
            with yt_dlp.YoutubeDL(o) as y:
                info = y.extract_info(job["url"], download=True)
            path = info["requested_downloads"][0]["filepath"]
            if t.get("compress"):
                path = self._compress(job, path, t, (sec["end"] - sec["start"]) if sec else (info.get("duration") or 0))
            rec = {"id": job["id"], "title": job["title"], "thumb": job["thumb"], "label": job["label"],
                   "size": os.path.getsize(path), "path": path, "ts": int(time.time())}
            with self._lock:
                self._lib.insert(0, rec)
                _save("library.json", self._lib)
            self._jobs.pop(job["id"], None)
        except DownloadCancelled:
            if job["intent"] == "cancel":
                self._jobs.pop(job["id"], None)
            else:
                job.update(status="paused", speed=0, eta=None)
        except Exception as e:
            job.update(status="error", error=str(e).replace("ERROR: ", "")[:200], speed=0)

    def _compress(self, job, src, t, dur):
        """Re-encode to H.265 with ffmpeg; replaces the downloaded file."""
        exe = str(Path(FFMPEG) / ("ffmpeg.exe" if os.name == "nt" else "ffmpeg")) if FFMPEG else "ffmpeg"
        out = str(Path(src).with_suffix("")) + ".hevc.mp4"
        cmd = [exe, "-y", "-i", src, "-map", "0:v:0", "-map", "0:a:0?", "-map_metadata", "0",
               "-c:v", "libx265", "-crf", str(t["crf"]), "-preset", "fast", "-tag:v", "hvc1",
               "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart", "-progress", "pipe:1", "-nostats", out]
        job.update(status="compressing", pct=0, speed=0, eta=None, intent=None)
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                             creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        t0 = time.time()
        for line in p.stdout:
            if job["intent"] == "cancel":
                p.kill(); p.wait()
                if os.path.exists(out):
                    os.remove(out)
                raise DownloadCancelled()
            if line.startswith("out_time_ms=") and dur:
                try:
                    pct = min(99.0, int(line.split("=")[1]) / 1e6 / dur * 100)
                except ValueError:
                    continue
                job["pct"] = round(pct, 1)
                if pct > 2:
                    job["eta"] = int((time.time() - t0) * (100 - pct) / pct)
        p.wait()
        if p.returncode != 0:
            if os.path.exists(out):
                os.remove(out)
            raise RuntimeError("ffmpeg could not compress this file (is ffmpeg installed with libx265?)")
        final = str(Path(src).with_suffix(".mp4"))
        os.remove(src)
        os.replace(out, final)
        return final

    # ---------- library ----------
    def get_library(self):
        return [r for r in self._lib if os.path.exists(r["path"])]

    def play(self, rid):
        r = next((r for r in self._lib if r["id"] == rid), None)
        if r:
            os.startfile(r["path"]) if os.name == "nt" else subprocess.Popen(["xdg-open", r["path"]])

    def open_location(self, rid):
        r = next((r for r in self._lib if r["id"] == rid), None)
        if r:
            subprocess.Popen(["explorer", "/select,", os.path.normpath(r["path"])]) if os.name == "nt" \
                else subprocess.Popen(["xdg-open", os.path.dirname(r["path"])])

    def delete_item(self, rid):
        with self._lock:
            r = next((r for r in self._lib if r["id"] == rid), None)
            if r:
                try:
                    os.remove(r["path"])
                except OSError:
                    pass
                self._lib.remove(r)
                _save("library.json", self._lib)
        return True


if __name__ == "__main__":
    webview.create_window("EXZE", str(ROOT / "web" / "index.html"), js_api=Api(),
                          width=1180, height=780, min_size=(900, 620))
    webview.start()
