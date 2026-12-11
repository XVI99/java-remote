@echo off
rem Runs a bash script inside the MSYS2 UCRT64 environment without opening a window or changing the system PATH.
rem Usage: run-ucrt64.cmd <posix-path-to-script.sh>
if "%~1"=="" exit /b 2
call "D:\DevTools\msys64\msys2_shell.cmd" -ucrt64 -defterm -no-start -here -c "bash %~1"
exit /b %ERRORLEVEL%
