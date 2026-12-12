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
for _parent in /data /data/nemesis /data/nemesis/apps /data/nemesis/apps/danpung /data/nemesis/apps/danpung/dp-manager; do
    [ ! -L "$_parent" ] || exit 64
done
[ -f /data/nemesis/apps/danpung/dp-manager/common.sh ] && [ ! -L /data/nemesis/apps/danpung/dp-manager/common.sh ] || exit 64
. /data/nemesis/apps/danpung/dp-manager/common.sh
LL_BASIC_TAGS='AndroidRuntime:E libc:F DEBUG:I dalvikvm:W
ActivityManager:I DanpungLane:V DanpungTheme:I DanpungCpLanes:V DanpungPPSwitch:V DanpungPPOwner:V DanpungBt:I DanpungMedia:I DanpungPPDelete:V EV6AAC:V
AAProjection:V CarPlayService:V MountService:D A2dpStateMachine:D MediaFocusControl:I BTCMStateMachine:I
PhoneProjection:D DiPOManager:E DanpungPattern:I MicomAudioManager:D CarPlay_:I GalReceiver:W iAP2:D BTCMService:I
TccCarPlay:I hostapd:I dnsmasq:I'

epoch_snapshot() {
    local _role=$1 _date=$2 _cap="$2 $3.999" _day _clock _rest _last= _reader= _stop=0 _count=0 _deadline
    set -f
    case "$_role:$_date:$3" in
        basic:[0-1][0-9]-[0-3][0-9]:[0-2][0-9]:[0-5][0-9]:[0-5][0-9])
            set -- -d -v threadtime -b system $LL_BASIC_TAGS '*:S' ;;
        detail:[0-1][0-9]-[0-3][0-9]:[0-2][0-9]:[0-5][0-9]:[0-5][0-9])
            set -- -d -v threadtime -b system $LL_DETAIL_TAGS '*:S' ;;
        *) return 1 ;;
    esac
    ll_uptime || return 1
    _deadline=$((LL_UP + 2))
    trap '_stop=1; [ -z "$_reader" ] || kill -KILL "$_reader" 2>/dev/null' TERM INT
    ( exec logcat "$@" ) |&
    _reader=$!
    # Busy KitKat rings may never give logcat its 5 ms idle timeout. Cap a
    # continuously producing -d reader, then reap it.
    while [ "$_stop" -eq 0 ]; do
        if read -r -p -t 1 _day _clock _rest; then
            case "$_day $_clock" in
                [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9])
                    if [ "$_day" = "$_date" ] && [[ ! "$_day $_clock" > "$_cap" ]]; then
                        if [ -z "$_last" ] || [[ "$_day $_clock" > "$_last" ]]; then _last="$_day $_clock"; fi
                    fi ;;
            esac
            _count=$((_count + 1))
            [ "$((_count & 31))" -eq 0 ] || continue
        elif ! kill -0 "$_reader" 2>/dev/null; then
            break
        fi
        ll_uptime && [ "$LL_UP" -lt "$_deadline" ] || _stop=1
    done
    [ "$_stop" -eq 0 ] || kill -KILL "$_reader" 2>/dev/null
    wait "$_reader" || return 1
    [ "$_stop" -eq 0 ] && print -ru3 -- "${_last:-empty}"
}
case "$#:$1" in
    0:|2:conn) ll_sched_bg ;;
    2:sampler) ll_sched_apps ;;
esac
ll_path_clean || exit 64
[ ! -L "$0" ] && [ ! -L "$LL_BIN/logfilter.sh" ] && [ ! -L "$LL_BIN/detailfilter.sh" ] || exit 64
ll_root_ok || exit 64
case "$#:$1:$2" in
    4:epoch:basic|4:epoch:detail) epoch_snapshot "$2" "$3" "$4"; exit $? ;;
esac
ll_dirs || exit 1
ll_read_boot || exit 1
# 이전 세그먼트의 작업자가 다음 감독자에 붙어 기록하지 않도록 소유자도 대조한다.
case "$1:${DANPUNG_FILTER_OWNER:-}" in
    sampler:[0-9]*|conn:[0-9]*)
        ll_owned() {
            ll_owned_file "$LL_RUN/$1.pid" || return 1
            [ "$1" != logd ] || [ "$OWN_PID" = "$DANPUNG_FILTER_OWNER" ]
        }
        ;;
esac
# Its own process, with its own command line, so that a stuck dumpsys holds nothing of the supervisor.
case "$#:$1:$2" in
    0::) ;;
    2:sampler:"$LL_SEG"/s[0-9]*) ll_product_ok || exit 64; ll_register_self sampler || exit 1; sampler_loop "$2"; exit 0 ;;
    2:conn:"$LL_SEG"/s[0-9]*) ll_product_ok || exit 64; ll_register_self connsnap || exit 1; conn_loop "$2"; exit 0 ;;
    *) exit 64 ;;
