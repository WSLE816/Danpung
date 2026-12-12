#!/system/bin/sh
BIN=/data/nemesis/apps/danpung/bin/DCore
[ -L /data/nemesis ] || [ -L /data/nemesis/apps ] || [ -L /data/nemesis/apps/danpung ] || [ -L /data/nemesis/apps/danpung/bin ] || [ -L "$BIN" ] && exit 1
chmod 0755 "$BIN" 2>/dev/null
exec /data/nemesis/apps/danpung/bin/DCore climate supervise "$@"
