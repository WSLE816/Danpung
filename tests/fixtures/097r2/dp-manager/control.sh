#!/system/bin/sh
# on a fixed list here, nothing is passed on, and no argument ever reaches eval, a redirect target or a command name.
# The app: ui-state, set <key> <value>, defaults, start, stop, collect, job-status, job-read, mark <1-5> [age_s],
# diag <lanes|conn|health|integrity>, livepatch-status, livepatch-safe <on|off>, livepatch-repair,
# erase-unsaved, pattern <a-l|all|check>, pattern-stop, scenario <n> <step> <result> [age_s], scenario-arm,
# dev-from-usb, dev-off, cc-layout <1..7|v2:...>. Numbers only: docs/technical/manager-operations.md.
# Dev mode: pattern and scenario run only in dev mode (dev-from-usb with DANPUNG-DEV.ini; dev-off disables).
# Others: reconcile (post-install), stop-for-uninstall (preun), status (by hand, adds a bookmark).
# pattern-note <check> <reason> <gear> <gpm> <dipo> <cps> (pattern.sh): numbers for marks.txt.
# job stop also completes a stop requested asynchronously by DCore.
export PATH=/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
export LC_ALL=C
umask 077
DCORE=/data/nemesis/apps/danpung/bin/DCore
D_CONTROL=/data/nemesis/danpung-control
D_CTL_FUSE=$D_CONTROL/dcrash.ctl
d_ctl_retryable() {
    local _saved _count _extra
    D_CTL_COUNT=0
    [ ! -L "$D_CTL_FUSE" ] || return 1
    [ -e "$D_CTL_FUSE" ] || return 0
    [ -f "$D_CTL_FUSE" ] && read -r _saved _count _extra < "$D_CTL_FUSE" || return 1
    [ "$_saved" = "$1" ] || return 0
    [ -z "$_extra" ] || return 1
    case "$_count" in 0|1) D_CTL_COUNT=$_count ;; *) return 1 ;; esac
}
for _path in /data /data/nemesis /data/nemesis/apps /data/nemesis/apps/danpung \
    /data/nemesis/apps/danpung/dp-manager /data/nemesis/apps/danpung/dp-manager/common.sh "$D_CONTROL"; do
    [ ! -L "$_path" ] || exit 1
done
if [ -f "$DCORE" ] && [ ! -L "$DCORE" ] && [ ! -L "${DCORE%/*}" ]; then
    _use_core=1
    for _flag in D.off D.off.safemode DCore.off DCorectl.off; do
        if [ -e "$D_CONTROL/$_flag" ] || [ -L "$D_CONTROL/$_flag" ]; then _use_core=0; break; fi
    done
    if [ "$_use_core" = 1 ] && IFS= read -r _ctl_boot < /proc/sys/kernel/random/boot_id && d_ctl_retryable "$_ctl_boot"; then
        case "$(id 2>/dev/null)" in uid=0\(*) ;; *) echo "거부: NEMESIS root 권한이 필요합니다."; exit 1 ;; esac
        [ -x "$DCORE" ] || chmod 0755 "$DCORE" 2>/dev/null
        if [ -x "$DCORE" ]; then
            # Preserve trailing newlines on completed requests. A partial native reply must not prefix the shell reply.
            _reply=$("$DCORE" ctl "$@" 2>/dev/null; _status=$?; print -rn -- .; exit "$_status")
            _rc=$?
            case "$_rc" in
                75|126|127) ;;
                *)
                    if [ "$_rc" -le 128 ] || [ "$_rc" -gt 192 ]; then
                        print -rn -- "${_reply%.}"
                        exit "$_rc"
                    fi
                    # 동시에 실패한 두 호출은 퓨즈 잠금만 공유한다. 진행 중인 설정 변경은 기다리지 않는다.
                    (
                        . /data/nemesis/apps/danpung/dp-manager/common.sh
                        LL_SLOCK_BASENAME=.ctl-fuse.lock
                        ll_settings_lock || exit 1
                        trap 'll_settings_unlock' EXIT
                        d_ctl_retryable "$_ctl_boot" || exit 0
                        _tmp=$D_CONTROL/.dcrash.ctl.new.$$
                        [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || exit 1
                        print -r -- "$_ctl_boot $((D_CTL_COUNT + 1))" > "$_tmp" &&
                            chmod 644 "$_tmp" && mv "$_tmp" "$D_CTL_FUSE" || rm -f "$_tmp"
                    ) >/dev/null 2>&1
                    case "$1" in
                        mark|pattern-note)
                            print -r -- '표시 저장 중 실행이 중단되어 완료 여부를 확인할 수 없습니다.'
                            exit "$_rc" ;;
                    esac ;;
            esac
        fi
    fi
fi
JOB=0
if [ "$1" = job ]; then JOB=1; shift; fi
ACTION=$1
# job.state's kind. A check sends no frame, so nothing that guards a running test applies to it.
JOB_NAME=$ACTION
if [ "$ACTION:${2:-}" = pattern:check ]; then JOB_NAME=check; fi
case "$JOB:$ACTION:$#" in
    0:d-set:3|0:d-reset:1|0:ui-state:1|0:set:3|0:defaults:1|0:start:1|?:stop:1|?:collect:1|0:job-status:1|0:job-read:1|0:mark:2|0:mark:3|0:pattern-note:7|0:diag:2|\
    0:erase-unsaved:1|?:pattern:2|0:pattern-stop:1|0:scenario:4|0:scenario:5|0:scenario-arm:1|0:status:1|0:reconcile:1|0:stop-for-uninstall:1|\
    0:dev-from-usb:1|0:dev-off:1|0:cc-layout:2|0:cpcc-layout:2|0:cc-preset-save:3|0:cpcc-preset-save:3|0:cc-preset-clear:2|0:cpcc-preset-clear:2|0:cp-theme-retry:1|0:livepatch-status:1|0:livepatch-safe:2|?:livepatch-repair:1) ;;
    *) echo "거부: 알 수 없는 동작입니다."; exit 1 ;;
esac
case "$ACTION" in
    d-set)
        case "$2" in D|DCore|DCorectl|DHealth|DLogd|DClimate|DCarPlay|DLanes|DAA) ;; *) echo "거부: 알 수 없는 동작입니다."; exit 1 ;; esac
        case "$3" in on|off) ;; *) echo "거부: 알 수 없는 동작입니다."; exit 1 ;; esac ;;
    set)
        case "$2:$3" in
            # 50..1000 m in tens and 0..200 km/h in fives, spelled out: no arithmetic on the argument.
            ar_dist_m:*|ar_low_m:*|ar_high_m:*) case "$3" in [5-9]0|[1-9][0-9]0|1000) ;; *) false ;; esac ;;
            ar_low_kmh:*|ar_high_kmh:*) case "$3" in 0|5|[1-9][05]|1[0-9][05]|200) ;; *) false ;; esac ;;
            ar_speed:on|ar_speed:off|log:on|log:off|detail_log:on|detail_log:off|dist_round:on|dist_round:off|switch_autoplay:on|switch_autoplay:off|aa_climate:on|aa_climate:off|cp_climate:on|cp_climate:off|cp_theme:on|cp_theme:off|cp_keepbt:on|cp_keepbt:off|media_auto_popup:on|media_auto_popup:off) ;;
            aa_version:1.6|aa_version:6.1) ;;
            aa_seat_c:*) case "$3" in [0-9]|[12][0-9]|3[0-5]) ;; *) false ;; esac ;;
            aa_dpi:240|aa_dpi:216|aa_dpi:200|aa_dpi:180|aa_dpi:160) ;;
            aa_buffer:normal|aa_buffer:large) ;;
            cp_appearance:auto|cp_appearance:light|cp_appearance:dark) ;;
            *) false ;;
        esac || { echo "거부: 허용되지 않은 설정입니다."; exit 1; } ;;
    mark)
        case "$2" in 1|2|3|4|5) ;; *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;; esac
        case "$#:${3:-}" in 2:|3:0|3:[1-9]|3:[1-9][0-9]|3:[1-9][0-9][0-9]|3:[1-9][0-9][0-9][0-9]) ;; *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;; esac ;;
    scenario)
        case "$2:$3:$4" in
            [1-9]:[1-9]:[0-3]|[1-3][0-9]:[1-9]:[0-3]|40:[1-9]:[0-3]|[1-9]:1[0-2]:[0-3]|[1-3][0-9]:1[0-2]:[0-3]|40:1[0-2]:[0-3]) ;;
            *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;;
        esac
        case "$#:${5:-}" in 4:|5:0|5:[1-9]|5:[1-9][0-9]|5:[1-9][0-9][0-9]|5:[1-9][0-9][0-9][0-9]) ;; *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;; esac ;;
    pattern-note)
        case "$2:$3" in 0:[1-4]|1:[0-4]) ;; *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;; esac
        # Same range as the patdiag line: -3..99999, as state() in pattern.sh gives it.
        for _v in "$4" "$5" "$6" "$7"; do
            case "$_v" in -[1-3]|0|[1-9]|[1-9][0-9]|[1-9][0-9][0-9]|[1-9][0-9][0-9][0-9]|[1-9][0-9][0-9][0-9][0-9]) ;; *) echo "거부: 알 수 없는 표시입니다."; exit 1 ;; esac
        done ;;
    diag) case "$2" in lanes|conn|health|integrity) ;; *) echo "거부: 알 수 없는 진단입니다."; exit 1 ;; esac ;;
    livepatch-safe) case "$2" in on|off) ;; *) echo "거부: 허용되지 않은 안전 모드 요청입니다."; exit 1 ;; esac ;;
    pattern) case "$2" in a|b|c|d|e|f|g|h|i|j|k|l|all|check) ;; *) echo "거부: 알 수 없는 시험입니다."; exit 1 ;; esac ;;
    cc-preset-save|cpcc-preset-save|cc-preset-clear|cpcc-preset-clear)
        case "$2" in [1-3]) ;; *) exit 1 ;; esac
        if [ "$#" -eq 3 ]; then
            case "$ACTION:$3" in cc-preset-save:[1-7]|cc-preset-save:v2:*|cpcc-preset-save:v1:*) ;; *) exit 1 ;; esac
            [ "${#3}" -le 200 ] || exit 1
            case "$3" in *[!A-Za-z0-9_,:-]*) exit 1 ;; esac
        fi ;;
    cpcc-layout)
        case "$2" in v1:*) ;; *) exit 1 ;; esac ;;
    cc-layout)
        case "$2" in
            1|2|3|4|5|6|7) ;;
            v2:*:*:*)
                [ "${#2}" -le 200 ] || { echo "거부: 알 수 없는 배치입니다."; exit 1; }
                case "$2" in *[!A-Za-z0-9_,:-]*) echo "거부: 알 수 없는 배치입니다."; exit 1 ;; esac ;;
            *) echo "거부: 알 수 없는 배치입니다."; exit 1 ;;
        esac ;;
esac
. /data/nemesis/apps/danpung/dp-manager/common.sh
if [ "$ACTION" = cc-layout ]; then
    ll_cc_layout_valid "$2" || { echo "거부: 알 수 없는 배치입니다."; exit 1; }
fi

LOCK=$LL_RUN/lock
EVICT=$LL_RUN/lock.evict
LOCKED=0
EVICTING=0
LOCK_WRITE_FAIL=0
SAVE_ANNOUNCED=0
LAST_SAY=

say() { LAST_SAY=$1; print -r -- "$1"; }
toast() {
    # Never waited for and holds no pipe of ours: the NEMESIS USB handler waits for this script without
    # a limit, and a wedged Activity Manager must hold neither a save nor the handler.
    ( am broadcast -a com.hkmc.intent.action.TOAST -e com.hkmc.intent.extra.TOAST_MESSAGE "$1" \
      --ez com.hkmc.intent.extra.TOAST_POPUPSHOWING true </dev/null >/dev/null 2>&1 & )
}
refuse() { say "거부: $1"; toast_outcome; exit 1; }
# The start toast promises a closing one. The toolkit gives it itself, after writing its result file to
# the stick; the app's button has only this, and the owner may have left the app long ago.
toast_outcome() {
    [ "$ACTION" = collect ] && [ "$SAVE_ANNOUNCED" -eq 1 ] || return 0
    toast "Danpung 기록: $LAST_SAY"
}
# The lock is a directory that is never seen half made or half gone: it appears by rename with its owner
# record already inside and leaves by rename, so a directory without a record is debris. Why that holds:
# - mv onto a held lock drops ours inside it, or fails, so a caller holds it only if it reads its own record back.
# - A dead owner cannot release, and only the one caller holding EVICT removes for it. So a record found dead and
#   then read again unchanged cannot go away or be replaced, and the rename that follows hits exactly that lock.
lock_line() {
    # $1 directory. Sets LOCK_LINE to its owner record.
    LOCK_LINE=
    [ -f "$1/owner" ] && [ ! -L "$1/owner" ] || return 1
    IFS= read -r LOCK_LINE 2>/dev/null < "$1/owner"
    [ -n "$LOCK_LINE" ]
}
lock_publish() {
    # $1 lock directory. 0 ours, 1 somebody else's, 2 nothing can be written here.
    local _new=$1.$$.new _mine
    rm -rf "$_new" 2>/dev/null
    mkdir "$_new" 2>/dev/null || return 2
    if ! ll_write_self "$_new/owner" || ! lock_line "$_new"; then
        rm -rf "$_new" 2>/dev/null
        return 2
    fi
    _mine=$LOCK_LINE
    mv "$_new" "$1" 2>/dev/null
    rm -rf "$_new" "$1/${_new##*/}" 2>/dev/null
    lock_line "$1" && [ "$LOCK_LINE" = "$_mine" ] || return 1
}
lock_release() {
    local _gone=$1.gone.$$
    rm -rf "$_gone" 2>/dev/null
    mv "$1" "$_gone" 2>/dev/null && rm -rf "$_gone" 2>/dev/null
}
lock_clear_dead() {
    # $1 directory, $2 1 when a directory without a record may go. 0 = it went.
    local _line
    if lock_line "$1"; then
        _line=$LOCK_LINE
        ll_record_live "$_line" && return 1
        lock_line "$1" && [ "$LOCK_LINE" = "$_line" ] || return 1
    elif [ "$2" -ne 1 ] || [ ! -d "$1" ]; then
        return 1
    fi
    lock_release "$1"
}
lock_evict() {
    # $1 lock_clear_dead's $2 for the lock, $2 the same for EVICT itself, which is held for milliseconds.
    local _rc=1
    if lock_publish "$EVICT"; then
        EVICTING=1
        lock_clear_dead "$LOCK" "$1"
        _rc=$?
        lock_release "$EVICT"
        EVICTING=0
    else
        # Only a caller killed inside lock_evict leaves this. Not guarded by anything: it takes that kill,
        # two callers on this line and a third taking EVICT in the same milliseconds to go wrong.
        lock_clear_dead "$EVICT" "$2"
    fi
    return "$_rc"
}
unlock() {
    [ "$EVICTING" -eq 0 ] || lock_release "$EVICT"
    EVICTING=0
    rm -rf "$LOCK.$$.new" "$EVICT.$$.new" 2>/dev/null
    [ "$LOCKED" -eq 1 ] || return 0
    lock_release "$LOCK"
    LOCKED=0
}
owns_stop_job() {
    local _line
    [ -f "$LL_RUN/job.state" ] && [ ! -L "$LL_RUN/job.state" ] &&
        IFS= read -r _line 2>/dev/null < "$LL_RUN/job.state" &&
        [ "$_line" = "stop running 0 $LL_BOOT" ] &&
        ll_owned_file "$LL_RUN/job.pid" && [ "$OWN_PID" = "$$" ]
}
on_exit() {
    ll_settings_unlock
    # 비동기 stop은 호출자가 게시한 자기 수령증만 잠금을 쥔 채 완료한다.
    if [ "$JOB:$ACTION" = 1:stop ]; then
        if [ "$LOCKED" = 1 ] && owns_stop_job; then
            job_state stop done "$1" && rm -f "$LL_RUN/job.pid" 2>/dev/null
        fi
        unlock
        return
    fi
    unlock
    [ "$JOB" -eq 1 ] || return 0
    job_state "$JOB_NAME" done "$1"
    rm -f "$LL_RUN/job.pid" "$LL_RUN/job.child" 2>/dev/null
}
trap 'on_exit "$?"' EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
# Every pass counts: a read-only or full /data makes the lock fail for good, and the NEMESIS USB handler
# and uninstall hook wait for this script without a timeout.
take_lock() {
    local _tries=0 _blank=0 _rc _late=0
    while :; do
        lock_publish "$LOCK"
        _rc=$?
        if [ "$_rc" -eq 0 ]; then
            LOCKED=1
            return 0
        fi
        if [ "$_rc" -ne 1 ]; then LOCK_WRITE_FAIL=1; return 1; fi
        _tries=$((_tries + 1))
        [ "$_tries" -le 8 ] || return 1
        [ "$_tries" -lt 3 ] || _late=1
        if lock_line "$LOCK"; then
            _blank=0
            if ll_record_live "$LOCK_LINE"; then
                [ "$_late" -eq 0 ] || return 1
            elif lock_evict 0 "$_late"; then
                continue
            fi
        elif [ -d "$LOCK" ]; then
            # Debris, but only three sightings across the waits say it is not a moment's reading.
            _blank=$((_blank + 1))
            if [ "$_blank" -ge 3 ] && lock_evict 1 "$_late"; then continue; fi
        else
            _blank=0
        fi
        sleep 1
    done
}

job_state() {
    # $1 kind, $2 running|done, $3 exit code. A reader sees the old line or the new one.
    print -r -- "$1 $2 $3 $LL_BOOT" 2>/dev/null > "$LL_RUN/job.state.tmp" && mv "$LL_RUN/job.state.tmp" "$LL_RUN/job.state" 2>/dev/null
}
case "$ACTION" in
    stop-for-uninstall) ;;
    *)
        ll_root_ok || refuse "NEMESIS root 권한이 필요합니다."
        ll_product_ok || refuse "한국형(*.KOR.*) Gen5W 차량 전용입니다."
        ll_boot_ok || refuse "부팅이 끝나지 않았습니다. 잠시 후 다시 실행하세요." ;;
esac
# Release mode: the parked cluster test and scenario tab are developer tools; cc-layout is available in release mode too.
case "$ACTION" in pattern|scenario|scenario-arm) ll_dev_on || refuse "개발 모드에서만 쓸 수 있습니다." ;; esac
ll_dirs || { [ "$ACTION" = stop-for-uninstall ] && exit 0; refuse "기록 폴더를 준비할 수 없습니다."; }
ll_read_boot || { [ "$ACTION" = stop-for-uninstall ] || refuse "부팅 정보를 읽을 수 없습니다."; }
# These read, append one line, or mutate settings under the separate LL_SETTINGS_LOCK so collect never deadlocks settings.
case "$ACTION:${2:-}" in
    d-set:*|d-reset:*|ui-state:*|job-status:*|job-read:*|diag:*|livepatch-status:*|mark:*|pattern-note:*|pattern-stop:*|scenario:*|cc-layout:*|cpcc-layout:*|cc-preset-*:*|cpcc-preset-*:*) ;;
    set:log)
        if ! take_lock; then
            [ "$LOCK_WRITE_FAIL" -eq 0 ] || refuse "기록 폴더에 쓸 수 없습니다. /data 상태를 확인하세요."
            refuse "다른 기록 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요."
        fi ;;
    set:*) ;;
    *)
        if ! take_lock; then
            if [ "$ACTION" != stop-for-uninstall ]; then
                [ "$LOCK_WRITE_FAIL" -eq 0 ] || refuse "기록 폴더에 쓸 수 없습니다. /data 상태를 확인하세요."
                refuse "다른 기록 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요."
            fi
        fi
        ;;
esac

own_slot() {
    case "$1" in
        com.google.android.projection.sink) SHORT=aa ;;
        com.daudio.app.dipo) SHORT=cp ;;
        com.mnsoft.navi) SHORT=navi ;;
    esac
}
OWN_PACKAGES='com.google.android.projection.sink com.daudio.app.dipo com.mnsoft.navi'
# Moving is atomic and each app write opens the file anew, so nothing is lost or half copied.
move_own() {
    local _dest=$1 _pkg _src _name
    for _pkg in $OWN_PACKAGES; do
        own_slot "$_pkg"
        _src=/data/data/$_pkg/files/danpung-lane.log
        for _name in .1 ''; do
            [ -f "$_src$_name" ] && [ ! -L "$_src$_name" ] && [ -s "$_src$_name" ] || continue
            [ -d "$_dest" ] || mkdir "$_dest" 2>/dev/null || return 1
            mv "$_src$_name" "$_dest/$SHORT$_name.log" 2>/dev/null || return 1
        done
    done
    # The raw AA files, also those left from before detail_log went off: saved like any other unsaved log.
    for _name in 0 1; do
        _src=$LL_RAW_FILE.$_name.bin
        [ -f "$_src" ] && [ ! -L "$_src" ] && [ -s "$_src" ] || continue
        [ -d "$_dest" ] || mkdir "$_dest" 2>/dev/null || return 1
        mv "$_src" "$_dest/aa-raw.$_name.bin" 2>/dev/null || return 1
    done
}
own_present() {
    local _pkg _src _name _f
    for _pkg in $OWN_PACKAGES; do
        _src=/data/data/$_pkg/files/danpung-lane.log
        for _name in .1 ''; do
            _f=$_src$_name
            [ ! -f "$_f" ] || [ -L "$_f" ] || [ ! -s "$_f" ] || return 0
        done
    done
    for _name in 0 1; do
        _f=$LL_RAW_FILE.$_name.bin
        [ ! -f "$_f" ] || [ -L "$_f" ] || [ ! -s "$_f" ] || return 0
    done
    return 1
}
erase_own() {
    local _pkg _src _name _f _rc=0
    for _pkg in $OWN_PACKAGES; do
        _src=/data/data/$_pkg/files/danpung-lane.log
        for _name in .1 ''; do
            _f=$_src$_name
            [ -f "$_f" ] && [ ! -L "$_f" ] || continue
            rm -f "$_f" 2>/dev/null
            if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
        done
    done
    for _name in 0 1; do
        _f=$LL_RAW_FILE.$_name.bin
        [ -f "$_f" ] && [ ! -L "$_f" ] || continue
        rm -f "$_f" 2>/dev/null
        if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
    done
    return "$_rc"
}
any_entry() {
    local _p
    for _p in "$1"/*; do
        [ -e "$_p" ] && return 0
    done
    return 1
}
# Closed data the owner has not saved. The active segment of a running logger does not count here.
unsaved() {
    local _d
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] || continue
        if ll_seg_empty "$_d"; then
            [ "$LOCKED" -eq 1 ] || continue
            ll_owned logd || ll_filter_live || rm -rf "$_d" 2>/dev/null
            continue
        fi
        return 0
    done
    if any_entry "$LL_SPOOL" || any_entry "$LL_BEFORE" || any_entry "$LL_FAULTS"; then return 0; fi
    if [ ! -f "$LL_SESSION" ] && ! logger_running && own_present; then return 0; fi
    return 1
}
H='[0-9A-Fa-f][0-9A-Fa-f]'
MAC="$H[:-]$H[:-]$H[:-]$H[:-]$H[:-]$H"
D9='[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]'
logger_running() { ll_owned logd || ll_filter_live || ll_owned producer; }
logger_state() {
    LOGD_STATE=
    IFS= read -r LOGD_STATE 2>/dev/null < "$LL_RUN/state"
}
logger_retiring() {
    logger_state
    case "$LOGD_STATE" in idle|stopped) return 0 ;; *) return 1 ;; esac
}
logger_starting() {
    ll_owned logd || return 1
    logger_state
    case "$LOGD_STATE" in failed*|low_space|idle|stopped|restart_limit|unsupported) return 1 ;; esac
    return 0
}
ensure_service() {
    local _try=0 _launcher= _retry_at=0
    while [ "$_try" -lt 10 ] && ll_owned logd && logger_retiring && ! ll_filter_live; do
        ll_poll_delay; _try=$((_try + LL_POLL_TICKS))
    done
    while :; do
        ll_filter_live && return 0
        [ "$_try" -lt 40 ] || return 1
        # 이전 래퍼가 등록 해제 중이면 start가 실행 중으로 끝날 수 있다.
        # 그 호출이 끝났고 소유자가 여전히 없을 때만 1초 뒤 인계를 재시도한다.
        if [ "$_try" -ge "$_retry_at" ] && ! ll_owned logd &&
            { [ -z "$_launcher" ] || { logger_retiring && ! kill -0 "$_launcher" 2>/dev/null; }; }; then
            "$LL_NEMESIS" service start "$LL_SERVICE" </dev/null >/dev/null 2>&1 &
            _launcher=$! _retry_at=$((_try + 5))
        fi
        ll_poll_delay; _try=$((_try + LL_POLL_TICKS))
    done
}
LL_DRAIN_TIMEOUT=0
stop_logger() {
    local _tries=0 _writer _limit=35
    if ll_owned dfilter; then ll_sched_apps "$OWN_PID"; _limit=20; fi
    ll_touch "$LL_RUN/stop.request" || return 1
    if ll_owned logd; then
        ll_stop_record "$OWN_PID $OWN_TOKEN $LL_BOOT" "$_limit"
    fi
    ll_stop_pipeline
    _tries=$?
    # After logd: it could set the flag again until it has gone.
    ll_aaraw_off
    for _writer in logd producer filter detailp detailf pcm sampler dump connsnap conndump connsvc; do
        ll_owned "$_writer" && return 1
    done
    # stop.request stays until the next logd start: a producer still on its way to registering reads it.
    rm -f "$LL_RUN/logd.pid" 2>/dev/null
    return "$_tries"
}
# A running logger may add marks during a copy, so a save takes the file as it stands at the stop.
marks_restore() {
    [ -f "$LL_MARKS_SAVE" ] || return 0
    [ ! -f "$LL_MARKS" ] || cat "$LL_MARKS" 2>/dev/null >> "$LL_MARKS_SAVE"
    mv "$LL_MARKS_SAVE" "$LL_MARKS" 2>/dev/null
}
end_session() {
    # Marker first and durable: the owner often stops the car right after saving. A marker that came back
    # would resume a finished session, while a key left at 1 is put right by the service at the next boot.
    rm -f "$LL_SESSION" "$LL_STOP_WALL" 2>/dev/null
    sync
    ll_set_effective "$(ll_config_value)" || say "주의: 로그 스위치 복원을 확인하지 못했습니다."
}

# Pressing the save button is the consent, so any one mounted stick will do. A stick is a slot: /storage/usbN and
# /mnt/media_rw/usbN are two views of it, and either may be the only one that /proc/mounts lists.
mount_points() {
    local _dev _point _rest
    USB_MOUNTS=" "
    while read -r _dev _point _rest; do
        case "$_point" in /storage/usb[012]|/mnt/media_rw/usb[012]) USB_MOUNTS="$USB_MOUNTS$_point " ;; esac
    done 2>/dev/null < /proc/mounts
}
is_mounted() { case "$USB_MOUNTS" in *" $1 "*) return 0 ;; esac; return 1; }
# Prefer the physical USB block mount when both aliases exist.
usb_block_view() {
    local _id _parent _dev _root _point _options _rest _type _seen=0
    while read -r _id _parent _dev _root _point _options _rest; do
        [ "$_point" = "$1" ] || continue
        [ "$_seen" -eq 0 ] || return 1
        _seen=1
        case "$_dev" in 0:*|:*|*:|*[!0-9:]*|*:*:*) return 1 ;; *:*) ;; *) return 1 ;; esac
        case "$_rest" in '- '*|*' - '*) ;; *) return 1 ;; esac
        _type=${_rest#*'- '}; _type=${_type%% *}
        case "$_type" in ''|fuse*|sdcardfs|esdfs|overlay*|tmpfs|rootfs) return 1 ;; esac
    done 2>/dev/null < /proc/self/mountinfo
    [ "$_seen" -eq 1 ]
}
# Either alias of the slot, the way NEMESIS itself decides "mounted" (util.c usb0_mounted).
usb_mounted() {
    local _slot=${1##*/usb}
    mount_points
    is_mounted "/storage/usb$_slot" || is_mounted "/mnt/media_rw/usb$_slot"
}
is_usb_root() {
    case "$1" in /storage/usb[012]|/mnt/media_rw/usb[012]) ;; *) return 1 ;; esac
    [ -d "$1" ] && [ ! -L "$1" ] && usb_mounted "$1"
}
find_usb() {
    local _slot _candidate _picked
    USB_ROOT= USB_COUNT=0
    if [ -n "$1" ]; then
        is_usb_root "$1" || return 1
        USB_ROOT=$1 USB_COUNT=1
    else
        mount_points
        for _slot in 0 1 2; do
            _picked=
            for _candidate in /storage/usb$_slot /mnt/media_rw/usb$_slot; do
                if [ -z "$_picked" ] && is_mounted "$_candidate" && [ -d "$_candidate" ] && [ ! -L "$_candidate" ]; then _picked=$_candidate; fi
            done
            [ -n "$_picked" ] || continue
            _candidate=/mnt/media_rw/usb$_slot
            if [ "$ACTION" = collect ] && is_mounted "$_candidate" && [ -d "$_candidate" ] &&
                [ ! -L "$_candidate" ] && usb_block_view "$_candidate"; then _picked=$_candidate; fi
            USB_COUNT=$((USB_COUNT + 1)); USB_ROOT=$_picked
        done
        # Never guess among two sticks.
        [ "$USB_COUNT" -eq 1 ] || return 1
    fi
}
# After a pull the mount-point directory may stay writable for root: mkdir, cp, cmp and the report would
# all read that same directory back. It has no mount entry and does not hold our folder.
stick_present() {
    usb_mounted "$USB_ROOT" || return 1
    [ -z "$USB_OUT" ] || { [ -d "$USB_OUT" ] && [ . -ef "$USB_OUT" ]; }
}

