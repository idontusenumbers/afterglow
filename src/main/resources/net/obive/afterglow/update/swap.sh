#!/bin/sh
# Afterglow update helper for macOS and Linux. The app starts this, then quits.
#
#   swap.sh PID TARGET NEW STAGING
#
# Waits for the app (PID) to quit, moves the installed app (TARGET) aside into STAGING/previous, moves the
# unpacked update (NEW) into its place, and starts it. The new version writes STAGING/started once its window
# is up; then the old copy and STAGING are deleted. If the new version does not start within AFTERGLOW_WAIT
# seconds (default 120), or any move fails, the old version is put back and started again, and STAGING/result
# says what went wrong (the app shows it).
#
# AFTERGLOW_LAUNCH, for tests only: a shell command run instead of opening the app ($1 is the app's path).

pid=$1
target=$2
new=$3
staging=$4
name=$(basename "$target")
backup="$staging/previous/$name"
wait_secs=${AFTERGLOW_WAIT:-120}

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*"; }

launch() {
    log "starting $1"
    if [ -n "$AFTERGLOW_LAUNCH" ]; then
        sh -c "$AFTERGLOW_LAUNCH" launch "$1"
    elif [ "$(uname)" = Darwin ]; then
        open "$1"
    else
        nohup "$1/bin/Afterglow" >/dev/null 2>&1 &
    fi
}

finish() {
    log "result: $1"
    printf '%s\n' "$1" > "$staging/result.tmp" && mv -f "$staging/result.tmp" "$staging/result"
}

stop_target() {
    [ -n "$AFTERGLOW_LAUNCH" ] && return
    pkill -f "$target/Contents/MacOS/" 2>/dev/null
    pkill -f "$target/bin/Afterglow" 2>/dev/null
    sleep 1
}

# 1. Wait up to 60 seconds for the app to quit.
i=0
while kill -0 "$pid" 2>/dev/null; do
    i=$((i + 1))
    if [ $i -gt 300 ]; then
        rm -rf "$new"
        finish "failed: Afterglow did not quit, so the update was not installed."
        exit 1
    fi
    sleep 0.2
done
log "app $pid has quit"

# 2. Swap the old version for the new one.
rm -rf "$staging/previous" "$staging/started" "$staging/result"
mkdir -p "$staging/previous"
if ! mv "$target" "$backup"; then
    rm -rf "$new"
    finish "failed: the old version could not be moved aside, so the update was not installed."
    launch "$target"
    exit 1
fi
if ! mv "$new" "$target"; then
    mv "$backup" "$target"
    finish "failed: the new version could not be moved into place, so the old version was kept."
    launch "$target"
    exit 1
fi
if [ "$(uname)" = Darwin ]; then
    # The app is unsigned: without this, Gatekeeper would block the new copy if it carried a quarantine flag.
    xattr -dr com.apple.quarantine "$target" 2>/dev/null
fi
log "installed the new version"
launch "$target"

# 3. Wait for the new version to say it started; otherwise put the old one back.
i=0
while [ ! -f "$staging/started" ]; do
    i=$((i + 1))
    if [ $i -gt $((wait_secs * 5)) ]; then
        log "the new version did not start; rolling back"
        stop_target
        mkdir -p "$staging/broken"
        mv "$target" "$staging/broken/$name" && mv "$backup" "$target"
        rm -rf "$staging/broken" "$staging/previous" "$staging/new"
        finish "rolled-back: the new version did not start, so the previous version was put back."
        launch "$target"
        exit 1
    fi
    sleep 0.2
done
log "the new version started; cleaning up"
rm -rf "$staging"
exit 0
