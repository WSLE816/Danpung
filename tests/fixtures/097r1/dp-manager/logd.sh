#!/system/bin/sh
# Danpung log v2 supervisor. NEMESIS [service.1] kind=sh mode=background, started at every boot.
# NEMESIS stop is TERM, 200 ms, KILL of this PID only, so waiting must stay interruptible and the
# children must be able to end without this shell: the filter drains by itself on producer EOF.
exec </dev/null >/dev/null 2>&1
cd /
export PATH=/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
export LC_ALL=C
umask 077
case "$0" in /data/nemesis/apps/danpung/dp-manager/logd.sh) ;; *) exit 64 ;; esac
[ -f /data/nemesis/apps/danpung/dp-manager/common.sh ] && [ ! -L /data/nemesis/apps/danpung/dp-manager/common.sh ] || exit 64
. /data/nemesis/apps/danpung/dp-manager/common.sh
ll_path_clean || exit 64
[ ! -L "$0" ] && [ ! -L "$LL_BIN/logfilter.sh" ] && [ ! -L "$LL_BIN/detailfilter.sh" ] || exit 64
ll_root_ok || exit 64
ll_dirs || exit 1
ll_read_boot || exit 1
# Its own process, with its own command line, so that a stuck dumpsys holds nothing of the supervisor.
case "$#:$1:$2" in
    0::) ;;
    2:sampler:"$LL_SEG"/s[0-9]*) ll_product_ok || exit 64; ll_register_self sampler || exit 1; sampler_loop "$2"; exit 0 ;;
    2:conn:"$LL_SEG"/s[0-9]*) ll_product_ok || exit 64; ll_register_self connsnap || exit 1; conn_loop "$2"; exit 0 ;;
    *) exit 64 ;;
esac
ll_owned logd && exit 0
ll_register_self logd || exit 1
# A power cut or a KILL leaves the flag. It stands only while a logger of this boot runs.
ll_aaraw_off

STOP=0 PAUSE_PID= SEGDIR=
state() { print -r -- "$1" 2>/dev/null > "$LL_RUN/state.tmp" && mv "$LL_RUN/state.tmp" "$LL_RUN/state" 2>/dev/null; }
on_term() {
    STOP=1
    # A service stop KILLs this shell 200 ms after the TERM, long before leave. The native tap reads this flag on its own,
    # so it goes here, and the stock iAP2 text lines are put back in a process of their own that the KILL does not reach.
    rm -f "$LL_RAW_FLAG" 2>/dev/null
    ( trap '' HUP TERM; ll_iap2_off ) </dev/null >/dev/null 2>&1 &
    ll_touch "$LL_RUN/stop.request"
    if ll_owned producer; then kill -TERM "$OWN_PID" 2>/dev/null; fi
    if ll_owned detailp; then kill -TERM "$OWN_PID" 2>/dev/null; fi
    [ -z "$PAUSE_PID" ] || kill -TERM "$PAUSE_PID" 2>/dev/null
}
trap on_term TERM INT
trap '' HUP
# An external in the foreground would hold the trap back past the 200 ms window. A trap that has just
# run must not start another wait either.
interruptible() {
    "$@" &
    PAUSE_PID=$!
    [ "$STOP" -ne 0 ] || wait "$PAUSE_PID"
    PAUSE_PID=
}
pause() { interruptible sleep "$1"; }
stopping() { [ "$STOP" -eq 1 ] || [ -e "$LL_RUN/stop.request" ]; }
leave() {
    ll_aaraw_off
    rm -f "$LL_RUN/logd.pid"
    state "$1"
    exit 0
}
wanted() {
    [ ! -f "$LL_SESSION" ] || return 0
    [ "$(ll_mode)" = on ] && ! ll_paused
}

