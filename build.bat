@echo off
rem JDK 17 이상이 필요하다. 결과물: migstudio.jar
cd /d "%~dp0"
if not exist build\classes mkdir build\classes
javac --release 17 -encoding UTF-8 -cp "lib/*" -d build\classes src\migstudio\*.java || exit /b 1
if not exist build\classes\web mkdir build\classes\web
copy /y web\* build\classes\web\ >nul
jar --create --file migstudio.jar --main-class migstudio.Server -C build\classes . || exit /b 1
echo 빌드 완료: migstudio.jar
