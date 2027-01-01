@echo off
setlocal
cd /d "%~dp0..\android"
if exist gradlew.bat (
    call gradlew.bat testDebugUnitTest lintDebug assembleDebug --no-daemon
) else (
    call gradle testDebugUnitTest lintDebug assembleDebug --no-daemon
)
if errorlevel 1 exit /b %errorlevel%
endlocal