esac
state() {
    local _stat _p=$$
    if IFS= read -r _stat 2>/dev/null < /proc/self/stat; then _p=${_stat%% *}; fi
    print -r -- "$1" 2>/dev/null > "$LL_RUN/state.tmp.$_p" && mv "$LL_RUN/state.tmp.$_p" "$LL_RUN/state" 2>/dev/null
}
d_logd_retryable() {
    local _fuse=$LL_CONF_DIR/dcrash.logd _saved _count _extra
    D_LOGD_COUNT=0
    [ ! -L "$_fuse" ] || return 1
    [ -e "$_fuse" ] || return 0
    [ -f "$_fuse" ] && read -r _saved _count _extra 2>/dev/null < "$_fuse" || return 1
    [ "$_saved" = "$LL_BOOT" ] || return 0
    [ -z "$_extra" ] || return 1
    case "$_count" in 0|1) D_LOGD_COUNT=$_count ;; *) return 1 ;; esac
}
dcore_allowed() {
    local _core=$1 _k
    [ ! -L "$LL_APP" ] && [ ! -L "$LL_APP/bin" ] && [ -f "$_core" ] && [ ! -L "$_core" ] || return 1
    [ "$2" = supervise ] || [ -x "$_core" ] || return 1
    [ ! -L "$LL_CONF_DIR" ] || return 1
    for _k in D.off D.off.safemode DCore.off DLogd.off; do
        [ ! -e "$LL_CONF_DIR/$_k" ] && [ ! -L "$LL_CONF_DIR/$_k" ] || return 1
    done
    d_logd_retryable || return 1
    return 0
}
# background 서비스는 NEMESIS가 재시작하지 않는다. 첫 실패를 관리 앱과
# 같은 종단값 2로 표시하여 다음 기동과 셸 log-epoch에서도 폴백을 유지한다.
dlogd_fuse() {
    local _tmp=$LL_CONF_DIR/.dcrash.logd.new.$$ _fuse=$LL_CONF_DIR/dcrash.logd
    [ ! -L "$LL_CONF_DIR" ] && d_logd_retryable || return
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return
    (set -C; print -r -- "$LL_BOOT 2" > "$_tmp") &&
        chmod 644 "$_tmp" && mv "$_tmp" "$_fuse" || rm -f "$_tmp"
}
dlogd_stop_current() {
    local _line
    [ -f "$LL_RUN/stop.request" ] && [ ! -L "$LL_RUN/stop.request" ] &&
        IFS= read -r _line < "$LL_RUN/stop.request" && [ "$_line" = "$DLOGD_STOP_ID" ]
}
dlogd_term() {
    [ "$DLOGD_STOP" = 0 ] || return
    DLOGD_STOP=1
    # 이미 등록한 자식의 소유 토큰은 collect의 직접 정지 요청과도 호환된다.
    local _record=
    if [ -f "$LL_RUN/logd.pid" ] && [ ! -L "$LL_RUN/logd.pid" ]; then
        IFS= read -r _record 2>/dev/null < "$LL_RUN/logd.pid"
    fi
    case "$_record" in "$DLOGD_CHILD "*)
        DLOGD_STOP_ID=$_record ;; *) DLOGD_STOP_ID="$$ 0 $LL_BOOT" ;;
    esac
    [ -z "$DLOGD_CHILD" ] || kill -TERM "$DLOGD_CHILD" 2>/dev/null
    [ ! -L "$LL_RUN/stop.request" ] && { [ ! -e "$LL_RUN/stop.request" ] || [ -f "$LL_RUN/stop.request" ]; } || return
    print -r -- "$DLOGD_STOP_ID" > "$LL_RUN/stop.request" || return
    (
        trap '' HUP TERM INT
        dlogd_stop_current || exit 0
        ll_register_self dlogd-drain || exit 1
        ll_sched_apps
        if ll_owned dfilter && [ "$OWN_PID" = "$DLOGD_CHILD" ]; then ll_sched_apps "$OWN_PID"; fi
        ll_iap2_off dlogd_stop_current
        dlogd_stop_current && ll_aaraw_off
        # 자식이 늦게 쓴 상태가 stopped를 덮거나 강제 종료 기록이 남지 않게 한다.
        if [ -n "$_record" ] && [ "$_record" = "$DLOGD_STOP_ID" ] && dlogd_stop_current; then
            ll_stop_record "$_record" 20
            local _last=
            if [ -f "$LL_RUN/logd.pid" ] && [ ! -L "$LL_RUN/logd.pid" ]; then
                IFS= read -r _last < "$LL_RUN/logd.pid"
                [ "$_last" != "$_record" ] || ll_record_live "$_record" || rm -f "$LL_RUN/logd.pid"
            fi
        fi
        dlogd_stop_current && state stopped
        rm -f "$LL_RUN/dlogd-drain.pid"
    ) </dev/null >/dev/null 2>&1 &
}
reattach_read() {
    local _file=$LL_RUN/$1 _line= _day
    REATTACH_DAY=
    [ -f "$_file" ] && [ ! -L "$_file" ] || return 1
    IFS= read -r _line 2>/dev/null < "$_file" || return 1
    case "$_line" in "$LL_BOOT "*) _day=${_line#* } ;; *) return 1 ;; esac
    case "$_day" in
        0[1-9]-0[1-9]|1[012]-0[1-9]|0[1-9]-[12][0-9]|1[012]-[12][0-9]|\
        0[13456789]-30|1[012]-30|0[13578]-31|1[02]-31) REATTACH_DAY=$_day; return 0 ;;
    esac
    return 1
}
supervise_dlogd() {
    local _core=$LL_APP/bin/DCore _rc
    dcore_allowed "$_core" supervise || return
    { [ -d "$LL_CONF_DIR" ] || mkdir "$LL_CONF_DIR"; } && chmod 755 "$LL_CONF_DIR" || return
    [ -x "$_core" ] || chmod 0755 "$_core" 2>/dev/null
    DLOGD_STOP=0 DLOGD_CHILD=
    trap dlogd_term HUP TERM INT
    "$_core" logd supervise --svc logd.sh &
    DLOGD_CHILD=$!
    # fork와 자식 PID 저장 사이에 TERM이 온 경우도 전달한다.
    if [ "$DLOGD_STOP" != 0 ]; then kill -TERM "$DLOGD_CHILD" 2>/dev/null; exit 0; fi
    wait "$DLOGD_CHILD"
    _rc=$?
    DLOGD_CHILD=
    [ "$DLOGD_STOP" = 0 ] || exit 0
    case "$_rc" in
        0) exit 0 ;;
        75)
            # 후임 셸이 낡은 요청 파일을 지우기 전에, 같은 부팅의 달력 인계만 받는다.
            if reattach_read reattach.request || reattach_read reattach.detail; then
                DLOGD_HANDOFF_DAY=$REATTACH_DAY
            fi ;;
        *) dlogd_fuse ;;
    esac
    ll_iap2_off
    ll_aaraw_off
    [ "$DLOGD_STOP" = 0 ] || exit 0
    trap - HUP TERM INT
}
while ll_owned dlogd-drain; do sleep 1; done
ll_owned logd && exit 0
DLOGD_HANDOFF_DAY=
supervise_dlogd
ll_owned logd && exit 0
ll_register_self logd || exit 1
state starting || exit 1
rm -f "$LL_RUN/dfilter.pid" "$LL_RUN/ddetailf.pid" || exit 1
LOGD_ID=
IFS= read -r LOGD_ID 2>/dev/null < "$LL_RUN/logd.pid"

