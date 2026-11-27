@echo off
chcp 949 >nul
title MigStudio
cd /d "%~dp0"
if not exist "migstudio.jar" goto nojar
where java >nul 2>nul
if errorlevel 1 goto nojava
echo MigStudio를 시작합니다. 브라우저가 자동으로 열립니다.
echo.
java -cp "migstudio.jar;lib/*" migstudio.Server %*
if not errorlevel 1 goto end
echo.
echo [오류] 프로그램이 비정상 종료했습니다. 위 메시지를 확인하십시오.
echo        Java 17 이상이 필요합니다. 지금 설치된 Java 버전:
java -version
goto fail
:nojar
echo [오류] migstudio.jar가 없습니다. 압축 파일 안에서 바로 실행하지 말고 폴더 전체를 푼 뒤 실행하십시오.
goto fail
:nojava
echo [오류] Java를 찾을 수 없습니다. JDK 17 이상을 설치한 뒤 다시 실행하십시오.
echo        설치 후에도 같은 메시지가 나오면 명령 프롬프트를 새로 열거나 PC를 다시 시작하십시오.
:fail
echo.
pause
exit /b 1
:end
