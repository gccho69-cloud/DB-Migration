#!/bin/sh
# JDK 17 이상이 필요하다. 결과물: migstudio.jar
set -e
cd "$(dirname "$0")"
mkdir -p build/classes
javac --release 17 -encoding UTF-8 -cp "lib/*" -d build/classes src/migstudio/*.java
mkdir -p build/classes/web
cp web/* build/classes/web/
jar --create --file migstudio.jar --main-class migstudio.Server -C build/classes .
echo "빌드 완료: migstudio.jar"