STOP=0 REATTACH_WAKE=0 PAUSE_PID= SLEEP_PID= SEGDIR= DRAIN_SPAWNED=0 HANDOFF_MODE= HANDOFF_DAY= DETAIL_HANDOFF= DETAIL_REATTACH_DAY= PIPE_PID=
if [ -n "$DLOGD_HANDOFF_DAY" ]; then
    HANDOFF_MODE=reattach HANDOFF_DAY=$DLOGD_HANDOFF_DAY
fi
logd_still_ours() {
    local _cur=
    [ -n "$LOGD_ID" ] && [ -e "$LL_RUN/stop.request" ] || return 1
    IFS= read -r _cur 2>/dev/null < "$LL_RUN/logd.pid" || return 1
    [ "$_cur" = "$LOGD_ID" ]
}
on_term() {
    print -r -- "$LOGD_ID" 2>/dev/null > "$LL_RUN/stop.request"
    STOP=1
    [ -z "$PAUSE_PID" ] || kill -TERM "$PAUSE_PID" 2>/dev/null
    # A service stop KILLs this bg shell 200 ms after TERM. Promote one detached
    # subshell to /apps nice 0 so drain, child cleanup and ll_iap2_off finish
    # even after SIGKILL without clobbering a restarted supervisor.
    if [ "$DRAIN_SPAWNED" -eq 0 ]; then
        DRAIN_SPAWNED=1
        (
            trap '' HUP TERM INT
            ll_sched_apps
            logd_still_ours || exit 0
            local _r _f_rec= _df_rec= _f2_rec= _df2_rec= _recs= _late= _p_rec= _t=0 _nl='
'
            # Snapshot child records using pure builtins while logd.pid is still ours,
            # then re-check ownership before touching flags, cgroups, signals or props.
            IFS= read -r _f_rec 2>/dev/null < "$LL_RUN/filter.pid"
            IFS= read -r _df_rec 2>/dev/null < "$LL_RUN/detailf.pid"
            for _r in producer detailp connsnap conndump connsvc pcm sampler dump; do
                _p_rec=
                IFS= read -r _p_rec 2>/dev/null < "$LL_RUN/$_r.pid"
                [ -z "$_p_rec" ] || _recs="$_recs$_p_rec$_nl"
            done
            logd_still_ours || exit 0
            rm -f "$LL_RAW_FLAG" 2>/dev/null
            if [ -n "$_f_rec" ] && ll_record_live "$_f_rec"; then ll_sched_apps "$OWN_PID"; fi
            if [ -n "$_df_rec" ] && ll_record_live "$_df_rec"; then ll_sched_apps "$OWN_PID"; fi
            _late=$_recs
            while [ -n "$_late" ]; do
                _p_rec=${_late%%"$_nl"*}
                _late=${_late#*"$_nl"}
                [ -n "$_p_rec" ] && ll_record_live "$_p_rec" && kill -TERM "$OWN_PID" 2>/dev/null
            done
            logd_still_ours || exit 0
            ll_iap2_off logd_still_ours
            _late=$_recs
            while [ -n "$_late" ]; do
                _p_rec=${_late%%"$_nl"*}
                _late=${_late#*"$_nl"}
                [ -z "$_p_rec" ] || ll_stop_record "$_p_rec" 2
            done
            logd_still_ours || exit 0
            _t=0
            while [ "$_t" -lt 2 ] && ll_record_live "$LOGD_ID"; do
                logd_still_ours || exit 0
                sleep 1; _t=$((_t + 1))
            done
            if ! ll_record_live "$LOGD_ID" && logd_still_ours; then
                # Single non-blocking snapshot of any child spawned in the 200 ms TERM->KILL window.
                _f2_rec= _df2_rec= _late=
                IFS= read -r _f2_rec 2>/dev/null < "$LL_RUN/filter.pid"
                IFS= read -r _df2_rec 2>/dev/null < "$LL_RUN/detailf.pid"
                for _r in producer detailp connsnap conndump connsvc pcm sampler dump; do
                    _p_rec=
                    IFS= read -r _p_rec 2>/dev/null < "$LL_RUN/$_r.pid"
                    [ -z "$_p_rec" ] || _late="$_late$_p_rec$_nl"
                done
                logd_still_ours || exit 0
                rm -f "$LL_RAW_FLAG" 2>/dev/null
                [ -z "$_f2_rec" ] || _f_rec=$_f2_rec
                [ -z "$_df2_rec" ] || _df_rec=$_df2_rec
                if [ -n "$_f_rec" ] && ll_record_live "$_f_rec"; then ll_sched_apps "$OWN_PID"; fi
                if [ -n "$_df_rec" ] && ll_record_live "$_df_rec"; then ll_sched_apps "$OWN_PID"; fi
                _recs=$_late
                while [ -n "$_recs" ]; do
                    _p_rec=${_recs%%"$_nl"*}
                    _recs=${_recs#*"$_nl"}
                    [ -n "$_p_rec" ] && ll_record_live "$_p_rec" && kill -TERM "$OWN_PID" 2>/dev/null
                done
                while [ -n "$_late" ]; do
                    _p_rec=${_late%%"$_nl"*}
                    _late=${_late#*"$_nl"}
                    [ -z "$_p_rec" ] || ll_stop_record "$_p_rec" 2
                done
                _t=0
                while [ "$_t" -lt 5 ]; do
                    { [ -n "$_f_rec" ] && ll_record_live "$_f_rec"; } ||
                        { [ -n "$_df_rec" ] && ll_record_live "$_df_rec"; } || break
                    logd_still_ours || exit 0
                    sleep 1; _t=$((_t + 1))
                done
                logd_still_ours || exit 0
                [ -z "$_f_rec" ] || ll_stop_record "$_f_rec" 2
                [ -z "$_df_rec" ] || ll_stop_record "$_df_rec" 2
                logd_still_ours || exit 0
                ll_iap2_off logd_still_ours
                logd_still_ours || exit 0
                ll_record_last
                logd_still_ours || exit 0
                state stopped
                logd_still_ours || exit 0
                rm -f "$LL_RUN/logd.pid" 2>/dev/null
            fi
        ) </dev/null >/dev/null 2>&1 &
    fi
}
on_reattach() {
    REATTACH_WAKE=1
    [ -z "$SLEEP_PID" ] || kill -TERM "$SLEEP_PID" 2>/dev/null
}
trap on_term TERM INT
trap on_reattach USR1
trap '' HUP
# A power cut or a KILL leaves the flag. It stands only while a logger of this boot runs.
ll_aaraw_off
# An external in the foreground would hold the trap back past the 200 ms window. A trap that has just
# run must not start another wait either.
interruptible() {
    "$@" &
    PAUSE_PID=$!
    [ "$STOP" -ne 0 ] || wait "$PAUSE_PID"
    PAUSE_PID=
}
pause() {
    [ "$STOP" -eq 0 ] && [ "$REATTACH_WAKE" -eq 0 ] || return 0
    sleep "$1" &
    PAUSE_PID=$! SLEEP_PID=$!
    if [ "$STOP" -ne 0 ] || [ "$REATTACH_WAKE" -ne 0 ]; then
        kill -TERM "$PAUSE_PID" 2>/dev/null
        wait "$PAUSE_PID" 2>/dev/null
    else
        wait "$PAUSE_PID"
    fi
    PAUSE_PID= SLEEP_PID=
}
stopping() { [ "$STOP" -eq 1 ] || [ -e "$LL_RUN/stop.request" ]; }
leave() {
    local _cur=
    ll_aaraw_off
    IFS= read -r _cur 2>/dev/null < "$LL_RUN/logd.pid"
    if [ -z "$LOGD_ID" ] || [ "$_cur" = "$LOGD_ID" ]; then
        state "$1"
        IFS= read -r _cur 2>/dev/null < "$LL_RUN/logd.pid"
        [ -z "$LOGD_ID" ] || [ "$_cur" != "$LOGD_ID" ] || rm -f "$LL_RUN/logd.pid" 2>/dev/null
    fi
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
        REATTACH_WAKE=0
        pause 1
        [ "$STOP" -eq 0 ] || leave stopped
    done
    if ll_owned logd && [ "$OWN_PID" != "$$" ]; then exit 0; fi
    ll_register_self logd || exit 1
    _new_id=
    IFS= read -r _new_id 2>/dev/null < "$LL_RUN/logd.pid"
    [ -z "$_new_id" ] || LOGD_ID=$_new_id
fi
# Persist properties and the wall clock settle only after boot.
[ "$STOP" -eq 0 ] || leave stopped
if [ -e "$LL_RUN/stop.request" ] || [ -L "$LL_RUN/stop.request" ]; then
    _sr=
    IFS= read -r _sr 2>/dev/null < "$LL_RUN/stop.request"
    if [ -z "$LOGD_ID" ] || [ "$_sr" != "$LOGD_ID" ]; then
        [ "$STOP" -eq 0 ] || leave stopped
        rm -f "$LL_RUN/stop.request" 2>/dev/null
        if [ "$STOP" -ne 0 ]; then
            print -r -- "$LOGD_ID" 2>/dev/null > "$LL_RUN/stop.request"
            leave stopped
        fi
    fi
fi
[ "$STOP" -eq 0 ] || leave stopped
rm -f "$LL_RUN/reattach.request" "$LL_RUN/reattach.detail" 2>/dev/null
while ! ll_boot_ok; do
    REATTACH_WAKE=0
    pause 2
    [ "$STOP" -eq 0 ] || leave stopped
done
[ "$STOP" -eq 0 ] || leave stopped
if ! ll_product_ok; then
    rm -f "$LL_RUN/logd.pid"
    exit 64
fi
# Recover any settings.txn stranded by a power cut at boot, even when DanpungManager is never opened and log=off (C1-28).
if [ -f "$LL_TXN" ] && [ ! -L "$LL_TXN" ] && [ -f "$LL_BIN/control.sh" ] && [ ! -L "$LL_BIN/control.sh" ]; then
    interruptible /system/bin/sh "$LL_BIN/control.sh" ui-state
    [ "$STOP" -eq 0 ] || leave stopped
fi
[ "$STOP" -eq 0 ] || leave stopped
if ! wanted; then
    # A power cut between marker removal and setprop must not leave the app logging. A pause keeps the key.
    [ "$(ll_mode)" = on ] || [ "$(ll_getprop persist.danpung.log)" = 0 ] || ll_set_effective 0
    leave idle
fi
[ "$STOP" -eq 0 ] || leave stopped
if [ "$(ll_getprop persist.danpung.log)" != 1 ]; then ll_set_effective 1; fi

# A killed earlier supervisor may have left its pipeline running.
ll_stop_pipeline
ll_record_last

reattach_any() {
    if [ -n "$DETAIL_REATTACH_DAY" ]; then
        REATTACH_DAY=$DETAIL_REATTACH_DAY
        return 0
    fi
    reattach_read reattach.request || reattach_read reattach.detail
}
has_stop_wall() {
    local _line=
    IFS= read -r _line 2>/dev/null < "$LL_STOP_WALL" || return 1
    case "$_line" in "$LL_BOOT "*) return 0 ;; esac
    return 1
}
read_epoch_snapshot() {
    local _file="$LL_RUN/epoch.$$.stamp"
    [ ! -L "$_file" ] || return 1
    interruptible /system/bin/sh "$LL_BIN/logd.sh" epoch "$1" "$2" "$3" 3> "$_file"
    EPOCH_LAST=
    IFS= read -r EPOCH_LAST < "$_file"
    rm -f "$_file"
    [ -n "$EPOCH_LAST" ] && ! stopping
}
start_epoch() {
    local _now _core=$LL_APP/bin/DCore _rc _tmp _fuse=$LL_CONF_DIR/dcrash.logd EPOCH_LAST
    _now=$(date '+%m-%d %H:%M:%S') || return 1
    case "$_now" in [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9]) ;; *) return 1 ;; esac
    # Acquire system-ring floor BEFORE writing the marker so a stalled probe emits nothing
    # and a same-day rollback cannot bake a future EPOCH_LAST > _now into EPOCH_FLOOR.
    read_epoch_snapshot "$2" "${_now%% *}" "${_now#* }" || return 1
    EPOCH_FLOOR=$_now.000
    if [ "$EPOCH_LAST" != empty ] && [[ "$EPOCH_LAST" > "$EPOCH_FLOOR" ]]; then
        EPOCH_FLOOR=$EPOCH_LAST
    fi
    EPOCH_TOKEN=$LL_BOOT:$1:$$
    if dcore_allowed "$_core"; then
        if "$_core" log-epoch "$EPOCH_TOKEN"; then
            EPOCH_COUNT=2
        else
            _rc=$?
            case "$_rc" in
                75|126|127) ;;
                *)
                    if [ ! -L "$LL_CONF_DIR" ] && { [ -d "$LL_CONF_DIR" ] || mkdir "$LL_CONF_DIR" 2>/dev/null; } &&
                       chmod 755 "$LL_CONF_DIR" 2>/dev/null && d_logd_retryable; then
                        _tmp=$LL_CONF_DIR/.dcrash.logd.new.$$
                        if [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ]; then
                            (set -C; print -r -- "$LL_BOOT $((D_LOGD_COUNT + 1))" > "$_tmp") 2>/dev/null &&
                                chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$_fuse" 2>/dev/null || rm -f "$_tmp" 2>/dev/null
                        fi
                    fi ;;
            esac
            EPOCH_TOKEN=$EPOCH_TOKEN.fb
            EPOCH_COUNT=1
            /system/bin/log -p i -t DanpungLogEpoch "$EPOCH_TOKEN" || return 1
        fi
    else
        EPOCH_COUNT=1
        /system/bin/log -p i -t DanpungLogEpoch "$EPOCH_TOKEN" || return 1
    fi
}

