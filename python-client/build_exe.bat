@echo off
echo Installing dependencies and PyInstaller...
python -m pip install --upgrade pip
python -m pip install -r requirements.txt pyinstaller

echo Building PocketCloudClient.exe ...
python -m PyInstaller --noconfirm --clean --onefile --windowed --name PocketCloudClient main.py

echo.
echo Done! Output executable: dist\PocketCloudClient.exe
pause