# Nothing may write to or prune the store until a running collect has flushed it or told a logger to go
# on in new segments. We registered before this check and collect marks itself before it reads logd.pid,
# so one of the two always sees the other. The stopping collect may remove our record, hence the second
# registration.
if ll_store_held; then
    while ll_store_held; do
        pause 1
        [ "$STOP" -eq 0 ] || leave stopped
    done
    if ll_owned logd && [ "$OWN_PID" != "$$" ]; then exit 0; fi
    ll_register_self logd || exit 1
fi
# Persist properties and the wall clock settle only after boot.
rm -f "$LL_RUN/stop.request"
while ! ll_boot_ok; do
    pause 2
    [ "$STOP" -eq 0 ] || leave stopped
done
if ! ll_product_ok; then
    rm -f "$LL_RUN/logd.pid"
    exit 64
fi
# Recover any settings.txn stranded by a power cut at boot, even when DanpungManager is never opened and log=off (C1-28).
if [ -f "$LL_TXN" ] && [ ! -L "$LL_TXN" ] && [ -f "$LL_BIN/control.sh" ] && [ ! -L "$LL_BIN/control.sh" ]; then
    interruptible /system/bin/sh "$LL_BIN/control.sh" ui-state
    [ "$STOP" -eq 0 ] || leave stopped
fi
if ! wanted; then
    # A power cut between marker removal and setprop must not leave the app logging. A pause keeps the key.
    [ "$(ll_mode)" = on ] || [ "$(ll_getprop persist.danpung.log)" = 0 ] || ll_set_effective 0
    leave idle
fi
if [ "$(ll_getprop persist.danpung.log)" != 1 ]; then ll_set_effective 1; fi

# A killed earlier supervisor may have left its pipeline running.
ll_stop_pipeline
ll_record_last

start_segment() {
    local _n=0 _meta
    read -r _n 2>/dev/null < "$LL_SEQ"
    case "$_n" in ''|*[!0-9]*) _n=0 ;; esac
    _n=$((_n + 1))
    while :; do
        typeset -Z6 _name=$_n
        SEGDIR=$LL_SEG/s$_name
        [ -e "$SEGDIR" ] || break
        _n=$((_n + 1))
    done
    print -r -- "$_n" > "$LL_SEQ.tmp" && mv "$LL_SEQ.tmp" "$LL_SEQ" || return 1
    mkdir "$SEGDIR" || return 1
    ll_ring_gap
    [ "$LL_GAP" -eq 0 ] || ll_mark ring_gap "seg=s$_name"
    ll_uptime
    _meta="start_wall=$(date 2>/dev/null)