start_segment() {
    local _n=0 _meta PCM_MS= _handoff=$HANDOFF_MODE _handoff_day=$HANDOFF_DAY _cont=0 _detail_on=0
    HANDOFF_MODE= HANDOFF_DAY= DETAIL_HANDOFF=
    EPOCH_TOKEN= EPOCH_FLOOR= EPOCH_COUNT= LL_SKIP=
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
    # Start before any ring scan. A blocked Binder snapshot in sampler_loop
    # cannot stall this worker. Bound the ready handshake.
    pcm_clock
    (
        ll_sched_apps
        ll_register_self pcm || exit 1
        [ ! -e "$LL_RUN/stop.request" ] || exit 0
        pcm_watch "$SEGDIR" "$PCM_MS"
    ) |&
    IFS= read -r -p -t 1 _pcm_ready
    if [ "$_handoff" != reattach ]; then
        if has_stop_wall || { ll_collecting && [ -e "$LL_RUN/lock/resume" ]; }; then
            _cont=1
        fi
    fi
    ll_ring_gap
    [ "$LL_GAP" -eq 0 ] || ll_mark ring_gap "seg=s$_name"
    if [ "$(ll_getprop persist.danpung.detail.log)" = 1 ]; then
        _detail_on=1
    else
        rm -f "$LL_RUN/detail.active" "$LL_RUN/last.detail.stamp" 2>/dev/null
    fi
    if [ "$_handoff" = reattach ]; then
        EPOCH_FLOOR="$_handoff_day 00:00:00.000"
        LL_SKIP="$EPOCH_FLOOR|0"
        [ "$_detail_on" -ne 1 ] || DETAIL_HANDOFF="$EPOCH_FLOOR|0"
    elif [ "$_cont" -eq 1 ]; then
        ll_skip_value
        if [ -n "$LL_SKIP" ]; then
            EPOCH_FLOOR=${LL_SKIP%%\|*}
        fi
        if [ "$_detail_on" -eq 1 ]; then
            ll_detail_skip_value
            [ -z "$LL_DETAIL_SKIP" ] || DETAIL_HANDOFF=$LL_DETAIL_SKIP
        fi
    fi
    if [ -z "$LL_SKIP" ]; then
        local _epoch_try=0 _epoch_delay=1 _epoch_seg=s$_name
        until start_epoch "$_epoch_seg" basic; do
            # A broken writer/snapshot cannot grant Live eligibility. A later healthy
            # acquisition gets a new token, including after a partial dual-ring write.
            stopping && return 1
            REATTACH_WAKE=0
            pause "$_epoch_delay"
            stopping && return 1
            _epoch_try=$((_epoch_try + 1))
            [ "$_epoch_delay" -ge 5 ] || _epoch_delay=$((_epoch_delay + 1))
            _epoch_seg=s$_name.retry$_epoch_try
        done
        # The current recording starts after this boundary even on the first start of a boot.
        LL_SKIP="$EPOCH_FLOOR|0"
    fi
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
        ll_sched_bg
        ll_register_self producer || exit 1
        # A stopper writes this before it reads the records and we write our record before we read this,
        # so a stop in the fork-to-register window is seen by one of the two. The filter then gets EOF.
        [ ! -e "$LL_RUN/stop.request" ] || exit 0
        set -f
        if [ -n "$EPOCH_TOKEN" ]; then
            exec logcat -v threadtime -b main -b system DanpungLogEpoch:I $LL_BASIC_TAGS '*:S'
        fi
        exec logcat -v threadtime -b main -b system $LL_BASIC_TAGS '*:S'
    ) 2>/dev/null | (
        cd / || exit 1
        trap '' HUP
        ll_sched_bg
        ll_register_self filter || exit 1
        [ ! -e "$LL_RUN/stop.request" ] || ll_sched_apps
        if [ -n "$EPOCH_TOKEN" ]; then
            exec /system/bin/sh "$LL_BIN/logfilter.sh" "$SEGDIR" "$LL_SKIP" "$EPOCH_TOKEN" "$EPOCH_COUNT"
        elif [ -n "$LL_SKIP" ]; then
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
    local EPOCH_TOKEN= EPOCH_FLOOR= EPOCH_COUNT= _detail_skip= _dfloor=
    if [ "${1:-}" = reattach ] && [ -n "${2:-}" ]; then
        _detail_skip="$2 00:00:00.000|0"
    elif [ -n "$DETAIL_HANDOFF" ]; then
        _detail_skip=$DETAIL_HANDOFF
        DETAIL_HANDOFF=
    else
        start_epoch "${SEGDIR##*/}.detail$DETAIL_STARTS" detail || return 1
    fi
    if [ "$(ll_getprop persist.danpung.detail.log)" != 1 ]; then
        rm -f "$LL_RUN/detail.active" "$LL_RUN/last.detail.stamp" 2>/dev/null
        return 0
    fi
    if [ -e "$LL_RUN/stop.request" ] || [ ! -f "$LL_RAW_FLAG" ]; then
        [ -e "$LL_RUN/stop.request" ] || rm -f "$LL_RUN/detail.active" "$LL_RUN/last.detail.stamp" 2>/dev/null
        return 0
    fi
    _dfloor=${_detail_skip:-$EPOCH_FLOOR}
    if [ -n "$_dfloor" ] && [ ! -L "$LL_RUN" ] && [ ! -L "$LL_RUN/detail.active.tmp.$$" ] && [ ! -L "$LL_RUN/detail.active" ]; then
        print -r -- "$LL_BOOT ${SEGDIR##*/} $_dfloor" 2>/dev/null > "$LL_RUN/detail.active.tmp.$$" &&
            mv "$LL_RUN/detail.active.tmp.$$" "$LL_RUN/detail.active" 2>/dev/null ||
            rm -f "$LL_RUN/detail.active.tmp.$$" 2>/dev/null
    fi
    if [ "$(ll_getprop persist.danpung.detail.log)" != 1 ]; then
        rm -f "$LL_RUN/detail.active" "$LL_RUN/last.detail.stamp" 2>/dev/null
        return 0
    fi
    if [ -e "$LL_RUN/stop.request" ] || [ ! -f "$LL_RAW_FLAG" ]; then
        [ -e "$LL_RUN/stop.request" ] || rm -f "$LL_RUN/detail.active" "$LL_RUN/last.detail.stamp" 2>/dev/null
        return 0
    fi
    rm -f "$LL_RUN/detailp.pid" "$LL_RUN/detailf.pid" 2>/dev/null
    (
        cd / || exit 1
        trap '' HUP
        ll_sched_bg
        ll_register_self detailp || exit 1
        # As with stop.request: an off removes the flag before it reads the records, so one of the two sees the other.
        [ ! -e "$LL_RUN/stop.request" ] && [ -f "$LL_RAW_FLAG" ] || exit 0
        set -f
        if [ -n "$EPOCH_TOKEN" ]; then
            exec logcat -v threadtime -b main -b system DanpungLogEpoch:I $LL_DETAIL_TAGS '*:S'
        fi
        exec logcat -v threadtime -b main -b system $LL_DETAIL_TAGS '*:S'
    ) 2>/dev/null | (
        cd / || exit 1
        trap '' HUP
        ll_sched_bg
        ll_register_self detailf || exit 1
        if [ -e "$LL_RUN/stop.request" ] || [ ! -f "$LL_RAW_FLAG" ]; then ll_sched_apps; fi
        if [ -n "$EPOCH_TOKEN" ]; then
            exec /system/bin/sh "$LL_BIN/detailfilter.sh" "$SEGDIR" "$EPOCH_FLOOR" "$EPOCH_TOKEN" "$EPOCH_COUNT"
        elif [ -n "$_detail_skip" ]; then
            exec /system/bin/sh "$LL_BIN/detailfilter.sh" "$SEGDIR" "$_detail_skip"
        fi
        exec /system/bin/sh "$LL_BIN/detailfilter.sh" "$SEGDIR"
    ) >/dev/null 2>&1 &
    DETAIL_PID=$!
}
# By the child, not by its record: what has not registered yet is no reason to start a second one.
# ll_pid_token rejects zombies (Z/X/x), unlike kill -0.
child_alive() { [ -n "$1" ] && ll_pid_token "$1" >/dev/null 2>&1; }
detail_sync() {
    local _drc _day
    ll_aaraw_sync
    if [ ! -f "$LL_RAW_FLAG" ]; then DETAIL_HANDOFF=; return 0; fi
    # An off that ran during it has taken the flag: nothing starts behind it.
    if ! ll_iap2_on && [ ! -f "$LL_RAW_FLAG" ]; then DETAIL_HANDOFF=; return 0; fi
    if reattach_any; then return 0; fi
    if ! child_alive "$DETAIL_PID"; then
        _drc=0
        if [ -n "$DETAIL_PID" ]; then
            # Stop stage 1 (detailp) before wait "$DETAIL_PID" so mksh does not stall on idle logcat.
            ll_stop_owned_file "$LL_RUN/detailp.pid" 2
            wait "$DETAIL_PID" 2>/dev/null
            _drc=$?
            DETAIL_PID=
        fi
        if [ "$_drc" -eq 76 ]; then
            # Treat detail calendar rollover as whole-segment rotation; never restart onto the old segment.
            _day=$(date '+%m-%d' 2>/dev/null)
            case "$_day" in
                [0-1][0-9]-[0-3][0-9])
                    DETAIL_REATTACH_DAY=$_day
                    ll_request_reattach reattach.detail "$_day" >/dev/null 2>&1 ;;
            esac
            return 0
        elif [ "$DETAIL_STARTS" -ge "$DETAIL_MAX" ]; then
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
    [ -z "$SEGDIR" ] || [ ! -f "$SEGDIR/filter.done" ] || return 0
    while [ "$_try" -lt 3 ]; do
        ll_filter_live && ll_owned producer && return 0
        child_alive "$PIPE_PID" || return 0
        sleep 1; _try=$((_try + 1))
    done
}
beat() {
    ll_uptime
    print -r -- "$LL_UP_RAW" 2>/dev/null > "$SEGDIR/hb.tmp" && mv "$SEGDIR/hb.tmp" "$SEGDIR/hb" 2>/dev/null
}
pipeline_alive() {
    ll_filter_live || return 1
    ll_owned producer
}
space_ok() {
    ll_free_mib
    [ "$LL_FREE" -lt 0 ] || [ "$LL_FREE" -ge "$LL_FREE_FLOOR_MIB" ]
}
reap_child() {
    [ -n "$1" ] || return 0
    if child_alive "$1"; then
        kill -TERM "$1" 2>/dev/null
        return 0
    fi
    wait "$1" 2>/dev/null
}
finish_pipeline() {
    # The producer is gone or going; the filter drains on EOF and owns its statistics.
    settle_pipeline
    ll_stop_pipeline
    reap_child "$PIPE_PID"; PIPE_PID=
    reap_child "$DETAIL_PID"; DETAIL_PID=
    reap_child "$CONN_PID"; CONN_PID=
    beat
    ll_record_last
}
check_reattach() {
    local _prc=0 _drc=0 _day
    if reattach_any; then
        return 0
    fi
    if ! ll_filter_live && [ -n "$PIPE_PID" ]; then
        ll_stop_owned_file "$LL_RUN/producer.pid" 2
        wait "$PIPE_PID" 2>/dev/null
        _prc=$?
        PIPE_PID=
        if [ "$_prc" -eq 76 ]; then
            _day=$(date '+%m-%d' 2>/dev/null)
            case "$_day" in [0-1][0-9]-[0-3][0-9]) REATTACH_DAY=$_day; return 0 ;; esac
        fi
    fi
    if ! ll_detail_live && [ -n "$DETAIL_PID" ]; then
        ll_stop_owned_file "$LL_RUN/detailp.pid" 2
        wait "$DETAIL_PID" 2>/dev/null
        _drc=$?
        DETAIL_PID=
        if [ "$_drc" -eq 76 ]; then
            _day=$(date '+%m-%d' 2>/dev/null)
            case "$_day" in [0-1][0-9]-[0-3][0-9]) REATTACH_DAY=$_day; return 0 ;; esac
        fi
    fi
    return 1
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
    if ! start_segment; then
        ll_stop_owned_file "$LL_RUN/pcm.pid" 3
        stopping && leave stopped
        leave failed_segment
    fi
    start_pipeline
    DETAIL_STARTS=0
    _try=0
    while ! ll_filter_live && [ "$_try" -lt 5 ]; do
        stopping && break
        REATTACH_WAKE=0
        reattach_any && break
        pause 1; _try=$((_try + 1))
    done
    if ! stopping && ! reattach_any; then
        detail_sync
        start_sampler
    fi
    beat
    PROC_LAST= PROC_COUNT=0
    proc_note
    TICK=0
    while :; do
        stopping && break
        REATTACH_WAKE=0
        reattach_any && break
        pipeline_alive || break
        pause 5
        stopping && break
        reattach_any && break
        pipeline_alive || break
        detail_sync
        reattach_any && break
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
    if check_reattach; then
        finish_pipeline
        DETAIL_REATTACH_DAY= REATTACH_WAKE=0
        rm -f "$LL_RUN/reattach.request" "$LL_RUN/reattach.detail" 2>/dev/null
        HANDOFF_MODE=reattach HANDOFF_DAY=$REATTACH_DAY
        continue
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
        REATTACH_WAKE=0
        pause 5
        stopping && leave stopped
        _try=$((_try + 1))
    done
done
