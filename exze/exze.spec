# Build with:  pyinstaller --noconfirm --clean exze.spec   ->  dist/EXZE.exe
import os
from PyInstaller.utils.hooks import collect_all

datas, binaries, hidden = [("web", "web")], [], ["webview"]
if os.path.isdir("bin"):
    datas.append(("bin", "bin"))
d, b, h = collect_all("yt_dlp")
datas += d; binaries += b; hidden += h

a = Analysis(["app.py"], datas=datas, binaries=binaries, hiddenimports=hidden)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, a.binaries, a.datas, [], name="EXZE", console=False, upx=False,
          icon="assets/icon.ico" if os.path.exists("assets/icon.ico") else None)
