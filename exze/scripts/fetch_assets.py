"""Downloads what the .exe needs to work offline: UI libraries and ffmpeg. Run once before building."""
import io, urllib.request, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VENDOR = {
    "tailwind.js": "https://cdn.tailwindcss.com/3.4.17",
    "react.js": "https://cdnjs.cloudflare.com/ajax/libs/react/18.3.1/umd/react.production.min.js",
    "react-dom.js": "https://cdnjs.cloudflare.com/ajax/libs/react-dom/18.3.1/umd/react-dom.production.min.js",
    "babel.js": "https://cdnjs.cloudflare.com/ajax/libs/babel-standalone/7.24.7/babel.min.js",
}
FFMPEG_ZIP = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip"


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    return urllib.request.urlopen(req, timeout=300).read()


vendor = ROOT / "web" / "vendor"
vendor.mkdir(parents=True, exist_ok=True)
for name, url in VENDOR.items():
    if not (vendor / name).exists():
        print("downloading", name)
        (vendor / name).write_bytes(get(url))

import sys
if "--vendor-only" in sys.argv:  # Android build: no ffmpeg needed
    print("vendor files ready"); sys.exit(0)

bin_dir = ROOT / "bin"
bin_dir.mkdir(exist_ok=True)
if not (bin_dir / "ffmpeg.exe").exists():
    print("downloading ffmpeg (large, one time)...")
    z = zipfile.ZipFile(io.BytesIO(get(FFMPEG_ZIP)))
    for member in z.namelist():
        for exe in ("ffmpeg.exe", "ffprobe.exe"):
            if member.endswith("/bin/" + exe):
                (bin_dir / exe).write_bytes(z.read(member))
print("assets ready")
