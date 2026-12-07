@echo off
setlocal
cd /d "%~dp0"

set "VENV_PY=%~dp0.venv\Scripts\python.exe"
set "VENV_PYW=%~dp0.venv\Scripts\pythonw.exe"

if not exist "%VENV_PY%" (
    echo [Work Briefing v2] Creating Python virtual environment...
    where py >nul 2>&1 && (
        py -3 -m venv .venv
    ) || (
        python -m venv .venv
    )
    if errorlevel 1 (
        echo [Error] Python 3 not found or venv creation failed.
        echo Please install Python 3 from https://www.python.org and retry.
        pause
        exit /b 1
    )
)

"%VENV_PY%" -c "import PySide6, googleapiclient, google_auth_oauthlib" >nul 2>&1
if errorlevel 1 (
    echo [Work Briefing v2] Installing required packages...
    "%VENV_PY%" -m pip install --upgrade pip >nul 2>&1
    "%VENV_PY%" -m pip install -r requirements.txt
    if errorlevel 1 (
        echo [Error] Failed to install dependencies. Check your network connection.
        pause
        exit /b 1
    )
)

if exist "%VENV_PYW%" (
    start "" "%VENV_PYW%" "src\main.py"
) else (
    "%VENV_PY%" "src\main.py"
    if errorlevel 1 pause
)
endlocal
exit /b 0
