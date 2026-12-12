#!/system/bin/sh
chmod 0755 /data/nemesis/apps/danpung/bin/DCore 2>/dev/null
exec /data/nemesis/apps/danpung/bin/DCore hook preun "$@"
