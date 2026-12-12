#!/system/bin/sh
# Danpung LivePatch Safe Mode emergency USB script.
# Pure KitKat mksh + toolbox only. Never touches /system.
export PATH=/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
umask 077

LP_NEMESIS=/system/xbin/nemesis
LP_LOG=/data/nemesis/danpung-safemode.log
LP_CONTROL=/data/nemesis/danpung-control
LP_NL='
'

lp_log() {
    print -r -- "Danpung SafeMode: $*"
    if [ ! -L /data ] && [ -d /data/nemesis ] && [ ! -L /data/nemesis ] && [ ! -L "$LP_LOG" ]; then
        print -r -- "$(date +%Y-%m-%dT%H:%M:%S 2>/dev/null) $*" >> "$LP_LOG" 2>/dev/null || true
    fi
}

lp_mark_safemode() {
    local _boot _flag=$LP_CONTROL/D.off.safemode _tmp=$LP_CONTROL/D.off.safemode.new.$$
    [ ! -L /data ] && [ ! -L /data/nemesis ] && [ ! -L "$LP_CONTROL" ] || return 1
    { [ -d "$LP_CONTROL" ] || mkdir "$LP_CONTROL"; } && chmod 755 "$LP_CONTROL" || return 1
    [ ! -L "$_flag" ] && { [ ! -e "$_flag" ] || [ -f "$_flag" ]; } || return 1
    [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || return 1
    IFS= read -r _boot < /proc/sys/kernel/random/boot_id || return 1
    case "$_boot" in *[!a-fA-F0-9-]*) return 1 ;; esac
    [ "${#_boot}" -eq 36 ] || return 1
    if print -r -- "v=1 boot=$_boot reason=safemode" > "$_tmp" &&
        chmod 644 "$_tmp" && mv "$_tmp" "$_flag"; then
        return 0
    fi
    rm -f "$_tmp"
    return 1
}

if [ ! -x "$LP_NEMESIS" ]; then
    lp_log "FAIL: $LP_NEMESIS not found"
    exit 1
fi

# Prevent infinite reboot loop when USB stays plugged in after booting into stock safe mode:
# if line 1 reports safe=1 and no target is mounted or farmed, safe mode is already active.
if _lp_status=$("$LP_NEMESIS" livepatch status 2>/dev/null); then
    _lp_line1=${_lp_status%%"$LP_NL"*}
    _lp_rest=
    case "$_lp_status" in
        *"$LP_NL"*) _lp_rest=${_lp_status#*"$LP_NL"} ;;
    esac
    _lp_active=0
    while [ -n "$_lp_rest" ]; do
        case "$_lp_rest" in
            *"$LP_NL"*)
                _lp_ln=${_lp_rest%%"$LP_NL"*}
                _lp_rest=${_lp_rest#*"$LP_NL"}
                ;;
            *)
                _lp_ln=$_lp_rest
                _lp_rest=
                ;;
        esac
        case "$_lp_ln" in
            *" mounted"|*" farmed") _lp_active=1; break ;;
        esac
    done
    case " $_lp_line1 " in
        *" safe=1 "*)
            if [ "$_lp_active" = 0 ]; then
                lp_log "safe mode already active (no mounted/farmed targets); skipping reboot"
                exit 0
            fi
            ;;
    esac
fi

lp_log "enabling NEMESIS LivePatch safe mode"
if ! "$LP_NEMESIS" livepatch safe on; then
    lp_log "FAIL: nemesis livepatch safe on returned non-zero"
    exit 1
fi
lp_mark_safemode || lp_log "could not record D.off.safemode"
lp_log "safe mode enabled; syncing and rebooting to stock"
sync
"$LP_NEMESIS" reboot && exit 0
exec /system/bin/reboot
