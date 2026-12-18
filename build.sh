#!/bin/sh
# Builds the command-line afterglow.jar with only a JDK (11 or newer), no window.
# For the desktop app (.app / .exe) use Gradle instead: see README.
set -e
cd "$(dirname "$0")"
rm -rf build/cli && mkdir -p build/cli/classes
javac --release 11 -encoding UTF-8 -d build/cli/classes $(find src/main/java -name '*.java' -not -path '*/ui/*' -not -path '*/update/*' -not -path '*/af/*' -not -path '*/ai/*')
cp -r src/main/resources/. build/cli/classes/
printf 'Main-Class: net.obive.afterglow.Main\n' > build/cli/manifest.txt
jar cfm afterglow.jar build/cli/manifest.txt -C build/cli/classes .
echo "Built afterglow.jar  ->  java -jar afterglow.jar input.png [output.svg]"