do_start() {
    local _mode
    _mode=$(ll_mode)
    if [ "$_mode" = on ]; then
        rm -f "$LL_SESSION" "$LL_PAUSED" 2>/dev/null
        ensure_service || refuse "기록을 시작하지 못했습니다. 진단 탭의 상태를 누르세요."
        say "상시 기록 모드입니다. 기록 중입니다."
        return 0
    fi
    if [ -f "$LL_SESSION" ]; then
        ensure_service || refuse "기록을 다시 시작하지 못했습니다. 진단 탭의 상태를 누르세요."
        say "이미 기록 중입니다."
        return 0
    fi
    if unsaved; then refuse "저장하지 않은 기록이 있습니다. 먼저 USB에 저장하세요."; fi
    ll_uptime
    rm -f "$LL_SESSION".tmp.* 2>/dev/null
    print -r -- "start_wall=$(date 2>/dev/null)
start_uptime=$LL_UP_RAW
boot_id=$LL_BOOT" 2>/dev/null > "$LL_SESSION.tmp.$$" && mv "$LL_SESSION.tmp.$$" "$LL_SESSION" 2>/dev/null || refuse "기록 표식을 쓸 수 없습니다."
    sync
    move_own "$LL_BEFORE" || say "주의: 이전 자체 로그 일부를 옮기지 못했습니다."
    if ! ll_set_effective 1; then
        end_session
        refuse "로그 스위치를 켤 수 없습니다."
    fi
    print -r -- "$LL_BOOT $LL_UP" 2>/dev/null > "$LL_RUN/start.time"
    rm -f "$LL_STOP_WALL" 2>/dev/null
    if ! ensure_service; then
        if logger_starting; then refuse "기록 서비스가 시작 중입니다. 잠시 후 상태를 확인하세요."; fi
        rm -f "$LL_RUN/start.time" 2>/dev/null
        end_session
        refuse "기록을 시작하지 못했습니다. 진단 탭의 상태를 누르세요."
    fi
    say "기록을 시작했습니다. 증상을 재현한 뒤 저장하세요. 재부팅해도 이어서 기록합니다."
}

COPY_OK=1 COPY_COUNT=0 UNSAFE=0 REVERIFY=cached USB_OUT= USB_LOGS=0
copy_check() {
    # $3=1 copies then compares; $3=0 repeats the comparison after sync. Keep the
    # original until the whole USB export succeeds. One closed ring member at a time.
    local _input=$1 _rc=0
    case "${1##*/}" in detail.txt|detail.txt.[1-7]|conn.txt|conn.txt.1|sysinfo.txt)
        _input=$LOCK/export.masked
        [ ! -e "$_input" ] && [ ! -L "$_input" ] || return 1
        mask_detail "$1" "$_input" || { rm -f "$_input" 2>/dev/null; return 1; } ;;
    esac
    if [ "$3" -eq 1 ]; then cp "$_input" "$2" 2>/dev/null || _rc=1; fi
    [ "$_rc" -ne 0 ] || cmp "$_input" "$2" >/dev/null 2>&1 || _rc=1
    [ "$_input" = "$1" ] || rm -f "$_input" 2>/dev/null || _rc=1
    return "$_rc"
}
copy_one() {
    # $1 source, $2 destination. What is listed here is all that a flush may delete.
    if [ -L "$1" ] || [ ! -f "$1" ]; then UNSAFE=$((UNSAFE + 1)); return 0; fi
    if copy_check "$1" "$2" 1; then
        COPIED_SRC[COPY_COUNT]=$1
        COPIED_DST[COPY_COUNT]=$2
        COPY_COUNT=$((COPY_COUNT + 1))
    else
        COPY_OK=0
    fi
}
mask_own() {
    local _f=$1 _line
    [ -f "$_f" ] && [ ! -L "$_f" ] || return 0
    # The raw AA log is binary. A line rebuild would destroy it and it has no road= field to mask.
    case "$_f" in *.bin) return 0 ;; esac
    grep -q 'road=[0-9][0-9]*:' "$_f" 2>/dev/null
    [ "$?" -ne 1 ] || return 0
    if while IFS= read -r _line || [ -n "$_line" ]; do
        case "$_line" in *road=*) _line=${_line//road=+([0-9]):*([! ])/road=<masked>} ;; esac
        print -r -- "$_line"
    done 2>/dev/null < "$_f" > "$_f.tmp" && mv "$_f.tmp" "$_f" 2>/dev/null; then
        return 0
    fi
    rm -f "$_f.tmp" 2>/dev/null
    return 1
}
copy_own_dir() {
    # copy_dir for own logs: a file that could not be masked is not copied and stays on the device.
    local _f
    for _f in "$1"/*; do
        mask_own "$_f" || { COPY_OK=0; return 0; }
    done
    copy_dir "$1" "$2"
}
# Exact same BTCMService device-name masking/withhold rule as detailfilter.sh so live, rotated, and exported logs match.
mask_btcm_detail_line() {
    local _line=$1 _lc _msg _gap _after _n
    typeset -l _lc
    BTCM_OUT=$_line
    case "$_line" in *' BTCMService: '*) ;; *) return 0 ;; esac
    _lc=$_line
    case "$_lc" in
        *removefactorydevice*|*'device name'*)
            _msg=${_line#*' BTCMService: '}
            while :; do case "$_msg" in ' '*|'	'*) _msg=${_msg#?} ;; *) break ;; esac; done
            case "$_msg" in
                '<>'*) _msg=${_msg#'<>'} ;;
                '<BTCM>'*) _msg=${_msg#'<BTCM>'} ;;
                '[BTCM]'*) _msg=${_msg#'[BTCM]'} ;;
            esac
            while :; do case "$_msg" in ' '*|'	'*) _msg=${_msg#?} ;; *) break ;; esac; done
            case "$_msg" in
                removeFactoryDevice*'device name is '*)
                    _gap=${_msg#removeFactoryDevice}
                    _gap=${_gap%%'device name is '*}
                    case "$_gap" in
                        *[!' 	:,()-']*) BTCM_OUT="${_line%%: *}: <WITHHELD>"; return 0 ;;
                    esac
                    _after=${_line#*'device name is '}
                    case "$_after" in
                        ''|null|'<NAME>') return 0 ;;
                    esac
                    BTCM_OUT="${_line:0:$((${#_line} - ${#_after}))}<NAME>"
                    return 0 ;;
                *) BTCM_OUT="${_line%%: *}: <WITHHELD>"; return 0 ;;
            esac ;;
        *)
            case "$_line" in *'; ('*)
                _after=${_line#*'; ('}
                case "$_after" in
                    *')')
                        _n=${_after%')'}
                        case "$_n" in
                            ''|null|'<NAME>') ;;
                            *) BTCM_OUT="${_line:0:$((${#_line} - ${#_after}))}<NAME>)" ;;
                        esac ;;
                    ''|null|'<NAME>') ;;
                    *) BTCM_OUT="${_line:0:$((${#_line} - ${#_after}))}<NAME>" ;;
                esac ;;
            esac
            return 0 ;;
    esac
}
privacy_candidates() {
    grep -qi -e ssid -e psk -e pass -e shared -e wep_ -e sae_ -e wlx -e ' BTCMService: ' -e 'btdump v=1' \
        -e 'destination.*name' -e 'cross.*road.*name' -e 'after.*maneuver.*road.*name' -e 'maneuver.*description' \
        -e 'connection.*name' -e 'connecteddevice.*name' -e 'showdevicechangebroadcast' \
        -e '[0-9]\.[0-9].*\.[0-9].*\.[0-9]' -e '::' -e '[0-9a-f]:[0-9a-f]*:[0-9a-f]*:[0-9a-f]' "$1" 2>/dev/null
}
mask_detail() {
    local _f=$1 _line _lc _kind=${1##*/} _rc=0
    typeset -l _lc
    [ -f "$_f" ] && [ ! -L "$_f" ] || return 1
    privacy_candidates "$_f" || _rc=$?
    if [ "$_rc" -eq 1 ]; then
        # Recheck the private snapshot itself before exposing any bytes on USB.
        cp "$_f" "$2" 2>/dev/null || return 1
        privacy_candidates "$2"
        [ "$?" -eq 1 ]; return
    fi
    [ "$_rc" -eq 0 ] || return 1
    while IFS= read -r _line || [ -n "$_line" ]; do
        _lc=$_line
        if [[ "$_kind:$_lc" = conn.txt*:*'btdump v=1'* ]] || ll_private_network_text "$_lc"; then
            case "$_line" in
                [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]' '*) _line="${_line:0:18} <WITHHELD>" ;;
                *) _line='<WITHHELD>' ;;
            esac
        elif [[ "$_kind" = detail.txt* ]] && ll_private_detail_field "$_lc"; then
            ll_private_detail_numbers "$_lc"
            case "$_line" in
                [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]' '*) _line="${_line:0:18} <WITHHELD>$LL_DETAIL_NUMBERS" ;;
                *) _line="<WITHHELD>$LL_DETAIL_NUMBERS" ;;
            esac
        else
            case "$_kind" in detail.txt*)
                mask_btcm_detail_line "$_line"
                _line=$BTCM_OUT ;;
            esac
        fi
        print -r -- "$_line" || return 1
    done 2>/dev/null < "$_f" > "$2"
}
copy_dir() {
    # $1 flat source dir, $2 new destination dir
    local _f
    mkdir "$2" 2>/dev/null || { COPY_OK=0; return 0; }
    for _f in "$1"/*; do
        [ -e "$_f" ] || [ -L "$_f" ] || continue
        case "${_f##*/}" in detail.txt*.tmp|conn.txt*.tmp|sysinfo.txt.tmp) continue ;; esac
        copy_one "$_f" "$2/${_f##*/}"
    done
}
# A failing stick must not grow the device without limit: only the owner ends that, and the free-space
# floor stops logging, not this.
cap_spool() {
    local _d _count=0 _kib
    for _d in "$LL_SPOOL"/*; do
        [ -d "$_d" ] && [ ! -L "$_d" ] && _count=$((_count + 1))
    done
    [ "$_count" -ge "$LL_SPOOL_MAX" ] || return 0
    ll_lost_read
    for _d in "$LL_SPOOL"/*; do
        [ -d "$_d" ] && [ ! -L "$_d" ] || continue
        [ "$_count" -ge "$LL_SPOOL_MAX" ] || break
        set -f; set -- $(ll_dir_kib "$_d"); set +f
        rm -rf "$_d" 2>/dev/null
        _count=$((_count - 1))
        LOST_SEGS=$((LOST_SEGS + 1)); LOST_KIB=$((LOST_KIB + ${1:-0}))
        ll_mark evict "spool=${_d##*/} kib=${1:-0}"
    done
    ll_lost_write
}
# Keep the /24 in memory for clash detection. Export only the address class.
ll_ipv4_prefix24() {
    local _addr=${1%%/*} _pfx _rest _o1 _o2 _o3 _o4 _o
    IPV4_P24= IPV4_CLASS=unknown
    case "$1" in
        */*)
            _pfx=${1#*/}
            case "$_pfx" in ''|*[!0-9]*|???*) return 1 ;; esac
            [ "$((10#$_pfx))" -le 32 ] || return 1 ;;
    esac
    case "$_addr" in
        0.0.0.0) IPV4_CLASS=none; return 1 ;;
        ''|*[!0-9.]*|.*|*.|*..*) return 1 ;;
    esac
    _o1=${_addr%%.*}; _rest=${_addr#*.}
    [ "$_rest" != "$_addr" ] || return 1
    _o2=${_rest%%.*}; _rest=${_rest#*.}
    case "$_rest" in *.*) ;; *) return 1 ;; esac
    _o3=${_rest%%.*}; _o4=${_rest#*.}
    case "$_o4" in *.*) return 1 ;; esac
    for _o in "$_o1" "$_o2" "$_o3" "$_o4"; do
        case "$_o" in ''|*[!0-9]*|????*) return 1 ;; esac
        [ "$((10#$_o))" -le 255 ] || return 1
    done
    _o1=$((10#$_o1)) _o2=$((10#$_o2)) _o3=$((10#$_o3))
    IPV4_P24="$_o1.$_o2.$_o3"
    case "$_o1.$_o2." in
        10.*|192.168.|172.1[6-9].|172.2[0-9].|172.3[01].) IPV4_CLASS=private ;;
        *) IPV4_CLASS=other ;;
    esac
}
# Name, link state and address class. The host address and prefix stay off the USB.
# ADB over network (persist.service.adb.tcp.enable=1) makes stock init give eth0 192.168.0.123, inside the hotspot's range;
# clash=1 when any active UP wireless IPv4 and active UP eth0 IPv4 share a /24, 0 not, -1 unread.
ll_net() {
    local _if _st _ip _rest _out= _clash=-1 _wifi_seen=0 _eth_seen=0 _wifi_p24=" " _eth_p24=" " _p
    while read -r _if _st _ip _rest; do
        case "$_if" in
            eth0|wlan[0-9]|wlan[0-9][0-9]|rtwlan[0-9]|rtwlan[0-9][0-9]|ap[0-9]|uap[0-9]|softap[0-9]|ra[0-9]|ath[0-9]|p2p[0-9]) ;;
            *) continue ;;
        esac
        case "$_st" in UP|DOWN) ;; *) _st=- ;; esac
        ll_ipv4_prefix24 "$_ip"
        _out="$_out $_if:$_st:$IPV4_CLASS"
        [ "$_st" != - ] && [ "$IPV4_CLASS" != unknown ] || continue
        case "$_if" in
            eth0)
                _eth_seen=1
                if [ "$_st" = UP ] && [ -n "$IPV4_P24" ]; then
                    case "$_eth_p24" in *" $IPV4_P24 "*) ;; *) _eth_p24="$_eth_p24$IPV4_P24 " ;; esac
                fi ;;
            *)
                _wifi_seen=1
                if [ "$_st" = UP ] && [ -n "$IPV4_P24" ]; then
                    case "$_wifi_p24" in *" $IPV4_P24 "*) ;; *) _wifi_p24="$_wifi_p24$IPV4_P24 " ;; esac
                fi ;;
        esac
    done
    if [ "$_wifi_seen" -eq 1 ] && [ "$_eth_seen" -eq 1 ]; then
        _clash=0
        for _p in $_eth_p24; do
            case "$_wifi_p24" in *" $_p "*) _clash=1; break ;; esac
        done
    fi
    _out="$_out clash=$_clash"
    print -r -- "${_out# }"
}
# readiness markers, the prepared theme reply, the theme identity, a copy an update set aside and the iAP2 library's
# numeric request record (its numbers come from DiPO through sys.danpung.cpreq, never from here). Presence only.
cp_files_line() {
    local _out= _pair _f
    for _pair in "cflag:$LL_CPC_FLAG" "tflag:$LL_THEME_FLAG" "cready:$LL_THEME_FILES/danpung-cpc.ready" "tready:$LL_THEME_FILES/danpung-theme.ready" \
                 "treply:$LL_THEME_FILES/danpung-theme.reply" "ident:$LL_THEME_FILES/cpc-airplay" "held:$LL_THEME_FILES/cpc-airplay.keep" \
                 "req:$LL_THEME_FILES/danpung-theme.req"; do
        _f=${_pair#*:}
        if [ -f "$_f" ] && [ ! -L "$_f" ]; then _out="$_out ${_pair%%:*}=1"; else _out="$_out ${_pair%%:*}=0"; fi
    done
    print -r -- "${_out# }"
}
cp_files2_line() {
    local _out= _pair _f
    for _pair in "tgate:$LL_THEME_FILES/danpung-theme.gate" "cguard:$LL_THEME_FILES/danpung-cpc.guard" "sguard:$LL_THEME_FILES/cpstd.guard" \
                 "latch:$LL_THEME_FILES/cpc-session.latch" "infofirst:$LL_THEME_FILES/cpc-session.infofirst"; do
        _f=${_pair#*:}
        if [ -f "$_f" ] && [ ! -L "$_f" ]; then _out="$_out ${_pair%%:*}=1"; else _out="$_out ${_pair%%:*}=0"; fi
    done
    print -r -- "${_out# }"
}
# Whether the iAP2 app's files/ exists (KitKat makes it only on the first getFilesDir()) and which of its D-native
# receipts are there. Presence only, never content.
iap2_files_line() {
    local _dir=/data/data/com.tcc.iap2server/files _ok=0 _out _n
    if [ ! -L /data/data ] && [ ! -L "${_dir%/*}" ] && [ -d "$_dir" ] && [ ! -L "$_dir" ]; then _ok=1; fi
    _out=dir=$_ok
    for _n in d_carplay.loading d_carplay.starts d_carplay.sess_guard d_lanes.loading d_lanes.starts; do
        if [ "$_ok" = 1 ] && [ -f "$_dir/$_n" ] && [ ! -L "$_dir/$_n" ]; then _out="$_out $_n=1"; else _out="$_out $_n=0"; fi
    done
    print -r -- "$_out"
}
# The D kill switches (name=0|1) and crash fuses (present/fired in this boot, as the bridges and climate.sh judge it:
# a link, an unreadable, multi-line or malformed record counts as fired). The boot token is compared, never printed.
d_control_line() {
    local _dir=$LL_CONF_DIR _out= _n _f _boot= _l1 _l2 _now _cr
    _cr=$(print -n '\r')
    IFS= read -r _boot 2>/dev/null < /proc/sys/kernel/random/boot_id
    for _n in D.off D.off.safemode DCore.off DCorectl.off DHealth.off DLogd.off DClimate.off DCarPlay.off DAA.off DLanes.off; do
        if [ -e "$_dir/$_n" ] || [ -L "$_dir/$_n" ]; then _out="$_out $_n=1"; else _out="$_out $_n=0"; fi
    done
    for _n in carplay climate aa lanes logd health ctl; do
        _f=$_dir/dcrash.$_n
        if [ ! -e "$_f" ] && [ ! -L "$_f" ]; then _out="$_out dcrash.$_n=0/0"; continue; fi
        _now=1 _l1= _l2=
        if [ -n "$_boot" ] && [ ! -L "$_dir" ] && [ -f "$_f" ] && [ ! -L "$_f" ]; then
            { IFS= read -r _l1; read -r _l2; } 2>/dev/null < "$_f"
            case "$_l1" in *"$_cr"*) _l2=x ;; esac
            if [ -z "$_l2" ] && [ "${#_l1}" -lt 127 ]; then
                set -f; set -- $_l1; set +f
                if [ "$#" -eq 2 ]; then
                    if [ "$1" != "$_boot" ]; then _now=0; else case "$2" in 0|1) _now=0 ;; esac; fi
                fi
            fi
        fi
        _out="$_out dcrash.$_n=1/$_now"
    done
    print -r -- "${_out# }"
}
# Which D daemons run now, by the kernel name DCore gives itself (prctl) and the two supervising scripts. 0|1 only.
# collect stops the logger before this runs, so logd_sh/logd/dfilter describe the moment of the save.
d_daemons_line() {
    local _p _line _comm _a0 _a1 _a2 _csh=0 _cli=0 _lsh=0 _logd=0 _health=0 _filter=0
    for _p in /proc/[0-9]*; do
        _line=
        IFS= read -r -t 0.05 _line 2>/dev/null < "$_p/stat" || continue
        _comm=${_line#*"("}; _comm=${_comm%%")"*}
        case "$_comm" in
            DClimate) _cli=1 ;;
            DLogd) _logd=1 ;;
            DHealth) _health=1 ;;
            DLogBasic|DLogDetail) _filter=1 ;;
            sh|mksh)
                _a0= _a1= _a2=
                { IFS= read -r -t 0.05 -d '' _a0; IFS= read -r -t 0.05 -d '' _a1; IFS= read -r -t 0.05 -d '' _a2; } 2>/dev/null < "$_p/cmdline"
                case "$_a1" in
                    */dp-manager/climate.sh|dp-manager/climate.sh) _csh=1 ;;
                    # The supervisor itself, not its "logd.sh conn" sampler.
                    */dp-manager/logd.sh|dp-manager/logd.sh) [ -n "$_a2" ] || _lsh=1 ;;
                esac ;;
        esac
    done
    print -r -- "climate_sh=$_csh climate=$_cli logd_sh=$_lsh logd=$_logd health=$_health dfilter=$_filter"
}
native_health_lines() {
    local _dir=/data/nemesis/danpung-native _iap=/data/data/com.tcc.iap2server/files _a _b _v _extra _f _c _r _state=unavailable
    local _boot= _seen _day _time _when _gen= _recordgen _observed=
    IFS= read -r _boot 2>/dev/null < /proc/sys/kernel/random/boot_id
    if [ -d "$_dir" ] && [ ! -L "$_dir" ]; then
        if [ -f "$_dir/generation" ] && [ ! -L "$_dir/generation" ]; then
            read -r _v _gen _seen _extra 2>/dev/null < "$_dir/generation" || _gen=
            [ "$_v" = v2 ] && [ -z "$_extra" ] && [ "${#_gen}" -eq 36 ] || _gen=
            case "$_gen" in *[!0-9a-f-]*) _gen= ;; esac
        fi
        if [ -f "$_dir/install" ] && [ ! -L "$_dir/install" ] &&
            read -r _v _a _b _extra 2>/dev/null < "$_dir/install" && [ "$_v" = v1 ] && [ -z "$_extra" ]; then
            case "$_a" in 0|20|21|22|23|24|25) case "$_b" in 0|20|21|22|23|24|25) _state="utils:$_a,opus:$_b" ;; esac ;; esac
        fi
        for _c in aa bt carplay codec iap2; do
            for _r in jni load symbol journal; do
                _f=$_dir/$_c.$_r
                [ -f "$_f" ] && [ ! -L "$_f" ] || continue
                read -r _v _recordgen _seen _day _time _extra 2>/dev/null < "$_f" || continue
                [ -n "$_gen" ] && [ "$_recordgen" = "$_gen" ] && [ "$_v" = v2 ] &&
                    [ -z "$_extra" ] && [ ${#_seen} -eq 36 ] || continue
                case "$_seen" in *[!0-9a-fA-F-]*) continue ;; esac
                case "$_day $_time" in
                    [0-9][0-9]-[0-9][0-9]' '[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]) ;;
                    *) continue ;;
                esac
                _when=unknown
                if [ -n "$_boot" ]; then
                    if [ "$_boot" = "$_seen" ]; then _when=current; else _when=previous; fi
                fi
                _observed=${_observed:+$_observed,}$_c.$_r
                print -r -- "native.last.$_c.$_r=$_when $_day $_time"
            done
        done
    fi
    [ -z "$_observed" ] || print -r -- "native.observed=$_observed"
    print -r -- "native.install=$_state"
    for _r in pending interrupted fault; do
        _f=$_iap/danpung-iap-native.$_r
        if [ -n "$_gen" ] && [ -f "$_f" ] && [ ! -L "$_f" ] &&
            read -r _v _recordgen _a _extra 2>/dev/null < "$_f" && [ "$_v" = v2 ] &&
            [ "$_recordgen" = "$_gen" ] && [ -z "$_extra" ]; then
            case "$_a" in 1|2|3) print -r -- "native.iap2.$_r=$_a" ;; esac
        fi
    done
}
seat_session_lines() {
    local _dir=$LL_THEME_FILES _name _file _line _key _value _i
    [ ! -L /data/data/com.daudio.app.dipo ] && [ -d "$_dir" ] && [ ! -L "$_dir" ] || return 0
    for _name in seats seats.prev; do
        _file=$_dir/danpung-cpc.$_name
        [ -f "$_file" ] && [ ! -L "$_file" ] || continue
        _i=0
        while IFS= read -r _line && [ "$_i" -lt 16 ]; do
            _i=$((_i + 1))
            _key=${_line%%=*}; _value=${_line#*=}
            case "$_key" in v|gen|mask|steps|max|sub0|sub1|write|raw|level|on|tx|sent) ;; *) continue ;; esac
            case "$_value" in ''|*[!0-9,-]*) continue ;; esac
            [ "${#_value}" -le 120 ] && print -r -- "cp.$_name.$_key=$_value"
        done 2>/dev/null < "$_file"
    done
    return 0
}

