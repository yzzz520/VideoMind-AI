@echo off
chcp 936 >nul
setlocal enabledelayedexpansion
title VideoMind AI
cd /d "%~dp0"

set "JAR=%~dp0ai-Springboot\target\ai-Springboot-0.0.1-SNAPSHOT.jar"
set "JAVA=D:\soft\Orcalejdk\jdk-21.0.7\bin\java.exe"
set "URL=http://localhost:8080/"

echo ==========================================
echo    VideoMind AI  启动器
echo ==========================================
echo.

if not exist "%JAVA%" (
  echo [错误] 找不到 Java：
  echo        %JAVA%
  echo        请右键编辑本文件，修改 JAVA= 那一行
  echo.
  if not "%VM_NOPAUSE%"=="1" pause
  exit /b 1
)

if not exist "%JAR%" (
  echo [错误] 找不到 jar 文件：
  echo        %JAR%
  echo        请先在 ai-Springboot 目录执行 mvn package
  echo.
  if not "%VM_NOPAUSE%"=="1" pause
  exit /b 1
)

echo [1/4] 检查 8080 端口...
set "FOUND="
for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":8080" ^| findstr "LISTENING"') do (
  echo        发现旧进程 PID %%a，正在结束
  taskkill /PID %%a /F >nul 2>nul
  set "FOUND=1"
)
if not defined FOUND echo        端口空闲

echo [2/4] 启动后端（会弹出 VideoMind Backend 窗口）...
start "VideoMind Backend" "%JAVA%" -jar "%JAR%"

echo [3/4] 等待服务就绪（最多 180 秒）...
set /a N=0
:WAIT
ping -n 3 127.0.0.1 >nul 2>nul
curl -s -o nul --max-time 2 "%URL%" >nul 2>nul
if not errorlevel 1 goto READY
set /a N+=1
if %N% GEQ 60 goto TIMEOUT
if %N%==10 echo        已等待 30 秒，继续等...
if %N%==20 echo        已等待 60 秒，继续等...
if %N%==40 echo        已等待 120 秒，继续等...
goto WAIT

:READY
echo        服务已就绪
echo [4/4] 打开浏览器...
ping -n 2 127.0.0.1 >nul
start "" "%URL%"

echo.
echo ==========================================
echo   已打开 http://localhost:8080
echo   本窗口可以关闭
echo   VideoMind Backend 窗口是后端，关掉即停服
echo ==========================================
echo.
if not "%VM_NOPAUSE%"=="1" pause
exit /b 0

:TIMEOUT
echo.
echo [失败] 180 秒内没等到响应。
echo        请看 VideoMind Backend 窗口最后的报错。
echo.
if not "%VM_NOPAUSE%"=="1" pause
exit /b 1