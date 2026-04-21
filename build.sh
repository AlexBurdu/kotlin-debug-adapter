#!/bin/sh
set -e
cd "$(dirname "$0")"
./gradlew :adapter:installDist -q
