@echo off
rem Compiles the OBD engine and runs its tests on the PC (no phone, no Gradle needed).
setlocal
cd /d "%~dp0"
if defined JAVA_HOME (set "JAVAC=%JAVA_HOME%\bin\javac.exe") else set "JAVAC=javac"
if exist "C:\Program Files\Android\Android Studio\jbr\bin\javac.exe" set "JAVAC=C:\Program Files\Android\Android Studio\jbr\bin\javac.exe"
set "OUT=%TEMP%\obd-engine-tests"
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%"
"%JAVAC%" --release 17 -encoding UTF-8 -d "%OUT%" app\src\main\java\dev\obdgarage\engine\*.java engine-tests\dev\obdgarage\engine\*.java || exit /b 1
"%JAVAC%" --version >nul 2>&1
for %%J in ("%JAVAC%") do set "JAVA=%%~dpJjava.exe"
if not exist "%JAVA%" set "JAVA=java"
"%JAVA%" -cp "%OUT%" dev.obdgarage.engine.EngineTests
exit /b %errorlevel%
