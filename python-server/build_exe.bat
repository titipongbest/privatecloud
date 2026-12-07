@echo off
setlocal
cd /d "%~dp0"

if not exist .venv (
    python -m venv .venv
)
call .venv\Scripts\activate.bat
python -m pip install --upgrade pip
python -m pip install -r requirements.txt pyinstaller

python -m unittest discover -s tests -v
if errorlevel 1 exit /b 1

python -m PyInstaller --noconfirm --clean --onefile --windowed --hidden-import=zeroconf --name PocketCloudServer main.py
if errorlevel 1 exit /b 1

.\dist\PocketCloudServer.exe --self-test
if errorlevel 1 exit /b 1

echo.
echo Built dist\PocketCloudServer.exe successfully!
pause