# The input is one bounded read of an atomically published snapshot. A NUL,
# oversized or partial record invalidates all fields before any line is emitted.
link_snapshot_record() {
    local _blob _payload _key _line _fields _prefix=$1
    if IFS= read -r -d '' _blob; then return 1; fi
    case "${_blob%%$'\n'*}" in
        v=1) _fields=$LL_CP_LINK_FIELDS; [ "${#_blob}" -le 512 ] || return 1 ;;
        v=2) _fields=$LL_CP_LINK_FIELDS_V2; [ "${#_blob}" -le 768 ] || return 1 ;;
        *) return 1 ;;
    esac
    _payload=
    for _key in $_fields; do
        case "$_blob" in *$'\n'*) ;; *) return 1 ;; esac
        _line=${_blob%%$'\n'*}; _blob=${_blob#*$'\n'}
        [ "${#_line}" -le 32 ] || return 1
        case "$_line" in "$_key="*) ;; *) return 1 ;; esac
        _payload="${_payload:+$_payload }$_line"
    done
    [ -z "$_blob" ] && ll_cp_link_fields_ok "$_payload" || return 1
    for _line in $_payload; do print -r -- "$_prefix.$_line"; done
}
nav_pcm_status() {
    local _raw _i _word _magnitude _limit _state _first _second
    _raw=$(ll_getprop sys.danpung.navpcm)
    case "$_raw" in ''|*[!0-9\ -]*) return 1 ;; esac
    [ "${#_raw}" -le 91 ] || return 1
    set -- $_raw
    [ "$#" -eq 10 ] && [ "$*" = "$_raw" ] && [ "$1" = 1 ] || return 1
    _i=0
    for _word in "$@"; do
        _i=$((_i+1))
        _magnitude=${_word#-}
        case "$_magnitude" in ''|*[!0-9]*|0?*|???????????*) return 1 ;; esac
        [ "$_word" != -0 ] || return 1
        _limit=2147483647
        case $_i in
            2) case "$_word" in 0|-*) return 1 ;; esac ;;
            3) case "$_word" in -*) return 1 ;; esac ;;
            4|6) case "$_word" in -*) _limit=2147483648 ;; esac ;;
            7|8) case "$_word" in -1) continue ;; -*|???????*) return 1 ;; esac ;;
            9|10) case "$_word" in -*|???????*) return 1 ;; esac ;;
        esac
        if [ "${#_magnitude}" -eq 10 ] && [[ $_magnitude > $_limit ]]; then return 1; fi
    done
    _first=$4; _state=$5; _second=$6
    [ "$_first" != 0 ] && [ "$9" -ge 1 ] && [ "${10}" -le "$9" ] || return 1
    case "$_state" in
        0) [ "$_second" = 0 ] && [ "$8" = -1 ] || return 1 ;;
        1) [ "$_second" = 0 ] || return 1 ;;
        2) [ "$_second" != 0 ] || return 1 ;;
        *) return 1 ;;
    esac
    kv navpcm "v=1 gen=$2 block=$3 first=$_first state=$_state second=$_second gap_us=$7 retry_us=$8 failures=$9 omitted=${10}"
}
link_session_lines() {
    local _dir=$LL_THEME_FILES _base=${LL_THEME_FILES%/*} _file _key
    [ ! -L "${_base%/*}" ] && [ ! -L "$_base" ] && [ ! -L "$_dir" ] && [ -d "$_dir" ] || return 0
    for _key in link link.prev; do
        _file=$_dir/danpung-cpc.$_key
        [ ! -L "$_file" ] && [ -f "$_file" ] || continue
        # The writer may rotate the name after the first check. Read only the
        # already-open regular file while its validated path still names it.
        {
            if [ ! -L "${_base%/*}" ] && [ ! -L "$_base" ] && [ ! -L "$_dir" ] &&
                [ ! -L "$_file" ] && [ -f /proc/self/fd/8 ] && [ "$_file" -ef /proc/self/fd/8 ]; then
                dd bs=769 count=1 <&8 2>/dev/null | link_snapshot_record "cp.$_key"
            fi
        } 2>/dev/null 8< "$_file"
    done
    return 0
}

# v1.17.2 .job contains private names, zip paths and a boot token. Only
# fixed enums reach the USB. .hook exists only while its hook is running.
install_history_rows() {
    local _skip=$1 _line _day _clock _seq _rc _state _step _rows=0 _n
    set -A _attempts --
    while IFS= read -r _line || [ -n "$_line" ]; do
        if [ "$_skip" = 1 ]; then _skip=0; continue; fi
        [ "${#_line}" -le 512 ] || continue
        case "$_line" in ????-??-??' '??:??:??' queue: job '*' danpung'*) ;; *) continue ;; esac
        _day=${_line%% *}; _line=${_line#* }; _clock=${_line%% *}
        case "$_day" in [0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]) ;; *) continue ;; esac
        case "$_clock" in [0-2][0-9]:[0-5][0-9]:[0-5][0-9]) ;; *) continue ;; esac
        _line=${_line#*' queue: job '}; _seq=${_line%% *}; _line=${_line#* }
        case "$_seq" in ''|*[!0-9]*|?????????*) continue ;; esac
        _rc=-1 _step=unknown
        case "$_line" in
            'install danpung rc='*)
                _rc=${_line#'install danpung rc='}
                case "$_rc" in 0) _state=success ;; [1-9]|[1-9][0-9]|[1-9][0-9][0-9]) _state=failed ;; *) continue ;; esac
                _step=job_exit ;;
            '(install danpung) interrupted by a reboot') _state=interrupted ;;
            '(install danpung) interrupted by a reboot inside a hook') _state=interrupted; _step=hook ;;
            *) continue ;;
        esac
        _attempts[_rows%8]="at=${_day}T$_clock seq=$_seq action=install step=$_step rc=$_rc state=$_state"
        _rows=$((_rows+1))
    done
    _n=0; [ "$_rows" -le 8 ] || _n=$((_rows-8))
    print -r -- "nemesis_history_rows=$((_rows-_n))"
    while [ "$_n" -lt "$_rows" ]; do
        print -r -- "nemesis.history=${_attempts[_n%8]}"
        _n=$((_n+1))
    done
}
install_history_summary() {
    local _root=/data/nemesis _size _skip=0 _path
    _path=$_root/nemesis.log
    if [ -L "$_root" ] || [ -L "$_path" ] || [ ! -f "$_path" ]; then print -r -- 'nemesis_history_rows=0'; return; fi
    # Read at most 257 KiB, including a possible partial first block. Never make a raw staging file.
    set -- $(ls -l "$_path" 2>/dev/null)
    _size=$4
    # Android toolbox: MODE USER GROUP SIZE; desktop/coreutils also prints a link count.
    case "$2" in ''|*[!0-9]*) ;; *) _size=$5 ;; esac
    case "$_size" in ''|*[!0-9]*|???????????*) print -r -- 'nemesis_history_rows=0'; return ;; esac
    if [ "$_size" -gt 262144 ]; then _skip=$((_size/1024-256)); fi
    if [ "$_skip" -gt 0 ]; then
        dd if="$_path" bs=1024 skip="$_skip" count=257 2>/dev/null | install_history_rows 1
    else
        dd if="$_path" bs=1024 count=257 2>/dev/null | install_history_rows 0
    fi
}
queue_summary() {
    local _dir=/data/nemesis/queue _file _seq _base _state _action _id _rc _unclean _step _error _line _row _i
    NEMESIS_QUEUE_ROWS=0
    if [ ! -L /data/nemesis ] && [ -d "$_dir" ] && [ ! -L "$_dir" ]; then
        set --
        for _file in "$_dir"/[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9].job; do
            [ -f "$_file" ] && [ ! -L "$_file" ] || continue
            set -- "$@" "$_file"
            [ "$#" -le 8 ] || shift
        done
        for _file in "$@"; do
            _base=${_file%.job}; _seq=${_base##*/}
            _action=unknown _state=unknown _id=other _rc=unknown _unclean=unknown _step=unknown _error=none _i=0
            while IFS= read -r _line && [ "$_i" -lt 24 ]; do
                _i=$((_i + 1))
                case "$_line" in
                    state=queued|state=running|state=failed|state=interrupted) _state=${_line#*=} ;;
                    action=install|action=uninstall|action=repair) _action=${_line#*=} ;;
                    id=danpung) _id=danpung ;;
                    rc=-1|rc=[0-9]|rc=[0-9][0-9]|rc=[0-9][0-9][0-9]) _rc=${_line#*=} ;;
                    unclean=0|unclean=1) _unclean=${_line#*=} ;;
                esac
            done 2>/dev/null < "$_file"
            if [ "$_id" = danpung ] && [ -f "$_base.hook" ] && [ ! -L "$_base.hook" ]; then
                _line=
                IFS= read -r _line 2>/dev/null < "$_base.hook"
                case "${_line##*/}" in pre.sh|post.sh|preun.sh|postun.sh) _step=${_line##*/} ;; esac
            fi
            case "$_state:$_unclean" in interrupted:1) _error=interrupted_in_hook ;; interrupted:*) _error=interrupted ;; failed:*) _error=job_failed ;; esac
            if [ "$_id:$_state" = danpung:failed ] && [ -f "$_base.out" ] && [ ! -L "$_base.out" ]; then
                # Display only a known package error code from the bounded diagnostic prefix.
                _line=$(dd if="$_base.out" bs=4096 count=8 2>/dev/null | while IFS= read -r _row; do
                    case "$_row" in
                        danpung.post.error=native_dir|danpung.post.error=epoch_read|danpung.post.error=boot_read|danpung.post.error=epoch_format|danpung.post.error=epoch_path|danpung.post.error=epoch_write|danpung.post.error=epoch_prop|\
                        danpung.post.error=control_path|danpung.post.error=safemode|danpung.post.error=build|danpung.post.error=wave|danpung.post.error=settings_lib|danpung.post.error=control_mode|danpung.post.error=d_flags|danpung.post.error=d_flags_busy)
                            print -r -- "${_row#*=}"; break ;;
                    esac
                done)
                if [ -n "$_line" ]; then _step=post.sh; _error=$_line; fi
            fi
            print -r -- "nemesis.queue.$_seq=state=$_state action=$_action id=$_id rc=$_rc unclean=$_unclean step=$_step error=$_error"
            NEMESIS_QUEUE_ROWS=$((NEMESIS_QUEUE_ROWS + 1))
        done
    fi
    print -r -- "nemesis_queue_rows=$NEMESIS_QUEUE_ROWS"
    install_history_summary
}
nav_audio_fields_ok() {
    local _row=$1 _name _names _v _min _glob=0
    [ "${#_row}" -le 512 ] || return 1
    case "$-" in *f*) ;; *) set -f; _glob=1 ;; esac
    set -- $_row
    [ "$_glob" -eq 0 ] || set +f
    [ "$*" = "$_row" ] || return 1
    _names='gen mode codec hz ch alt_starts alt_rebuf alt_grace alt_pcm_retry0 alt_pcm_retry1 alt_first_buf_min_ms alt_first_buf_max_ms native_rebuf'
    case "$#" in 13) ;; 15) _names="$_names policy wake" ;; 18) _names="$_names policy wake part full init_ms" ;; *) return 1 ;; esac
    for _name in $_names; do
        _v=${1#*=}; [ "$1" = "$_name=$_v" ] || return 1; shift
        case "$_v" in
            -1) case "$_name" in gen|alt_starts|alt_rebuf|alt_pcm_retry[01]) return 1 ;; esac ;;
            ''|*[!0-9]*|0?*|???????????*) return 1 ;;
            ??????????) [[ "$_v" > 2147483647 ]] && return 1 ;;
        esac
        case "$_name" in
            gen) [ "$_v" -ge 1 ] || return 1 ;;
            mode|policy) case "$_v" in -1|[012]) ;; *) return 1 ;; esac ;;
            codec) case "$_v" in -1|[123]) ;; *) return 1 ;; esac ;;
            hz) case "$_v" in -1|16000|24000|44100|48000) ;; *) return 1 ;; esac ;;
            ch) case "$_v" in -1|[12]) ;; *) return 1 ;; esac ;;
            alt_first_buf_min_ms) _min=$_v ;;
            alt_first_buf_max_ms)
                if [ "$_min" -eq -1 ]; then [ "$_v" -eq -1 ] || return 1
                else [ "$_v" -ge "$_min" ] && [ "$_v" -le 120000 ] || return 1; fi ;;
            init_ms) [ "$_v" -le 120000 ] || return 1 ;;
        esac
    done
    return 0
}
nav_audio_summary() {
    local _file _row
    newest_seg
    if [ -z "$SEG_NEWEST" ] || [ -L "$SEG_NEWEST" ]; then
        print -r -- 'navaudio=unobserved'; return 0
    fi
    for _file in "$SEG_NEWEST/live.kv" "$SEG_NEWEST/detail.stats"; do
        [ -f "$_file" ] && [ ! -L "$_file" ] || continue
        while IFS= read -r _row; do
            case "$_row" in 'navaudio=gen='*) ;; *) continue ;; esac
            if nav_audio_fields_ok "${_row#navaudio=}"; then print -r -- "$_row"; return 0; fi
        done 2>/dev/null < "$_file"
    done
    print -r -- 'navaudio=unobserved'
}
write_sysinfo() {
    local _d _nv _nv2 _build= _id
    if [ -f "$LL_APP/BUILD" ] && [ ! -L "$LL_APP/BUILD" ] && IFS= read -r _build 2>/dev/null < "$LL_APP/BUILD"; then
        _build=${_build%% *}
        case "$_build" in *[!A-Za-z0-9._-]*) _build=unreadable ;; esac
    fi
    _nv=$("$LL_NEMESIS" version 2>/dev/null)
    case "$_nv" in *[!0-9A-Za-z._-]*) _nv=unreadable ;; esac
    ll_uptime
    {
        print -r -- "build=$_build"
        print -r -- "product=$(ll_getprop ro.build.product)"
        print -r -- "compat_tier=$(ll_product_tier)"
        print -r -- "onebin_model=$(ll_onebin_model)"
        print -r -- "persist.danpung.log=$(ll_getprop persist.danpung.log)"
        print -r -- "persist.danpung.lane.log=$(ll_getprop persist.danpung.lane.log)"
        print -r -- "persist.danpung.cp.lanes=$(ll_getprop persist.danpung.cp.lanes)"
        print -r -- "persist.danpung.cp.keepbt=$(ll_getprop persist.danpung.cp.keepbt)"
        print -r -- "persist.danpung.media.autopopup=$(ll_getprop persist.danpung.media.autopopup)"
        print -r -- "persist.danpung.delete.aa=$(ll_getprop persist.danpung.delete.aa)"
        print -r -- "persist.danpung.ar.dist=$(ll_getprop persist.danpung.ar.dist)"
        print -r -- "persist.danpung.dist.round=$(ll_getprop persist.danpung.dist.round)"
        for _id in $AR_SPEED_PROPS sys.danpung.ar.aa sys.danpung.ar.cp; do print -r -- "$_id=$(ll_getprop "$_id")"; done
        print -r -- "persist.danpung.aa.version=$(ll_getprop persist.danpung.aa.version)"
        print -r -- "persist.danpung.detail.log=$(ll_getprop persist.danpung.detail.log)"
        for _id in persist.danpung.aa.climate persist.danpung.aa.seat_c persist.danpung.aa.dpi persist.danpung.aa.buffer persist.danpung.cp.climate persist.danpung.cp.theme persist.danpung.cp.appearance persist.danpung.switch.keep persist.danpung.switch.autoenter persist.danpung.switch.autoplay; do
            print -r -- "$_id=$(ll_getprop "$_id")"
        done
        # also cover a session that began before this recording), then which gate and theme files exist. Only whether
        # a file is there is read, never what is in it.
        for _id in sys.danpung.cptheme sys.danpung.cptheme.guard sys.danpung.cpc.guard sys.danpung.cpstd.guard sys.danpung.d.carplay sys.danpung.d.climate sys.danpung.aaclimate sys.danpung.cc.guard sys.danpung.cpsess0 sys.danpung.cplayout0 sys.danpung.cpreq0 sys.danpung.cpsess sys.danpung.cplayout sys.danpung.cpreq sys.danpung.themegate sys.danpung.ppswitch sys.danpung.cpappear sys.danpung.cpappear.set; do
            _nv2=$(ll_getprop "$_id")
            if [ "$_id" = sys.danpung.d.climate ]; then
                # The climate rail's own enum (ClimateAuthority): anything else is withheld.
                case "$_nv2" in ''|dcore|legacy|0|1) ;; *) _nv2=unreadable ;; esac
            else
                case "$_nv2" in *[!0-9v\;-]*) _nv2=unreadable ;; esac
                [ "${#_nv2}" -le 91 ] || _nv2=unreadable
            fi
            print -r -- "$_id=$_nv2"
        done
        print -r -- "cpfiles=$(cp_files_line)"
        print -r -- "cpfiles2=$(cp_files2_line)"
        print -r -- "iap2files=$(iap2_files_line)"
        print -r -- "dcontrol=$(d_control_line)"
        print -r -- "ddaemons=$(d_daemons_line)"
        print -r -- "ccfiles=$(ll_cc_files_line)"
        seat_session_lines
        link_session_lines
        nav_audio_summary
        nav_pcm_status || kv navpcm unobserved
        queue_summary
        print -r -- "usb_logs=${USB_LOGS:-0}"
        native_health_lines
        print -r -- "aa_climate_state=$(aa_climate_state)"
        print -r -- "cp_climate_state=$(cp_climate_state)"
        for _id in $LL_IAP2_PROPS; do print -r -- "$_id=$(ll_getprop "$_id")"; done
        print -r -- "aa_version=$(ll_aa_version)"
        for _id in persist.service.adb.tcp.enable persist.adb.tcp.port service.adb.tcp.port; do
            print -r -- "$_id=$(ll_getprop "$_id")"
        done
        print -r -- "net=$(netcfg 2>/dev/null | ll_net)"
        print -r -- "wall=$(date 2>/dev/null)"
        print -r -- "uptime=$LL_UP_RAW"
        print -r -- "boot_id=$LL_BOOT"
        print -r -- "nemesis=$_nv"
        print -r -- "mode=$(ll_mode)"
        print -r -- "integrity=$(integrity_line)"
        print -r -- "processes=$(ll_procs)"
        for _d in "$LL_SEG"/s*; do
            [ -d "$_d" ] || continue
            print -r -- "segment=${_d##*/}"
        done
        df /data 2>/dev/null
    } 2>/dev/null > "$1"
}
# The owner approved exactly these two NEMESIS files, nothing else from /data/nemesis/logs. Read only; what is
# copied is the masked tail in LL_RUN. /data/nemesis/nemesis.log is not one of them.
USB_LOG_LINES=512 USB_LOG_WHOLE_KIB=1024 USB_LOG_TAIL_KIB=256
tail_stage() {
    local _n=0 _i _line _lc
    typeset -l _lc
    set -A TAIL_BUF
    while IFS= read -r _line || [ -n "$_line" ]; do
        if [ "$1" -eq 1 ]; then set -- 0; continue; fi
        TAIL_BUF[_n % USB_LOG_LINES]=$_line
        _n=$((_n + 1))
    done
    _i=0
    [ "$_n" -le "$USB_LOG_LINES" ] || _i=$((_n - USB_LOG_LINES))
    while [ "$_i" -lt "$_n" ]; do
        _line=${TAIL_BUF[_i % USB_LOG_LINES]}
        _i=$((_i + 1))
        # Cut before masking: a mask costs the square of the length. Masks shrink the text, so what this cut split
        # could move into the 400 kept below: a cut line also loses the hex or digit run at its end.
        if [ "${#_line}" -gt 512 ]; then
            _line=${_line:0:512}
            _line=${_line%%+([0-9A-Fa-f:-])}
        fi
        _lc=$_line
        if ll_private_network_text "$_lc"; then print -r -- '<WITHHELD>'; continue; fi
        case "$_line" in *[!\ -~]*) _line=${_line//[!\ -~]/?} ;; esac
        _line=${_line//[0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f]/<MAC>}
        _line=${_line//[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*([0-9])/<NUM>}
        # A case pattern does take a variable. Should a mask not have worked, the line stays out.
        case "$_line" in *$MAC*|*$D9*|*'<NUM>'[0-9]*) _line='<LINE WITHHELD: mask failed>' ;; esac
        print -r -- "${_line:0:400}"
    done
}
tail_masked() {
    # $1 source, $2 destination. 1 = nothing to copy, also for a log too long to read here without dd.
    local _size=0 _line
    [ -f "$1" ] && [ ! -L "$1" ] || return 1
    _line=$(ls -l "$1" 2>/dev/null)
    set -f; set -- "$1" "$2" $_line; set +f
    _size=$6
    case "$_size" in ''|*[!0-9]*) return 1 ;; esac
    if [ "$((_size / 1024))" -le "$USB_LOG_WHOLE_KIB" ]; then
        tail_stage 0 2>/dev/null < "$1" > "$2"
    else
        dd if="$1" bs=1024 skip=$((_size / 1024 - USB_LOG_TAIL_KIB)) 2>/dev/null | tail_stage 1 2>/dev/null > "$2"
    fi
    [ -s "$2" ]
}
copy_usb_logs() {
    # $1 destination folder on the stick.
    local _work=$LL_RUN/usblogs _name
    rm -rf "$_work" 2>/dev/null
    mkdir "$_work" 2>/dev/null || return 0
    tail_masked /data/nemesis/logs/usb-handler/usb-handler.log "$_work/usb-handler.log" || rm -f "$_work/usb-handler.log" 2>/dev/null
    tail_masked /data/nemesis/logs/usb-session.log "$_work/usb-session.log" || rm -f "$_work/usb-session.log" 2>/dev/null
    if any_entry "$_work"; then
        copy_dir "$_work" "$1"
        for _name in usb-handler.log usb-session.log; do
            [ -s "$_work/$_name" ] && [ -f "$1/$_name" ] && [ ! -L "$1/$_name" ] &&
                cmp "$_work/$_name" "$1/$_name" >/dev/null 2>&1 && USB_LOGS=$((USB_LOGS + 1))
        done
    fi
}
# Format of `nemesis livepatch status`:
#   Line 1: wrapper=<0|1> safe=<0|1>
#   Lines 2..N: <target_path> <mounted|farmed|unmounted>
# Format of livepatch-targets.txt:
#   <mounted|farmed> <target_path> <md5|-|featurexml|audio:reference-input:reference-output>
lp_state_for() {
    local _nl='
' _rest=$LP_STATUS_ROWS _row _p _s
    LP_GOT=missing
    while [ -n "$_rest" ]; do
        _row=${_rest%%"$_nl"*}
        _rest=${_rest#*"$_nl"}
        [ -n "$_row" ] || continue
        _p=${_row%% *}
        _s=${_row#* }
        if [ "$_p" = "$1" ]; then
            LP_GOT=$_s
            return 0
        fi
    done
    return 1
}
lp_odex_ok() {
    local _f=$1 _h1= _h2=
    [ -f "$_f" ] && [ ! -L "$_f" ] && [ -s "$_f" ] || return 1
    { IFS= read -r _h1 && IFS= read -r -d '' _h2; } 2>/dev/null < "$_f" || true
    [ "$_h1" = dey ] || return 1
    case "$_h2" in 035|036) return 0 ;; esac
    return 1
}
lp_featurexml_clean() {
    local _f=$1 _line _cr
    [ -f "$_f" ] && [ ! -L "$_f" ] || return 1
    _cr=$(print -n '\r')
    while IFS= read -r _line || [ -n "$_line" ]; do
        _line=${_line%"$_cr"}
        while :; do case "$_line" in ' '*|'	'*) _line=${_line#?} ;; *) break ;; esac; done
        while :; do case "$_line" in *' '|*'	') _line=${_line%?} ;; *) break ;; esac; done
        case "$_line" in
            ''|'#'*) continue ;;
            '-/system/etc/permissions/com.hkmc.software.wifihotspot.xml'|\
            '-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml'|\
            '-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml')
                return 1 ;;
        esac
    done 2>/dev/null < "$_f"
    return 0
}
lp_featurexml_status() {
    local _nl='
' _rest=$LP_STATUS_ROWS _row _p _s _sub _td _td_seen=0 _f
    LP_FX_LIVE_OK=0 LP_FX_MATCHED=0 LP_FX_PATHS= LP_FX_TD_NEED= LP_FX_DISK_ANY=0
    [ "$LP_OK" -eq 1 ] || return 1
    _td=$(ll_getprop ro.mobis.targetdir)
    while :; do case "$_td" in */) _td=${_td%/} ;; *) break ;; esac; done
    case "$_td" in
        /system/onebin/?*)
            _sub=${_td#/system/onebin/}
            case "$_sub" in */*|''|.|..) ;; *)
                [ ! -f "$_td/featurexml.cfg" ] || LP_FX_TD_NEED=$_td/featurexml.cfg ;;
            esac ;;
    esac
    LP_FX_LIVE_OK=1
    while [ -n "$_rest" ]; do
        _row=${_rest%%"$_nl"*}
        _rest=${_rest#*"$_nl"}
        [ -n "$_row" ] || continue
        _p=${_row%% *}
        _s=${_row#* }
        case "$_p" in
            /system/onebin/*/featurexml.cfg)
                _sub=${_p#/system/onebin/}; _sub=${_sub%/featurexml.cfg}
                case "$_sub" in ''|.|..|*/*) continue ;; esac ;;
            *) continue ;;
        esac
        LP_FX_MATCHED=$((LP_FX_MATCHED + 1))
        LP_FX_PATHS="$LP_FX_PATHS$_p$_nl"
        [ "$_p" != "$LP_FX_TD_NEED" ] || _td_seen=1
        case "$_s" in
            mounted|farmed) ;;
            *) LP_FX_LIVE_OK=0 ;;
        esac
    done
    if [ -n "$LP_FX_TD_NEED" ] && [ "$_td_seen" -ne 1 ]; then
        LP_FX_LIVE_OK=0
    fi
    if [ "$LP_FX_MATCHED" -eq 0 ]; then
        for _f in /system/onebin/*/featurexml.cfg; do
            [ ! -f "$_f" ] || LP_FX_DISK_ANY=1
        done
        if [ "$LP_SAFE" = 1 ] || [ "$LP_FX_DISK_ANY" -eq 1 ]; then
            LP_FX_LIVE_OK=0
        fi
    fi
    [ "$LP_FX_LIVE_OK" -eq 1 ]
}
lp_read_status() {
    local _out _nl='
' _rest _row _first=1 _exp _target _md5 _extra _got
    LP_OK=0 LP_WRAPPER=unknown LP_SAFE=unknown
    LP_MOUNTED_OK=0 LP_MOUNTED_TOTAL=0 LP_FARMED_OK=0 LP_FARMED_TOTAL=0 LP_UNMOUNTED=0
    LP_TARGETS_OK=0 LP_STATUS_ROWS= LP_BUILD=unknown
    if [ -f "$LL_APP/BUILD" ] && [ ! -L "$LL_APP/BUILD" ] && IFS= read -r LP_BUILD 2>/dev/null < "$LL_APP/BUILD"; then
        LP_BUILD=${LP_BUILD%% *}
        case "$LP_BUILD" in ''|*[!A-Za-z0-9._-]*) LP_BUILD=unreadable ;; esac
    fi
    if [ -x "$LL_NEMESIS" ] && _out=$("$LL_NEMESIS" livepatch status 2>/dev/null); then
        _rest=$_out$_nl
        while [ -n "$_rest" ]; do
            _row=${_rest%%"$_nl"*}
            _rest=${_rest#*"$_nl"}
            [ -n "$_row" ] || continue
            if [ "$_first" -eq 1 ]; then
                _first=0
                case "$_row" in
                    'wrapper='[01]' safe='[01])
                        LP_WRAPPER=${_row#wrapper=}; LP_WRAPPER=${LP_WRAPPER%% *}
                        LP_SAFE=${_row#*safe=}
                        LP_OK=1 ;;
                    *) break ;;
                esac
            else
                LP_STATUS_ROWS="$LP_STATUS_ROWS$_row$_nl"
            fi
        done
    fi
    if [ -s "$LL_LP_TARGETS" ] && [ ! -L "$LL_LP_TARGETS" ]; then
        LP_TARGETS_OK=1
        while read -r _exp _target _md5 _extra; do
            case "$_exp" in ''|'#'*) continue ;; esac
            case "$_exp" in
                mounted) LP_MOUNTED_TOTAL=$((LP_MOUNTED_TOTAL + 1)) ;;
                farmed) LP_FARMED_TOTAL=$((LP_FARMED_TOTAL + 1)) ;;
                *) continue ;;
            esac
            if [ "$_exp" = mounted ] && [ "$_target" = '/system/onebin/*/featurexml.cfg' ] && [ "$_md5" = featurexml ]; then
                if lp_featurexml_status; then
                    LP_MOUNTED_OK=$((LP_MOUNTED_OK + 1))
                else
                    LP_UNMOUNTED=$((LP_UNMOUNTED + 1))
                fi
                continue
            fi
            lp_state_for "$_target"
            if [ "$_exp" = mounted ] && { [ "$LP_GOT" = mounted ] || [ "$LP_GOT" = farmed ]; }; then
                LP_MOUNTED_OK=$((LP_MOUNTED_OK + 1))
            elif [ "$_exp" = farmed ] && [ "$LP_GOT" = farmed ]; then
                LP_FARMED_OK=$((LP_FARMED_OK + 1))
            else
                LP_UNMOUNTED=$((LP_UNMOUNTED + 1))
            fi
        done 2>/dev/null < "$LL_LP_TARGETS"
    elif [ "$LP_OK" -eq 1 ]; then
        _rest=$LP_STATUS_ROWS
        while [ -n "$_rest" ]; do
            _row=${_rest%%"$_nl"*}
            _rest=${_rest#*"$_nl"}
            [ -n "$_row" ] || continue
            _got=${_row#* }
            case "$_got" in
                mounted) LP_MOUNTED_OK=$((LP_MOUNTED_OK + 1)); LP_MOUNTED_TOTAL=$((LP_MOUNTED_TOTAL + 1)) ;;
                farmed) LP_FARMED_OK=$((LP_FARMED_OK + 1)); LP_FARMED_TOTAL=$((LP_FARMED_TOTAL + 1)) ;;
                unmounted) LP_UNMOUNTED=$((LP_UNMOUNTED + 1)) ;;
            esac
        done
    fi
    [ "$LP_OK" -eq 1 ]
}
lp_is_md5() {
    case "$1" in
        [0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]) return 0 ;;
        *) return 1 ;;
    esac
}
lp_table_out_md5() {
    local _want=$1 _t _o _s _m _extra
    typeset -l _m _s
    LP_TABLE_MD5=
    LP_TABLE_STOCK=
    [ -f "$LL_LP_TABLE" ] && [ ! -L "$LL_LP_TABLE" ] || return 1
    while read -r _t _o _s _m _extra; do
        [ "$_t" = "$_want" ] || continue
        if lp_is_md5 "$_m"; then
            LP_TABLE_MD5=$_m
            LP_TABLE_STOCK=$_s
            return 0
        fi
        return 1
    done 2>/dev/null < "$LL_LP_TABLE"
    return 1
}
lp_pkg_status_ok() {
    local _f=$LL_LP_PKG_STATUS _t _st _det _lc _seen_ok=0
    typeset -l _lc
    if [ ! -f "$_f" ] || [ -L "$_f" ] || [ ! -r "$_f" ] || [ ! -s "$_f" ]; then
        return 2
    fi
    while IFS='	' read -r _t _st _det || [ -n "$_t" ]; do
        [ -n "$_t" ] || continue
        _lc=$_st
        case "$_lc" in *failed*|*damaged*) return 1 ;; esac
        case "$_lc" in *active*|*applied*|ok|done|patched) _seen_ok=1 ;; esac
        _lc="$_t $_st $_det"
        case " $_lc " in *' failed '*|*' damaged '*) return 1 ;; esac
        case " $_lc " in *' active '*|*' applied '*|*' ok '*) _seen_ok=1 ;; esac
    done 2>/dev/null < "$_f"
    [ "$_seen_ok" -eq 1 ] && return 0
    return 1
}
# NEMESIS records the final hash in table and writes a separate target/state/detail
# row for every package in the chain. Detail is free text and cannot establish ownership.
lp_native_ownership() {
    local _want=$1 _own_dir=${LL_LP_PKG_STATUS%/status} _root _dir _st _t _s _detail _own=0 _peer=0 _unknown=0
    _root=${_own_dir%/*}
    LP_NATIVE_OWNER=unknown
    [ -d "$_root" ] && [ ! -L "$_root" ] && [ -r "$_root" ] && [ -x "$_root" ] || return
    for _dir in "$_root"/*; do
        [ ! -L "$_dir" ] || { _unknown=1; continue; }
        [ -d "$_dir" ] || continue
        _st=$_dir/status
        [ -f "$_st" ] && [ ! -L "$_st" ] && [ -r "$_st" ] || { _unknown=1; continue; }
        while IFS='	' read -r _t _s _detail || [ -n "$_t" ]; do
            [ "$_t" = "$_want" ] || continue
            case "$_s" in
                ok|active|applied|done|patched)
                    if [ "$_dir" = "$_own_dir" ]; then _own=1; else _peer=1; fi ;;
                *) _unknown=1 ;;
            esac
        done 2>/dev/null < "$_st"
    done
    if [ "$_own" -eq 1 ] && [ "$_peer" -eq 1 ]; then LP_NATIVE_OWNER=shared
    elif [ "$_own" -eq 1 ] && [ "$_unknown" -eq 0 ]; then LP_NATIVE_OWNER=single
    fi
}
lp_assembly_pin() {
    local _pairs=$1 _wanted=$2 _pair _seen=, _matched=
    typeset -l _source _output
    LP_ASSEMBLY_MD5=
    lp_is_md5 "$_wanted" || return 1
    [ -n "$_pairs" ] || return 0
    case "$_pairs" in *,) return 1 ;; esac
    while [ -n "$_pairs" ]; do
        _pair=${_pairs%%,*}
        case "$_pair" in *:*) ;; *) return 1 ;; esac
        _source=${_pair%%:*} _output=${_pair#*:}
        lp_is_md5 "$_source" && lp_is_md5 "$_output" || return 1
        case "$_seen" in *,"$_source",*) return 1 ;; esac
        _seen="$_seen$_source,"
        [ "$_source" != "$_wanted" ] || _matched=$_output
        [ "$_pairs" != "$_pair" ] || break
        _pairs=${_pairs#*,}
    done
    LP_ASSEMBLY_MD5=$_matched
    return 0
}
LP_INT_STATUS=unavailable LP_INT_OUT_OK=0 LP_INT_TOTAL=0 LP_INT_LIVE_OK=0 LP_INT_SYS_BAD=0 LP_INT_PKG_OK=1 LP_INT_LINE=
integrity_check() {
    local _exp _target _md5 _extra _out _got _verdict _build_ok=0 _md5_ok=0 _fx_out_ok _fx_sys_bad _fx_rest _fx_p _pkg_st=ok _pkg_rc=0 _unavail=0 _mismatch=0 _md5_l _nl='
'
    typeset -l _got _md5_l
    LP_INT_STATUS=unavailable LP_INT_OUT_OK=0 LP_INT_TOTAL=0 LP_INT_LIVE_OK=0 LP_INT_SYS_BAD=0 LP_INT_PKG_OK=1 LP_INT_LINE=
    LP_INT_SHARED=0 LP_INT_CHAIN_OK=0
    lp_read_status
    whence md5 >/dev/null 2>&1 && _md5_ok=1
    [ "$_md5_ok" -eq 1 ] || _unavail=1
    case "$LP_BUILD" in danpung-?*) _build_ok=1 ;; esac
    lp_pkg_status_ok
    _pkg_rc=$?
    if [ "$_pkg_rc" -eq 2 ]; then
        LP_INT_PKG_OK=0
        _pkg_st=unavailable
        _unavail=1
    elif [ "$_pkg_rc" -ne 0 ]; then
        LP_INT_PKG_OK=0
        _pkg_st=bad
        _mismatch=1
    fi
    if [ ! -f "$LL_LP_TABLE" ] || [ -L "$LL_LP_TABLE" ] || [ ! -r "$LL_LP_TABLE" ] || [ ! -s "$LL_LP_TABLE" ]; then
        _unavail=1
    fi
    if [ "$LP_TARGETS_OK" -eq 1 ]; then
        while read -r _exp _target _md5 _extra; do
            case "$_exp" in ''|'#'*) continue ;; esac
            LP_INT_TOTAL=$((LP_INT_TOTAL + 1))
            case "$_exp:$_target:${_extra:-}" in
                mounted:/system/*:|farmed:/system/*:) ;;
                *) _mismatch=1; continue ;;
            esac
            case "$_target" in *..*) _mismatch=1; continue ;; esac
            if [ "$_exp" = mounted ] && [ "$_target" = '/system/onebin/*/featurexml.cfg' ] && [ "$_md5" = featurexml ]; then
                lp_featurexml_status
                if [ "$LP_FX_LIVE_OK" -eq 1 ]; then
                    LP_INT_LIVE_OK=$((LP_INT_LIVE_OK + 1))
                else
                    _mismatch=1
                fi
                _fx_out_ok=1 _fx_sys_bad=0
                if [ "$LP_FX_MATCHED" -gt 0 ]; then
                    _fx_rest=$LP_FX_PATHS
                    while [ -n "$_fx_rest" ]; do
                        _fx_p=${_fx_rest%%"$_nl"*}
                        _fx_rest=${_fx_rest#*"$_nl"}
                        [ -n "$_fx_p" ] || continue
                        if ! lp_featurexml_clean "$LL_LP_OUT$_fx_p"; then
                            _fx_out_ok=0
                            _mismatch=1
                        fi
                        if lp_table_out_md5 "$_fx_p"; then
                            if [ "$_md5_ok" -ne 1 ]; then
                                _fx_out_ok=0
                                _unavail=1
                            elif [ -f "$LL_LP_OUT$_fx_p" ] && [ ! -L "$LL_LP_OUT$_fx_p" ]; then
                                _got=$(md5 "$LL_LP_OUT$_fx_p" 2>/dev/null); _got=${_got%% *}
                                if [ "$_got" != "$LP_TABLE_MD5" ]; then
                                    _fx_out_ok=0
                                    _mismatch=1
                                fi
                            else
                                _fx_out_ok=0
                                _mismatch=1
                            fi
                        else
                            _fx_out_ok=0
                            _unavail=1
                        fi
                        if [ ! -f "$_fx_p" ] || [ ! -r "$_fx_p" ]; then
                            _fx_sys_bad=1
                            _mismatch=1
                        fi
                    done
                    if [ -n "$LP_FX_TD_NEED" ]; then
                        if ! lp_featurexml_clean "$LL_LP_OUT$LP_FX_TD_NEED"; then
                            _fx_out_ok=0
                            _mismatch=1
                        fi
                        if lp_table_out_md5 "$LP_FX_TD_NEED"; then
                            if [ "$_md5_ok" -ne 1 ]; then
                                _fx_out_ok=0
                                _unavail=1
                            elif [ -f "$LL_LP_OUT$LP_FX_TD_NEED" ] && [ ! -L "$LL_LP_OUT$LP_FX_TD_NEED" ]; then
                                _got=$(md5 "$LL_LP_OUT$LP_FX_TD_NEED" 2>/dev/null); _got=${_got%% *}
                                if [ "$_got" != "$LP_TABLE_MD5" ]; then
                                    _fx_out_ok=0
                                    _mismatch=1
                                fi
                            else
                                _fx_out_ok=0
                                _mismatch=1
                            fi
                        else
                            _fx_out_ok=0
                            _unavail=1
                        fi
                        if [ ! -f "$LP_FX_TD_NEED" ] || [ ! -r "$LP_FX_TD_NEED" ]; then
                            _fx_sys_bad=1
                            _mismatch=1
                        fi
                    fi
                elif [ "$LP_FX_DISK_ANY" -eq 1 ] || [ "$LP_OK" -ne 1 ]; then
                    _fx_out_ok=0
                    _mismatch=1
                fi
                [ "$_fx_out_ok" -ne 1 ] || LP_INT_OUT_OK=$((LP_INT_OUT_OK + 1))
                [ "$_fx_sys_bad" -eq 0 ] || LP_INT_SYS_BAD=$((LP_INT_SYS_BAD + 1))
                continue
            fi
            lp_state_for "$_target"
            if [ "$LP_GOT" = "$_exp" ] || { [ "$_exp" = mounted ] && [ "$LP_GOT" = farmed ]; }; then
                LP_INT_LIVE_OK=$((LP_INT_LIVE_OK + 1))
            else
                _mismatch=1
            fi
            _out=$LL_LP_OUT$_target
            if [ "$_md5" = - ]; then
                if ! lp_odex_ok "$_out"; then
                    _mismatch=1
                elif ! lp_table_out_md5 "$_target"; then
                    _unavail=1
                elif [ "$_md5_ok" -ne 1 ]; then
                    _unavail=1
                elif [ -f "$_out" ] && [ ! -L "$_out" ]; then
                    _got=$(md5 "$_out" 2>/dev/null); _got=${_got%% *}
                    if [ "$_got" = "$LP_TABLE_MD5" ]; then
                        LP_INT_OUT_OK=$((LP_INT_OUT_OK + 1))
                    else
                        _mismatch=1
                    fi
                else
                    _mismatch=1
                fi
            elif ! lp_table_out_md5 "$_target"; then
                _unavail=1
            elif [ "$_md5_ok" -ne 1 ]; then
                _unavail=1
            elif [ -f "$_out" ] && [ ! -L "$_out" ]; then
                _got=$(md5 "$_out" 2>/dev/null); _got=${_got%% *}
                _md5_l=$_md5
                LP_NATIVE_OWNER=single
                case "$_target" in /system/lib/*.so) lp_native_ownership "$_target" ;; esac
                case "$_target:$_md5" in
                    /system/lib/*.so:assembly:*)
                        lp_assembly_pin "${_md5#assembly:}" "$LP_TABLE_STOCK" || _mismatch=1
                        _md5_l=$LP_ASSEMBLY_MD5 ;;
                    /system/lib/libCarPlayAudio.so:audio:*:*)
                        local _audio_pair=${_md5#audio:}
                        if ! lp_is_md5 "$LP_TABLE_STOCK"; then _md5_l=
                        elif [ "$LP_TABLE_STOCK" = "${_audio_pair%%:*}" ]; then _md5_l=${_audio_pair#*:}
                        else _md5_l=
                        fi ;;
                esac
                if [ "$LP_NATIVE_OWNER" = shared ]; then LP_INT_SHARED=$((LP_INT_SHARED + 1)); fi
                if [ "$_got" != "$LP_TABLE_MD5" ]; then
                    _mismatch=1
                elif [ "$LP_NATIVE_OWNER" != single ] || [ -z "$_md5_l" ]; then
                    LP_INT_CHAIN_OK=$((LP_INT_CHAIN_OK + 1))
                    _unavail=1
                elif [ "$_got" = "$_md5_l" ] && [ "$_got" = "$LP_TABLE_MD5" ]; then
                    LP_INT_OUT_OK=$((LP_INT_OUT_OK + 1))
                else
                    _mismatch=1
                fi
            else
                _mismatch=1
            fi
            # Farmed targets live as symlinks on a tmpfs farm; follow symlink when checking live readability.
            if [ ! -f "$_target" ] || [ ! -r "$_target" ]; then
                LP_INT_SYS_BAD=$((LP_INT_SYS_BAD + 1))
                _mismatch=1
            fi
        done 2>/dev/null < "$LL_LP_TARGETS"
    fi
    if [ "$LP_OK" -ne 1 ]; then _verdict=unavailable
    elif [ "$LP_SAFE" = 1 ]; then _verdict=safe_mode
    elif [ "$LP_TARGETS_OK" -ne 1 ]; then _verdict=unavailable
    elif [ "$_mismatch" -eq 1 ]; then _verdict=mismatch
    elif [ "$_unavail" -eq 1 ]; then _verdict=unavailable
    elif [ "$LP_WRAPPER" = 1 ] && [ "$LP_INT_TOTAL" -gt 0 ] &&
         [ "$LP_INT_LIVE_OK" -eq "$LP_INT_TOTAL" ] && [ "$LP_INT_OUT_OK" -eq "$LP_INT_TOTAL" ] &&
         [ "$LP_INT_SYS_BAD" -eq 0 ] && [ "$_build_ok" -eq 1 ] && [ "$LP_INT_PKG_OK" -eq 1 ]; then _verdict=ok
    else _verdict=mismatch; fi
    LP_INT_STATUS=$_verdict
    LP_INT_LINE="status=$_verdict wrapper=$LP_WRAPPER safe=$LP_SAFE live=$LP_INT_LIVE_OK/$LP_INT_TOTAL out=$LP_INT_OUT_OK/$LP_INT_TOTAL mounted=$LP_MOUNTED_OK/$LP_MOUNTED_TOTAL farmed=$LP_FARMED_OK/$LP_FARMED_TOTAL unmounted=$LP_UNMOUNTED sys_bad=$LP_INT_SYS_BAD pkg_status=$_pkg_st build=$LP_BUILD shared=$LP_INT_SHARED chain_only=$LP_INT_CHAIN_OK"
}
integrity_line() {
    integrity_check
    print -r -- "$LP_INT_LINE"
}
stat_add() {
    # $1 stats file: adds ring losses and reads the segment's own span.
    local _key _value
    [ -f "$1" ] || return 0
    while IFS='=' read -r _key _value; do
        case "$_value" in ''|*[!0-9]*) continue ;; esac
        case "$_key" in
            nav_discarded_lines|event_discarded_lines) RING_LOST=$((RING_LOST + _value)) ;;
            accepted_lines) ACCEPTED=$((ACCEPTED + _value)) ;;
        esac
    done 2>/dev/null < "$1"
}
detail_add() {
    # $1 detail statistics of a segment. What was stored, and what the rotation, the rate limit and a failed write cost.
    local _key _value
    [ -f "$1" ] || return 0
    while IFS='=' read -r _key _value; do
        case "$_value" in ''|*[!0-9]*) continue ;; esac
        case "$_key" in
            stored_lines) DETAIL_KEPT=$((DETAIL_KEPT + _value)) ;;
            rotated_out_lines|rate_dropped|write_failed) DETAIL_LOST=$((DETAIL_LOST + _value)) ;;
            max_lag_s) [ "$_value" -le "$DETAIL_LAG" ] || DETAIL_LAG=$_value ;;
        esac
    done 2>/dev/null < "$1"
}
span_add() {
    # $1 segment: uptime covered, and how many boots the saved segments span.
    local _key _value _start= _boot= _hb=
    [ -f "$1/seg.meta" ] || return 0
    while IFS='=' read -r _key _value; do
        case "$_key" in
            start_uptime) _start=${_value%%.*} ;;
            boot_id) _boot=$_value ;;
            ring_gap) [ "$_value" != 1 ] || RING_GAPS=$((RING_GAPS + 1)) ;;
        esac
    done 2>/dev/null < "$1/seg.meta"
    [ "$_boot" = "$SPAN_BOOT" ] || { BOOTS=$((BOOTS + 1)); SPAN_BOOT=$_boot; }
    IFS= read -r _hb 2>/dev/null < "$1/hb"
    _hb=${_hb%%.*}
    case "$_start:$_hb" in *[!0-9:]*|:*|*:) return 0 ;; esac
    [ "$_hb" -lt "$_start" ] || RECORDED=$((RECORDED + _hb - _start))
}
# cmp right after cp may only have read the page cache. Without a sync that reached the stick and a
# fresh read of it, nothing shows that the files are there, and the device copies go next.
settle_usb() {
    sync
    if [ -w /proc/sys/vm/drop_caches ] && print 1 2>/dev/null > /proc/sys/vm/drop_caches; then
        REVERIFY=cold
    else
        REVERIFY=cached
    fi
}
reverify_copied() {
    local _i=0
    settle_usb
    while [ "$_i" -lt "$COPY_COUNT" ]; do
        if ! copy_check "${COPIED_SRC[_i]}" "${COPIED_DST[_i]}" 0; then
            COPY_OK=0
            return 1
        fi
        _i=$((_i + 1))
    done
}
flush_copied() {
    local _i=0 _d
    while [ "$_i" -lt "$COPY_COUNT" ]; do
        rm -f "${COPIED_SRC[_i]}" 2>/dev/null
        _i=$((_i + 1))
    done
    # A directory goes only once nothing unsaved is left in it. Newer ones belong to the running logger.
    for _d in "$LL_SEG"/s* "$LL_SPOOL"/*; do
        [ -d "$_d" ] && [ ! -L "$_d" ] || continue
        case "$_d" in "$LL_SEG"/*) if [[ "${_d##*/}" > "$COPY_LAST" ]]; then continue; fi ;; esac
        any_entry "$_d" || rm -rf "$_d" 2>/dev/null
    done
    rm -f "$LL_LOST" 2>/dev/null
}
do_collect() {
    # $1 optional explicit USB root. Sets COLLECT_RESULT.
    local _mode _n _out _d _seq _name _first= _last= _segs=0 _unclean=0 _raw _result _spool _value _report=$LL_RUN/report.tmp _written _was_live=0
    COLLECT_RESULT=FAILED COLLECT_FLUSHED=0 COLLECT_INFO_ONLY=0
    _mode=$(ll_mode)
    if ! find_usb "$1"; then
        [ "$USB_COUNT" -lt 2 ] || refuse "USB가 ${USB_COUNT}개 연결되어 있습니다. 하나만 남기고 다시 실행하세요."
        refuse "기록용 USB 하나를 연결하세요."
    fi
    if [ "$_mode" = off ] && [ ! -f "$LL_SESSION" ] && ! unsaved && ! own_present; then
        # With recording off the export still includes system and USB handler information.
        COLLECT_INFO_ONLY=1
    fi
    toast "Danpung 기록: USB에 저장 중입니다. 끝났다는 알림이 나올 때까지 USB를 빼지 마세요."
    SAVE_ANNOUNCED=1
    cd -P "$USB_ROOT" && usb_mounted "$USB_ROOT" && [ . -ef "$USB_ROOT" ] ||
        refuse "USB 연결을 확인할 수 없습니다. 기록은 기기에 남아 있습니다."
    _n=1
    while [ -e "DANPUNG-LOG-$_n" ] || [ -L "DANPUNG-LOG-$_n" ]; do _n=$((_n + 1)); done
    _out=DANPUNG-LOG-$_n
    mkdir "$_out" 2>/dev/null || refuse "USB에 결과 폴더를 만들 수 없습니다. 기록은 기기에 남아 있습니다."
    cd -P "$_out" || refuse "USB 결과 폴더를 열지 못했습니다. 기록은 기기에 남아 있습니다."
    USB_OUT=$USB_ROOT/$_out
    if ! stick_present; then
        refuse "USB 연결을 확인할 수 없습니다. 기록은 기기에 남아 있습니다."
    fi
    # Keep every destination attached to the opened USB directory on lazy unmount.
    COLLECT_DIR=${_out##*/}
    _out=.

    # Before the logger is stopped: a service start from now on waits for the flush (logd.sh).
    ll_touch "$LOCK/collecting"
    # The time before the stop: all that follows, and the stop itself, can outlast the kernel buffers.
    if logger_running || [ -f "$LL_SESSION" ]; then _was_live=1; fi
    if logger_running; then ll_note_stop; fi
    # the producers stop, so nothing is written behind move_own and sysinfo.txt says persist.danpung.log=0. The session
    # marker stays until end_session: a failed save (after_collect -> ensure_service -> logd) or a power cut resumes it.
    if [ "$_mode" = off ] && [ "$_was_live" -eq 1 ] && [ -f "$LL_SESSION" ]; then
        ll_set_effective 0 || say "주의: 로그 스위치를 확인하지 못했습니다."
        COLLECT_FLUSHED=1
    fi
    _raw=0
    [ ! -e "$LL_RAW_FLAG" ] || _raw=1
    # runs, so what the apps write until their cache sees the closed gate still reaches the filter; then the stop.
    [ "$COLLECT_FLUSHED" -ne 1 ] || sleep 2
    if ! stop_logger; then
        say "기록 프로세스가 멈추지 않아 USB 저장을 중단했습니다. 기록은 기기에 있습니다."
        return 1
    fi
    # The native writer opens the file once per 100 ms pass. One second covers the pass in progress.
    [ "$_raw" -eq 0 ] || sleep 1
    # And one more second after the stop for a flushed save, so at least 3 s pass between the gate and move_own.
    if [ "$COLLECT_FLUSHED" -eq 1 ] && [ "$_raw" -eq 0 ]; then sleep 1; fi
    ll_record_last
    read -r _seq 2>/dev/null < "$LL_SEQ"
    case "$_seq" in ''|*[!0-9]*) _seq=0 ;; esac
    typeset -Z6 _name=$_seq
    if own_present || any_entry "$LL_FAULTS"; then cap_spool; fi
    _spool=$LL_SPOOL/c$_name
    _n=0
    while [ -e "$_spool" ]; do _n=$((_n + 1)); _spool=$LL_SPOOL/c$_name-$_n; done
    if ! move_own "$_spool"; then
        COPY_OK=0
        say "자체 로그 일부를 옮기지 못했습니다. 이미 옮긴 기록과 남은 원본은 기기에 보관합니다."
    fi
    # Freeze the independent fault pages before an always-on logger resumes.
    # The spool is reverified on USB and flushed only by a successful collect.
    if [ "$COPY_OK" -eq 1 ]; then
        for _d in "$LL_FAULTS"/fault-*.txt*; do
            [ -e "$_d" ] || [ -L "$_d" ] || continue
            if [ ! -f "$_d" ] || [ -L "$_d" ]; then COPY_OK=0; break; fi
            [ -d "$_spool" ] || mkdir "$_spool" 2>/dev/null || { COPY_OK=0; break; }
            mv "$_d" "$_spool/${_d##*/}" 2>/dev/null || { COPY_OK=0; break; }
        done
    fi

    # What exists now is what this save holds. A long copy must not outlast the kernel buffers, so an
    # always-on logger goes on at once in a new segment, which is left to the next save.
    COPY_LAST=
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] && COPY_LAST=${_d##*/}
    done
    marks_restore
    [ ! -f "$LL_MARKS" ] || mv "$LL_MARKS" "$LL_MARKS_SAVE" 2>/dev/null
    if [ "$_mode" = on ] && [ "$COPY_OK" -eq 1 ] && ! ll_paused; then
        ll_touch "$LOCK/resume"
        ll_owned logd || "$LL_NEMESIS" service start "$LL_SERVICE" >/dev/null 2>&1
    fi

    # Copy. A failure is remembered but the rest is still copied: the USB gets all it can.
    RING_LOST=0 ACCEPTED=0 RECORDED=0 BOOTS=0 SPAN_BOOT= RING_GAPS=0 DETAIL_KEPT=0 DETAIL_LOST=0 DETAIL_LAG=0
    mkdir "$_out/seg" 2>/dev/null || COPY_OK=0
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] || continue
        if [[ "${_d##*/}" > "$COPY_LAST" ]]; then continue; fi
        if ll_seg_empty "$_d"; then
            rm -rf "$_d" 2>/dev/null
            continue
        fi
        _segs=$((_segs + 1))
        [ -n "$_first" ] || _first=${_d##*/}
        _last=${_d##*/}
        ll_seg_clean "$_d" || _unclean=$((_unclean + 1))
        stat_add "$_d/filter.stats"
        detail_add "$_d/detail.stats"
        span_add "$_d"
        copy_dir "$_d" "$_out/seg/${_d##*/}"
    done
    if any_entry "$LL_SPOOL"; then
        mkdir "$_out/spool" 2>/dev/null || COPY_OK=0
        for _d in "$LL_SPOOL"/*; do
            [ -d "$_d" ] && [ ! -L "$_d" ] || continue
            copy_own_dir "$_d" "$_out/spool/${_d##*/}"
        done
    fi
    if any_entry "$LL_BEFORE"; then copy_own_dir "$LL_BEFORE" "$_out/before"; fi
    [ ! -f "$LL_MARKS_SAVE" ] || copy_one "$LL_MARKS_SAVE" "$_out/marks.txt"
    copy_usb_logs "$_out/nemesis"
    write_sysinfo "$_out/sysinfo.txt"
    [ -s "$_out/sysinfo.txt" ] || COPY_OK=0
    ll_lost_read
    [ "$COPY_OK" -ne 1 ] || reverify_copied
    stick_present || COPY_OK=0

    _result=OK
    if [ "$_unclean" -gt 0 ] || [ "$LL_DRAIN_TIMEOUT" -ne 0 ] || [ "$UNSAFE" -gt 0 ] || [ "$RING_GAPS" -gt 0 ]; then _result=PARTIAL; fi
    local _log_result=$_result
    [ "$COPY_OK" -eq 1 ] || _log_result=FAILED
    [ "$COPY_OK" -eq 1 ] || _result=FAILED
    ll_uptime
    # REPORT.txt goes last and through the same cp+cmp: its presence means the copy finished.
    _written=$_result
    if print -r -- "RESULT=$_result
storage_tree=disabled
recording_result=$_log_result
nemesis_queue_rows=${NEMESIS_QUEUE_ROWS:-0}
segments=$_segs first=${_first:-none} last=${_last:-none} boots=$BOOTS recorded_seconds=$RECORDED files=$COPY_COUNT accepted=$ACCEPTED unclean=$_unclean ring_gaps=$RING_GAPS ring_lost_lines=$RING_LOST evicted_segments=$LOST_SEGS evicted_sparse=$LOST_SPARSE evicted_kib=$LOST_KIB unsafe=$UNSAFE reverify=$REVERIFY usb_logs=$USB_LOGS detail_lines=$DETAIL_KEPT detail_lost=$DETAIL_LOST detail_lag_s=$DETAIL_LAG uptime=$LL_UP_RAW" 2>/dev/null > "$_report"; then
        if cp "$_report" "$_out/REPORT.txt" 2>/dev/null; then
            settle_usb
            cmp "$_report" "$_out/REPORT.txt" >/dev/null 2>&1 || COPY_OK=0
            [ -d "$_out/seg" ] || COPY_OK=0
            stick_present || COPY_OK=0
        else
            COPY_OK=0
        fi
    else
        COPY_OK=0
    fi
    rm -f "$_report" 2>/dev/null
    [ "$COPY_OK" -eq 1 ] || _result=FAILED
    COLLECT_RESULT=$_result
    if [ "$_result" = FAILED ]; then
        # The check of the report itself failed: what it says may no longer be so. A report that says FAILED stays.
        [ "$_written" = FAILED ] || rm -f "$_out/REPORT.txt" 2>/dev/null
        marks_restore
        say "결과: 저장 실패. 기록은 기기에 그대로 남아 있습니다. USB를 확인하고 다시 실행하세요."
        return 1
    fi

    # Every listed member is on the stick and was read back: flush exactly those.
    flush_copied
    sync
    if [ "$UNSAFE" -gt 0 ]; then
        say "결과: 복사할 수 없는 항목 ${UNSAFE}개는 기기에 남기고 나머지를 저장했습니다. 폴더: $COLLECT_DIR"
    elif [ "$RING_GAPS" -gt 0 ]; then
        say "결과: 저장했지만 구간 ${RING_GAPS}곳은 다시 시작하는 동안 기록이 빠졌을 수 있습니다. 폴더: $COLLECT_DIR"
    elif [ "$_result" = PARTIAL ]; then
        say "결과: 일부 구간은 전원 차단 등으로 끝맺음이 없지만 모두 저장했습니다. 폴더: $COLLECT_DIR"
    else
        say "결과: 저장 완료. 폴더: $COLLECT_DIR"
    fi
}
after_collect() {
    # $1 rc of do_collect
    local _mode
    _mode=$(ll_mode)
    if [ "$_mode" = on ]; then
        rm -f "$LL_SESSION" 2>/dev/null
        if ll_paused; then
            say "상시 기록은 종료 버튼으로 쉬는 중입니다. 다음 부팅이나 시작 버튼으로 다시 기록합니다."
        elif ensure_service; then
            if [ "$1" -eq 0 ]; then
                say "상시 기록을 계속합니다."
            else
                say "저장은 실패했고 상시 기록은 계속합니다. USB를 확인하고 다시 실행하세요."
            fi
        else
            say "주의: 상시 기록을 다시 시작하지 못했습니다. 진단 탭의 상태를 누르세요."
            [ "$1" -ne 0 ] || say "저장은 끝났으니 USB를 빼도 됩니다. 상시 기록은 멈춰 있습니다. 진단 탭의 상태를 누르세요."
            return 1
        fi
    elif [ -f "$LL_SESSION" ]; then
        if [ "$1" -eq 0 ]; then
            end_session
            say "기록을 끝냈습니다."
        else
            # here first and does not wait for the service (which may be held by the save marker a moment longer).
            ll_set_effective 1 || say "주의: 로그 스위치를 확인하지 못했습니다."
            if ensure_service; then
                # The toolkit toast shows the last line, so it has to carry the failure too.
                say "저장은 실패했고 기록은 계속합니다. USB를 확인하고 다시 실행하세요."
            else
                say "주의: 저장은 실패했고 기록도 멈춰 있습니다. 진단 탭의 상태를 누르세요."
            fi
        fi
    fi
    return 0
}
collect_flow() {
    local _rc
    do_collect "$1"
    _rc=$?
    rm -f "$LOCK/collecting" 2>/dev/null
    if ! after_collect "$_rc"; then _rc=1
    elif [ "$_rc" -eq 0 ]; then
        # The toolkit toast shows the last line: it is the answer to "may I pull the stick now".
        if [ "$COLLECT_RESULT" = OK ] && [ "$COLLECT_FLUSHED" -eq 1 ]; then
            say "로그 플러시·기록 종료 및 USB 저장 완료: $COLLECT_DIR. 이제 USB를 빼도 됩니다."
        elif [ "$COLLECT_RESULT" = OK ] && [ "$COLLECT_INFO_ONLY" -eq 1 ]; then
            say "일반 기록 없이 기기 정보를 저장했습니다. $COLLECT_DIR. 이제 USB를 빼도 됩니다."
        elif [ "$COLLECT_RESULT" = OK ]; then
            say "저장 완료: $COLLECT_DIR. 이제 USB를 빼도 됩니다."
        else
            say "일부 구간에 빠진 부분이 있을 수 있지만 저장을 마쳤습니다: $COLLECT_DIR. 이제 USB를 빼도 됩니다."
        fi
    fi
    toast_outcome
    return "$_rc"
}

# Ending or pausing the recording would leave the frames running and their record lost.
refuse_during_pattern() {
    job_read
    if [ "$JOB_KIND:$JOB_STATE" = pattern:running ]; then refuse "패턴 시험 중입니다. 먼저 진단 화면의 시험 중단을 누르세요."; fi
}
do_stop() {
    local _rc=0
    refuse_during_pattern
    stop_logger || _rc=1
    if [ "$(ll_mode)" = on ]; then
        rm -f "$LL_SESSION" 2>/dev/null
        # USB 저장 runs after this in the app's own help text and must not end the pause.
        print -r -- "$LL_BOOT" 2>/dev/null > "$LL_PAUSED" || say "주의: 멈춤 표시를 쓸 수 없습니다. USB에 저장하면 다시 기록할 수 있습니다."
        say "상시 기록을 멈췄습니다. 다음 부팅까지 쉬고, 기록은 기기에 남아 있습니다."
    else
        if [ -f "$LL_SESSION" ]; then end_session; fi
        say "기록을 멈췄습니다. 기록은 기기에 남아 있습니다. USB에 저장하세요."
    fi
    return "$_rc"
}
do_status() {
    local _mode _segs=0 _d _state=
    _mode=$(ll_mode)
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] && _segs=$((_segs + 1))
    done
    IFS= read -r _state 2>/dev/null < "$LL_RUN/state"
    if [ "$_mode" = on ]; then say "모드: 상시 기록"; else say "모드: 필요할 때만 기록"; fi
    if [ -f "$LL_SESSION" ]; then say "기록 구간: 진행 중"; else say "기록 구간: 없음"; fi
    if ll_filter_live; then say "기록기: 실행 중"; else say "기록기: 멈춤"; fi
    if [ "$_mode" = on ] && ll_paused; then say "상시 기록: 다음 부팅까지 쉬는 중"; fi
    # Off mode has no supervisor after a session ends, so the file can outlive what it reports.
    if [ "$_mode" = on ] || [ -f "$LL_SESSION" ]; then
        case "$_state" in
            low_space) say "주의: 저장 공간이 부족해 기록을 멈췄습니다." ;;
            restart_limit) say "주의: 기록기가 반복 종료되어 멈췄습니다. 저장 후 다시 시작하세요." ;;
        esac
    fi
    say "구간 수: $_segs"
    if unsaved; then say "미저장 기록: 있음"; else say "미저장 기록: 없음"; fi
    ll_free_mib
    if [ "$LL_FREE" -ge 0 ]; then say "/data 여유: ${LL_FREE}MiB"; fi
    ll_uptime
    if ll_mark bookmark "mode=$_mode"; then
        say "북마크를 남겼습니다. 가동 시간 $LL_UP 초"
    else
        say "주의: 북마크를 저장하지 못했습니다. /data 상태를 확인하세요."
    fi
}
# settings.conf is what survives an update: every restore clears the properties and post.sh puts them back.
CONF_ar_dist_m=350 CONF_ar_speed=off CONF_ar_low_kmh=30 CONF_ar_low_m=300 CONF_ar_high_kmh=80 CONF_ar_high_m=1000 CONF_dist_round=off CONF_log=off CONF_aa_version=6.1 CONF_detail_log=off CONF_switch_autoplay=on CONF_aa_climate=on CONF_aa_seat_c=18 CONF_aa_dpi=216 CONF_aa_buffer=normal CONF_cp_climate=on CONF_cp_theme=off CONF_cp_appearance=auto CONF_cp_keepbt=off CONF_media_auto_popup=off
# F2: defaults fixed 350 m and speed mode off (stock), and the phone distance without rounding. The apps read
# persist.danpung.dist.round unset as off (the phone's value); we always write it.
# aa_dpi defaults to 216 (DanpungAaSide accepts 240/216/200/180/160); aa_buffer defaults to normal (0; large=1).
# S1 defaults to climate on and Ultra theme off.
# cp_appearance (auto|light|dark, default auto) is stored as text in persist.danpung.cp.appearance; DiPO pushes it live.
AR_SPEED_PROPS="persist.danpung.ar.speed persist.danpung.ar.low.kmh persist.danpung.ar.low.m persist.danpung.ar.high.kmh persist.danpung.ar.high.m"
conf_reset_defaults() {
    CONF_ar_dist_m=350 CONF_ar_speed=off CONF_ar_low_kmh=30 CONF_ar_low_m=300 CONF_ar_high_kmh=80 CONF_ar_high_m=1000 CONF_dist_round=off CONF_log=off CONF_aa_version=6.1 CONF_detail_log=off CONF_switch_autoplay=on CONF_aa_climate=on CONF_aa_seat_c=18 CONF_aa_dpi=216 CONF_aa_buffer=normal CONF_cp_climate=on CONF_cp_theme=off CONF_cp_appearance=auto CONF_cp_keepbt=off CONF_media_auto_popup=off
}
conf_value_ok() {
    case "$1:$2" in
        ar_dist_m:[5-9]0|ar_dist_m:[1-9][0-9]0|ar_dist_m:1000|ar_low_m:[5-9]0|ar_low_m:[1-9][0-9]0|ar_low_m:1000) return 0 ;;
        ar_high_m:[5-9]0|ar_high_m:[1-9][0-9]0|ar_high_m:1000) return 0 ;;
        ar_low_kmh:0|ar_low_kmh:5|ar_low_kmh:[1-9][05]|ar_low_kmh:1[0-9][05]|ar_low_kmh:200) return 0 ;;
        ar_high_kmh:0|ar_high_kmh:5|ar_high_kmh:[1-9][05]|ar_high_kmh:1[0-9][05]|ar_high_kmh:200) return 0 ;;
        ar_speed:on|ar_speed:off|log:on|log:off|detail_log:on|detail_log:off|dist_round:on|dist_round:off|switch_autoplay:on|switch_autoplay:off|aa_climate:on|aa_climate:off|cp_climate:on|cp_climate:off|cp_theme:on|cp_theme:off|cp_keepbt:on|cp_keepbt:off|media_auto_popup:on|media_auto_popup:off) return 0 ;;
        aa_version:1.6|aa_version:6.1) return 0 ;;
        aa_seat_c:[0-9]|aa_seat_c:[12][0-9]|aa_seat_c:3[0-5]) return 0 ;;
        aa_dpi:240|aa_dpi:216|aa_dpi:200|aa_dpi:180|aa_dpi:160) return 0 ;;
        aa_buffer:normal|aa_buffer:large) return 0 ;;
        cp_appearance:auto|cp_appearance:light|cp_appearance:dark) return 0 ;;
        *) return 1 ;;
    esac
}
# Unified parser: reuse settings.sh (ls_parse + ls_get) so BOM, CRLF, section headers, spaces around '=',
# inline '#' comments, '1'/'0'/'default' aliases, lane_log, and retired keys match install-time parsing.
CONF_LS_LOADED=0
settings_lib() {
    [ "$CONF_LS_LOADED" -ne 1 ] || return 0
    [ -f "$LL_BIN/settings.sh" ] && [ ! -L "$LL_BIN/settings.sh" ] || return 1
    . "$LL_BIN/settings.sh" || return 1
    CONF_LS_LOADED=1
}
conf_load() {
    local _k _v
    conf_reset_defaults
    [ -f "$LL_CONF" ] && [ ! -L "$LL_CONF" ] && [ -r "$LL_CONF" ] || return 1
    settings_lib || return 1
    ls_parse "$LL_CONF" "" "" install || return 1
    for _k in $LS_KEYS; do
        _v=$(ls_get "$_k") || _v=$(ls_default "$_k") || continue
        case "$_k" in
            ar_dist_m) CONF_ar_dist_m=$_v ;;
            ar_speed) CONF_ar_speed=$_v ;;
            ar_low_kmh) CONF_ar_low_kmh=$_v ;;
            ar_low_m) CONF_ar_low_m=$_v ;;
            ar_high_kmh) CONF_ar_high_kmh=$_v ;;
            ar_high_m) CONF_ar_high_m=$_v ;;
            dist_round) CONF_dist_round=$_v ;;
            log) CONF_log=$_v ;;
            aa_version) CONF_aa_version=$_v ;;
            detail_log) CONF_detail_log=$_v ;;
            switch_autoplay) CONF_switch_autoplay=$_v ;;
            aa_climate) CONF_aa_climate=$_v ;;
            aa_seat_c) CONF_aa_seat_c=$_v ;;
            aa_dpi) CONF_aa_dpi=$_v ;;
            aa_buffer) CONF_aa_buffer=$_v ;;
            cp_climate) CONF_cp_climate=$_v ;;
            cp_theme) CONF_cp_theme=$_v ;;
            cp_appearance) CONF_cp_appearance=$_v ;;
            cp_keepbt) CONF_cp_keepbt=$_v ;;
            media_auto_popup) CONF_media_auto_popup=$_v ;;
        esac
    done
    [ -z "$LS_PRE_R6" ] || CONF_cp_climate=on
    CONF_cp_theme=$(ls_theme_value "$LL_CONF_DIR" "$CONF_cp_climate") || return 1
    CONF_CP_INIT=0
    [ "$LS_THEME_ROW" = 1 ] && [ -f "$LL_CONF_DIR/cptheme1.migrated" ] && [ ! -L "$LL_CONF_DIR/cptheme1.migrated" ] || CONF_CP_INIT=1
    [ -f "$LL_CONF_DIR/keepbt0.migrated" ] && [ ! -L "$LL_CONF_DIR/keepbt0.migrated" ] || CONF_cp_keepbt=off
    [ "$CONF_aa_version" != 1.6 ] || CONF_aa_climate=off
    return 0
}
conf_write_file() {
    local _dst=$1
    print -r -- "ar_dist_m=$CONF_ar_dist_m
ar_speed=$CONF_ar_speed
ar_low_kmh=$CONF_ar_low_kmh
ar_low_m=$CONF_ar_low_m
ar_high_kmh=$CONF_ar_high_kmh
ar_high_m=$CONF_ar_high_m
dist_round=$CONF_dist_round
log=$CONF_log
aa_version=$CONF_aa_version
detail_log=$CONF_detail_log
switch_autoplay=$CONF_switch_autoplay
aa_climate=$CONF_aa_climate
aa_seat_c=$CONF_aa_seat_c
aa_dpi=$CONF_aa_dpi
aa_buffer=$CONF_aa_buffer
cp_climate=$CONF_cp_climate
cp_appearance=$CONF_cp_appearance
cp_keepbt=$CONF_cp_keepbt
media_auto_popup=$CONF_media_auto_popup
cp_theme=$CONF_cp_theme" 2>/dev/null > "$_dst" || return 1
    chmod 644 "$_dst" 2>/dev/null || return 1
    sync
}
keepbt0_flag_mark() {
    local _flag=$LL_CONF_DIR/keepbt0.migrated _tmp=$LL_CONF_DIR/keepbt0.migrated.tmp.$$
    [ ! -f "$_flag" ] || return 0
    [ ! -L "$LL_CONF_DIR" ] && [ ! -L "$_flag" ] && [ ! -d "$_flag" ] || return 1
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    print -r -- "v=1" 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$_flag" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
conf_write() {
    local _tmp=$LL_CONF.tmp.$$
    [ ! -L "$LL_CONF_DIR" ] && [ ! -L "$LL_CONF" ] && [ ! -d "$LL_CONF" ] || return 1
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    conf_write_file "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    mv "$_tmp" "$LL_CONF" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
prop_set() {
    local _try=0
    [ "${#1}" -le 31 ] || return 1
    setprop "$1" "$2" 2>/dev/null || return 1
    while [ "$(ll_getprop "$1")" != "$2" ]; do
        [ "$_try" -lt 5 ] || return 1
        sleep 1; _try=$((_try + 1))
    done
}
LL_PROP_DIR=${LL_PROP_DIR:-/data/property}
# KitKat /data/property guard: never create empty persist.* files for unset keys; remove file after clearing set ones.
prop_clear_if_set() {
    local _p=$1 _cur=
    [ ! -L "$LL_PROP_DIR" ] || return 1
    if _cur=$(getprop "$_p" 2>/dev/null) && [ -z "$_cur" ] && [ ! -e "$LL_PROP_DIR/$_p" ] && [ ! -L "$LL_PROP_DIR/$_p" ]; then
        return 0
    fi
    prop_set "$_p" "" || return 1
    rm -f "$LL_PROP_DIR/$_p" 2>/dev/null
    [ ! -e "$LL_PROP_DIR/$_p" ] && [ ! -L "$LL_PROP_DIR/$_p" ]
}
prop_restore() {
    local _p=$1 _val=$2 _hf=$3 _cur
    [ ! -L "$LL_PROP_DIR" ] || return 1
    if [ -z "$_val" ] && [ "$_hf" = 0 ]; then prop_clear_if_set "$_p"; return $?; fi
    if ! _cur=$(getprop "$_p" 2>/dev/null) || [ "$_cur" != "$_val" ] ||
       { [ "$_hf" = 1 ] && [ ! -f "$LL_PROP_DIR/$_p" ]; }; then
        prop_set "$_p" "$_val" || return 1
    fi
    if [ "$_hf" = 0 ]; then
        # A build.prop default can be live without a persistent override on disk.
        rm -f "$LL_PROP_DIR/$_p" 2>/dev/null && [ ! -e "$LL_PROP_DIR/$_p" ] && [ ! -L "$LL_PROP_DIR/$_p" ]
    fi
}
on_digit() { if [ "$1" = on ]; then echo 1; else echo 0; fi; }
buf_digit() { if [ "$1" = large ]; then echo 1; else echo 0; fi; }
# The properties the running apps read, from CONF_*. persist.danpung.log follows through do_reconcile.
props_apply() {
    local _key
    [ "$CONF_aa_version" != 1.6 ] || CONF_aa_climate=off
    prop_set persist.danpung.ar.dist "$CONF_ar_dist_m" || return 1
    prop_set persist.danpung.ar.speed "$(on_digit "$CONF_ar_speed")" || return 1
    prop_set persist.danpung.ar.low.kmh "$CONF_ar_low_kmh" || return 1
    prop_set persist.danpung.ar.low.m "$CONF_ar_low_m" || return 1
    prop_set persist.danpung.ar.high.kmh "$CONF_ar_high_kmh" || return 1
    prop_set persist.danpung.ar.high.m "$CONF_ar_high_m" || return 1
    prop_set persist.danpung.dist.round "$(on_digit "$CONF_dist_round")" || return 1
    prop_set persist.danpung.media.autopopup "$(on_digit "$CONF_media_auto_popup")" || return 1
    prop_set persist.danpung.cp.keepbt "$(on_digit "$CONF_cp_keepbt")" || return 1
    prop_set persist.danpung.aa.version "$CONF_aa_version" || return 1
    ll_aa_write "$CONF_aa_version" || return 1
    prop_set persist.danpung.detail.log "$(on_digit "$CONF_detail_log")" || return 1
    [ "$CONF_detail_log" = on ] || ll_aaraw_off
    prop_set persist.danpung.switch.autoplay "$(on_digit "$CONF_switch_autoplay")" || return 1
    prop_set persist.danpung.aa.climate "$(on_digit "$CONF_aa_climate")" || return 1
    prop_set persist.danpung.aa.seat_c "$CONF_aa_seat_c" || return 1
    prop_set persist.danpung.aa.dpi "$CONF_aa_dpi" || return 1
    prop_set persist.danpung.aa.buffer "$(buf_digit "$CONF_aa_buffer")" || return 1
    prop_set persist.danpung.cp.climate "$(on_digit "$CONF_cp_climate")" || return 1
    ll_cpc_flag "$CONF_cp_climate" || return 1
    prop_set persist.danpung.cp.theme "$(on_digit "$CONF_cp_theme")" || return 1
    ll_theme_flag "$CONF_cp_theme" || return 1
    prop_set persist.danpung.cp.appearance "$CONF_cp_appearance" || return 1
    for _key in $LS_RETIRED_KEYS; do
        case "$_key" in
            cp_nav_audio) continue ;;
            cp_lanes|bt_relisten|delete_aa|switch_keep|switch_autoenter) ;;
            *) [ "$1" = defaults ] || continue ;;
        esac
        ls_apply_retired "$_key" "$LL_PROP_DIR" || return 1
    done
    prop_set persist.danpung.lane.log "$(on_digit "$CONF_log")"
}
# Two-phase persistent transaction journal for do_set and do_defaults (#27, #32):
#   Phase 0 (txn_begin): snapshot old conf/props/flags into LL_TXN + LL_TXN_OLD, stage new conf into LL_TXN_NEW (0 live mutations).
#   Phase 1: apply runtime props + flags (+ cc.layout for defaults). Failure or kill before mv rolls back to ALL OLD.
#   Phase 2 (txn_commit_conf): atomic mv LL_TXN_NEW -> LL_CONF. Kill after mv rolls forward to ALL NEW.
txn_writable_props() {
    local _key _prop _props=
    for _key in $LS_KEYS $LS_ALIAS_KEYS $LS_RETIRED_KEYS; do
        [ "$_key" != switch_autoenter ] || continue
        _prop=$(ls_prop "$_key") || return 1
        _props="$_props $_prop"
    done
    print -r -- "$_props "
}
txn_prop_line() {
    local _p=$1 _v _hf=0
    _v=$(ll_getprop "$_p")
    if [ -e "$LL_PROP_DIR/$_p" ] || [ -L "$LL_PROP_DIR/$_p" ]; then _hf=1; fi
    print -r -- "prop=$_p:$_hf:$_v"
}
txn_begin() {
    # $1 op (set|defaults), $2 touch_aa, $3 touch_cp, $4 touch_cc, $5 space-separated prop list
    local _op="$1" _taa="$2" _tcp="$3" _tcc="$4" _props="$5" _old_conf=absent _old_aa=absent _old_cpc=0 _old_theme=0 _old_cc=absent _p _tmp=$LL_TXN.tmp.$$
    if [ "$_op" = defaults ]; then _props=$(txn_writable_props) || return 1; fi
    [ ! -L "$LL_CONF_DIR" ] && [ ! -L "$LL_CONF" ] && [ ! -d "$LL_CONF" ] || return 1
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    rm -f "$_tmp" "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null
    if [ -f "$LL_CONF" ] && [ ! -L "$LL_CONF" ]; then
        cp "$LL_CONF" "$LL_TXN_OLD" 2>/dev/null && cmp "$LL_CONF" "$LL_TXN_OLD" >/dev/null 2>&1 || { rm -f "$LL_TXN_OLD" 2>/dev/null; return 1; }
        chmod 600 "$LL_TXN_OLD" 2>/dev/null
        _old_conf=present
    fi
    conf_write_file "$LL_TXN_NEW" || { rm -f "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null; return 1; }
    if [ -f "$LL_AA_FILE" ] && [ ! -L "$LL_AA_FILE" ]; then _old_aa=$(ll_aa_version); fi
    if [ -f "$LL_CPC_FLAG" ] && [ ! -L "$LL_CPC_FLAG" ]; then _old_cpc=1; fi
    if [ -f "$LL_THEME_FLAG" ] && [ ! -L "$LL_THEME_FLAG" ]; then _old_theme=1; fi
    if [ -f "$LL_CC_LAYOUT" ] && [ ! -L "$LL_CC_LAYOUT" ]; then _old_cc=$(ll_cc_layout); fi
    if {
        print -r -- "op=$_op"
        print -r -- "old_conf=$_old_conf"
        print -r -- "touch_aa=$_taa"
        print -r -- "touch_cp=$_tcp"
        print -r -- "touch_cc=$_tcc"
        print -r -- "old_aa=$_old_aa"
        print -r -- "old_cpc=$_old_cpc"
        print -r -- "old_theme=$_old_theme"
        print -r -- "old_cc=$_old_cc"
        if [ "$_tcc" = 1 ]; then
            if [ -f "$LL_CONF_DIR/cpcc.layout" ]; then
                print -r -- "old_cpcc=$(ls_cpcc_read "$LL_CONF_DIR")"
            else print -r -- old_cpcc=absent; fi
        fi
        for _p in $_props; do
            txn_prop_line "$_p"
        done
    } 2>/dev/null > "$_tmp" && chmod 600 "$_tmp" 2>/dev/null && sync && mv "$_tmp" "$LL_TXN" 2>/dev/null; then
        sync
        return 0
    fi
    rm -f "$_tmp" "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null
    return 1
}
txn_commit_conf() {
    mv "$LL_TXN_NEW" "$LL_CONF" 2>/dev/null || return 1
    sync
    return 0
}
txn_close() {
    ls_theme_finish "$LL_CONF_DIR" "$1" "$LL_TXN" || return 1
    # Finish defaults after commit. A rollback must never resurrect the retired audio override.
    if [ "$1" = defaults ]; then
        ls_apply_retired cp_nav_audio "$LL_PROP_DIR" || return 1
        if [ "$(ll_mode)" = on ] || [ -f "$LL_SESSION" ]; then
            prop_set persist.danpung.log 1 || return 1
        else
            prop_set persist.danpung.log 0 || return 1
        fi
    fi
    rm -f "$LL_TXN" "$LL_TXN_OLD" 2>/dev/null
    if [ -e "$LL_TXN" ] || [ -L "$LL_TXN" ] || [ -e "$LL_TXN_OLD" ] || [ -L "$LL_TXN_OLD" ]; then
        return 1
    fi
    sync
    return 0
}
txn_rollback() {
    local _line _old_conf= _taa=0 _tcp=0 _tcc=0 _old_aa=absent _old_cpc=0 _old_theme=0 _old_cc=absent _old_cpcc= _rest _p _hf _val _open=0 _ok=1
    [ -f "$LL_TXN" ] && [ ! -L "$LL_TXN" ] || { rm -f "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null; return 0; }
    local _allowed
    _allowed=$(txn_writable_props) || return 1
    {
        _open=1
        while IFS= read -r _line || [ -n "$_line" ]; do
            case "$_line" in
                old_conf=*) _old_conf=${_line#old_conf=} ;;
                touch_aa=*) _taa=${_line#touch_aa=} ;;
                touch_cp=*) _tcp=${_line#touch_cp=} ;;
                touch_cc=*) _tcc=${_line#touch_cc=} ;;
                old_aa=*) _old_aa=${_line#old_aa=} ;;
                old_cpc=*) _old_cpc=${_line#old_cpc=} ;;
                old_theme=*) _old_theme=${_line#old_theme=} ;;
                old_cc=*) _old_cc=${_line#old_cc=} ;;
                old_cpcc=*) _old_cpcc=${_line#old_cpcc=} ;;
                prop=*)
                    _rest=${_line#prop=}
                    _p=${_rest%%:*}; _rest=${_rest#*:}
                    _hf=${_rest%%:*}; _val=${_rest#*:}
                    case "$_p" in
                        persist.danpung.switch.autoenter|persist.danpung.cp.skip_usb_reset|persist.danpung.cp.navaudio) continue ;;
                        *)
                            case "$_allowed" in
                                *" $_p "*) prop_restore "$_p" "$_val" "$_hf" </dev/null || _ok=0 ;;
                                *) _ok=0 ;;
                            esac ;;
                    esac
                    ;;
            esac
        done
    } 2>/dev/null < "$LL_TXN"
    if [ "$_open" != 1 ]; then
        _ok=0
    else
        if [ "$_taa" = 1 ]; then
            if [ "$_old_aa" = absent ]; then ll_aa_write 1.6 || _ok=0; else ll_aa_write "$_old_aa" || _ok=0; fi
        fi
        if [ "$_tcp" = 1 ]; then
            if [ "$_old_cpc" = 1 ]; then ll_cpc_flag on || _ok=0; else ll_cpc_flag off || _ok=0; fi
            if [ "$_old_theme" = 1 ]; then ll_theme_flag on || _ok=0; else ll_theme_flag off || _ok=0; fi
        fi
        if [ "$_tcc" = 1 ]; then
            if [ -n "$_old_cpcc" ]; then ls_cpcc_write "$LL_CONF_DIR" "$_old_cpcc" || _ok=0; fi
            if [ "$_old_cc" = absent ]; then ll_cc_layout_write 1 || _ok=0; else ll_cc_layout_write "$_old_cc" || _ok=0; fi
        fi
        if [ "$_old_conf" = present ] && [ -f "$LL_TXN_OLD" ] && [ ! -L "$LL_TXN_OLD" ]; then
            if ! cmp "$LL_TXN_OLD" "$LL_CONF" >/dev/null 2>&1; then
                if cp "$LL_TXN_OLD" "$LL_CONF.rb.$$" 2>/dev/null && chmod 644 "$LL_CONF.rb.$$" 2>/dev/null &&
                   mv "$LL_CONF.rb.$$" "$LL_CONF" 2>/dev/null; then
                    :
                else
                    rm -f "$LL_CONF.rb.$$" 2>/dev/null
                    _ok=0
                fi
            fi
        elif [ "$_old_conf" = present ]; then
            _ok=0
        elif [ "$_old_conf" = absent ]; then
            rm -f "$LL_CONF" 2>/dev/null
            [ ! -e "$LL_CONF" ] && [ ! -L "$LL_CONF" ] || _ok=0
        fi
    fi
    if [ "$_ok" -eq 1 ]; then
        rm -f "$LL_TXN" "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null
        sync
        return 0
    fi
    sync
    return 1
}
txn_recover() {
    settings_lib || return 1
    local _op
    if [ ! -e "$LL_TXN" ] && [ ! -L "$LL_TXN" ]; then
        rm -f "$LL_TXN_OLD" "$LL_TXN_NEW" 2>/dev/null
        return $?
    fi
    [ -f "$LL_TXN" ] && [ ! -L "$LL_TXN" ] && [ ! -L "$LL_TXN_NEW" ] || return 1
    [ ! -e "$LL_TXN_NEW" ] || [ -f "$LL_TXN_NEW" ] || return 1
    _op=$(ls_txn_op "$LL_TXN" "$LL_PROP_DIR") || return 1
    if [ -f "$LL_TXN_NEW" ]; then
        txn_rollback
        return $?
    fi
    # LL_TXN_NEW is already gone -> mv LL_TXN_NEW -> LL_CONF committed; roll forward to ALL NEW.
    conf_load || return 1
    [ "$CONF_CP_INIT" = 0 ] || conf_write || return 1
    props_apply "$_op" || return 1
    if [ "$_op" = defaults ]; then
        ls_cpcc_write "$LL_CONF_DIR" absent && ll_cc_layout_write 1 && ll_cc_guard_clear || return 1
    fi
    txn_close "$_op"
}
settings_lock_or_refuse() {
    ll_settings_lock 10 && return 0
    [ "$LL_SLOCK_FAIL" -eq 0 ] || refuse "설정 폴더에 쓸 수 없습니다. /data 상태를 확인하세요."
    refuse "다른 설정 작업이 진행 중입니다. 잠시 후 다시 시도하세요."
}
do_d_control() {
    settings_lib || refuse "설정 도구를 읽을 수 없습니다."
    settings_lock_or_refuse
    LS_D_ERR=
    if [ "$ACTION" = d-set ]; then
        ls_d_set "$1" "$2" || {
            [ "$LS_D_ERR" != safemode ] || refuse "안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다."
            refuse "D 모듈 설정을 변경할 수 없습니다."
        }
    else
        ls_d_reset || {
            [ "$LS_D_ERR" != safemode ] || refuse "안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다."
            refuse "D 모듈 설정을 변경할 수 없습니다."
        }
    fi
    ll_settings_unlock
    return 0
}
cp_switch_apply() {
    local _key=$1 _v=$2 _changed=$3
    if [ "$_key" != "$_changed" ]; then
        [ "$CONF_CP_INIT" = 1 ] || return 0
        case "$_key" in
            cp_climate) prop_set persist.danpung.cp.climate "$(on_digit "$_v")" || return 1 ;;
            cp_theme) prop_set persist.danpung.cp.theme "$(on_digit "$_v")" || return 1 ;;
            *) return 1 ;;
        esac
    fi
    case "$_key" in cp_climate) ll_cpc_flag "$_v" ;; cp_theme) ll_theme_flag "$_v" ;; esac
}

