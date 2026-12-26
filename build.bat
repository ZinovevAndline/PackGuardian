@echo off
setlocal
cd /d "%~dp0"
set "GRADLE_CMD="
if exist "gradlew.bat" set "GRADLE_CMD=%CD%\gradlew.bat"
if not defined GRADLE_CMD if defined GRADLE_HOME if exist "%GRADLE_HOME%\bin\gradle.bat" set "GRADLE_CMD=%GRADLE_HOME%\bin\gradle.bat"
if not defined GRADLE_CMD for %%G in (gradle.bat) do if not "%%~$PATH:G"=="" set "GRADLE_CMD=%%~$PATH:G"
if not defined GRADLE_CMD if exist "E:\gradle\bin\gradle.bat" set "GRADLE_CMD=E:\gradle\bin\gradle.bat"
if not defined GRADLE_CMD (
  echo [ERROR] Gradle not found. Install Gradle 8.10+ or set GRADLE_HOME.
  pause
  exit /b 1
)
call "%GRADLE_CMD%" --no-daemon clean build
if errorlevel 1 (
  echo [ERROR] Build failed.
  pause
  exit /b 1
)
echo.
echo [SUCCESS] File: build\libs\PackGuardian-1.2.12.jar
pause
