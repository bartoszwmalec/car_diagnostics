@echo off
setlocal
set "PYTHONPATH=%~dp0"
py -3 -m obd_garage %*
if "%~1"=="" pause