aa_version=$(ll_aa_version)
start_uptime=$LL_UP_RAW
boot_id=$LL_BOOT
mode=$(ll_mode)
session=$([ -f "$LL_SESSION" ] && echo 1 || echo 0)
skip_before=$LL_SKIP
ring_gap=$LL_GAP"
    print -r -- "$_meta" > "$SEGDIR/seg.meta" || return 1
}
start_pipeline() {
    rm -f "$LL_RUN/producer.pid" "$LL_RUN/filter.pid"
    (
        cd / || exit 1
        trap '' HUP
        ll_register_self producer || exit 1
        # A stopper writes this before it reads the records and we write our record before we read this,
        # so a stop in the fork-to-register window is seen by one of the two. The filter then gets EOF.
        [ ! -e "$LL_RUN/stop.request" ] || exit 0
        exec logcat -v threadtime -b main -b system AndroidRuntime:E libc:F DEBUG:I dalvikvm:W \
          ActivityManager:I DanpungLane:V DanpungTheme:I DanpungCpLanes:V DanpungPPSwitch:V DanpungPPOwner:V DanpungMedia:I DanpungPPDelete:V EV6AAC:V \
          AAProjection:V CarPlayService:V MountService:D A2dpStateMachine:D MediaFocusControl:I BTCMStateMachine:I \
          PhoneProjection:D DiPOManager:E DanpungPattern:I MicomAudioManager:D CarPlay_:I GalReceiver:W iAP2:D BTCMService:I \
          TccCarPlay:I hostapd:I dnsmasq:I '*:S'
    ) 2>/dev/null | (
        cd / || exit 1
        trap '' HUP
        ll_register_self filter || exit 1
        if [ -n "$LL_SKIP" ]; then
            exec /system/bin/sh "$LL_BIN/logfilter.sh" "$SEGDIR" "$LL_SKIP"
        fi
        exec /system/bin/sh "$LL_BIN/logfilter.sh" "$SEGDIR"
    ) >/dev/null 2>&1 &
    PIPE_PID=$!
}
# The detail stream. Started and stopped on its own, in the 5 s pass: a change of the option restarts nothing of the numeric pipeline,
# and when this one dies that one goes on. Bounded: it is a diagnostic, not worth a restart loop.
DETAIL_STARTS=0 DETAIL_MAX=5 DETAIL_PID= CONN_PID=
detail_start() {
    local _skip=${LL_SKIP%%\|*} _now
    # logcat re-reads its whole buffer on attach. What it holds from before this start was logged while the option was off,
    # or before the recording: never stored. So the skip is at least now, to the end of this second.
    _now=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
    case "$_now" in
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9])
            if [ -z "$_skip" ] || [[ "$_now.999" > "$_skip" ]]; then _skip=$_now.999; fi ;;
    esac
    rm -f "$LL_RUN/detailp.pid" "$LL_RUN/detailf.pid"
    (
        cd / || exit 1
        trap '' HUP
        ll_register_self detailp || exit 1
        # As with stop.request: an off removes the flag before it reads the records, so one of the two sees the other.
        [ ! -e "$LL_RUN/stop.request" ] && [ -f "$LL_RAW_FLAG" ] || exit 0
        set -f
        exec logcat -v threadtime -b main -b system $LL_DETAIL_TAGS '*:S'
    ) 2>/dev/null | (
        cd / || exit 1
        trap '' HUP
        ll_register_self detailf || exit 1
        if [ -n "$_skip" ]; then
            exec /system/bin/sh "$LL_BIN/detailfilter.sh" "$SEGDIR" "$_skip"
        fi
        exec /system/bin/sh "$LL_BIN/detailfilter.sh" "$SEGDIR"
    ) >/dev/null 2>&1 &
    DETAIL_PID=$!
}
# By the child, not by its record: what has not registered yet is no reason to start a second one.
child_alive() { [ -n "$1" ] && kill -0 "$1" 2>/dev/null; }
detail_sync() {
    ll_aaraw_sync
    [ -f "$LL_RAW_FLAG" ] || return 0
    # An off that ran during it has taken the flag: nothing starts behind it.
    ll_iap2_on || [ -f "$LL_RAW_FLAG" ] || return 0
    if ! child_alive "$DETAIL_PID"; then
        if [ "$DETAIL_STARTS" -ge "$DETAIL_MAX" ]; then
            [ "$DETAIL_STARTS" -ne "$DETAIL_MAX" ] || ll_mark detail_limit "seg=${SEGDIR##*/}"
            DETAIL_STARTS=$((DETAIL_MAX + 1))
        else
            ll_stop_detail
            DETAIL_STARTS=$((DETAIL_STARTS + 1))
            detail_start
        fi
    fi
    if ! child_alive "$CONN_PID"; then
        ( cd / || exit 1; trap '' HUP; exec /system/bin/sh "$LL_BIN/logd.sh" conn "$SEGDIR" ) </dev/null >/dev/null 2>&1 &
        CONN_PID=$!
    fi
}
start_sampler() {
    rm -f "$LL_RUN/sampler.pid"
    ( cd / || exit 1; trap '' HUP; exec /system/bin/sh "$LL_BIN/logd.sh" sampler "$SEGDIR" ) </dev/null >/dev/null 2>&1 &
}
# G1: process identities, a line when one changes. Bounded: a restart loop stops adding at PROC_LINES.
PROC_LAST= PROC_COUNT=0 PROC_LINES=512
proc_note() {
    local _now
    _now=$(ll_procs)
    [ "$_now" != "$PROC_LAST" ] && [ "$PROC_COUNT" -lt "$PROC_LINES" ] || return 0
    PROC_LAST=$_now; PROC_COUNT=$((PROC_COUNT + 1))
    ll_uptime
    print -r -- "up=$LL_UP_RAW $_now" 2>/dev/null >> "$SEGDIR/procs.txt"
}
# A stop may arrive before the stages have registered: what is not on record cannot be stopped, and
# the producer that registers from now on leaves by itself. Our TERM window is 200 ms: being killed here is
# fine, the stop request stays behind.
settle_pipeline() {
    local _try=0
    while [ "$_try" -lt 3 ]; do
        ll_owned filter && ll_owned producer && return 0
        kill -0 "$PIPE_PID" 2>/dev/null || return 0
        sleep 1; _try=$((_try + 1))
    done
}
beat() {
    ll_uptime
    print -r -- "$LL_UP_RAW" 2>/dev/null > "$SEGDIR/hb.tmp" && mv "$SEGDIR/hb.tmp" "$SEGDIR/hb" 2>/dev/null
}
pipeline_alive() {
    ll_owned filter || return 1
    ll_owned producer
}
space_ok() {
    ll_free_mib
    [ "$LL_FREE" -lt 0 ] || [ "$LL_FREE" -ge "$LL_FREE_FLOOR_MIB" ]
}
finish_pipeline() {
    # The producer is gone or going; the filter drains on EOF and owns its statistics.
    settle_pipeline
    ll_stop_pipeline
    beat
    ll_record_last
}

