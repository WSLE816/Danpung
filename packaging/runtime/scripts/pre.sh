#!/system/bin/sh
chmod 0755 ./bin/DCore 2>/dev/null
exec ./bin/DCore hook pre "$@"
