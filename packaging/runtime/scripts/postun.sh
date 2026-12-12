#!/system/bin/sh
[ -e "/data/nemesis/apps/danpung/bin/DCore" ] || exit 0
chmod 0755 /data/nemesis/apps/danpung/bin/DCore 2>/dev/null
exec /data/nemesis/apps/danpung/bin/DCore hook postun "$@"
