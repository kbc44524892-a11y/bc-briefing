@echo off
setlocal
cd /d "%~dp0.."

set "VENV_PY=%~dp0..\.venv\Scripts\python.exe"
if not exist "%VENV_PY%" (
    echo [Error] .venv not found. Run 실행.bat once first.
    pause
    exit /b 1
)

echo [1/5] Installing PyInstaller and Pillow (if needed)...
"%VENV_PY%" -m pip install --quiet pyinstaller pillow pypdf
if errorlevel 1 (
    echo [Error] Failed to install PyInstaller.
    pause
    exit /b 1
)

"%VENV_PY%" -m pip install --quiet comtypes
"%VENV_PY%" -c "import comtypes.client as c; c.GetModule('UIAutomationCore.dll')"

echo [2/5] Generating BC Briefing icon...
"%VENV_PY%" -c "from PIL import Image, ImageDraw; img=Image.new('RGBA',(256,256),(0,0,0,0)); d=ImageDraw.Draw(img); d.rounded_rectangle((16,16,240,240),radius=52,fill=(31,90,138,255)); d.text((54,78),'BC',fill=(255,255,255,255)); img.save('build/bc_icon.ico',format='ICO',sizes=[(256,256),(128,128),(64,64),(48,48),(32,32),(16,16)])"

set "CRED_ARG="
if exist "credentials.json" (
    set "CRED_ARG=--add-data credentials.json;."
    echo [Info] Bundling project credentials.json into EXE.
) else if exist "%LOCALAPPDATA%\업무브리핑\credentials.json" (
    copy /Y "%LOCALAPPDATA%\업무브리핑\credentials.json" "credentials.json" >nul
    set "CRED_ARG=--add-data credentials.json;."
    echo [Info] Copied and bundling AppData credentials.json into EXE.
) else (
    echo [Warn] credentials.json not found. Users will need to add credentials.json manually.
)

echo [3/5] Building Windows executable with PyInstaller...
"%VENV_PY%" -m PyInstaller --noconfirm --clean --onedir --windowed ^
    --name "BC_Briefing" ^
    --icon "build/bc_icon.ico" ^
    --add-data "src/briefing_ui.html;src" ^
    --hidden-import comtypes.gen.UIAutomationClient ^
    %CRED_ARG% ^
    src/main.py
if errorlevel 1 (
    echo [Error] PyInstaller build failed.
    pause
    exit /b 1
)

echo [4/5] Building lightweight hotpatch (dist_installer\patch.zip)...
if not exist "dist_installer" mkdir "dist_installer"
"%VENV_PY%" -c "import zipfile; z=zipfile.ZipFile('dist_installer/patch.zip','w',zipfile.ZIP_DEFLATED); z.write('src/briefing_ui.html','briefing_ui.html'); z.close(); print('[Done] dist_installer/patch.zip created')"

echo [5/5] Checking Inno Setup for single-file installer...
set "ISCC=C:\Program Files (x86)\Inno Setup 6\ISCC.exe"
if not exist "%ISCC%" set "ISCC=%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe"
if exist "%ISCC%" (
    "%ISCC%" "build\bc_briefing.iss"
    echo [Done] Installer created in dist_installer\
) else (
    echo [Done] Portable build ready in dist\BC_Briefing\BC_Briefing.exe
    echo [Tip] Install Inno Setup 6 to also create single-file BC_Briefing_Setup.exe
)

endlocal
pause