RESTARTS=0 WINDOW=0
state running
while :; do
    stopping && leave stopped
    wanted || leave idle
    # failed save), never while a save holds the store: its flush closed the gate on purpose.
    ll_collecting || [ "$(ll_getprop persist.danpung.log)" = 1 ] || ll_set_effective 1
    ll_collecting || ll_prune ""
    if ! space_ok; then
        ll_mark low_space "free_mib=$LL_FREE"
        leave low_space
    fi
    ll_skip_value
    start_segment || leave failed_segment
    start_pipeline
    DETAIL_STARTS=0
    detail_sync
    _try=0
    while ! ll_owned filter && [ "$_try" -lt 5 ]; do pause 1; _try=$((_try + 1)); done
    start_sampler
    beat
    PROC_LAST= PROC_COUNT=0
    proc_note
    TICK=0
    while :; do
        pause 5
        stopping && break
        pipeline_alive || break
        detail_sync
        TICK=$((TICK + 1))
        if [ "$TICK" -ge 12 ]; then
            TICK=0
            beat
            proc_note
            ll_collecting || ll_prune "$SEGDIR"
            if ! space_ok; then
                ll_mark low_space "free_mib=$LL_FREE seg=${SEGDIR##*/}"
                # Nobody asked for this stop either: a later start in this boot must see what the ring lost.
                ll_note_stop
                finish_pipeline
                leave low_space
            fi
            interruptible sync
        fi
    done
    if stopping; then
        finish_pipeline
        leave stopped
    fi
    # When it died is not known. Before the drain, so that the drain's own time does not hide a wrap.
    ll_note_stop
    finish_pipeline
    # Unexpected end: bounded restarts, at most five in ten minutes, then stay down and say so.
    ll_uptime
    if [ "$((LL_UP - WINDOW))" -ge 600 ]; then WINDOW=$LL_UP; RESTARTS=0; fi
    RESTARTS=$((RESTARTS + 1))
    if [ "$RESTARTS" -gt 5 ]; then
        ll_mark restart_limit "restarts=$RESTARTS seg=${SEGDIR##*/}"
        leave restart_limit
    fi
    ll_mark pipeline_restart "restarts=$RESTARTS seg=${SEGDIR##*/}"
    _try=0
    while [ "$_try" -lt "$RESTARTS" ]; do
        pause 5
        stopping && leave stopped
        _try=$((_try + 1))
    done
done
