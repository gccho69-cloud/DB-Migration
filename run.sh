#!/bin/sh
# 사용법: ./run.sh [--port 8787] [--host 127.0.0.1] [--data data]
cd "$(dirname "$0")"
exec java -Dfile.encoding=UTF-8 -cp "migstudio.jar:lib/*" migstudio.Server "$@"
