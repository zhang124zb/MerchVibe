#!/usr/bin/env bash
set -euo pipefail

if ! command -v apt-get >/dev/null 2>&1; then
    printf '%s\n' 'Install Python 3.10+, a Java 21+ JDK, PostgreSQL server and client tools, FFmpeg, and a Chinese font using your Linux package manager.' >&2
    exit 1
fi

apt=(apt-get)
if (( EUID != 0 )); then
    apt=(sudo apt-get)
fi

"${apt[@]}" update
"${apt[@]}" install -y ca-certificates python3 openjdk-21-jdk-headless postgresql ffmpeg fonts-noto-cjk