do_set() {
    local _prop _value=$2 _aa_clim_off=0 _taa=0 _tcp=0 _tprops=
    [ "$1" != log ] || refuse_during_pattern
    settings_lock_or_refuse
    txn_recover || refuse "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요."
    # Distinguish first-time missing file creation from existing unreadable/oversized file (#26):
    # existing unreadable/corrupt file MUST refuse before any setprop or file mutation.
    if [ -e "$LL_CONF" ] || [ -L "$LL_CONF" ]; then
        conf_load || refuse "기존 설정 파일을 읽을 수 없습니다."
    else
        conf_reset_defaults
        CONF_CP_INIT=1
    fi
    if [ "$1:$2" = aa_climate:on ]; then
        if [ "$(ll_aa_version)" != 6.1 ] || [ "$CONF_aa_version" != 6.1 ]; then
            refuse "Android Auto 공조는 버전 요청 6.1에서만 설정할 수 있습니다."
        fi
    fi
    case "$1" in
        ar_dist_m) _prop=persist.danpung.ar.dist; CONF_ar_dist_m=$2 ;;
        ar_speed) _prop=persist.danpung.ar.speed; CONF_ar_speed=$2; _value=$(on_digit "$2") ;;
        ar_low_kmh) _prop=persist.danpung.ar.low.kmh; CONF_ar_low_kmh=$2 ;;
        ar_low_m) _prop=persist.danpung.ar.low.m; CONF_ar_low_m=$2 ;;
        ar_high_kmh) _prop=persist.danpung.ar.high.kmh; CONF_ar_high_kmh=$2 ;;
        ar_high_m) _prop=persist.danpung.ar.high.m; CONF_ar_high_m=$2 ;;
        dist_round) _prop=persist.danpung.dist.round; CONF_dist_round=$2; _value=$(on_digit "$2") ;;
        log) _prop=persist.danpung.lane.log; CONF_log=$2; _value=$(on_digit "$2") ;;
        aa_version)
            _prop=persist.danpung.aa.version; _taa=1; CONF_aa_version=$2
            if [ "$2" = 1.6 ]; then
                if [ "$CONF_aa_climate" = on ] || [ "$(ll_getprop persist.danpung.aa.climate)" = 1 ]; then
                    _aa_clim_off=1
                fi
                CONF_aa_climate=off
            fi ;;
        detail_log) _prop=persist.danpung.detail.log; CONF_detail_log=$2; _value=$(on_digit "$2") ;;
        switch_autoplay) _prop=persist.danpung.switch.autoplay; CONF_switch_autoplay=$2; _value=$(on_digit "$2") ;;
        aa_climate) _prop=persist.danpung.aa.climate; CONF_aa_climate=$2; _value=$(on_digit "$2") ;;
        aa_seat_c) _prop=persist.danpung.aa.seat_c; CONF_aa_seat_c=$2 ;;
        aa_dpi) _prop=persist.danpung.aa.dpi; CONF_aa_dpi=$2 ;;
        aa_buffer) _prop=persist.danpung.aa.buffer; CONF_aa_buffer=$2; _value=$(buf_digit "$2") ;;
        cp_theme) _prop=persist.danpung.cp.theme; _tcp=1; CONF_cp_theme=$2; _value=$(on_digit "$2") ;;
        cp_climate) _prop=persist.danpung.cp.climate; _tcp=1; CONF_cp_climate=$2; _value=$(on_digit "$2") ;;
        media_auto_popup) _prop=persist.danpung.media.autopopup; CONF_media_auto_popup=$2; _value=$(on_digit "$2") ;;
        cp_keepbt) _prop=persist.danpung.cp.keepbt; CONF_cp_keepbt=$2; _value=$(on_digit "$2") ;;
        cp_appearance) _prop=persist.danpung.cp.appearance; CONF_cp_appearance=$2 ;;
    esac
    _tprops=$_prop
    [ "$_aa_clim_off" -ne 1 ] || _tprops="$_tprops persist.danpung.aa.climate"
    if [ "$CONF_CP_INIT" = 1 ]; then
        _tcp=1
        [ "$1" = cp_climate ] || _tprops="$_tprops persist.danpung.cp.climate"
        [ "$1" = cp_theme ] || _tprops="$_tprops persist.danpung.cp.theme"
    fi
    txn_begin set "$_taa" "$_tcp" 0 "$_tprops" || refuse "설정 파일을 쓸 수 없습니다."
    if ! ls_apply_retired switch_autoenter "$LL_PROP_DIR" || ! prop_set "$_prop" "$_value"; then
        txn_rollback
        refuse "값을 적용하지 못했습니다."
    fi
    if [ "$1" = aa_version ] && ! ll_aa_write "$2"; then
        txn_rollback
        refuse "AA 버전 파일을 쓸 수 없습니다."
    fi
    if [ "$_aa_clim_off" -eq 1 ] && ! prop_set persist.danpung.aa.climate 0; then
        txn_rollback
        refuse "값을 적용하지 못했습니다."
    fi
    if [ "$_tcp" = 1 ]; then
        if ! cp_switch_apply cp_climate "$CONF_cp_climate" "$1" ||
           ! cp_switch_apply cp_theme "$CONF_cp_theme" "$1"; then
            txn_rollback
            refuse "CarPlay 공조·테마 스위치를 맞추지 못했습니다. 다시 적용해 주세요."
        fi
    fi
    if ! txn_commit_conf; then
        txn_rollback
        refuse "설정 파일을 쓸 수 없습니다."
    fi
    txn_close set || refuse "설정 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요."
    [ "$1" != cp_keepbt ] || keepbt0_flag_mark || true
    # Off holds at once. On waits for a running logd, which sets the flag within one 5 s pass.
    [ "$1:$2" != detail_log:off ] || ll_aaraw_off
    if [ "$1" = aa_climate ] && ! ll_cc_guard_clear; then say "주의: Android Auto 공조의 보호 기록을 지우지 못했습니다. Android Auto를 한 번 연결했다 끊은 뒤 다시 켜 주세요."; fi
    ll_settings_unlock
    say "설정했습니다: $1=$2"
    [ "$1" != log ] || do_reconcile
}
do_defaults() {
    refuse_during_pattern
    settings_lock_or_refuse
    txn_recover || refuse "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요."
    conf_reset_defaults
    txn_begin defaults 1 1 1 "" || refuse "설정 파일을 쓸 수 없습니다."
    if ! props_apply defaults || ! ll_cc_layout_write 1 || ! ls_cpcc_write "$LL_CONF_DIR" absent; then
        txn_rollback
        refuse "기본값을 적용하지 못했습니다."
    fi
    if ! txn_commit_conf; then
        txn_rollback
        refuse "설정 파일을 쓸 수 없습니다."
    fi
    if ! ll_cc_guard_clear; then
        # Leave LL_TXN (op=defaults, LL_TXN_NEW absent) on disk so retry/boot recovery completes guard cleanup.
        refuse "기본 설정은 저장했으나 Android Auto 공조 보호 기록을 지우지 못했습니다. 잠시 후 기본값 복원을 다시 실행하세요."
    fi
    txn_close defaults || refuse "설정 복원 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요."
    keepbt0_flag_mark || true
    ll_settings_unlock
    say "기본값으로 되돌렸습니다."
    do_reconcile
}
do_reconcile() {
    if ll_settings_lock 10; then
        txn_recover
        if conf_load && ! { { [ "$CONF_CP_INIT" = 0 ] || conf_write; } && props_apply && ls_theme_mark "$LL_CONF_DIR"; }; then
            say "주의: 설정값을 다시 적용하지 못했습니다."
        fi
        ll_settings_unlock
    else
        say "주의: 다른 설정 작업이 진행 중이어서 설정 동기화를 건너뛰었습니다."
    fi
    if [ "$(ll_mode)" = on ]; then
        rm -f "$LL_SESSION" 2>/dev/null
        ll_set_effective 1 || say "주의: 로그 스위치를 확인하지 못했습니다."
        if ll_paused; then
            say "상시 기록으로 맞췄습니다. 종료 버튼으로 다음 부팅까지 쉽니다."
            return 0
        fi
        ensure_service || { say "주의: 상시 기록을 시작하지 못했습니다."; return 1; }
        say "상시 기록으로 맞췄습니다."
        return 0
    fi
    rm -f "$LL_PAUSED" 2>/dev/null
    if [ -f "$LL_SESSION" ]; then
        ll_set_effective 1 || say "주의: 로그 스위치를 확인하지 못했습니다."
        ensure_service || { say "주의: 기록 서비스 기동을 확인하지 못했습니다."; return 1; }
        say "진행 중인 기록 구간을 유지합니다."
        return 0
    fi
    if logger_running; then stop_logger; fi
    ll_set_effective 0 || say "주의: 로그 스위치를 확인하지 못했습니다."
    say "필요할 때만 기록으로 맞췄습니다."
    if unsaved; then say "저장하지 않은 기록이 남아 있습니다."; fi
}
kv() { print -r -- "$1=$2"; }
newest_seg() {
    local _d
    SEG_NEWEST=
    for _d in "$LL_SEG"/s*; do [ -d "$_d" ] && SEG_NEWEST=$_d; done
}
# ar_dist_m as the runtime reads it: unset or invalid means 350 (F2).
effective_dist() {
    effective_num persist.danpung.ar.dist ar_dist_m 350
}
# $1 property, $2 conf key, $3 the apps' default: the value the runtime uses.
effective_num() {
    local _v
    _v=$(ll_getprop "$1")
    conf_value_ok "$2" "$_v" || _v=$3
    print -r -- "$_v"
}
# only within 6 s of now. Sets AR_SRC AR_MODE AR_KMH AR_WIN; - and -1 when there is none.
ar_live() {
    local _r _v _t _m _k _w _best=-1
    AR_SRC=- AR_MODE=-1 AR_KMH=-1 AR_WIN=-1
    ll_uptime || return 0
    for _r in aa cp; do
        _v=$(ll_getprop sys.danpung.ar.$_r)
        case "$_v" in 'v1;'*) _v=${_v#v1;} ;; *) continue ;; esac
        _t=${_v%%;*}; _v=${_v#*;}; _m=${_v%%;*}; _v=${_v#*;}; _k=${_v%%;*}; _w=${_v#*;}
        case "$_t" in ''|*[!0-9]*|0?*|??????????*) continue ;; esac
        case "$_m" in 1|2) ;; *) continue ;; esac
        case "$_k" in -1|[0-9]|[1-9][0-9]|[1-4][0-9][0-9]|50[0-9]|510) ;; *) continue ;; esac
        conf_value_ok ar_dist_m "$_w" || continue
        [ $((LL_UP - _t)) -le 6 ] && [ $((_t - LL_UP)) -le 2 ] && [ "$_t" -gt "$_best" ] || continue
        _best=$_t AR_SRC=$_r AR_MODE=$_m AR_KMH=$_k AR_WIN=$_w
    done
}
effective_on() { if [ "$(ll_getprop "$1")" = 1 ]; then echo on; else echo "$2"; fi; }
live_value() {
    # $1 key of the newest live.kv. Sets LIVE_VALUE.
    local _line
    LIVE_VALUE=
    [ -n "$SEG_NEWEST" ] && [ -f "$SEG_NEWEST/live.kv" ] && [ ! -L "$SEG_NEWEST/live.kv" ] || return 1
    while IFS= read -r _line; do
        case "$_line" in "$1="*) LIVE_VALUE=${_line#*=}; return 0 ;; esac
    done 2>/dev/null < "$SEG_NEWEST/live.kv"
    return 1
}
job_read() {
    local _boot= _kind2 _state2 _rc2 _boot2
    JOB_KIND=- JOB_STATE=none JOB_RC=0 JOB_UNREAD=0
    read -r JOB_KIND JOB_STATE JOB_RC _boot 2>/dev/null < "$LL_RUN/job.state" || { JOB_KIND=- JOB_STATE=none; return 0; }
    case "$JOB_STATE" in
        running)
            if ! ll_owned_file "$LL_RUN/job.pid"; then
                # Exit publishes done before dropping job.pid. A reader may have read running just before that
                # publication, then observe the dropped pid. Re-read only this race; real missing owners stay lost.
                JOB_STATE=lost
                if read -r _kind2 _state2 _rc2 _boot2 2>/dev/null < "$LL_RUN/job.state" &&
                   [ "$_kind2" = "$JOB_KIND" ] && [ "$_boot2" = "$_boot" ] && [ "$_state2" = done ]; then
                    JOB_STATE=done; JOB_RC=$_rc2
                fi
            fi ;;
        done) ;;
        *) JOB_KIND=- JOB_STATE=none JOB_RC=0 ;;
    esac
    case "$JOB_STATE" in done|lost) [ -e "$LL_RUN/job.read" ] || JOB_UNREAD=1 ;; esac
}
ui_d_state() {
    local _mod _off= _fused= _name _file _boot _count _extra _states= _value _flags
    for _mod in D DCore DCorectl DHealth DLogd DClimate DCarPlay DLanes DAA; do
        _file=$LL_CONF_DIR/$_mod.off
        if [ -e "$_file" ] || [ -L "$_file" ] ||
            { [ "$_mod" = D ] && { [ -e "$LL_CONF_DIR/D.off.safemode" ] || [ -L "$LL_CONF_DIR/D.off.safemode" ]; }; }; then
            _off=${_off:+$_off,}$_mod
        fi
        case "$_mod" in
            D|DCore) continue ;;
            DCorectl) _name=ctl ;;
            DHealth) _name=health ;;
            DLogd) _name=logd ;;
            DClimate) _name=climate ;;
            DCarPlay) _name=carplay ;;
            DLanes) _name=lanes ;;
            DAA) _name=aa ;;
        esac
        case "$_mod" in
            DLanes|DCarPlay|DAA)
                if settings_lib && ls_d_app_fused "$LL_BOOT" "$_mod"; then
                    _fused=${_fused:+$_fused,}$_mod
                    continue
                fi ;;
        esac
        _file=$LL_CONF_DIR/dcrash.$_name
        [ -f "$_file" ] && [ ! -L "$_file" ] && read -r _boot _count _extra 2>/dev/null < "$_file" &&
            [ "$_boot" = "$LL_BOOT" ] && [ -z "$_extra" ] || continue
        case "$_count" in ''|*[!0-9]*|0*|1) continue ;; esac
        _fused=${_fused:+$_fused,}$_mod
    done
    kv d_off "${_off:-none}"
    kv d_fused "${_fused:-none}"
    for _mod in DLanes DClimate DCarPlay DAA; do
        _value=absent
        _flags="D.off D.off.safemode $_mod.off"
        if [ "$_mod" = DClimate ]; then
            [ -f "$DCORE" ] && [ ! -L "$DCORE" ] && _value=ready
            _flags="$_flags DCore.off"
        else
            # NEMESIS의 라이브러리는 일반 파일을 가리키는 farm 심볼릭 링크일 수 있다.
            [ -f "${DANPUNG_SYSTEM_ROOT:-/system}/lib/lib$_mod.so" ] && _value=ready
        fi
        if [ "$_value" = ready ]; then
            case ",$_fused," in *,"$_mod",*) _value=fused ;; esac
        fi
        for _name in $_flags; do
            _file=$LL_CONF_DIR/$_name
            if [ -f "$_file" ] && [ ! -L "$_file" ]; then _value=off; break; fi
            if [ "$_mod" = DClimate ] && { [ -e "$_file" ] || [ -L "$_file" ]; }; then _value=off; break; fi
        done
        [ "$_mod" != DClimate ] || UI_D_CLIMATE=$_value
        _states=${_states:+$_states,}$_mod:$_value
    done
    kv d_state "$_states"
}
do_ui_state() {
    local _d _segs=0 _state= _build= _aa_ver=
    # Non-blocking crash recovery: if a killed set/defaults left LL_TXN behind and no live writer holds LL_SETTINGS_LOCK, recover immediately.
    if [ -f "$LL_TXN" ] && [ ! -L "$LL_TXN" ]; then
        if ll_settings_lock 0; then
            txn_recover
            ll_settings_unlock
        fi
    fi
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] && _segs=$((_segs + 1))
    done
    newest_seg
    IFS= read -r _state 2>/dev/null < "$LL_RUN/state"
    case "$_state" in low_space|restart_limit) ;; *) _state=none ;; esac
    if [ "$(ll_mode)" != on ] && [ ! -f "$LL_SESSION" ]; then _state=none; fi
    if IFS= read -r _build 2>/dev/null < "$LL_APP/BUILD"; then
        _build=${_build%% *}
        case "$_build" in *[!A-Za-z0-9._-]*) _build=unreadable ;; esac
    fi
    job_read
    ll_free_mib
    if ll_filter_live; then kv recording 1; else kv recording 0; fi
    if [ -f "$LL_SESSION" ]; then kv session 1; else kv session 0; fi
    kv mode "$(ll_mode)"
    if [ "$(ll_mode)" = on ] && ll_paused; then kv paused 1; else kv paused 0; fi
    if unsaved; then kv unsaved 1; else kv unsaved 0; fi
    kv segments "$_segs"
    kv free_mib "$LL_FREE"
    kv alert "$_state"
    lp_read_status
    kv lp_wrapper "$LP_WRAPPER"
    kv lp_safe "$LP_SAFE"
    kv lp_mounted_ok "$LP_MOUNTED_OK"
    kv lp_mounted_total "$LP_MOUNTED_TOTAL"
    kv lp_farmed_ok "$LP_FARMED_OK"
    kv lp_farmed_total "$LP_FARMED_TOTAL"
    kv lp_unmounted "$LP_UNMOUNTED"
    kv job "$JOB_STATE"
    kv job_kind "$JOB_KIND"
    kv job_rc "$JOB_RC"
    kv job_unread "$JOB_UNREAD"
    kv ar_dist_m "$(effective_dist)"
    if [ "$(ll_getprop persist.danpung.ar.speed)" = 1 ]; then kv ar_speed on; else kv ar_speed off; fi
    kv ar_low_kmh "$(effective_num persist.danpung.ar.low.kmh ar_low_kmh 30)"
    kv ar_low_m "$(effective_num persist.danpung.ar.low.m ar_low_m 300)"
    kv ar_high_kmh "$(effective_num persist.danpung.ar.high.kmh ar_high_kmh 80)"
    kv ar_high_m "$(effective_num persist.danpung.ar.high.m ar_high_m 1000)"
    kv dist_round "$(effective_on persist.danpung.dist.round off)"
    ar_live
    kv ar_src "$AR_SRC"
    kv ar_mode "$AR_MODE"
    kv ar_kmh "$AR_KMH"
    kv ar_win "$AR_WIN"
    kv log "$(effective_on persist.danpung.lane.log off)"
    _aa_ver=$(ll_aa_version)
    kv aa_version "$_aa_ver"
    kv detail_log "$(effective_on persist.danpung.detail.log off)"
    case "$(ll_getprop persist.danpung.switch.autoplay)" in 0) kv switch_autoplay off ;; *) kv switch_autoplay on ;; esac
    if [ "$_aa_ver" = 6.1 ]; then
        kv aa_climate "$(effective_on persist.danpung.aa.climate off)"
    else
        kv aa_climate off
    fi
    kv aa_climate_state "$(aa_climate_state)"
    kv aa_seat_c "$(effective_num persist.danpung.aa.seat_c aa_seat_c 18)"
    kv aa_dpi "$(effective_num persist.danpung.aa.dpi aa_dpi 216)"
    case "$(ll_getprop persist.danpung.aa.buffer)" in 1) kv aa_buffer large ;; *) kv aa_buffer normal ;; esac
    kv cp_climate "$(effective_on persist.danpung.cp.climate off)"
    kv media_auto_popup "$(effective_on persist.danpung.media.autopopup off)"
    kv cp_keepbt "$(effective_on persist.danpung.cp.keepbt off)"
    kv cp_theme "$(effective_on persist.danpung.cp.theme off)"
    kv cp_mode_live "$(cp_mode_live)"
    if [ -f "$LL_THEME_FLAG" ] && [ ! -L "$LL_THEME_FLAG" ]; then kv cp_theme_gate on; else kv cp_theme_gate off; fi
    kv cp_theme_state "$(cp_theme_state)"
    if [ -f "$LL_CPC_FLAG" ] && [ ! -L "$LL_CPC_FLAG" ]; then kv cp_climate_gate on; else kv cp_climate_gate off; fi
    kv cp_climate_state "$(cp_climate_state)"
    kv cp_appearance "$(cp_appearance_value)"
    kv cp_appearance_live "$(cp_appearance_live)"
    if [ -f "$LL_BIN/pattern.sh" ] && [ ! -L "$LL_BIN/pattern.sh" ] && ll_dev_on; then kv pattern_tools on; else kv pattern_tools off; fi
    if ll_dev_on; then kv dev_mode 1; else kv dev_mode 0; fi
    ui_d_state
    kv cc_layout "$(ll_cc_layout)"
    if settings_lib; then
        kv cpcc_layout "$(ls_cpcc_read "$LL_CONF_DIR")"
        local _kind _slot
        for _kind in cc cpcc; do
            for _slot in 1 2 3; do
                kv "${_kind}_preset_$_slot" "$(ls_preset_read "$LL_CONF_DIR" "$_kind" "$_slot")"
            done
        done
    fi
    kv cpcc_caps "$(cpcc_caps)"
    kv cpcc_detected "$(cpcc_detected)"
    kv compat_tier "$(ll_product_tier)"
    kv onebin_model "$(ll_onebin_model)"
    if [ -f "$LL_RAW_FLAG" ] && [ ! -L "$LL_RAW_FLAG" ]; then kv raw_log on; else kv raw_log off; fi
    if ll_detail_live; then kv detail_stream on; else kv detail_stream off; fi
    if [ -f "$LL_CONF" ] && [ ! -L "$LL_CONF" ]; then kv conf present; else kv conf absent; fi
    kv build "${_build:-unknown}"
    scenario_read
    kv scenario "$SCEN_N"
    kv scenario_step "$SCEN_STEP"
    kv scenario_result "$SCEN_RESULT"
    ll_uptime
    kv uptime_s "$LL_UP"
    if live_value lane.summary; then kv lane_summary "$LIVE_VALUE"; else kv lane_summary none; fi
}
do_cp_theme_retry() {
    local _count=0 _state
    settings_lock_or_refuse
    [ "$(cp_theme_state)" = guarded ] && [ "$(ll_getprop sys.danpung.cptheme.guard)" = 1 ] ||
        refuse "CarPlay 공조·테마가 보호 중인 경우에만 재시도할 수 있습니다."
    ll_uptime || refuse "현재 시동의 시간을 읽을 수 없습니다."
    setprop sys.danpung.cpretry "q$LL_UP" 2>/dev/null || refuse "재시도 요청을 전달하지 못했습니다."
    while [ "$_count" -lt 6 ]; do
        sleep 1
        _state=$(ll_getprop sys.danpung.cpretry)
        if [ "$_state" = done ]; then
            say "테마 보호를 해제했습니다. iPhone을 다시 연결해 주세요."
            return 0
        fi
        _count=$((_count + 1))
    done
    refuse "보호 해제를 확인하지 못했습니다. CarPlay 연결을 종료한 뒤 다시 시도해 주세요."
}
# CpLayoutDiag의 세션과 레이아웃은 별도 속성으로 발행된다. 세션 번호·이벤트가 모두 일치해야 한다.
cp_mode_live() {
    local _session _layout _id _ev _offer _enabled _value IFS=';'
    _session=$(ll_getprop sys.danpung.cpsess)
    case "$_session" in v1\;*) ;; *) echo unknown; return ;; esac
    case "$_session" in *[!v0-9\;-]*|*\;) echo unknown; return ;; esac
    set -- ${_session#v1;}
    [ "${#_session}" -le 91 ] && [ "$#" = 19 ] || { echo unknown; return; }
    for _value in "$@"; do
        case "$_value" in -1) ;; ''|*[!0-9]*|?????????*) echo unknown; return ;; esac
    done
    _id=$1 _ev=$2
    case "$_id:$_ev" in 0*|-*|?????*:*) echo unknown; return ;; *:1|*:2) ;; *) echo unknown; return ;; esac
    case "$3" in 0) echo S0; return ;; 1) ;; *) echo unknown; return ;; esac
    if [ "$(ll_getprop sys.danpung.d.carplay)" = 0 ] || [ "$(ll_getprop sys.danpung.cpstd.guard)" = 1 ]; then
        echo S0; return
    fi
    _layout=$(ll_getprop sys.danpung.cplayout)
    case "$_layout" in v1\;*) ;; *) echo unknown; return ;; esac
    case "$_layout" in *[!v0-9\;-]*|*\;) echo unknown; return ;; esac
    set -- ${_layout#v1;}
    [ "${#_layout}" -le 91 ] && [ "$#" = 22 ] || { echo unknown; return; }
    for _value in "$@"; do
        case "$_value" in -1) ;; ''|*[!0-9]*|?????????*) echo unknown; return ;; esac
    done
    [ "$1:$2:${17}" = "$_id:$_ev:1" ] || { echo unknown; return; }
    _offer=${18} _enabled=${19}
    case "$_offer" in [0-9]|1[0-5]) ;; *) echo unknown; return ;; esac
    case "$_enabled" in [0-9]|1[0-5]) ;; *) echo unknown; return ;; esac
    [ "$((_enabled & ~_offer))" = 0 ] || { echo unknown; return; }
    case "$_enabled:${21}" in
        0:0) echo S0 ;; 1:0|5:0) echo S1 ;; 3:1|7:1|11:1|15:1) echo S2 ;; *) echo unknown ;;
    esac
}

