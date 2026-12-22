@echo off
setlocal
cd /d "%~dp0"
py -3 -m pip install --upgrade pyinstaller -r requirements.txt
if errorlevel 1 exit /b %errorlevel%
py -3 -m PyInstaller --noconfirm --clean --onefile --windowed --name MobileFTP-Compagnon-Windows-v1.9.1 --hidden-import=pyftpdlib.handlers.ftps.control --hidden-import=pyftpdlib.handlers.ftps.data --hidden-import=OpenSSL --hidden-import=zxingcpp --hidden-import=PIL.ImageTk --hidden-import=remote_ui --hidden-import=remote_transfer --hidden-import=remote_defaults mobileftp_companion.py
exit /b %errorlevel%
