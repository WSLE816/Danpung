#!/system/bin/sh
[ ! -L /data ] && [ ! -L /data/nemesis ] || exit 1
APPS=/data/nemesis/apps
if [ -L "$APPS" ]; then
    # NEMESIS 1.17.4. The marker preserves any trailing newline in the link itself.
    LINK=$(/system/bin/toolbox readlink "$APPS" && print -r -- .) || exit 1
    APPS=/data/nemesis/storage/apps
    [ "$LINK" = "$APPS"$'\n.' ] || exit 1
    [ ! -L /data/nemesis/storage ] && [ ! -L "$APPS" ] && [ -d "$APPS" ] || exit 1
fi
BIN=$APPS/danpung/bin/DCore
[ ! -L "$APPS/danpung" ] && [ ! -L "$APPS/danpung/bin" ] && [ ! -L "$BIN" ] || exit 1
[ -e "$BIN" ] || exit 0
[ -f "$BIN" ] || exit 1
chmod 0755 "$BIN" 2>/dev/null
exec "$BIN" hook postun "$@"