cp_theme_state() {
    local _on _raw _rest _ver _att _st _why
    _on=$(effective_on persist.danpung.cp.theme off)
    if [ "$_on" != on ] || [ ! -f "$LL_THEME_FLAG" ] || [ -L "$LL_THEME_FLAG" ]; then
        print -r -- off
        return 0
    fi
    if [ "$(ll_getprop sys.danpung.cptheme.guard)" = 1 ]; then
        print -r -- guarded
        return 0
    fi
    _raw=$(ll_getprop sys.danpung.cptheme)
    case "$_raw" in
        v1\;*\;*\;*\;*)
            _ver=${_raw%%;*}; _rest=${_raw#*;}
            _att=${_rest%%;*}; _rest=${_rest#*;}
            _st=${_rest%%;*}; _rest=${_rest#*;}
            _why=${_rest%%;*}
            case "$_st:$_why" in
                5:*) print -r -- guarded; return 0 ;;
                3:*|4:*) print -r -- ready; return 0 ;;
                2:21) print -r -- wait_first; return 0 ;;
                1:*|2:*) print -r -- preparing; return 0 ;;
            esac ;;
    esac
    if [ -f "$LL_THEME_FILES/danpung-theme.ready" ] && [ ! -L "$LL_THEME_FILES/danpung-theme.ready" ] &&
       [ -f "$LL_THEME_FILES/danpung-theme.reply" ] && [ ! -L "$LL_THEME_FILES/danpung-theme.reply" ]; then
        print -r -- ready
    elif [ -f "$LL_THEME_FILES/cpc-airplay" ] && [ ! -L "$LL_THEME_FILES/cpc-airplay" ]; then
        print -r -- preparing
    else
        print -r -- wait_first
    fi
}
# persist.danpung.cp.appearance as DiPO reads it: light and dark pin, anything else is auto.
cp_appearance_value() {
    case "$(ll_getprop persist.danpung.cp.appearance)" in light) echo light ;; dark) echo dark ;; *) echo auto ;; esac
}
# sys.danpung.cpappear from DiPO: v1;policy;carNight;eff;setting;pushes (digits, v, ';' and '-' only).
cp_appearance_live() {
    local _v
    _v=$(ll_getprop sys.danpung.cpappear)
    case "$_v" in
        '') echo unobserved ;;
        v1\;*) case "$_v" in *[!0-9v\;-]*) echo unreadable ;; *) [ "${#_v}" -le 40 ] && echo "$_v" || echo unreadable ;; esac ;;
        *) echo unreadable ;;
    esac
}
cp_climate_state() {
    local _on _dir=$LL_THEME_FILES _f _line _a0 _ver _off _en _tg _tr _sb _rest _bits
    _on=$(effective_on persist.danpung.cp.climate off)
    if [ "$_on" != on ] || [ ! -f "$LL_CPC_FLAG" ] || [ -L "$LL_CPC_FLAG" ]; then
        print -r -- off
        return 0
    fi
    if [ "$(ll_getprop sys.danpung.cpc.guard)" = 1 ] || [ "$(ll_getprop sys.danpung.cpstd.guard)" = 1 ]; then
        print -r -- guarded
        return 0
    fi
    if [ -L /data/data ] || [ -L "${_dir%/*}" ] || [ ! -d "$_dir" ] || [ -L "$_dir" ]; then
        print -r -- not_ready
        return 0
    fi
    _f=$_dir/danpung-cpc.ready
    _line=
    if [ -f "$_f" ] && [ ! -L "$_f" ]; then IFS= read -r _line 2>/dev/null < "$_f"; fi
    case "$_line" in
        [1-9]|[1-9][0-9]|[1-9][0-9][0-9]|[1-9][0-9][0-9][0-9]|[1-9][0-9][0-9][0-9][0-9]|[1-9][0-9][0-9][0-9][0-9][0-9]|[1-9][0-9][0-9][0-9][0-9][0-9][0-9]) ;;
        *) print -r -- not_ready; return 0 ;;
    esac
    _a0=
    if [ -r "/proc/$_line/cmdline" ]; then
        IFS= read -r -d '' _a0 2>/dev/null < "/proc/$_line/cmdline" || true
        _a0=${_a0%%'
'*}
    fi
    case "$_a0" in
        com.daudio.app.dipo|com.daudio.app.dipo:*) ;;
        *) print -r -- not_ready; return 0 ;;
    esac
    _f=$_dir/danpung-cpc.setup
    if [ ! -f "$_f" ] || [ -L "$_f" ] || ! read -r _ver _off _en _tg _tr _sb _rest 2>/dev/null < "$_f"; then
        print -r -- idle
        return 0
    fi
    case "$_ver:$_off:$_en" in
        2:[0-9]*:[0-9]*)
            case "$_off$_en" in *[!0-9]*) print -r -- idle; return 0 ;; esac
            [ "${#_off}" -le 8 ] && [ "${#_en}" -le 8 ] || { print -r -- idle; return 0; } ;;
        *) print -r -- idle; return 0 ;;
    esac
    case "$_sb" in
        2) print -r -- not_ready; return 0 ;;
    esac
    if [ "$((10#$_off & 1))" -eq 0 ]; then
        print -r -- no_offer
        return 0
    fi
    if [ "$((10#$_en & 1))" -eq 0 ]; then
        print -r -- not_ready
        return 0
    fi
    _f=$_dir/danpung-cpc.streams
    if [ -f "$_f" ] && [ ! -L "$_f" ] && read -r _ver _bits _rest 2>/dev/null < "$_f"; then
        if [ "$_ver" = 2 ] && [ -n "$_bits" ]; then
            case "$_bits" in *[!0-9]*) _bits=0 ;; esac
        elif [ -z "$_bits" ]; then
            case "$_ver" in ''|*[!0-9]*) _bits=0 ;; *) _bits=$_ver ;; esac
        else
            _bits=0
        fi
        [ "${#_bits}" -le 8 ] || _bits=0
        if [ "$((10#$_bits & 3))" -ne 0 ]; then
            print -r -- active
            return 0
        fi
    fi
    print -r -- setup_only
}
aa_climate_state() {
    local _on _guard _raw _rest _st _tok _n _has_ext=0
    local _f2 _f3 _f4 _f5 _f6 _f7 _f8 _f9 _f10 _f11 _f12 _f13 _f14
    if [ "$(ll_aa_version)" != 6.1 ]; then
        print -r -- off
        return 0
    fi
    _on=$(effective_on persist.danpung.aa.climate off)
    if [ "$_on" != on ]; then
        print -r -- off
        return 0
    fi
    _guard=$(ll_getprop sys.danpung.cc.guard)
    _raw=$(ll_getprop sys.danpung.aaclimate)
    case "$_raw" in
        v2\;*\;*\;*\;*\;*\;*\;*\;*)
            if [ "${#_raw}" -le 91 ]; then
                case "$_raw" in
                    *[!0-9v\;]*|*\;\;*|*\;) ;;
                    *)
                        _rest=${_raw#v2;}
                        _f2=${_rest%%;*}; _rest=${_rest#*;}
                        _f3=${_rest%%;*}; _rest=${_rest#*;}
                        _f4=${_rest%%;*}; _rest=${_rest#*;}
                        _f5=${_rest%%;*}; _rest=${_rest#*;}
                        _f6=${_rest%%;*}; _rest=${_rest#*;}
                        _f7=${_rest%%;*}; _rest=${_rest#*;}
                        _f8=${_rest%%;*}; _rest=${_rest#*;}
                        case "$_rest" in
                            *\;*\;*\;*\;*\;*\;*) _f9= ;;
                            *\;*\;*\;*\;*\;*)
                                _f9=${_rest%%;*}; _rest=${_rest#*;}
                                _f10=${_rest%%;*}; _rest=${_rest#*;}
                                _f11=${_rest%%;*}; _rest=${_rest#*;}
                                _f12=${_rest%%;*}; _rest=${_rest#*;}
                                _f13=${_rest%%;*}; _f14=${_rest#*;}
                                _has_ext=1 ;;
                            *\;*\;*) _f9= ;;
                            *\;*) _f9=${_rest%%;*}; _f10=${_rest#*;} ;;
                            *)
                                _f9=$_rest
                                _f10=$(ll_cc_layout)
                                case "$_f10" in [1-7]) ;; *) _f10=0 ;; esac ;;
                        esac
                        if [ -n "$_f9" ]; then
                            _n=1
                            for _tok in "$_f2" "$_f3" "$_f4" "$_f5" "$_f6" "$_f7" "$_f8" "$_f9" "$_f10"; do
                                case "$_tok" in ''|*[!0-9]*) _n=0; break ;; esac
                                [ "${#_tok}" -le 7 ] || { _n=0; break; }
                            done
                            case "$_f2:$_f4:$_f10" in [0-4]:[0-3]:[0-7]) ;; *) _n=0 ;; esac
                            if [ "$_n" -eq 1 ] && [ "$_has_ext" -eq 1 ]; then
                                for _tok in "$_f11" "$_f12" "$_f13" "$_f14"; do
                                    case "$_tok" in ''|*[!0-9]*) _n=0; break ;; esac
                                    [ "${#_tok}" -le 6 ] || { _n=0; break; }
                                done
                                if [ "$_n" -eq 1 ]; then
                                    [ "$((10#$_f11))" -le 20 ] && [ "$((10#$_f12))" -le 20 ] || _n=0
                                    case "$_f13" in 0|1) ;; *) _n=0 ;; esac
                                fi
                            fi
                            if [ "$_n" -eq 1 ]; then
                                [ "$_guard" != 1 ] || _f2=4
                                if [ "$_has_ext" -eq 1 ]; then
                                    print -r -- "v2;$_f2;$_f3;$_f4;$_f5;$_f6;$_f7;$_f8;$_f9;$_f10;$_f11;$_f12;$_f13;$_f14"
                                else
                                    print -r -- "v2;$_f2;$_f3;$_f4;$_f5;$_f6;$_f7;$_f8;$_f9;$_f10"
                                fi
                                return 0
                            fi
                        fi ;;
                esac
            fi ;;
    esac
    if [ "$_guard" = 1 ]; then
        print -r -- guarded
        return 0
    fi
    case "$_raw" in
        v1\;*\;*\;*)
            _rest=${_raw#*;}
            _st=${_rest%%;*}
            case "$_st" in
                3) print -r -- guarded; return 0 ;;
                2) print -r -- active; return 0 ;;
                1) print -r -- declared; return 0 ;;
                0) print -r -- waiting; return 0 ;;
            esac ;;
    esac
    print -r -- waiting
}
do_job_status() {
    local _line _n=0 _i
    job_read
    kv job "$JOB_STATE"
    kv kind "$JOB_KIND"
    kv rc "$JOB_RC"
    [ -f "$LL_RUN/job.out" ] && [ ! -L "$LL_RUN/job.out" ] || return 0
    while IFS= read -r _line; do
        JOB_LINES[_n % 24]=$_line
        _n=$((_n + 1))
    done 2>/dev/null < "$LL_RUN/job.out"
    _i=0
    [ "$_n" -le 24 ] || _i=$((_n - 24))
    while [ "$_i" -lt "$_n" ]; do
        kv out "${JOB_LINES[_i % 24]}"
        _i=$((_i + 1))
    done
}
# Bookmark 5 asks the sampler for one audio sample. Its own file: the filter's rename of audiowant must not replace it.
audio_want() {
    newest_seg
    [ -n "$SEG_NEWEST" ] && [ ! -L "$SEG_NEWEST/audiowant.mark" ] || return 0
    print -r -- "$LL_UP 1" 2>/dev/null > "$SEG_NEWEST/audiowant.mark.$$" &&
      mv "$SEG_NEWEST/audiowant.mark.$$" "$SEG_NEWEST/audiowant.mark" 2>/dev/null
}
scenario_read() {
    # The app keeps nothing, and this has to outlast a reboot of the unit. Anything but three plain numbers reads as none.
    local _n= _step= _result= _rest
    SCEN_N=0 SCEN_STEP=0 SCEN_RESULT=0
    [ -f "$LL_SCENARIO" ] && [ ! -L "$LL_SCENARIO" ] || return 0
    read -r _n _step _result _rest 2>/dev/null < "$LL_SCENARIO"
    case "$_n:$_step:$_result" in
        [1-9]:[1-9]:[0-3]|[1-3][0-9]:[1-9]:[0-3]|40:[1-9]:[0-3]|[1-9]:1[0-2]:[0-3]|[1-3][0-9]:1[0-2]:[0-3]|40:1[0-2]:[0-3])
            SCEN_N=$_n SCEN_STEP=$_step SCEN_RESULT=$_result ;;
    esac
}
scenario_seg() {
    # The running segment's number, 0 without a logger. A closed segment is no place for a mark.
    SCEN_SEG=0 SCEN_DIR=
    ll_filter_live || return 0
    newest_seg
    [ -n "$SEG_NEWEST" ] || return 0
    SCEN_DIR=$SEG_NEWEST
    SCEN_SEG=${SEG_NEWEST##*/s}
    case "$SCEN_SEG" in ''|*[!0-9]*) SCEN_SEG=0 SCEN_DIR= ;; *) SCEN_SEG=$((10#$SCEN_SEG)) ;; esac
}
scenario_armed() {
    ll_filter_live && [ "$(ll_getprop persist.danpung.detail.log)" = 1 ]
}
do_scenario() {
    # $1 scenario, $2 step, $3 0 start, 1 success, 2 failure, 3 next step, $4 seconds since the press.
    # Takes no lock, like mark: it must answer during a save. A start needs a recording to split, so the app asks and then arms.
    local _age=${4:-0} _snap=0 _name
    if [ "$3" = 0 ] && ! scenario_armed; then
        kv scenario_need 1
        return 0
    fi
    scenario_seg
    # Only with the flag, so that the option being off stays the whole answer for what this text may hold.
    if [ "$3" != 3 ] && [ -n "$SCEN_DIR" ] && [ -f "$LL_RAW_FLAG" ] && ll_detail_live; then _snap=1; fi
    ll_mark scenario "n=$1 step=$2 result=$3 age=$_age seg=$SCEN_SEG snap=$_snap" || refuse "시나리오 표시를 저장하지 못했습니다. /data 상태를 확인하세요."
    # toolbox log, as in pattern.sh: this line in the event stream carries the logcat time the PC tool cuts by.
    log -p i -t DanpungPattern "scendiag v=1 n=$1 step=$2 result=$3 age=$_age up=$LL_UP seg=$SCEN_SEG snap=$_snap" >/dev/null 2>&1
    print -r -- "$1 $2 $3" 2>/dev/null > "$LL_SCENARIO.tmp" && mv "$LL_SCENARIO.tmp" "$LL_SCENARIO" 2>/dev/null ||
      say "주의: 진행 번호를 저장하지 못했습니다."
    [ "$_snap" -eq 0 ] || ll_scenario_snap "$SCEN_DIR" "$1" "$2" "$3"
    case "$3" in 0) _name=시작 ;; 1) _name=성공 ;; 2) _name=실패 ;; 3) _name=다음 ;; esac
    if [ -n "$SCEN_DIR" ]; then
        say "시나리오 $1 $_name, 단계 $2, 가동 시간 $LL_UP 초"
    else
        say "시나리오 $1 $_name, 단계 $2, 가동 시간 $LL_UP 초. 지금은 기록 중이 아닙니다."
    fi
}
do_scenario_arm() {
    # Recording first: a refused start (unsaved data) leaves the option as the owner set it.
    local _try=0
    do_start
    if [ "$(ll_getprop persist.danpung.detail.log)" != 1 ]; then do_set detail_log on; fi
    # logd sets the flag in its next pass. The first start snapshot waits for it here, under the lock.
    while [ "$_try" -lt 40 ]; do
        [ -f "$LL_RAW_FLAG" ] && ll_detail_live && return 0
        ll_poll_delay
        _try=$((_try + LL_POLL_TICKS))
    done
    { [ -f "$LL_RAW_FLAG" ] && ll_detail_live; } || say "상세 기록이 아직 시작되지 않았습니다. 시작 때 연결 상태가 빠질 수 있습니다."
}
do_mark() {
    # up and wall are this line's own; the press was age seconds earlier.
    ll_mark symptom "id=$1 age=${2:-0}" || refuse "표시를 저장하지 못했습니다. /data 상태를 확인하세요."
    case "$1" in
        1) _NAME="연결 실패" ;;
        2) _NAME="차선 없음" ;;
        3) _NAME="게이지" ;;
        4) _NAME="기타" ;;
        5) _NAME="소리 문제" ;;
    esac
    ll_uptime
    if ll_filter_live; then
        [ "$1" != 5 ] || audio_want
        say "표시를 남겼습니다: $_NAME, 가동 시간 $LL_UP 초"
    else
        say "표시를 남겼습니다: $_NAME, 가동 시간 $LL_UP 초. 지금은 기록 중이 아닙니다."
    fi
}
wifi_grt_installed() {
    local _dir _pkg
    [ ! -L /data ] && [ ! -L /data/nemesis ] || return 1
    for _dir in /data/nemesis/apps /data/nemesis/packages; do
        [ ! -L "$_dir" ] || continue
        _pkg=$_dir/usbwifi.hotspot
        [ -d "$_pkg" ] && [ ! -L "$_pkg" ] && return 0
    done
    return 1
}
wifi_iface_drv() {
    local _p= _d=
    if [ -d "/sys/class/net/$1/device/driver" ]; then
        _p=$(cd -P "/sys/class/net/$1/device/driver" 2>/dev/null && pwd -P)
        _d=${_p##*/}
    fi
    case "$_d" in ''|*[!A-Za-z0-9._-]*) _d=none ;; esac
    [ "${#_d}" -le 64 ] || _d=none
    print -r -- "$_d"
}
wifi_wlan0_drv() { wifi_iface_drv wlan0; }
wifi_is_usb_iface() {
    local _dev=
    if [ -d "/sys/class/net/$1/device" ]; then
        _dev=$(cd -P "/sys/class/net/$1/device" 2>/dev/null && pwd -P)
    fi
    if [ -z "$_dev" ] && [ -e "/sys/class/net/$1" ]; then
        _dev=$(cd -P "/sys/class/net/$1" 2>/dev/null && pwd -P)
    fi
    case "$_dev" in */usb*) return 0 ;; esac
    return 1
}
wifi_ap_probe() {
    local _d _if _oper _best_if= _best_drv= _drv
    WIFI_AP_IF=none WIFI_AP_DRV=none
    for _d in /sys/class/net/*; do
        [ -e "$_d" ] || continue
        _if=${_d##*/}
        case "$_if" in
            wlan[1-9]|wlan[0-9][0-9]|rtwlan[0-9]|rtwlan[0-9][0-9]|ap[0-9]|uap[0-9]|softap[0-9]|ra[0-9]|ath[0-9]) ;;
            *) continue ;;
        esac
        wifi_is_usb_iface "$_if" || continue
        _drv=$(wifi_iface_drv "$_if")
        _oper=
        IFS= read -r _oper 2>/dev/null < "$_d/operstate"
        if [ "$_oper" = up ] || [ -z "$_best_if" ]; then
            _best_if=$_if
            _best_drv=$_drv
            [ "$_oper" != up ] || break
        fi
    done
    if [ -n "$_best_if" ]; then
        WIFI_AP_IF=$_best_if
        WIFI_AP_DRV=$_best_drv
    fi
}
wifi_backend() {
    # $1 sanitized sys.danpung.grt.ap value, $2 WIFI_AP_IF. Vendor-agnostic: builtin|usb-wlan0|grt|external-usb|none.
    local _grt=$1 _ap_if=$2 _dev= _w0=none
    if [ -d /sys/class/net/wlan0 ]; then
        if [ -d /sys/class/net/wlan0/device ]; then
            _dev=$(cd -P /sys/class/net/wlan0/device 2>/dev/null && pwd -P)
        fi
        if [ -z "$_dev" ]; then
            _dev=$(cd -P /sys/class/net/wlan0 2>/dev/null && pwd -P)
        fi
        case "$_dev" in
            */usb*) _w0=usb ;;
            ''|/sys/class/net/wlan0|*/virtual/*) _w0=none ;;
            *) _w0=builtin ;;
        esac
    fi
    if [ "$_w0" = builtin ]; then print -r -- builtin; return 0; fi
    case "$_grt" in
        '1;0;'*)
            if wifi_grt_installed && [ "$(ll_getprop persist.sys.usbwifi.hotspot)" = 1 ]; then
                print -r -- grt
            else
                print -r -- external-usb
            fi
            return 0 ;;
        '1;1;'*)
            if [ "$_w0" = usb ]; then print -r -- usb-wlan0; else print -r -- builtin; fi
            return 0 ;;
    esac
    if [ "$_w0" = usb ]; then print -r -- usb-wlan0; return 0; fi
    if wifi_grt_installed; then
        if [ "$(ll_getprop persist.sys.usbwifi.hotspot)" = 1 ] || [ -d /sys/class/net/rtwlan0 ]; then
            print -r -- grt
            return 0
        fi
    fi
    if [ "$_ap_if" != none ]; then print -r -- external-usb; return 0; fi
    print -r -- none
}
do_diag() {
    local _line _prefix _wdrv _wgrt _wbe _won _wnet _wclash
    newest_seg
    if ll_filter_live; then kv recording 1; else kv recording 0; fi
    case "$1" in
        lanes|conn)
            _prefix=lane.
            if [ "$1" = conn ]; then _prefix=conn.; link_session_lines; fi
            [ -n "$SEG_NEWEST" ] && [ -f "$SEG_NEWEST/live.kv" ] && [ ! -L "$SEG_NEWEST/live.kv" ] || return 0
            while IFS= read -r _line; do
                case "$_line" in "$_prefix"*) print -r -- "$_line" ;;
                    cplink.native=*) if [ "$1" = conn ] && ll_cp_link_fields_ok "${_line#*=}"; then print -r -- "$_line"; fi ;;
                    cplink.*) [ "$1" != conn ] || print -r -- "$_line" ;; esac
            done 2>/dev/null < "$SEG_NEWEST/live.kv" ;;
        health)
            seat_session_lines
            link_session_lines
            nav_audio_summary
            nav_pcm_status || kv navpcm unobserved
            native_health_lines
            kv compat_tier "$(ll_product_tier)"
            kv onebin_model "$(ll_onebin_model)"
            kv processes "$(ll_procs)"
            kv service.logd "$("$LL_NEMESIS" service status "$LL_SERVICE" 2>/dev/null)"
            kv service.grt "$("$LL_NEMESIS" service status "$LL_ID/dp-usbwifi-provider" 2>/dev/null)"
            kv service.native "$("$LL_NEMESIS" service status "$LL_ID/dp-native-health" 2>/dev/null)"
            kv service.climate "$("$LL_NEMESIS" service status "$LL_CLIMATE_SERVICE" 2>/dev/null)"
            lp_read_status
            kv livepatch "wrapper=$LP_WRAPPER safe=$LP_SAFE mounted=$LP_MOUNTED_OK/$LP_MOUNTED_TOTAL farmed=$LP_FARMED_OK/$LP_FARMED_TOTAL unmounted=$LP_UNMOUNTED"
            _wdrv=$(wifi_wlan0_drv)
            wifi_ap_probe
            _wgrt=$(ll_getprop sys.danpung.grt.ap)
            if [ -z "$_wgrt" ]; then
                _wgrt=unset
            else
                case "$_wgrt" in *[!0-9\;]*) _wgrt=unreadable ;; esac
                [ "${#_wgrt}" -le 91 ] || _wgrt=unreadable
            fi
            _wbe=$(wifi_backend "$_wgrt" "$WIFI_AP_IF")
            _won=$(settings get global wifi_on 2>/dev/null)
            _won=${_won%$'\r'}
            case "$_won" in [0-9]|null) ;; *) _won=unknown ;; esac
            _wnet=$(netcfg 2>/dev/null | ll_net)
            _wclash=-1
            case " $_wnet " in
                *' clash=1 '*) _wclash=1 ;;
                *' clash=0 '*) _wclash=0 ;;
            esac
            kv wifi.backend "$_wbe"
            kv wifi.wlan0_drv "$_wdrv"
            kv wifi.ap_if "$WIFI_AP_IF"
            kv wifi.ap_drv "$WIFI_AP_DRV"
            kv wifi.grt_ap "$_wgrt"
            kv wifi.client_on "$_won"
            kv wifi.eth_clash "$_wclash"
            for _line in persist.ium.support persist.sys.iap2.wifi persist.iap2.iden.wireless persist.wifi.state persist.danpung.log persist.danpung.lane.log persist.service.adb.tcp.enable; do
                kv "prop.$_line" "$(ll_getprop "$_line")"
            done
            ll_free_mib
            kv free_mib "$LL_FREE"
            if [ -f "$LL_RUN/cluster.last" ] && IFS= read -r _line 2>/dev/null < "$LL_RUN/cluster.last"; then kv cluster "$_line"; fi ;;
        integrity)
            queue_summary
            integrity_check
            kv integrity "$LP_INT_LINE"
            kv status "$LP_INT_STATUS"
            kv wrapper "$LP_WRAPPER"
            kv safe "$LP_SAFE"
            kv mounted "$LP_MOUNTED_OK/$LP_MOUNTED_TOTAL"
            kv farmed "$LP_FARMED_OK/$LP_FARMED_TOTAL"
            kv unmounted "$LP_UNMOUNTED"
            kv out_verified "$LP_INT_OUT_OK/$LP_INT_TOTAL"
            if [ "$LP_INT_PKG_OK" -eq 1 ]; then kv pkg_status ok; else kv pkg_status bad; fi
            kv compat_tier "$(ll_product_tier)"
            kv onebin_model "$(ll_onebin_model)"
            kv build "$LP_BUILD" ;;
    esac
}
do_livepatch_status() {
    queue_summary
    lp_read_status
    kv wrapper "$LP_WRAPPER"
    kv safe "$LP_SAFE"
    kv mounted_ok "$LP_MOUNTED_OK"
    kv mounted_total "$LP_MOUNTED_TOTAL"
    kv farmed_ok "$LP_FARMED_OK"
    kv farmed_total "$LP_FARMED_TOTAL"
    kv unmounted "$LP_UNMOUNTED"
    kv build "$LP_BUILD"
}
do_livepatch_safe() {
    local _flag=$LL_CONF_DIR/D.off.safemode _tmp=$LL_CONF_DIR/D.off.safemode.tmp.$$
    refuse_during_pattern
    if ll_owned_file "$LL_RUN/job.pid"; then refuse "다른 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요."; fi
    [ -x "$LL_NEMESIS" ] || refuse "NEMESIS 실행 파일을 찾을 수 없습니다."
    [ -x /system/bin/reboot ] || refuse "재부팅 도구를 찾을 수 없습니다."
    "$LL_NEMESIS" livepatch safe "$1" >/dev/null 2>&1 || refuse "안전 모드 설정에 실패했습니다."
    if [ "$1" = on ]; then
        if [ ! -L "$LL_CONF_DIR" ] && { [ -d "$LL_CONF_DIR" ] || mkdir "$LL_CONF_DIR" 2>/dev/null; } &&
           chmod 755 "$LL_CONF_DIR" 2>/dev/null &&
           [ ! -L "$_flag" ] && { [ ! -e "$_flag" ] || [ -f "$_flag" ]; } &&
           [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ]; then
            if (set -C; print -r -- "v=1 boot=$LL_BOOT reason=safemode" > "$_tmp") 2>/dev/null &&
               chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$_flag" 2>/dev/null; then
                :
            else
                rm -f "$_tmp" 2>/dev/null
            fi
        fi
    else
        if [ ! -L "$LL_CONF_DIR" ] && [ ! -d "$_flag" ]; then
            rm -f "$_flag" 2>/dev/null
        fi
    fi
    sync
    if [ "$1" = on ]; then
        ll_mark livepatch_safe "v=1 on=1"
        say "안전 모드(순정 부팅)로 전환했습니다. 잠시 후 헤드유닛을 재부팅합니다."
    else
        ll_mark livepatch_safe "v=1 on=0"
        say "안전 모드를 해제했습니다(단풍 복귀). 잠시 후 헤드유닛을 재부팅합니다."
    fi
    ( trap '' HUP; sleep 1; /system/bin/reboot ) </dev/null >/dev/null 2>&1 &
}
do_livepatch_repair() {
    local _rc
    [ -x "$LL_NEMESIS" ] || refuse "NEMESIS 실행 파일을 찾을 수 없습니다."
    # 7x uncached dexopt --preopt can take 1-2 minutes; release LOCK so ui-state/job-status/mark stay live while job.pid guards concurrency.
    unlock
    "$LL_NEMESIS" livepatch repair "$LL_ID" >/dev/null 2>&1
    _rc=$?
    if [ "$_rc" -ne 0 ]; then
        ll_mark livepatch_repair "v=1 ok=0 rc=$_rc"
        refuse "패치 다시 빌드에 실패했습니다(종료값 $_rc). /data/nemesis/logs/livepatch-danpung.log를 확인하세요."
    fi
    ll_mark livepatch_repair "v=1 ok=1"
    say "패치 다시 빌드를 마쳤습니다. 관련 앱이 다시 시작되었으며, 권한 반영을 위해 재부팅을 권장합니다."
}
do_erase() {
    local _fail=0 _d _f
    if [ -f "$LL_SESSION" ] || logger_running; then refuse "기록 중에는 지울 수 없습니다. 먼저 종료하세요."; fi
    if ll_owned_file "$LL_RUN/job.pid"; then refuse "다른 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요."; fi
    for _d in "$LL_SEG" "$LL_SPOOL" "$LL_BEFORE" "$LL_FAULTS"; do
        [ -e "$_d" ] || [ -L "$_d" ] || continue
        rm -rf "$_d" 2>/dev/null
        if [ -e "$_d" ] || [ -L "$_d" ]; then _fail=1; fi
    done
    for _f in "$LL_MARKS" "$LL_MARKS_SAVE" "$LL_LOST" "$LL_SCENARIO"; do
        [ -e "$_f" ] || [ -L "$_f" ] || continue
        rm -f "$_f" 2>/dev/null
        if [ -e "$_f" ] || [ -L "$_f" ]; then _fail=1; fi
    done
    erase_own || _fail=1
    ll_dirs || _fail=1
    if [ "$_fail" -ne 0 ]; then
        refuse "미저장 기록 일부를 지우지 못했습니다. /data 상태를 확인하세요."
    fi
    say "저장하지 않은 기록을 지웠습니다."
}
# collect and pattern take minutes and the NEMESIS bridge returns output only when the child has ended and its
# pipe is closed, so the work runs in a new process that holds none of our descriptors. job-status reads the result.
do_detach() {
    local _pid _token
    if ll_owned_file "$LL_RUN/job.pid"; then refuse "다른 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요."; fi
    rm -f "$LL_RUN/job.read" 2>/dev/null
    job_state "$JOB_NAME" running 0
    rm -f "$LL_RUN/job.out" 2>/dev/null
    ( trap '' HUP; cd /; exec /system/bin/sh "$LL_BIN/control.sh" job "$@" ) </dev/null 2>/dev/null >"$LL_RUN/job.out" 2>&1 &
    _pid=$!
    # What ended this soon has already written its result.
    if _token=$(ll_pid_token "$_pid"); then
        print -r -- "$_pid $_token $LL_BOOT" 2>/dev/null > "$LL_RUN/job.pid"
    fi
    kv job started
}
do_pattern() {
    if [ ! -f "$LL_BIN/pattern.sh" ] || [ -L "$LL_BIN/pattern.sh" ]; then refuse "패턴 시험이 이 빌드에 없습니다."; fi
    local _pid _token _rc
    # pattern.sh checks the parked gate, then starts the recording through this file, which needs the lock.
    unlock
    # job.child names pattern.sh itself: a TERM must reach it, or it would go on sending cluster frames. This shell
    # stays to keep the exit code for job-status, and job.pid stays on it so that a finished child is never "lost".
    /system/bin/sh "$LL_BIN/pattern.sh" "$1" &
    _pid=$!
    if _token=$(ll_pid_token "$_pid"); then
        print -r -- "$_pid $_token $LL_BOOT" 2>/dev/null > "$LL_RUN/job.child"
    fi
    wait "$_pid"
}
# Only asks: finish() in pattern.sh restores the cluster and job-status reports it. A KILL here would skip the restore.
do_pattern_stop() {
    job_read
    if [ "$JOB_KIND:$JOB_STATE" != pattern:running ]; then
        say "실행 중인 패턴 시험이 없습니다."
    elif ll_owned_file "$LL_RUN/job.child"; then
        kill -TERM "$OWN_PID" 2>/dev/null
        say "패턴 시험 중단을 요청했습니다. 원상 복구 결과를 기다리세요."
    else
        # The button stays live, so it can beat the job to writing job.child.
        say "패턴 시험이 시작되는 중입니다. 잠시 후 다시 누르세요."
    fi
}
# "USB에서 개발 모드 켜기": scans mounted USB root for valid DANPUNG-DEV.ini matching current BUILD and writes dev.mode.
do_dev_from_usb() {
    local _build= _why
    refuse_during_pattern
    if ! find_usb ""; then
        [ "$USB_COUNT" -lt 2 ] || refuse "USB가 ${USB_COUNT}개 연결되어 있습니다. DANPUNG-DEV.ini가 든 USB 하나만 남기고 다시 실행하세요."
        refuse "연결된 USB를 찾지 못했습니다. DANPUNG-DEV.ini가 든 USB 하나를 꽂고 다시 실행하세요."
    fi
    [ -f "$LL_APP/BUILD" ] && [ ! -L "$LL_APP/BUILD" ] && IFS= read -r _build 2>/dev/null < "$LL_APP/BUILD" || refuse "설치된 빌드 정보를 읽을 수 없습니다."
    _build=${_build%% *}
    [ -n "$_build" ] || refuse "설치된 빌드 정보를 읽을 수 없습니다."
    settings_lib || refuse "설정 검사 도구를 찾을 수 없습니다."
    ls_dev_check "$USB_ROOT/DANPUNG-DEV.ini" "$_build"
    _why=$?
    case "$_why" in
        1) ;;
        0) refuse "USB 최상위에 DANPUNG-DEV.ini 파일이 없습니다." ;;
        2) refuse "USB의 DANPUNG-DEV.ini가 일반 파일이 아닙니다." ;;
        3) refuse "USB의 DANPUNG-DEV.ini 크기가 너무 큽니다." ;;
        4) refuse "USB의 DANPUNG-DEV.ini의 패키지 식별값이 단풍과 다릅니다." ;;
        5) refuse "USB의 DANPUNG-DEV.ini 형식이 올바르지 않습니다." ;;
        6) refuse "USB의 DANPUNG-DEV.ini의 빌드 값이 현재 설치된 빌드($_build)와 다릅니다." ;;
        *) refuse "USB의 DANPUNG-DEV.ini를 확인할 수 없습니다." ;;
    esac
    settings_lock_or_refuse
    ls_dev_commit "$_build" || refuse "개발 모드 설정을 저장하지 못했습니다."
    ll_settings_unlock
    sync
    ll_mark devmode "v=1 on=1 why=1"
    say "개발 모드를 켰습니다. 패턴 시험과 시나리오 탭을 쓸 수 있습니다."
}
# "배포판으로 전환": disables dev mode while preserving user-chosen cc.layout. A running pattern/check job is stopped cleanly first.
do_dev_off() {
    ll_dev_on || { rm -f "$LL_DEV_MODE" 2>/dev/null; say "이미 배포판 모드입니다."; return 0; }
    job_read
    case "$JOB_KIND:$JOB_STATE" in pattern:running|check:running) ll_stop_owned_file "$LL_RUN/job.child" 50 ;; esac
    rm -f "$LL_DEV_MODE" 2>/dev/null
    [ ! -e "$LL_DEV_MODE" ] || refuse "개발 모드 파일을 지우지 못했습니다."
    sync
    ll_mark devmode "v=1 on=0 why=9"
    say "배포판 모드로 바꿨습니다. 패턴 시험과 시나리오 탭은 이제 쓰지 않습니다."
}
# Nothing else changes; the AA app reads the file at its next session start. The session's own line says which one it
# used (aactl ev=1, field d), so no bookmark is written here.
cpcc_caps() {
    local _f=/data/data/com.daudio.app.dipo/files/danpung-cpc.caps _ver _pid _mask _steps _extra _proc _line
    if [ -f "$_f" ] && [ ! -L "$_f" ] && {
        IFS=' ' read -r _ver _pid _mask _steps _extra && [ -z "$_extra" ] &&
            ! IFS= read -r _line && [ -z "$_line" ]
    } 2>/dev/null < "$_f" && [ "$_ver" = 1 ] && settings_lib && ls_cpcc_valid "v1:$_mask"; then
        case "$_steps" in ''|*[!0-9]*|0?*) print -r -- -1; return ;; esac
        if [ "${#_steps}" -gt 3 ] || [ "$_steps" -gt 127 ]; then print -r -- -1; return; fi
        case "$_pid" in ''|0*|*[!0-9]*) ;; *)
            if [ "${#_pid}" -le 8 ] && IFS= read -r -d '' _proc 2>/dev/null < "/proc/$_pid/cmdline" &&
                    [ "$_proc" = com.daudio.app.dipo ]; then print -r -- "$_mask"; return; fi ;;
        esac
    fi
    print -r -- -1
}
cpcc_detected() {
    local _f=${1:-/data/data/com.daudio.app.dipo/files/danpung-cpc.detected}
    local _want_scope _line _ver= _scope= _det= _n=0 _bytes=0 _bad=0 _dir
    if [ "$#" -eq 0 ] && [ "$UI_D_CLIMATE" = ready ] &&
        [ -f "$LL_CONF_DIR/d_climate.detected" ] && [ ! -L "$LL_CONF_DIR/d_climate.detected" ]; then
        _f=$LL_CONF_DIR/d_climate.detected
    fi
    if [ "$#" -ge 2 ]; then _want_scope=$2; else _want_scope=$(ll_climate_scope); fi
    _dir=${_f%/*}
    if [ -n "$_dir" ] && [ "$_dir" != "$_f" ] && [ -L "$_dir" ]; then
        print -r -- 0
        return 0
    fi
    if [ ! -f "$_f" ] || [ -L "$_f" ]; then
        print -r -- 0
        return 0
    fi
    while IFS= read -r _line || [ -n "$_line" ]; do
        _n=$((_n + 1))
        _bytes=$((_bytes + ${#_line} + 1))
        if [ "$_n" -gt 16 ] || [ "$_bytes" -gt 512 ]; then _bad=1; break; fi
        case "$_line" in
            *$'\r'*) _bad=1; break ;;
            v=1|v=2)
                if [ -n "$_ver" ]; then _bad=1; break; fi
                _ver=${_line#v=} ;;
            scope=?*)
                if [ -n "$_scope" ]; then _bad=1; break; fi
                _scope=${_line#scope=} ;;
            detected=?*)
                if [ -n "$_det" ]; then _bad=1; break; fi
                _det=${_line#detected=} ;;
            steps=?*|steps_known=?*|seat_opts=?*|steer_opt=?*) ;;
            *) _bad=1; break ;;
        esac
    done 2>/dev/null < "$_f"
    if [ "$_bad" -eq 0 ] && { [ "$_ver" = 1 ] || [ "$_ver" = 2 ]; } && [ -n "$_scope" ] && [ "$_scope" = "$_want_scope" ]; then
        case "$_det" in
            ''|*[!0-9]*|0?*|????????*) ;;
            *)
                if [ "$_det" -ge 0 ] && [ "$_det" -le 4194303 ]; then
                    if [ "$_ver" = 1 ]; then
                        print -r -- "$((_det & 4165696))"
                    else
                        print -r -- "$((_det & 4166736))"
                    fi
                    return 0
                fi ;;
        esac
    fi
    print -r -- 0
}
do_cpcc_layout() {
    settings_lib && ls_cpcc_valid "$1" || refuse "잘못된 CarPlay 공조 구성입니다."
    settings_lock_or_refuse
    txn_recover && ls_cpcc_write "$LL_CONF_DIR" "$1" || refuse "CarPlay 공조 구성을 저장하지 못했습니다."
    ll_settings_unlock
    say "CarPlay 공조 구성을 저장했습니다. 다음 CarPlay 연결부터 적용됩니다."
}
do_preset() {
    local _kind=${ACTION%%-*} _value=absent
    settings_lib || refuse "설정을 읽지 못했습니다."
    if [ "${ACTION##*-}" = save ]; then
        ls_layout_valid "$_kind.preset.$1" "$2" || refuse "프리셋 값이 올바르지 않습니다."
        _value=$2
    fi
    settings_lock_or_refuse
    txn_recover && ls_preset_write "$LL_CONF_DIR" "$_kind" "$1" "$_value" || refuse "프리셋을 변경하지 못했습니다."
    ll_settings_unlock
    say "내 프리셋 $1 변경을 저장했습니다."
}
do_cc_layout() {
    settings_lock_or_refuse
    txn_recover || refuse "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요."
    ll_cc_layout_write "$1" || refuse "차량 제어 배치 파일을 쓸 수 없습니다."
    ll_settings_unlock
    case "$1" in
        [1-7]) say "차량 제어 배치 $1번으로 맞췄습니다. 다음 Android Auto 연결부터 적용됩니다." ;;
        *) say "사용자 공조 배치를 저장했습니다. 다음 Android Auto 연결부터 적용됩니다." ;;
    esac
}
do_uninstall() {
    job_read
    # finish() in pattern.sh can take about 45 s to put the cluster back, and a KILL would skip that.
    case "$JOB_KIND:$JOB_STATE" in pattern:running|check:running) ll_stop_owned_file "$LL_RUN/job.child" 50 ;; esac
    # Our jar and its cache, left by a run that was killed or lost power. pattern.sh removes them itself otherwise.
    rm -rf /data/local/tmp/danpung-pattern "/data/dalvik-cache/data@local@tmp@danpung-pattern@pattern.jar@classes.dex" 2>/dev/null
    stop_logger
    rm -f "$LL_SESSION" "$LL_PAUSED" 2>/dev/null
    ll_set_effective "$(ll_config_value)"
    say "기록기를 멈췄습니다. 저장하지 않은 기록은 지우지 않았습니다."
    return 0
}

if [ "$JOB" -eq 1 ]; then
    if [ "$ACTION" = stop ]; then
        owns_stop_job || refuse "현재 종료 작업의 소유자를 확인할 수 없습니다."
    else
        ll_register_self job
    fi
fi
case "$ACTION" in
    ui-state) do_ui_state ;;
    d-set|d-reset) do_d_control "$2" "$3" ;;
    set) do_set "$2" "$3" ;;
    defaults) do_defaults ;;
    cp-theme-retry) do_cp_theme_retry ;;
    start) do_start ;;
    collect) if [ "$JOB" -eq 1 ]; then collect_flow ""; else do_detach collect; fi ;;
    stop) do_stop ;;
    status) do_status ;;
    job-status)
        do_job_status
        true ;;
    job-read)
        # Sent only after the app has shown the answer, so one that reached no live screen stays unread.
        # A file of its own: job.state stays the job's.
        job_read
        case "$JOB_STATE" in done|lost) ll_touch "$LL_RUN/job.read" ;; esac
        true ;;
    mark) do_mark "$2" "$3" ;;
    scenario) do_scenario "$2" "$3" "$4" "$5" ;;
    scenario-arm) do_scenario_arm ;;
    diag) do_diag "$2" ;;
    livepatch-status) do_livepatch_status ;;
    livepatch-safe) do_livepatch_safe "$2" ;;
    livepatch-repair)
        if [ "$JOB" -eq 1 ]; then
            do_livepatch_repair
        else
            refuse_during_pattern
            [ -x "$LL_NEMESIS" ] || refuse "NEMESIS 실행 파일을 찾을 수 없습니다."
            do_detach livepatch-repair
        fi ;;
    erase-unsaved) do_erase ;;
    pattern) if [ "$JOB" -eq 1 ]; then do_pattern "$2"; else do_detach pattern "$2"; fi ;;
    pattern-stop) do_pattern_stop ;;
    pattern-note) ll_mark patgate "check=$2 reason=$3 gear=$4 gpm=$5 dipo=$6 cps=$7" ;;
    reconcile) do_reconcile ;;
    stop-for-uninstall) do_uninstall ;;
    dev-from-usb) do_dev_from_usb ;;
    dev-off) do_dev_off ;;
    cc-layout) do_cc_layout "$2" ;;
    cpcc-layout) do_cpcc_layout "$2" ;;
    cc-preset-save|cc-preset-clear|cpcc-preset-save|cpcc-preset-clear) do_preset "$2" "$3" ;;
esac
exit $?
