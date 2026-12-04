@echo off
cd /d "%~dp0"
python -m venv .venv || goto :err
call .venv\Scripts\activate
python -m pip install -U pip || goto :err
pip install -r requirements.txt "pyinstaller>=6" pillow || goto :err
python scripts\fetch_assets.py || goto :err
pyinstaller --noconfirm --clean exze.spec || goto :err
echo.
echo Done: dist\EXZE.exe
echo For a Start-menu/desktop installer, install Inno Setup and run: iscc installer.iss
pause
exit /b 0
:err
echo Build failed.
pause
exit /b 1
