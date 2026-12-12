#!/system/bin/sh
# Danpung log v2 filter for Android 4.4 mksh, derived from the AA crash kit filter-worker.sh.
# args: SEGDIR [SKIP_BEFORE [EPOCH_TOKEN MARKERS]]. Input is logcat -v threadtime.
# SKIP_BEFORE = "MM-DD HH:MM:SS.mmm|N": on a same-boot restart, input older than the stamp is dropped
# and the first N accepted lines at exactly that stamp are dropped too (they were already saved).
export LC_ALL=C
umask 077
set -f
_bin=${0%/*}
[ "$_bin" != "$0" ] || _bin=.
. "$_bin/common.sh" || exit 64
case "$#:${4-}" in 1:|2:|4:1|4:2) ;; *) exit 64 ;; esac
DIR=$1
SKIP_ARG=${2:-}
EPOCH_TOKEN=${3-} EPOCH_LEFT=${4-} EPOCH_FLOOR=${SKIP_ARG%%\|*}
EPOCH_CHECK_UP= EPOCH_CHECK_DAY= EPOCH_TODAY=
EPOCH_NOW= EPOCH_NOW_UP=
EPOCH_WALL_MAX=${EPOCH_FLOOR%.*} EPOCH_WALL_UP= EPOCH_LIVE=0 EPOCH_LIVE_UP= EPOCH_LIVE_CC=0 EPOCH_LIVE_WALL_S= EPOCH_LIVE_FLOOR_CS=0 EPOCH_SAW_OTHER_DAY=0 EPOCH_ROLLED_BACK=0
REATTACH=0 REATTACH_DAY=
case "$DIR" in /*) ;; *) exit 64 ;; esac
case "$DIR" in *..*|*$'\n'*) exit 64 ;; esac
[ -d "$DIR" ] && [ ! -L "$DIR" ] || exit 64
for _name in navlog.txt navlog.txt.1 navlog.txt.2 navlog.txt.3 navlog.txt.4 navlog.txt.5 navlog.txt.6 navlog.txt.7 events.txt events.txt.1 events.txt.2 events.txt.3 events-first.txt filter.stats filter.stats.tmp filter.done filter.done.tmp live.kv live.kv.tmp near near.tmp audiowant audiowant.tmp; do
    [ ! -e "$DIR/$_name" ] && [ ! -L "$DIR/$_name" ] || exit 64
done

SKIP_ACTIVE=0 SKIP_STAMP= SKIP_LEFT=0 SKIPPED=0 SKIP_FLOOR_DAY=
SKIP_WALL_MAX= SKIP_WALL_UP= SKIP_NOW= SKIP_NOW_UP= SKIP_LIVE=0 SKIP_LIVE_UP= SKIP_LIVE_CC=0 SKIP_LIVE_WALL_S= SKIP_LIVE_FLOOR_CS=0 SKIP_SAW_OTHER_DAY=0 SKIP_ROLLED_BACK=0
SKIP_CHECK_UP= SKIP_CHECK_DAY= SKIP_TODAY=
if [ -n "$EPOCH_TOKEN" ]; then
    _now=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
    case "$_now" in
        "${EPOCH_FLOOR%% *} "[0-2][0-9]:[0-5][0-9]:[0-5][0-9])
            if [[ "$_now" > "$EPOCH_WALL_MAX" ]]; then EPOCH_WALL_MAX=$_now; fi ;;
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9])
            EPOCH_SAW_OTHER_DAY=1 ;;
    esac
elif [ -n "$SKIP_ARG" ]; then
    SKIP_STAMP=${SKIP_ARG%%\|*}; SKIP_LEFT=${SKIP_ARG##*\|}
    case "$SKIP_STAMP" in
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9])
            case "$SKIP_LEFT" in ''|*[!0-9]*) SKIP_LEFT=0 ;; esac
            SKIP_FLOOR_DAY=${SKIP_STAMP%% *}
            # A wall clock older than the stamp on the same day means it moved backward before start.
            _now=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
            ll_skip_arm_startup "$_now" ;;
    esac
fi
LAST_STAMP=none LAST_LINES=0 MASKED=0 SYNC_AT=-5 CRASH_SYNCS=0

INPUT=0 ACCEPTED=0 REJECTED=0 OVERSIZE=0 REDACTED=0
# Rejected lines are counted per known tag; the tag text itself is never written.
set -A REJECT_TAG -- 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0
NAV_ACCEPTED=0 NAV_BYTES=0 NAV_DROP=0 NAV_DROP_BYTES=0 NAV_ROTATIONS=0
EVENT_ACCEPTED=0 EVENT_BYTES=0 EVENT_DROP=0 EVENT_DROP_BYTES=0 EVENT_ROTATIONS=0
HEAD_LINES=0 HEAD_BYTES=0 HEAD_CLOSED=0 HEAD_FIRST=none HEAD_LAST=none
HEAD_SEEN1=' ' HEAD_SEEN2=' ' HEAD_SEEN3=' ' HEAD_SIG_DROPPED=0 HEAD_TAKEN=0
AUDIO_DROP=0 AUDIO_SUPPRESSED=0 AUDIO_TEN=-100 POOR_DROP=0 LIVE_DIRTY=0
SYSTEM_ACCEPTED=0 PATDIAG_TRAILING=0
IAP2_5204=0 IAP2_OTHER=0 IAP2_SUPPRESSED=0 IAP2_AT=none IAP2_SEC=0
IAP2_LEN0=0 IAP2_LEN1=0 IAP2_LEN2=0 IAP2_LEN3=0 IAP2_CLASS1=0 IAP2_CLASS2=0 IAP2_CLASS3=0 IAP2_CLASS4=0
NAV_LINE_CAP=16384 NAV_BYTE_CAP=2097152 EVENT_LINE_CAP=2048 EVENT_BYTE_CAP=1048576
HUD_PER_MIN=180 HUD_MIN= HUD_IN_MIN=0 HUD_DROPPED=0 HUD_DROP=0
set -A BTDEV_KEY --
set -A BTDEV_NO --
BTDEV_N=0 BTDEV_ASKS=0 BTDEV_FAILS=0 BTDEV_UNANSWERED=0 BTDEV_FAIL_AT=0 BTDEV_KEEP=16 BTDEV_FAIL_MAX=3 BTDEV_WAIT=3 BTDEV_REARM=20 BT_UP=0 PP_NO=0 EXTRA=
set -A STREAM_LINES -- 0 0 0 0 0 0 0 0 0 0 0 0
set -A STREAM_BYTES -- 0 0 0 0 0 0 0 0 0 0 0 0
set -A STREAM_FIRST -- none none none none none none none none none none none none
set -A STREAM_LAST -- none none none none none none none none none none none none
H='[0-9A-Fa-f][0-9A-Fa-f]'
MAC="$H[:-]$H[:-]$H[:-]$H[:-]$H[:-]$H"
D9='[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]'
PH1='[0-9]-[0-9][0-9][0-9][0-9]-[0-9][0-9][0-9][0-9]'
PH2='[0-9]-[0-9][0-9][0-9]-[0-9][0-9][0-9][0-9]'
V='[A-HJ-NPR-Za-hj-npr-z0-9]'
VIN="$V$V$V$V$V$V$V$V$V$V$V$V$V$V$V$V$V"
CONTROL=$'[\001-\010\013-\037\177]'
SYMBOL_BAD='[!][A-Za-z0-9_.$/<>();]'

reject_tag() {
    local _i
    case "$TAG" in
        AndroidRuntime) _i=0 ;; libc) _i=1 ;; DEBUG) _i=2 ;; dalvikvm) _i=3 ;; ActivityManager) _i=4 ;;
        AAProjection) _i=5 ;; CarPlayService) _i=6 ;; MountService) _i=7 ;; A2dpStateMachine) _i=8 ;;
        MediaFocusControl) _i=9 ;; DanpungPPSwitch) _i=10 ;; DanpungPPOwner) _i=11 ;; DanpungLane) _i=12 ;;
        DanpungCpLanes) _i=13 ;; DanpungPPDelete) _i=14 ;; EV6AAC) _i=15 ;; PhoneProjection) _i=17 ;; DiPOManager) _i=18 ;; DanpungPattern) _i=19 ;; MicomAudioManager) _i=20 ;; CarPlay_) _i=21 ;; GalReceiver) _i=22 ;; iAP2) _i=23 ;; BTCMService) _i=24 ;; BTCMStateMachine) _i=25 ;; *) _i=16 ;;
    esac
    REJECT_TAG[_i]=$((REJECT_TAG[_i] + 1))
}
stats() {
    local _keep_nav=0 _keep_nav_b=0 _keep_ev=0 _keep_ev_b=0 _nav_first=none _ev_first=none _i _summary _stat _rest _ut=0 _st=0
    [ ! -L "$DIR/filter.stats" ] && [ ! -L "$DIR/filter.stats.tmp" ] || return 1
    _i=7
    while [ "$_i" -ge 0 ]; do
        _keep_nav=$((_keep_nav + STREAM_LINES[_i])); _keep_nav_b=$((_keep_nav_b + STREAM_BYTES[_i]))
        if [ "$_nav_first" = none ] && [ "${STREAM_LINES[_i]}" -gt 0 ]; then _nav_first=${STREAM_FIRST[_i]}; fi
        _i=$((_i - 1))
    done
    _i=11
    while [ "$_i" -ge 8 ]; do
        _keep_ev=$((_keep_ev + STREAM_LINES[_i])); _keep_ev_b=$((_keep_ev_b + STREAM_BYTES[_i]))
        if [ "$_ev_first" = none ] && [ "${STREAM_LINES[_i]}" -gt 0 ]; then _ev_first=${STREAM_FIRST[_i]}; fi
        _i=$((_i - 1))
    done
    # Builtin read in this process: /proc/self is this filter, not a child.
    if IFS= read -r _stat 2>/dev/null < /proc/self/stat; then
        _rest=${_stat##*) }
        set -- $_rest
        if [ "$#" -ge 13 ]; then shift 11; _ut=$1; _st=$2; fi
    fi
    _summary="version=3
input_lines=$INPUT
accepted_lines=$ACCEPTED
rejected_lines=$REJECTED
oversized_lines=$OVERSIZE
redacted_lines=$REDACTED
skipped_lines=$SKIPPED
last_stamp=$LAST_STAMP
last_stamp_lines=$LAST_LINES
filter_utime=$_ut
filter_stime=$_st
crash_syncs=$CRASH_SYNCS
nav_accepted_lines=$NAV_ACCEPTED
nav_accepted_bytes=$NAV_BYTES
nav_retained_lines=$_keep_nav
nav_retained_bytes=$_keep_nav_b
nav_discarded_lines=$NAV_DROP
nav_discarded_bytes=$NAV_DROP_BYTES
nav_rotations=$NAV_ROTATIONS
nav_first_retained=$_nav_first
nav_last_retained=${STREAM_LAST[0]}
nav_chunk_line_limit=$NAV_LINE_CAP
nav_chunk_byte_limit=$NAV_BYTE_CAP
nav_file_limit=8
event_accepted_lines=$EVENT_ACCEPTED
event_accepted_bytes=$EVENT_BYTES
event_retained_lines=$_keep_ev
event_retained_bytes=$_keep_ev_b
event_discarded_lines=$EVENT_DROP
event_discarded_bytes=$EVENT_DROP_BYTES
event_rotations=$EVENT_ROTATIONS
event_first_retained=$_ev_first
event_last_retained=${STREAM_LAST[8]}
event_chunk_line_limit=$EVENT_LINE_CAP
event_chunk_byte_limit=$EVENT_BYTE_CAP
event_file_limit=4
event_first_lines=$HEAD_LINES
event_first_bytes=$HEAD_BYTES
event_first_limit_reached=$HEAD_CLOSED
event_first_first=$HEAD_FIRST
event_first_last=$HEAD_LAST
event_first_line_limit=256
event_first_byte_limit=524288
event_first_repeat_dropped=$HEAD_SIG_DROPPED
system_event_lines=$SYSTEM_ACCEPTED
hud_budget_per_minute=$HUD_PER_MIN
hud_budget_dropped_lines=$HUD_DROPPED
btdev_count=$BTDEV_N
btdev_ask_count=$BTDEV_ASKS
btdev_unanswered=$BTDEV_UNANSWERED
audio_suppressed=$AUDIO_SUPPRESSED
iap2_5204=$IAP2_5204
iap2_nomatch_other=$IAP2_OTHER
iap2_suppressed=$IAP2_SUPPRESSED
iap2_reject_len_0_31=$IAP2_LEN0
iap2_reject_len_32_63=$IAP2_LEN1
iap2_reject_len_64_127=$IAP2_LEN2
iap2_reject_len_128_up=$IAP2_LEN3
iap2_reject_class_handlemsg=$IAP2_CLASS1
iap2_reject_class_control=$IAP2_CLASS2
iap2_reject_class_reject=$IAP2_CLASS3
iap2_reject_class_other=$IAP2_CLASS4
patdiag_trailing_space=$PATDIAG_TRAILING
rejected_tag_androidruntime=${REJECT_TAG[0]}
rejected_tag_libc=${REJECT_TAG[1]}
rejected_tag_debug=${REJECT_TAG[2]}
rejected_tag_dalvikvm=${REJECT_TAG[3]}
rejected_tag_activitymanager=${REJECT_TAG[4]}
rejected_tag_aaprojection=${REJECT_TAG[5]}
rejected_tag_carplayservice=${REJECT_TAG[6]}
rejected_tag_mountservice=${REJECT_TAG[7]}
rejected_tag_a2dpstatemachine=${REJECT_TAG[8]}
rejected_tag_mediafocuscontrol=${REJECT_TAG[9]}
rejected_tag_danpungppswitch=${REJECT_TAG[10]}
rejected_tag_danpungppowner=${REJECT_TAG[11]}
rejected_tag_danpunglane=${REJECT_TAG[12]}
rejected_tag_danpungcplanes=${REJECT_TAG[13]}
rejected_tag_danpungppdelete=${REJECT_TAG[14]}
rejected_tag_ev6aac=${REJECT_TAG[15]}
rejected_tag_phoneprojection=${REJECT_TAG[17]}
rejected_tag_dipomanager=${REJECT_TAG[18]}
rejected_tag_danpungpattern=${REJECT_TAG[19]}
rejected_tag_micomaudiomanager=${REJECT_TAG[20]}
rejected_tag_carplay=${REJECT_TAG[21]}
rejected_tag_galreceiver=${REJECT_TAG[22]}
rejected_tag_iap2=${REJECT_TAG[23]}
rejected_tag_btcmservice=${REJECT_TAG[24]}
rejected_tag_btcmstatemachine=${REJECT_TAG[25]}
rejected_tag_other=${REJECT_TAG[16]}"
    print -r -- "$_summary" 2>/dev/null > "$DIR/filter.stats.tmp" || return 1
    mv "$DIR/filter.stats.tmp" "$DIR/filter.stats" 2>/dev/null
}
failed() { stats >/dev/null 2>&1 || true; exit 74; }
trap 'live_write 1 0 >/dev/null 2>&1; stats >/dev/null 2>&1; exit 143' TERM
trap 'live_write 1 0 >/dev/null 2>&1; stats >/dev/null 2>&1; exit 130' INT
trap '' HUP
# print, not ':': a failed redirect on a special builtin ends the shell before failed() can run.
print -n 2>/dev/null > "$DIR/navlog.txt" || failed
print -n 2>/dev/null > "$DIR/events.txt" || failed
print -n 2>/dev/null > "$DIR/events-first.txt" || failed
stats || failed

# 두 수집기가 독립 실행되므로 동일한 wire 형식을 검사하고 검증된 본문만 반환한다.
display_uint() {
    local _n=$1 _limit=$2
    case "$_n" in 0|[1-9]*([0-9])) ;; *) return 1 ;; esac
    [ "${#_n}" -lt "${#_limit}" ] || { [ "${#_n}" -eq "${#_limit}" ] && [[ "$_n" < "$_limit" || "$_n" = "$_limit" ]]; }
}
display_diag() {
    local _tag=$1 _level=$2 _body=$3 _dim _status _seq
    # Core / DanpungLane.note()가 붙인 알려진 접두만 제거한다. 저장 시각은 logcat에서 온다.
    case "$_tag/$_level" in
        TccCarPlay/[VDIWEF])
            _body=${_body##+([ $'\t'])}; _body=${_body#'[AirPlay] '}; _body=${_body%%+([ $'\t'])} ;;
        DanpungLane/I)
            case "$_body" in
                [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' '[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]' t='+([0-9])' up='+([0-9])' src=aa aacompact '*)
                    _body=${_body#*' src=aa '} ;;
            esac ;;
        DanpungTheme/I) ;;
        *) return 1 ;;
    esac
    set -- $_body
    [ "$*" = "$_body" ] || return 1
    case "$_tag/$_body" in
        DanpungTheme/'cpuisync v=1 seq='*' cmd=19 ui='@(-1|[0-9]|99)' map='@(-1|[0-9]|99))
            [ "$#" -eq 6 ] || return 1
            _seq=${3#seq=}; [ "$_seq" != 0 ] && display_uint "$_seq" 2147483647 || return 1 ;;
        DanpungLane/'aacompact v=1 seq='*' vid='*' reg='*' surf='*' dpi='*)
            [ "$#" -eq 7 ] || return 1
            _seq=${3#seq=}; [ "$_seq" != 0 ] && display_uint "$_seq" 99999999 || return 1
            for _dim in "${4#vid=}" "${5#reg=}" "${6#surf=}"; do
                case "$_dim" in *x*) ;; *) return 1 ;; esac
                display_uint "${_dim%x*}" 65535 && display_uint "${_dim#*x}" 65535 || return 1
            done
            display_uint "${7#dpi=}" 65535 || return 1 ;;
        TccCarPlay/'### danpung-info-appear night='@(-1|[01])' set='[0-2]' stock_nm='@(-10|-1|[01]|[1-8][0-9]|99)' stock_ad='@(-10|-1|[01]|[1-8][0-9]|99)) ;;
        TccCarPlay/'### danpung-appearance target='[023]' mode='[01]' setting='[0-2]' serial='*' status='*)
            [ "$#" -eq 7 ] || return 1
            _seq=${6#serial=}; [ "$_seq" != 0 ] && display_uint "$_seq" 134217727 || return 1
            _status=${7#status=}
            case "$_status" in
                -0) return 1 ;;
                -*) display_uint "${_status#-}" 2147483648 || return 1 ;;
                *) display_uint "$_status" 2147483647 || return 1 ;;
            esac ;;
        *) return 1 ;;
    esac
    DISPLAY_DIAG=$_body
}
number() {
    [ -n "$1" ] && [ "${#1}" -le 8 ] || return 1
    case "$1" in *[!0-9]*) return 1 ;; esac
}
signed_number() {
    local _n=${1#-}
    number "$_n"
}
hex32() {
    local _n=${1#0x}
    [ -n "$_n" ] && [ "${#_n}" -le 8 ] || return 1
    case "$_n" in *[!0-9a-fA-F]*) return 1 ;; esac
}
has_vin() {
    # A VIN-like candidate is17 permitted letters/digits with at least one digit.
    # All-letter Java names (IllegalStateException) must not be redacted as VINs.
    local _s=$1 _front
    case "$_s" in *$VIN*) ;; *) return 1 ;; esac
    while [ "${#_s}" -ge 17 ]; do
        _front=${_s:0:17}
        case "$_front" in $VIN) case "$_front" in *[0-9]*) return 0 ;; esac ;; esac
        _s=${_s#?}
    done
    return 1
}
safe_symbol() {
    typeset -u _symbol_upper
    [ -n "$1" ] && [ "${#1}" -le 240 ] || return 1
    # A name part never starts with a zero digit: that is a number split at its dots.
    case "$1" in *$SYMBOL_BAD*|*$D9*|*[./\$]0[0-9]*) return 1 ;; esac
    _symbol_upper=$1
    case "$_symbol_upper" in *://*|*SIP:*|*SIPS:*|*TEL:*) return 1 ;; esac
    has_vin "$1" && return 1
    case "$1" in
        java.*|javax.*|android.*|dalvik.*|com.android.*|com.google.android.*|com.hkmc.*|com.daudio.*|com.tcc.*|com.broadcom.bt.*|com.ev6.cpwl.*|kr.danpung.*|com.mnsoft.*|com.nemesis.*|kr.danpung.control.*|\
        Ljava/*|Ljavax/*|Landroid/*|Ldalvik/*|Lcom/android/*|Lcom/google/android/*|Lcom/hkmc/*|Lcom/daudio/*|Lcom/tcc/*|Lcom/broadcom/bt/*|Lcom/ev6/cpwl/*|Lkr/danpung/*|Lcom/mnsoft/*|Lcom/nemesis/*|Lkr/danpung/control/*) return 0 ;;
    esac
    return 1
}
known_process() {
    PROC='<other-process>'
    case "$1" in
        com.google.android.projection.sink|com.daudio.app.dipo|com.tcc.iap2server|com.daudio.app.phoneprojection|com.mnsoft.navi|com.nemesis.manager|com.android.bluetooth|com.android.btsettings|kr.danpung.manager|kr.danpung.control|system_server) PROC=$1 ;;
    esac
}
module_path() {
    [ "${#1}" -le 180 ] || return 1
    case "$1" in *[!A-Za-z0-9_./+-]*|*..*|*$D9*) return 1 ;; esac
    has_vin "$1" && return 1
    case "$1" in
        /system/lib/lib*.so|/vendor/lib/lib*.so|/system/lib/hw/*.so|/vendor/lib/hw/*.so|/system/bin/app_process|/system/bin/app_process.real|/system/bin/linker) return 0 ;;
    esac
    return 1
}
signal_name() {
    case "$1" in SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGKILL|SIGSYS) return 0 ;; esac
    return 1
}

java_line() {
    local _rest _class _frame _loc _line _kind=exception _pid _w _k _v _meta= _refs=0 _linkage=0
    case "$MSG" in
        'FATAL EXCEPTION: '*)
            case "${MSG#FATAL EXCEPTION: }" in main) OUT='FATAL EXCEPTION: main' ;; *) OUT='FATAL EXCEPTION: <thread-redacted>' ;; esac
            return 0 ;;
        'Process: '*)
            set -- $MSG
            [ "$#" -eq 4 ] && [ "$3" = PID: ] && number "$4" || return 1
            known_process "${2%,}"; OUT="Process: $PROC, PID: $4"; return 0 ;;
        'at '*|$'\tat '*)
            _rest=${MSG#*$'at '}; _frame=${_rest%%\(*}
            [ "$_frame" != "$_rest" ] || return 1
            if ! safe_symbol "$_frame"; then _frame='<symbol-redacted>'; fi
            _loc=${_rest#*\(}; _loc=${_loc%%\)*}
            case "$_loc" in
                'Native Method') OUT="at $_frame (Native Method)" ;;
                'Unknown Source') OUT="at $_frame (Unknown Source)" ;;
                *:*) _line=${_loc##*:}; number "$_line" || return 1; OUT="at $_frame (source-line $_line)" ;;
                *) OUT="at $_frame (<source-redacted>)" ;;
            esac
            return 0 ;;
        'Caused by: '*) _rest=${MSG#Caused by: }; _kind='Caused by' ;;
        'Suppressed: '*) _rest=${MSG#Suppressed: }; _kind=Suppressed ;;
        '... '*)
            set -- $MSG
            [ "$#" -eq 3 ] && number "$2" && [ "$3" = more ] || return 1
            OUT="... $2 more"; return 0 ;;
        *) _rest=$MSG ;;
    esac
    _class=${_rest%%:*}; _class=${_class%% *}
    case "$_class" in *Exception|*Error|*Throwable) ;; *) return 1 ;; esac
    safe_symbol "$_class" || _class='<exception-class-redacted>'
    case "$_class" in
        java.lang.NoSuchMethodError|java.lang.NoSuchFieldError|java.lang.NoClassDefFoundError|java.lang.VerifyError|java.lang.IllegalAccessError|java.lang.UnsatisfiedLinkError) _linkage=1 ;;
    esac
    OUT="$_kind: $_class <message-redacted>"
    for _w in $_rest; do
        case "$_w" in
            length=*|index=*|size=*|offset=*|capacity=*)
                _k=${_w%%=*}; _v=${_w#*=}; _v=${_v%;}; _v=${_v%,}
                if signed_number "$_v"; then _meta="$_meta $_k=$_v"; fi ;;
            android.permission.GET_TASKS) _meta="$_meta permission=android.permission.GET_TASKS" ;;
            *)
                # Ordinary exception messages can contain user-chosen code-looking text.
                if [ "$_linkage" -eq 1 ] && [ "$_refs" -lt 3 ] && [ "$_w" != "$_class" ] && safe_symbol "$_w"; then
                    _meta="$_meta ref=$_w"; _refs=$((_refs + 1))
                fi ;;
        esac
    done
    OUT="$OUT$_meta"
}
libc_line() {
    local _sig _addr= _code= _w
    set -- $MSG
    [ "$#" -ge 4 ] && [ "$1:$2" = 'Fatal:signal' ] && number "$3" && [ "${#3}" -le 2 ] || return 1
    _sig=${4#\(}; _sig=${_sig%,}; _sig=${_sig%\)}; signal_name "$_sig" || return 1
    OUT="Fatal signal $3 ($_sig)"
    shift 4
    if [ "$#" -ge 2 ] && [ "$1" = at ] && hex32 "$2"; then _addr=$2; fi
    for _w in "$@"; do
        case "$_w" in '(code='*) _code=${_w#\(code=}; _code=${_code%%\)*}; signed_number "$_code" || _code= ;; esac
    done
    while [ "$#" -ge 2 ]; do
        if [ "$1" = code ]; then _w=${2%,}; if signed_number "$_w"; then _code=$_w; fi; fi
        if [ "$#" -ge 3 ] && [ "$1:$2" = 'fault:addr' ] && hex32 "$3"; then _addr=$3; fi
        shift
    done
    [ -z "$_addr" ] || OUT="$OUT at $_addr"
    [ -z "$_code" ] || OUT="$OUT code=$_code"
}
debug_line() {
    local _pid _tid _pkg _sig _code _pc _idx _path
    case "$MSG" in
        'pid: '*)
            set -- $MSG
            [ "$#" -ge 4 ] && [ "$3" = tid: ] || return 1
            _pid=${2%,}; _tid=${4%,}; number "$_pid" && number "$_tid" || return 1
            _pkg=${MSG#*>>> }; _pkg=${_pkg%% <<<*}; known_process "$_pkg"
            OUT="pid: $_pid, tid: $_tid, process: $PROC" ;;
        'signal '*)
            set -- $MSG
            [ "$#" -ge 5 ] && number "$2" && [ "${#2}" -le 2 ] && [ "$4" = code ] || return 1
            _sig=${3#\(}; _sig=${_sig%\),}; signal_name "$_sig" || return 1
            _code=${5%,}; signed_number "$_code" || return 1
            OUT="signal $2 ($_sig), code $_code"
            while [ "$#" -ge 3 ]; do
                if [ "$1:$2" = 'fault:addr' ] && hex32 "$3"; then OUT="$OUT, fault addr $3"; break; fi
                shift
            done ;;
        backtrace:) OUT=backtrace: ;;
        \#*)
            set -- $MSG
            [ "$#" -ge 4 ] && [ "$2" = pc ] || return 1
            _idx=${1#\#}; number "$_idx" && [ "${#_idx}" -le 4 ] && hex32 "$3" && module_path "$4" || return 1
            # No unfiltered suffix or symbol is retained.
            OUT="#$_idx pc $3 $4" ;;
        *) return 1 ;;
    esac
}
dalvik_line() {
    local _w _refs= _count=0
    case "$MSG" in
        VFY:*) OUT='VFY: <details-redacted>' ;;
        'JNI ERROR'*|'JNI WARNING'*) OUT='JNI diagnostic: <details-redacted>' ;;
        *NoSuchMethodError*|*NoSuchFieldError*|*NoClassDefFoundError*|*VerifyError*|*IllegalAccessError*|*UnsatisfiedLinkError*|\
        'Could not find method '*|'Unable to resolve '*|'Unable to load '*|'Failed resolving '*|'Rejecting class '*) OUT='VM linkage diagnostic: <details-redacted>' ;;
        *) return 1 ;;
    esac
    # Only bounded code identifiers are kept. No argument value, path or message suffix.
    for _w in $MSG; do
        [ "$_count" -lt 4 ] || break
        if safe_symbol "$_w"; then _refs="$_refs $_w"; _count=$((_count + 1)); fi
    done
    [ -z "$_refs" ] || OUT="$OUT refs:$_refs"
}
activity_pkg_label() {
    case "$1" in
        com.google.android.projection.sink) ACT_LABEL=AA ;;
        com.android.bluetooth) ACT_LABEL=BT ;;
        com.android.btsettings) ACT_LABEL=BTSettings ;;
        *) return 1 ;;
    esac
}
activity_service_field() {
    # $1 component "<pkg>/<cls>". Sets PROC and ACT_SVC; rejects unknown packages.
    local _pkg _cls _full
    case "$1" in */*) ;; *) return 1 ;; esac
    _pkg=${1%%/*}; _cls=${1#*/}
    [ -n "$_pkg" ] && [ -n "$_cls" ] || return 1
    known_process "$_pkg"
    [ "$PROC" != '<other-process>' ] || return 1
    case "$_cls" in .*) _full="$_pkg$_cls" ;; *) _full="$_cls" ;; esac
    if safe_symbol "$_full"; then
        ACT_SVC=$_cls
    else
        ACT_SVC='<service-redacted>'
    fi
}
activity_line() {
    local _rest _pid _pkg _comp _delay _cnt _rec _w
    case "$MSG" in
        'Start proc '*)
            set -- $MSG
            [ "$#" -ge 3 ] && activity_pkg_label "$3" || return 1
            _pkg=$3
            _rest=${MSG#*pid=}; [ "$_rest" != "$MSG" ] || return 1
            _pid=${_rest%% *}; _pid=${_pid%,}; number "$_pid" || return 1
            OUT="$ACT_LABEL process started pid=$_pid package=$_pkg" ;;
        'Process '*' (pid '*)
            _pkg=${MSG#'Process '}; _pkg=${_pkg%%' (pid '*}
            activity_pkg_label "$_pkg" || return 1
            _rest=${MSG#*'(pid '}; _pid=${_rest%%\)*}; number "$_pid" || return 1
            case "$MSG" in *'has died'*) OUT="$ACT_LABEL process died pid=$_pid package=$_pkg" ;; *) return 1 ;; esac ;;
        'Process '*' has crashed too many times: killing!'*)
            _pkg=${MSG#'Process '}; _pkg=${_pkg%%' has crashed too many times:'*}
            known_process "$_pkg"
            [ "$PROC" != '<other-process>' ] || return 1
            OUT="AM process crash-stop reason=excessive-crashes package=$PROC" ;;
        'ANR in '*)
            _pkg=${MSG#'ANR in '}; _pkg=${_pkg%% *}
            activity_pkg_label "$_pkg" || return 1
            OUT="$ACT_LABEL ANR package=$_pkg" ;;
        'Force stopping '*)
            _pkg=${MSG#'Force stopping '}; _pkg=${_pkg%% *}
            activity_pkg_label "$_pkg" || return 1
            OUT="$ACT_LABEL force-stop package=$_pkg" ;;
        'Force finishing activity '*/*)
            _pkg=${MSG#'Force finishing activity '}; _pkg=${_pkg%%/*}
            activity_pkg_label "$_pkg" || return 1
            OUT="$ACT_LABEL activity finished package=$_pkg" ;;
        'Killing '*)
            set -- $MSG; _rest=$2
            case "$_rest" in *:*/*) ;; *) return 1 ;; esac
            _pid=${_rest%%:*}; number "$_pid" || return 1
            _pkg=${_rest#*:}; _pkg=${_pkg%%/*}
            activity_pkg_label "$_pkg" || return 1
            OUT="$ACT_LABEL process killed pid=$_pid package=$_pkg" ;;
        'Scheduling restart of crashed service '*' in '*'ms'|'Scheduling restart of crashed service '*' in '*'ms '*)
            _rest=${MSG#'Scheduling restart of crashed service '}
            _comp=${_rest%%' in '*}
            _delay=${_rest#*' in '}; _delay=${_delay%%ms*}
            number "$_delay" || return 1
            activity_service_field "$_comp" || return 1
            OUT="AM service restart reason=crashed package=$PROC service=$ACT_SVC delay_ms=$_delay" ;;
        'Service crashed '*' times, stopping: ServiceRecord{'*'}'*)
            _rest=${MSG#'Service crashed '}
            _cnt=${_rest%%' times, stopping:'*}
            number "$_cnt" || return 1
            _rec=${MSG#*'ServiceRecord{'}; _rec=${_rec%%'}'*}
            _comp=
            for _w in $_rec; do
                case "$_w" in */*) _comp=$_w; break ;; esac
            done
            activity_service_field "$_comp" || return 1
            OUT="AM service stopped reason=excessive-crashes count=$_cnt package=$PROC service=$ACT_SVC" ;;
        *) return 1 ;;
    esac
}
# Danpung F3, 6.38 (activity_line stays the delivered crash-kit parser): the two screens the key-279 race is about. Only
# these two components, the whole name up to a space or the closing brace; the flags, extras and the caller pid are not
# read. a = 1 device popup, 2 CarPlay screen.
activity_start_line() {
    local _pp=com.daudio.app.phoneprojection/.wireless.popup.WirelessAlertDialogActivity _cp=com.daudio.app.dipo/.ui.DipoActivity
    case "$MSG" in
        "START u0 {cmp=$_pp"[' }']*|"START u0 {"*" cmp=$_pp"[' }']*) system_emit 6 38 1 0 0 ;;
        "START u0 {cmp=$_cp"[' }']*|"START u0 {"*" cmp=$_cp"[' }']*) system_emit 6 38 2 0 0 ;;
        *) return 1 ;;
    esac
}
# Exact .04 structural records. Counts/enums only; never accept arbitrary values or keys.
diag_int() {
    local _n=$1 _digits=${1#-}
    case "$_n" in -1) [ "$2" -le -1 ]; return ;; esac
    case "$_digits" in ''|*[!0-9]*|0[0-9]*|?????????*) return 1 ;; esac
    [ "$_n" = "$_digits" ] && [ "$_n" -ge "$2" ] && [ "$_n" -le "$3" ]
}
diag_list() {
    local _list=$1 _maxitems=$2 _maxvalue=$3 _item _count=0 IFS=,
    [ "$_list" = - ] && return 0
    case "$_list" in ''|,*|*,|*,,*|*[!0-9,]*) return 1 ;; esac
    for _item in $_list; do
        diag_int "$_item" 0 "$_maxvalue" || return 1
        _count=$((_count + 1)); [ "$_count" -le "$_maxitems" ] || return 1
    done
}
diag_tags() {
    local _tags=$1 _tuple _count=0 _part IFS=,
    [ "$_tags" = - ] && return 0
    case "$_tags" in ''|,*|*,|*,,*|*[!0-9.,]*) return 1 ;; esac
    for _tuple in $_tags; do
        case "$_tuple" in .*|*.|*..*) return 1 ;; esac
        IFS=.; set -- $_tuple; IFS=,
        [ "$#" -eq 4 ] || return 1
        diag_int "$1" 0 3 && diag_int "$2" 1 65536 &&
          diag_int "$3" 0 5 && diag_int "$4" 1 8192 || return 1
        _count=$((_count + 1)); [ "$_count" -le 32 ] || return 1
    done
}
nav_diag_line() {
    local _body=$1 _token _key _value _keys
    set -- $_body
    [ "$#" -eq 25 ] || return 1
    _keys='v seq kind bytes scan parse level fields steps lanes dirs shapes recfields unknown overflow tagcap tags psteps planes pdirs prec selected frame gate output'
    for _key in $_keys; do
        _token=$1; shift
        [ "${_token%%=*}" = "$_key" ] || return 1
        _value=${_token#*=}
        case "$_key" in
            v) [ "$_value" = 1 ] || return 1 ;;
            seq) diag_int "$_value" 0 99999999 || return 1 ;;
            kind) case "$_value" in 0|32774|32775) ;; *) return 1 ;; esac ;;
            bytes) diag_int "$_value" 0 16384 || return 1 ;;
            scan) diag_int "$_value" 1 4 || return 1 ;;
            parse) case "$_value" in -1|0|2|3) ;; *) return 1 ;; esac ;;
            level) diag_int "$_value" -1 3 || return 1 ;;
            lanes) diag_list "$_value" 64 65535 || return 1 ;;
            planes) diag_list "$_value" 64 16 || return 1 ;;
            tags) diag_tags "$_value" || return 1 ;;
            overflow|tagcap) diag_int "$_value" 0 1 || return 1 ;;
            psteps) diag_int "$_value" 0 64 || return 1 ;;
            selected) diag_int "$_value" -1 63 || return 1 ;;
            frame) diag_int "$_value" 0 4 || return 1 ;;
            gate) diag_int "$_value" 0 2 || return 1 ;;
            output) diag_int "$_value" 0 3 || return 1 ;;
            dirs|pdirs|prec) diag_int "$_value" 0 16384 || return 1 ;;
            *) diag_int "$_value" 0 8192 || return 1 ;;
        esac
    done
    OUT="src=aa navdiag $_body"
}
nav_legacy_line() {
    local _body=$1 _keys _key _token _value
    set -- $_body
    if [ "$#" -eq 3 ] && [ "$1" = v=1 ]; then
        [ "${2%%=*}" = seq ] && diag_int "${2#*=}" 0 99999999 && [ "$3" = suppressed=1 ] || return 1
    else
        [ "$#" -eq 11 ] || return 1
        _keys='v seq status reason lanes dirs preferred recommended ambiguous selected output'
        for _key in $_keys; do
            _token=$1; shift; [ "${_token%%=*}" = "$_key" ] || return 1
            _value=${_token#*=}
            case "$_key" in
                v) [ "$_value" = 2 ] || return 1 ;;
                seq) diag_int "$_value" 0 99999999 || return 1 ;;
                status) diag_int "$_value" 0 2 || return 1 ;;
                reason) diag_int "$_value" 0 9 || return 1 ;;
                lanes|preferred|recommended|ambiguous) diag_int "$_value" 0 8 || return 1 ;;
                dirs) diag_int "$_value" 0 24 || return 1 ;;
                selected) diag_int "$_value" 0 1 || return 1 ;;
                output) diag_int "$_value" 0 3 || return 1 ;;
            esac
        done
    fi
    OUT="src=aa navlegacy $_body"
}
nav_main_line() {
    local _body=$1 _keys _key _token _value
    set -- $_body
    [ "$#" -eq 10 ] || return 1
    _keys='v seq kind type primary event side scope decision meters'
    for _key in $_keys; do
        _token=$1; shift; [ "${_token%%=*}" = "$_key" ] || return 1
        _value=${_token#*=}
        case "$_key" in
            v) [ "$_value" = 1 ] || return 1 ;;
            seq) diag_int "$_value" 0 99999999 || return 1 ;;
            kind) diag_int "$_value" 0 65535 || return 1 ;;
            type) diag_int "$_value" 0 65536 || return 1 ;;
            primary) diag_int "$_value" -1 63 || return 1 ;;
            event) diag_int "$_value" -1 255 || return 1 ;;
            side) diag_int "$_value" 0 255 || return 1 ;;
            scope) diag_int "$_value" 0 1 || return 1 ;;
            decision) diag_int "$_value" 0 12 || return 1 ;;
            meters) diag_int "$_value" -1 10000000 || return 1 ;;
        esac
    done
    OUT="src=aa navmain $_body"
}
cp_diag_line() {
    local _body=$1 _stage _keys _key _value _token _expected
    set -- $_body
    [ "$#" -ge 5 ] && [ "$1" = v=1 ] && [ "${2%%=*}" = seq ] &&
      diag_int "${2#*=}" 1 99999999 && [ "${3%%=*}" = stage ] || return 1
    _stage=${3#*=}; shift 3
    case "$_stage" in
        1) _keys='event value ids limit slots result'; _expected=6 ;;
        2) _keys='boundary code object ready'; _expected=4 ;;
        3) _keys='at reason'; _expected=2 ;;
        4) _keys='items matches lanes'; _expected=3 ;;
        5) _keys='index status angles highlights'; _expected=4 ;;
        6) _keys='lanes directions recommended gate'; _expected=4 ;;
        7) _keys='msgs items fresh failed state visible index total shown'; _expected=9 ;;
        8) _keys='msgs item1 linked failed first'; _expected=5 ;;
        9) _keys='idx of kind id'; _expected=4 ;;
        10) _keys='recv bound cur stored lanes act why unk uid ulen wid'; _expected=11 ;;
        11) _keys='index st pos na a0 a1 a2 nh h0 h1 h2 ok'; _expected=12 ;;
        12) _keys='msg n ids tint tstr tbyt toth hi hid rep chg'; _expected=11 ;;
        13) _keys='msg id type cnt len v0 vok'; _expected=7 ;;
        14) _keys='comp index count state rem m derived'; _expected=7 ;;
        15) _keys='comp index kind in out why'; _expected=6 ;;
        *) return 1 ;;
    esac
    [ "$#" -eq "$_expected" ] || return 1
    for _key in $_keys; do
        _token=$1; shift; [ "${_token%%=*}" = "$_key" ] || return 1
        _value=${_token#*=}
        case "$_stage:$_key" in
            1:event) diag_int "$_value" 1 2 || return 1 ;;
            1:value|1:slots|1:result|6:gate) diag_int "$_value" -1 1 || return 1 ;;
            1:ids) case "$_value" in -1|0|3) ;; *) return 1 ;; esac ;;
            1:limit) case "$_value" in -1|0|64) ;; *) return 1 ;; esac ;;
            2:boundary) diag_int "$_value" 1 3 || return 1 ;;
            2:code) [ "$_value" = 122 ] || return 1 ;;
            2:object) diag_int "$_value" 0 3 || return 1 ;;
            2:ready) diag_int "$_value" -1 15 || return 1 ;;
            3:*) diag_int "$_value" 1 8 || return 1 ;;
            4:lanes|5:angles|5:highlights) diag_int "$_value" -1 65535 || return 1 ;;
            4:*) diag_int "$_value" 0 65535 || return 1 ;;
            5:index) diag_int "$_value" 0 15 || return 1 ;;
            5:status) diag_int "$_value" -1 3 || return 1 ;;
            6:lanes) diag_int "$_value" 0 16 || return 1 ;;
            6:*) diag_int "$_value" 0 48 || return 1 ;;
            7:msgs|8:msgs) diag_int "$_value" 1 99999999 || return 1 ;;
            7:items|8:linked|9:of) diag_int "$_value" 0 65535 || return 1 ;;
            7:fresh|7:failed) diag_int "$_value" 0 31 || return 1 ;;
            8:failed) diag_int "$_value" 0 3 || return 1 ;;
            7:state) diag_int "$_value" -1 255 || return 1 ;;
            7:visible|7:shown) diag_int "$_value" -1 1 || return 1 ;;
            7:index|7:total|8:item1|8:first|9:id) diag_int "$_value" -1 65535 || return 1 ;;
            9:idx) diag_int "$_value" 0 15 || return 1 ;;
            9:kind) diag_int "$_value" -1 1 || return 1 ;;
            10:recv) diag_int "$_value" -1 65536 || return 1 ;;
            10:bound|10:cur|10:uid|10:ulen) diag_int "$_value" -1 65535 || return 1 ;;
            10:stored|10:lanes) diag_int "$_value" 0 8 || return 1 ;;
            10:act) diag_int "$_value" 0 10 || return 1 ;;
            10:why) diag_int "$_value" 0 15 || return 1 ;;
            10:unk) diag_int "$_value" 0 65535 || return 1 ;;
            10:wid) diag_int "$_value" 0 7 || return 1 ;;
            11:index) diag_int "$_value" 0 15 || return 1 ;;
            11:st|11:pos) diag_int "$_value" -1 65535 || return 1 ;;
            11:na|11:nh) diag_int "$_value" 0 3 || return 1 ;;
            11:a?|11:h?) ranged "$_value" -32768 32767 || return 1 ;;
            11:ok|13:vok) diag_int "$_value" 0 1 || return 1 ;;
            12:msg|13:msg) diag_int "$_value" 1 4 && [ "$_value" != 3 ] || return 1 ;;
            12:n|12:hi) diag_int "$_value" 0 256 || return 1 ;;
            12:ids|12:tint|12:tstr|12:tbyt|12:toth) ranged "$_value" 0 2147483647 || return 1 ;;
            12:hid|13:id|13:cnt|13:len) diag_int "$_value" -1 65535 || return 1 ;;
            12:rep) diag_int "$_value" 1 99999999 || return 1 ;;
            12:chg) diag_int "$_value" 0 65535 || return 1 ;;
            13:type) diag_int "$_value" -1 255 || return 1 ;;
            13:v0) ranged "$_value" -99999999 99999999 || return 1 ;;
            14:comp|14:index|14:count) diag_int "$_value" -1 65535 || return 1 ;;
            14:state) diag_int "$_value" -1 255 || return 1 ;;
            14:rem|14:m) diag_int "$_value" -1 99999999 || return 1 ;;
            14:derived) diag_int "$_value" 0 1 || return 1 ;;
            15:comp|15:index|15:in) diag_int "$_value" -1 65535 || return 1 ;;
            15:out) diag_int "$_value" 0 65535 || return 1 ;;
            15:kind) diag_int "$_value" 0 5 || return 1 ;;
            15:why) diag_int "$_value" 0 4 || return 1 ;;
        esac
    done
    OUT="cpdiag $_body"
}
switch_diag_line() {
    local _body=$1 _key _token _value
    set -- $_body
    [ "$#" -eq 11 ] || return 1
    for _key in v seq event gen target phase status attempt confirmed queued result; do
        # The marker is outside the fixed body; exactly eleven key/value fields follow.
        _token=$1; shift
        [ "${_token%%=*}" = "$_key" ] || return 1
        _value=${_token#*=}
        case "$_key" in
            v) [ "$_value" = 1 ] || return 1 ;;
            seq) diag_int "$_value" 1 99999999 || return 1 ;;
            event) diag_int "$_value" 1 8 || return 1 ;;
            gen) diag_int "$_value" 0 99999999 || return 1 ;;
            target) diag_int "$_value" 0 2 || return 1 ;;
            phase) diag_int "$_value" 0 6 || return 1 ;;
            status) diag_int "$_value" -1 4 || return 1 ;;
            attempt) diag_int "$_value" 0 20 || return 1 ;;
            confirmed|queued) diag_int "$_value" 0 1 || return 1 ;;
            result) diag_int "$_value" 0 15 || return 1 ;;
        esac
    done
    [ "$#" -eq 0 ] || return 1
    OUT="switchdiag $_body"
}
switch_line() {
    case "$MSG" in
        'switchdiag '*) switch_diag_line "${MSG#switchdiag }" ;;
        'connmask '*) fixed_line connmask "$CONNMASK" "${MSG#connmask }" ;;
        'connstatus '*) fixed_line connstatus "$CONNSTATUS" "${MSG#connstatus }" ;;
        'connselect '*) fixed_line connselect "$CONNSELECT" "${MSG#connselect }" ;;
        'conncancel '*) fixed_line conncancel "$CONNCANCEL" "${MSG#conncancel }" ;;
        'conntable '*) fixed_line conntable "$CONNTABLE" "${MSG#conntable }" ;;
        'switchother '*) fixed_line switchother "$SWITCHOTHER" "${MSG#switchother }" ;;
        'sppin '*) fixed_line sppin "$SPPIN" "${MSG#sppin }" ;;
        'sppstate '*) fixed_line sppstate "$SPPSTATE" "${MSG#sppstate }" ;;
        'sppcheck '*) fixed_line sppcheck "$SPPCHECK" "${MSG#sppcheck }" ;;
        'ppdev '*) fixed_line ppdev "$PPDEV" "${MSG#ppdev }" ;;
        'connfront '*) fixed_line connfront "$CONNFRONT" "${MSG#connfront }" ;;
        'connhold '*) fixed_line connhold "$CONNHOLD" "${MSG#connhold }" ;;
        'connend '*) fixed_line connend "$CONNEND" "${MSG#connend }" ;;
        'connattach '*) fixed_line connattach "$CONNATTACH" "${MSG#connattach }" ;;
        'aaver '*) fixed_line aaver "$AAVER" "${MSG#aaver }" ;;
        'connbt '*) fixed_line connbt "$CONNBT" "${MSG#connbt }" ;;
        *) return 1 ;;
    esac
}
CONNMASK='v:1:1 seq:1:99999999 site:1:3 mask:-1:15 gpm:-1:255 mode:-1:255 type:-1:255 transfer:-1:255 cur:-1:15 same:-1:1'
CONNSTATUS='v:1:1 seq:1:99999999 status:-1:15 type:-1:255 transfer:-1:255 caller:0:5'
CONNSELECT='v:1:1 seq:1:99999999 sw:0:99999999 reason:0:24 ttype:-1:255 ttransfer:-1:255 ptype:-1:255 ptransfer:-1:255 status:-1:15'
CONNCANCEL='v:1:1 seq:1:99999999 sw:0:99999999 cause:1:4 value:-1:255'
# connbt: ms from the switch tap to each Bluetooth step of the target phone (-1 not seen), joined to connselect by seq/gen.
CONNBT='v:1:1 seq:1:99999999 gen:0:99999999 acl:-1:9999999 uuid:-1:9999999 hfp1:-1:9999999 hfp2:-1:9999999 rf:-1:9999999'
CONNTABLE='v:1:1 seq:1:99999999 op:1:5 type:-1:2 status:-1:15 live:-1:1 mask:-1:15 oem:-1:15 gpm:-1:255 why:0:16 match:-1:1'
SWITCHOTHER='v:1:1 seq:1:99999999 sw:0:99999999 op:1:5 type:-1:2 mask:-1:15 why:0:15'
CPSTOP='v:1:1 seq:1:99999999 op:1:8 gen:0:99999999 sgen:0:99999999 try:0:3 ret:-1:20 ctl:-1:15 cev:0:3 cage:-1:999999 comp:0:9 live:0:1 age:-1:99999999 stop:-1:999999'
CALLSUB='v:1:1 seq:1:99999999 op:1:6 gen:0:99999999 try:0:3 cs:-1:3 cu:-1:3'
CALLKEY='v:2:2 seq:1:99999999 down:0:1 wl:0:1 stat:-1:99 scr:-1:99 call:-1:99 cpc:-1:1 speech:-1:99 bt:-1:1 lp:-1:1 rv:-1:1 open:0:3'
# Danpung r6a A1: log-only entry of the stock CALL key handler, wired and wireless (DanpungPPOwner). Numbers only.
CALLSTOCK='v:1:1 seq:1:99999999 act:-1:99 lng:0:1 can:0:1 wl:0:1 stat:-1:99 scr:-1:99 cpc:-1:1 bt:-1:1 lp:-1:1 rv:-1:1 tmu:-1:1 br:0:9'
# Danpung r6a A2: the wireless CarPlay NowPlaying start (track info and cover art on the head unit screen). Numbers only.
NOWSUB='v:1:1 seq:1:99999999 op:1:7 gen:0:99999999 try:0:3 np:-1:4 fin:-1:1'
MEDIA='v:2:2 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999'
AACLIM='v:1:1 seq:1:99999999 kind:1:2 code:0:15 a:-1:99 b:-1:99 own:-1:99 last:-1:99'
AASIDE='v:2:2 seq:1:99999999 why:1:4 clim:0:1 dpi:0:999'
AACTL='v:1:1 seq:1:99999999 ev:1:17 a:-1:2147483647 b:-255:2147483647 c:-9999:2147483647 d:-255:2147483647'
AAAUDIO='v:1:1 seq:1:99999999 ch:0:99 mode:0:9 frames:1:99 aac:0:1 buf:0:1'
CPTHEME='v:1:1 seq:1:99999999 ev:1:2 up:0:99999999 st:-1:3 why:0:99 att:-1:99999999 first:-1:99999999 n:0:9999'
CPTHEME2='v:2:2 seq:1:99999999 ev:1:3 up:0:99999999 st:-1:5 why:0:99 att:-1:99999999 first:-1:99999999 n:0:9999 wk:0:3'
CPSESS='v:1:1 seq:1:99999999 ev:1:3 n:1:9999 tr:-1:9 up:-1:99999999 st:-1:3 why:0:99 id:0:1 cr:0:1 trd:0:1 rp:0:1 dur:-1:99999 c32:-1:99 c35:-1:99 k32:-1:999999 k35:-1:999999 sk:-1:1 sr:-1:99 sy:-1:1 sm:-1:9999'
# cpsessx: written right after cpsess ev=3; okn themed sessions that reached SETUP this boot, ce stock onSessionFailed.
CPSESSX='v:1:1 seq:1:99999999 n:1:9999 okn:0:9999 ce:0:1'
CPSESS2='v:2:2 seq:1:99999999 ev:1:3 n:1:9999 tr:-1:9 up:-1:99999999 st:-1:5 why:0:99 id:0:1 cr:0:1 trd:0:1 rp:0:1 dur:-1:99999 c32:-1:99 c35:-1:99 k32:-1:999999 k35:-1:999999 sk:-1:1 sr:-1:99 sy:-1:1 sm:-1:9999 kr:0:9999 ka:0:9999 gd:0:2 ge:-1:8 ow:-1:1 sw:-1:1 hd:0:1 gn:0:9999'
CPLAYOUT='v:1:1 seq:1:99999999 ev:1:3 n:1:9999 info:0:1 vspi:-1:999999 panels:-1:99 area:-1:1 edge:-1:9 w:-1:9999 h:-1:9999 wmm:-1:9999 hmm:-1:9999 disp:-1:9 tgate:-1:1 treply:-1:1 theme:-1:1 only:-1:1 setup:0:1 offer:-1:15 en:-1:15 sg:-1:1 sp:-1:1 streams:-1:127'
CPLAYOUT2='v:2:2 seq:1:99999999 ev:1:3 n:1:9999 info:0:1 vspi:-1:999999 panels:-1:99 area:-1:1 edge:-1:9 w:-1:9999 h:-1:9999 wmm:-1:9999 hmm:-1:9999 disp:-1:9 tgate:-1:1 treply:-1:1 theme:-1:1 only:-1:1 il:-1:3 iv:-1:1 ia:-1:2 ifst:-1:1 setup:0:1 offer:-1:15 en:-1:15 sg:-1:1 sp:-1:1 sb:-1:4 lt:-1:1 ls:-1:7 lg:-1:3 lw:-1:1 lo:-1:15 tx:-1:9999 streams:-1:127 s0:-1:13 s1:-1:13 s2:-1:13 s3:-1:13'
THEMEGATE='v:1:1 seq:1:99999999 up:0:99999999 ok:0:1 why:0:6 n:1:9999 up0:0:99999999 why0:0:6'
THEMEGATE2='v:2:2 seq:1:99999999 up:0:99999999 ok:0:1 why:0:6 n:1:9999 up0:0:99999999 why0:0:6 wr:0:1'
CPREQ='v:1:1 seq:1:99999999 ev:0:3 n:0:9999 rec:0:1 rx:-1:9999 tx:-1:9999 last:-1:9'
CPFRAME='v:1:1 tx:0:9999 src:1:4 mode:-1:2 vendor:-1:1 cfg5703:-1:1 channel:0:255 rf:-1:1 v4:0:4 v6:0:4 port:7000:7000 bytes:6:512 id:-1:1'
SPPIN='v:1:1 seq:1:99999999 tok:0:99999999 tphase:0:6 vendor:-1:65535 count:-1:2 slot:-1:2 hfp:-1:2 prof:-1:7 hfpk:-1:3'
SPPSTATE='v:1:1 seq:1:99999999 acl:-1:1 a2dp:-1:3 stream:-1:2 busy:-1:1 ready:-1:1 state:-1:255 spp:-1:1 sppst:-1:255'
SPPCHECK='v:1:1 seq:1:99999999 path:0:7 branch:0:5 pre:-1:1 pret:-1:1 ret:0:1 mismatch:-1:1'
PPDEV='v:1:1 seq:1:99999999 line:1:4 no:0:9 cur:0:9'
CONNFRONT='v:1:1 seq:1:99999999 site:1:4 top:-1:3 under:-1:3 hfp:-1:3 slot:-1:4 keep:-1:1 cp:0:15 aa:0:15'
CONNHOLD='v:1:1 seq:1:99999999 site:1:4 lq:-1:2 eu:-1:9 t4:-1:1 cps:-1:99999999 cpl:-1:99999999 aas:-1:99999999 aal:-1:99999999'
CONNEND='v:1:1 seq:1:99999999 type:1:2 status:0:4 held:-1:1 eu:-1:9 ask:-1:99999999 by:0:3 age:-1:99999999'
CONNATTACH='v:1:1 seq:1:99999999 gen:0:99999999 op:1:2 result:0:8 why:0:15 ms:-1:9999999 end:-1:9999999 go:-1:9999999 spp:-1:9999999 s2:-1:9999999'
AAVER='v:1:1 seq:1:99999999 ev:1:6 compat:0:1 state:-1:4 why:0:7'
TBTOUT='v:1:1 seq:1:99999999 path:1:5 type:-1:65535 side:-1:65535 dir:-1:3600 d10:-1:100000000 a5:-65536:65536 a6:-65536:65536 unit:-1:255 bar:-1:255 err:-16:16 win:50:1000'
_HV='-99999999:99999999'
HUDTRAP="v:1:1 seq:1:99999999 path:1:6 n:0:22 f0:$_HV f1:$_HV f2:$_HV f3:$_HV f4:$_HV f5:$_HV f6:$_HV f7:$_HV f8:$_HV f9:$_HV f10:$_HV f11:$_HV f12:$_HV f13:$_HV f14:$_HV f15:$_HV f16:$_HV f17:$_HV f18:$_HV f19:$_HV f20:$_HV f21:$_HV proj:-1:1 skip:0:9999"
HUDTURN='v:1:1 seq:1:99999999 path:1:8 len:0:255 b0:-1:255 b1:-1:255 b2:-1:255 b3:-1:255 b4:-1:255 proj:-1:1 skip:0:9999'
HUDPE='v:1:1 seq:1:99999999 path:3:8 id:3:12 len:0:8 b0:-1:255 b1:-1:255 b2:-1:255 b3:-1:255 b4:-1:255 b5:-1:255 b6:-1:255 b7:-1:255 proj:-1:1 skip:0:9999'
HUDSUB2C="v:1:1 seq:1:99999999 path:1:4 a0:$_HV a1:$_HV a2:$_HV a3:$_HV a4:$_HV a5:$_HV a6:$_HV a7:$_HV a8:$_HV proj:-1:1 skip:0:9999"
HUDREMAIN="v:1:1 seq:1:99999999 path:4:4 dist:$_HV unit:$_HV dec:$_HV tg:$_HV proj:-1:1 skip:0:9999"
HUDINT="v:1:1 seq:1:99999999 path:4:4 type:6116:6124 n:0:16 a0:$_HV a1:$_HV a2:$_HV a3:$_HV a4:$_HV a5:$_HV a6:$_HV a7:$_HV a8:$_HV a9:$_HV proj:-1:1 skip:0:9999"
TRAPBAR='v:1:1 seq:1:99999999 ev:1:17 path:0:2 bar:-1:100 stock:-1:1 zone:-1:1'
TRAPHELD="v:1:1 seq:1:99999999 ev:18:18 path:1:2 bar:1:100 stock:1:1 zone:1:1 f0:$_HV f1:$_HV f3:$_HV f4:$_HV f5:$_HV f6:$_HV f7:$_HV f9:$_HV f10:$_HV f11:$_HV f13:$_HV f17:$_HV f18:$_HV f19:$_HV f21:$_HV"
TRAPZONE="v:1:1 seq:1:99999999 ev:19:19 path:1:2 bar:1:100 stock:1:1 zone:0:0 own:0:1 calls:0:99999999 f0:$_HV f1:$_HV f2:$_HV f3:$_HV f4:$_HV f5:$_HV f6:$_HV f7:$_HV f9:$_HV f10:$_HV f11:$_HV f13:$_HV f17:$_HV f18:$_HV f19:$_HV f21:$_HV"
HUDJV='v:1:1 seq:1:99999999 ev:1:8 a:-1:65535 b:-1:65535 type:-1:255 lanes:0:8 exit:0:2 side:0:2 mode:0:2 m:-1:99999999 li:-1:65535 si:-1:65535 why:0:17'
REFRESH='v:1:1 seq:1:99999999 k:1:3 ev:1:3 n:0:99999999 s:0:99999 why:0:9'
BTDEV='v:1:1 domain:4:18 event:1:20 dev:0:9'
ARWIN='v:1:1 mode:0:2 kmh:-1:510 win:50:1000'
CPLABEL='v:1:1 hl:0:30 main:0:4 show:0:1 why:0:6'
NAVLANE='v:1:1 seq:0:99999999 step:0:63 lanes:0:16 dirs:0:256 unrep:0:5 pshape:0:2047 rec:0:256 unkrec:0:256'
NAVPROTO='v:1:1 major:-1:65535 minor:-1:65535'
NAVHOLD='v:1:1 act:1:2 kmh:-1:510 quiet:0:600'
AAVERSION='v:1:1 major:1:6 minor:0:9 file:0:2'
AARAW='v:2:2 on:0:1 slot:0:1 recs:0:2147483647 bytes:0:2147483647 lost:0:2147483647 err:0:4095 rot:0:2147483647 masked:0:2147483647 tx:0:2147483647 ctrl:0:2147483647 txlost:0:2147483647 ctrllost:0:2147483647 txother:0:2147483647 epoch:0:2147483647'
AAKIND='v:1:1 src:1:2 kind:0:65535 n:1:2147483647 first:0:2147483647'
AASDP='v:1:1 r:0:3 in:0:65533 out:0:65533 id:0:127'
NAVINIT='v:1:1 channel:-1:255 interval:-1:65535 type:-1:255 width:-1:65535 height:-1:65535 depth:-1:255'
NAVSTART='v:1:1 sid:1:99999999'
PATDIAG='v:1:1 ev:1:7 up:0:2147483647 run:0:2147483647 case:0:12 step:0:17 n:0:99 rc:0:255 fail:0:999 gear:-3:99999 gpm:-3:99999 dipo:-3:99999 cps:-3:99999'
SCENDIAG='v:1:1 n:1:40 step:1:12 result:0:3 age:0:9999 up:0:2147483647 seg:0:999999 snap:0:1'
# toolbox log ends what it writes with one space, so the wire form of this one emitter has it: exactly one is taken
# off here, and fixed_fields stays strict. The saved line has none; patdiag_trailing_space says the car really does this.
# control.sh scenario sends through the same tag and the same tool, so no logcat argument changed for it.
pattern_line() {
    local _m=${MSG%' '}
    case "$_m" in
        'scendiag '*) fixed_line scendiag "$SCENDIAG" "${_m#scendiag }"; return ;;
        'patdiag '*) fixed_line patdiag "$PATDIAG" "${_m#patdiag }" || return 1 ;;
        *) return 1 ;;
    esac
    [ "$_m" = "$MSG" ] || PATDIAG_TRAILING=$((PATDIAG_TRAILING + 1))
}
NAVSESSION='v:1:1 sid:0:99999999 state:0:99999999 position:0:99999999 lanestate:0:99999999 maxlanes:0:65535 maxsteps:0:65535 maxdest:0:65535 maxposdest:0:65535 lturn:0:99999999 ldist:0:99999999 status:0:99999999 last:-1:255'
ranged() {
    local _d=${1#-}
    case "$_d" in ''|*[!0-9]*|0[0-9]*|???????????*) return 1 ;; esac
    # Arithmetic here is 32 bit, and a tenth digit could wrap into range.
    if [ "${#_d}" -eq 10 ] && [[ "$_d" > 2147483647 ]]; then return 1; fi
    [ "$1" != -0 ] && [ "$1" -ge "$2" ] && [ "$1" -le "$3" ]
}
fixed_fields() {
    local _spec=$1 _text=$2 _f _token _range
    set -- $2
    [ "$*" = "$_text" ] || return 1
    for _f in $_spec; do
        [ "$#" -gt 0 ] || return 1
        _token=$1; shift
        [ "${_token%%=*}" = "${_f%%:*}" ] || return 1
        _range=${_f#*:}
        ranged "${_token#*=}" "${_range%:*}" "${_range#*:}" || return 1
    done
    [ "$#" -eq 0 ]
}
# $1 marker, $2 table, $3 body, $4 optional text in front of the marker.
fixed_line() {
    fixed_fields "$2" "$3" || return 1
    OUT="$4$1 $3"
}
hud_line() {
    local _body="${MSG#* $2 }" _path _id _table
    _path=${_body#*path=}; _path=${_path%% *}
    case "$2:$1:$_path" in
        hudtrap:aa:1|hudtrap:cp:2|hudtrap:stocknavi:[3456]) _table=$HUDTRAP ;;
        hudturn:aa:1|hudturn:cp:2|hudturn:stocknavi:3|hudturn:stocknavi:8) _table=$HUDTURN ;;
        hudpe:stocknavi:3|hudpe:stocknavi:8)
            _table=$HUDPE; _id=${_body#*' id='}; _id=${_id%% *}
            case "$_id" in 3|12) ;; *) return 1 ;; esac ;;
        hudsub2c:aa:1|hudsub2c:cp:2|hudsub2c:stocknavi:4) _table=$HUDSUB2C ;;
        hudremain:stocknavi:4) _table=$HUDREMAIN ;;
        hudint:stocknavi:4)
            _table=$HUDINT; _id=${_body#*' type='}; _id=${_id%% *}
            case "$_id" in 6116|6117|6121|6124) ;; *) return 1 ;; esac ;;
        *) return 1 ;;
    esac
    fixed_line "$2" "$_table" "$_body" "src=$1 " || return 1
    if [ "$HUD_MIN" != "$DATE ${CLOCK%:*}" ]; then HUD_MIN="$DATE ${CLOCK%:*}"; HUD_IN_MIN=0; fi
    if [ "$HUD_IN_MIN" -ge "$HUD_PER_MIN" ]; then
        HUD_DROPPED=$((HUD_DROPPED + 1)); HUD_DROP=1; OUT=; return 1
    fi
    HUD_IN_MIN=$((HUD_IN_MIN + 1))
}
pp_ask() {
    local _out _code
    BTDEV_ASKS=$((BTDEV_ASKS + 1)); PP_NO=0
    _out=$( { am broadcast -a kr.danpung.ppdev.NUMBER -f 0x10000000 --es a "$1" com.daudio.app.phoneprojection </dev/null & _p=$!
              ( sleep "$BTDEV_WAIT"; kill -9 "$_p" ) </dev/null >/dev/null 2>&1 & _w=$!
              wait "$_p"; kill -9 "$_w"; } 2>/dev/null )
    case "$_out" in *'Broadcast completed: result='*) ;; *) return 1 ;; esac
    _code=${_out##*'Broadcast completed: result='}; _code=${_code%%[!0-9]*}
    case "$_code" in 10[1-9]) PP_NO=${_code#10}; return 0 ;; esac
    return 1
}
# r6a A4: whole seconds of uptime in BT_UP (0 if unreadable). Read only when a question fails or the asking is stopped.
bt_uptime() {
    local _u _rest
    read -r _u _rest 2>/dev/null </proc/uptime
    _u=${_u%%.*}
    case "$_u" in ''|*[!0-9]*) _u=0 ;; esac
    BT_UP=$_u
}
# r6a A4: a PP that starts again or dies numbers from 1 again, so what this run was told is dropped (the next line asks).
pp_proc_note() {
    case "$MSG" in
        'Start proc com.daudio.app.phoneprojection '*|'Process com.daudio.app.phoneprojection (pid '*)
            set -A BTDEV_KEY --; set -A BTDEV_NO --; BTDEV_N=0 BTDEV_FAILS=0 BTDEV_FAIL_AT=0 ;;
    esac
}
bt_dev() {
    local _pre _mac _i=0 _dev=0 _src=0
    case "$MSG" in
        *$MAC*)
            _pre=${MSG%%[0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f]*}
            _mac=${MSG#"$_pre"}; _mac=${_mac:0:17}
            typeset -u _mac; _mac=${_mac//-/:}
            while [ "$_i" -lt "$BTDEV_N" ]; do
                if [ "${BTDEV_KEY[_i]}" = "$_mac" ]; then _dev=${BTDEV_NO[_i]}; _src=1; break; fi
                _i=$((_i + 1))
            done
            if [ "$_src" -eq 0 ]; then
                if [ "$BTDEV_FAILS" -ge "$BTDEV_FAIL_MAX" ]; then
                    bt_uptime
                    if [ "$((BT_UP - BTDEV_FAIL_AT))" -ge "$BTDEV_REARM" ] || [ "$BT_UP" -lt "$BTDEV_FAIL_AT" ]; then BTDEV_FAILS=0; fi
                fi
                if [ "$BTDEV_N" -ge "$BTDEV_KEEP" ]; then _src=3
                elif [ "$BTDEV_FAILS" -ge "$BTDEV_FAIL_MAX" ]; then _src=2
                elif pp_ask "$_mac"; then BTDEV_KEY[BTDEV_N]=$_mac; BTDEV_NO[BTDEV_N]=$PP_NO; BTDEV_N=$((BTDEV_N + 1)); _dev=$PP_NO; _src=1
                else BTDEV_FAILS=$((BTDEV_FAILS + 1)); BTDEV_UNANSWERED=$((BTDEV_UNANSWERED + 1)); bt_uptime; BTDEV_FAIL_AT=$BT_UP; _src=2; fi
            fi ;;
    esac
    EXTRA="btdev v=2 domain=$1 event=$2 dev=$_dev src=$_src"
}
trap_bar_line() {
    local _body="${MSG#* trapbar }" _ev _path
    _ev=${_body#*' ev='}; _ev=${_ev%% *}
    _path=${_body#*' path='}; _path=${_path%% *}
    case "$1:$_ev:$_path" in
        stocknavi:18:[12]) fixed_line trapbar "$TRAPHELD" "$_body" "src=$1 "; return $? ;;
        stocknavi:19:[12]) fixed_line trapbar "$TRAPZONE" "$_body" "src=$1 "; return $? ;;
        stocknavi:[1-9]:[012]|stocknavi:13:[012]|aa:1[0124567]:1|cp:1[0124567]:2) ;;
        *) return 1 ;;
    esac
    fixed_line trapbar "$TRAPBAR" "$_body" "src=$1 "
}
hud_junction_line() {
    local _body="${MSG#* hudjv }" _ev
    _ev=${_body#*' ev='}; _ev=${_ev%% *}
    case "$1:$_ev" in cp:[1-6]|stocknavi:[78]) ;; *) return 1 ;; esac
    fixed_line hudjv "$HUDJV" "$_body" "src=$1 "
}
tbt_line() {
    local _body="${MSG#* tbtout }" _path
    _path=${_body#*path=}; _path=${_path%% *}
    case "$1:$_path" in aa:1|cp:2|stocknavi:3|stocknavi:4|stocknavi:5) ;; *) return 1 ;; esac
    fixed_line tbtout "$TBTOUT" "$_body" "src=$1 "
}
# Exact existing owner messages, mapped to an event code. No free text or identifiers.
owner_line() {
    local _event
    case "$MSG" in
        'wireless connected submitted from native session') _event=1 ;;
        'wireless end submitted after inactive barrier') _event=2 ;;
        'r4 previous wireless end submitted after generation change') _event=3 ;;
        'native disconnect reported error; no end submitted') _event=4 ;;
        'operation unavailable; no synthetic completion') _event=5 ;;
        'worker rejected operation') _event=6 ;;
        'worker rejected delayed operation') _event=7 ;;
        'r4 connected held until previous session end is submitted') _event=8 ;;
        'r4 explicit native connect reported error; explicit lock released, no state published') _event=9 ;;
        'explicit wireless native connect requested') _event=10 ;;
        'explicit paired-peer bootstrap requested') _event=11 ;;
        'r4 explicit connect produced no native session; explicit lock released') _event=12 ;;
        'r4 explicit target cancelled before any native session; explicit lock released') _event=13 ;;
        'r4 cancelled explicit target started late; ending its native session') _event=14 ;;
        'r4 native identity belongs to another learned phone; session not attributed') _event=15 ;;
        'r4 native identity differs from learned peer; session not attributed') _event=16 ;;
        'r4 owed end dropped after profile change') _event=17 ;;
        'r4 owed end unavailable; dropped') _event=18 ;;
        'attach unavailable') _event=19 ;;
        'receiver removal unavailable') _event=20 ;;
        # 21, 22 and 86..88 are owner_keepbt_line's.
        'cp theme bootstrap failed; detached half-open comp4 iap2') _event=89 ;;
        'cp theme guard tripped; detached half-open comp4 iap2') _event=90 ;;
        'cp queued attach skipped while aa active') _event=91 ;;
        'cp auto attach skipped while aa active') _event=92 ;;
        'cp ignored stale comp4 disconnect during pending bt attach') _event=93 ;;
        'cp video command='[0-4]' submitted='[01])
            local _cmd=${MSG#'cp video command='}
            OUT="cpvideo v=1 cmd=${_cmd%% *} ok=${MSG##*=}"
            return 0 ;;
        *) return 1 ;;
    esac
    OUT="ppowner v=1 event=$_event"
}
owner_auto_line() {
    local _op _why
    case "$MSG" in
        'cp auto arm gen='*) _op=0 _why=1 ;;
        'cp recovery hold screen') _op=1 _why=1 ;;
        'cp auto enter fallback Z(0) gen='*) _op=1 _why=2 ;;
        'cp auto enter already_fg gen='*) _op=1 _why=3 ;;
        'cp auto enter blocked gen='*|'cp auto enter teardown gen='*) _op=1 _why=4 ;;
        'cp recovery hold paused') _op=2 _why=1 ;;
        'cp recovery hold vehicle audio mode='*) _op=2 _why=2 ;;
        'cp auto play sent gen='*' main='[01]) _op=2 _why=3 ;;
        'cp auto play focus_denied gen='*) _op=2 _why=4 ;;
        'cp auto play noop_playing gen='*) _op=2 _why=5 ;;
        'cp auto play teardown gen='*|'cp auto play blocked gen='*) _op=2 _why=6 ;;
        'cp auto first_frame_retry '*)
            ll_cp_link_int_ok "${MSG##* gen=}" unsigned || return 1
            case "${MSG% gen=*}" in
                'cp auto first_frame_retry blocked') _why=1 ;;
                'cp auto first_frame_retry lost_screen') _why=2 ;;
                'cp auto first_frame_retry fg_changed') _why=3 ;;
                *) return 1 ;;
            esac
            _op=3 ;;
        *) return 1 ;;
    esac
    OUT="cpauto v=1 op=$_op why=$_why"
}
owner_keepbt_line() {
    case "$MSG" in
        'cp keepbt passed disable') OUT='ppowner v=1 event=21' ;;
        'cp keepbt skipped disable') OUT='ppowner v=1 event=22' ;;
        'cp keepbt skipped disable after wireless end') OUT='ppowner v=1 event=86' ;;
        'cp keepbt passed disable usb') OUT='ppowner v=1 event=87' ;;
        'cp keepbt passed disable switch off') OUT='ppowner v=1 event=88' ;;
        *) return 1 ;;
    esac
}
owner_cpstop_line() {
    case "$MSG" in
        'cpstop '*) fixed_line cpstop "$CPSTOP" "${MSG#cpstop }" ;;
        *) return 1 ;;
    esac
}
owner_call_line() {
    case "$MSG" in
        'callsub '*) fixed_line callsub "$CALLSUB" "${MSG#callsub }" ;;
        'callkey '*) fixed_line callkey "$CALLKEY" "${MSG#callkey }" ;;
        'callstock '*) fixed_line callstock "$CALLSTOCK" "${MSG#callstock }" ;;
        'nowsub '*) fixed_line nowsub "$NOWSUB" "${MSG#nowsub }" ;;
        *) return 1 ;;
    esac
}
owner_aaclim_line() {
    case "$MSG" in
        'aaclim '*) fixed_line aaclim "$AACLIM" "${MSG#aaclim }" ;;
        *) return 1 ;;
    esac
}
owner_cplayout_line() {
    case "$MSG" in
        'routesub v=1 '*) fixed_line routesub 'v:1:1 gen:0:99999999 op:1:5 ok:-1:1' "${MSG#routesub }" ;;
        'cptheme v=2 '*) fixed_line cptheme "$CPTHEME2" "${MSG#cptheme }" ;;
        'cptheme '*) fixed_line cptheme "$CPTHEME" "${MSG#cptheme }" ;;
        'cpsess v=2 '*) fixed_line cpsess "$CPSESS2" "${MSG#cpsess }" ;;
        'cpsess '*) fixed_line cpsess "$CPSESS" "${MSG#cpsess }" ;;
        'cpsessx '*) fixed_line cpsessx "$CPSESSX" "${MSG#cpsessx }" ;;
        'cplayout v=2 '*) fixed_line cplayout "$CPLAYOUT2" "${MSG#cplayout }" ;;
        'cplayout '*) fixed_line cplayout "$CPLAYOUT" "${MSG#cplayout }" ;;
        'cpreq '*)
            fixed_line cpreq "$CPREQ" "${MSG#cpreq }" || return 1
            cp_boot_request
            return 0 ;;
        'cpframe '*) fixed_line cpframe "$CPFRAME" "${MSG#cpframe }" ;;
        *) return 1 ;;
    esac
}
owner_fallback_line() {
    local _event
    case "$MSG" in
        'cp fallback started') _event=23 ;;
        'cp fallback bootstrap requested') _event=24 ;;
        'cp fallback no session') _event=25 ;;
        'cp fallback session created') _event=26 ;;
        'cp fallback refused') _event=27 ;;
        'cp fallback cancelled') _event=28 ;;
        'bootstrap silent no owner') _event=29 ;;
        'run silent register') _event=30 ;;
        'details silent '[1-9]|'details silent 1'[0-2]) _event=$((30 + ${MSG##* })) ;;
        'details unavailable') _event=43 ;;
        'cp explicit session ended unpublished; explicit lock released') _event=44 ;;
        'cp fallback waits for live attach') _event=45 ;;
        'cp fallback detaches ended attach') _event=46 ;;
        'cp key popup kept') _event=49 ;;
        'publish silent '[1-9]|'publish silent 1'[0-9]|'publish silent 2'[0-3]) _event=$((50 + ${MSG##* })) ;;
        'connect silent '[1-6]) _event=$((79 + ${MSG##* })) ;;
        *) return 1 ;;
    esac
    OUT="ppowner v=1 event=$_event"
}
# What DanpungGuide writes: 1;up;live;n;lt;bt;bd;ls;lc;ld;label;seq, widths per field. up and lt are
# elapsedRealtime, seq counts to 9999. No field has a leading zero, so a phone number split at its dashes
# or semicolons cannot pass.
set -A GUIDE_WIDTH -- 1 11 1 2 11 4 7 2 2 7 1 4
guide_tuple() {
    local _v _f _n=0
    case "$1" in '1;'*) ;; *) return 1 ;; esac
    [ "${#1}" -le 80 ] || return 1
    _v="$1;"
    while [ -n "$_v" ]; do
        [ "$_n" -lt 12 ] || return 1
        _f=${_v%%\;*}; _v=${_v#*\;}
        _f=${_f#-}
        case "$_f" in ''|*[!0-9]*|0?*) return 1 ;; esac
        [ "${#_f}" -le "${GUIDE_WIDTH[_n]}" ] || return 1
        _n=$((_n + 1))
    done
    [ "$_n" -eq 12 ]
}
# Every integer the own lines carry: - for "no value", else no leading zero and no separators.
log_int() {
    [ "$1" != - ] || return 0
    case "${1#-}" in ''|*[!0-9]*|0?*) return 1 ;; esac
}
# DanpungLane.decode: at most MAX_LANES byte values, comma separated, empty with no lanes.
byte_list() {
    local _v="$1," _f _n=0
    [ -n "$1" ] || return 0
    while [ -n "$_v" ]; do
        _f=${_v%%,*}; _v=${_v#*,}
        case "$_f" in ?([0-9a-f])[0-9a-f]) ;; *) return 1 ;; esac
        _n=$((_n + 1))
    done
    [ "$_n" -le 8 ]
}
# The same lanes as a.b.c triplets of byte values.
arrow_list() {
    local _v="$1," _f _n=0
    [ -n "$1" ] || return 0
    while [ -n "$_v" ]; do
        _f=${_v%%,*}; _v=${_v#*,}
        case "$_f" in ?([0-9a-f])[0-9a-f].?([0-9a-f])[0-9a-f].?([0-9a-f])[0-9a-f]) ;; *) return 1 ;; esac
        _n=$((_n + 1))
    done
    [ "$_n" -le 8 ]
}
# DanpungLane.decode other=: - or offset:byte pairs inside one frame.
frame_other() {
    local _v="$1," _f
    [ "$1" != - ] || return 0
    while [ -n "$_v" ]; do
        _f=${_v%%,*}; _v=${_v#*,}
        case "$_f" in ?([0-9])?([0-9])[0-9]:?([0-9a-f])[0-9a-f]) ;; *) return 1 ;; esac
    done
}
# DanpungGuide remain=: off, or the four RemainDis values.
remain_value() {
    local _v="$1," _f _n=0
    [ "$1" != off ] || return 0
    while [ -n "$_v" ]; do
        _f=${_v%%,*}; _v=${_v#*,}
        case "$_f" in ''|*[!0-9a-f]*|0?*|??????*) return 1 ;; esac
        _n=$((_n + 1))
    done
    [ "$_n" -eq 4 ]
}
own_line() {
    local _w _body= _value _key _safe _hex _exact _rest _dash
    case "$MSG" in
        'RouteGuidanceComponent adds 7 MaxLaneGuidanceDescriptionLength=64, 8 MaxLaneGuidanceStorageCapacity=1')
            OUT='cp_capability built=1 enabled=1 ids=3 limit=64 slots=1'; return 0 ;;
        'RouteGuidanceComponent without lane guidance (persist.danpung.cp.lanes=0, compatibility identification)')
            OUT='cp_capability built=1 enabled=0 ids=0 limit=0 slots=0'; return 0 ;;
        *' src=aa navdiag '*) nav_diag_line "${MSG#* navdiag }"; return $? ;;
        *' src=aa navlane '*) fixed_line navlane "$NAVLANE" "${MSG#* navlane }" 'src=aa '; return $? ;;
        *' src=aa navlegacy '*) nav_legacy_line "${MSG#* navlegacy }"; return $? ;;
        *' src=aa navmain '*) nav_main_line "${MSG#* navmain }"; return $? ;;
        'cpdiag '*) cp_diag_line "${MSG#cpdiag }"; return $? ;;
        'themegate v=2 '*) [ "$TAG" = DanpungCpLanes ] && fixed_line themegate "$THEMEGATE2" "${MSG#themegate }"; return $? ;;
        'themegate '*) [ "$TAG" = DanpungCpLanes ] && fixed_line themegate "$THEMEGATE" "${MSG#themegate }"; return $? ;;
        *' src=aa tbtout '*) tbt_line aa; return $? ;;
        *' src=cp tbtout '*) tbt_line cp; return $? ;;
        *' src=stocknavi tbtout '*) tbt_line stocknavi; return $? ;;
        *' src=aa arwin '*) fixed_line arwin "$ARWIN" "${MSG#* arwin }" 'src=aa '; return $? ;;
        *' src=cp arwin '*) fixed_line arwin "$ARWIN" "${MSG#* arwin }" 'src=cp '; return $? ;;
        *' src=cp cplabel '*) fixed_line cplabel "$CPLABEL" "${MSG#* cplabel }" 'src=cp '; return $? ;;
        *' src=aa refresh '*) fixed_line refresh "$REFRESH" "${MSG#* refresh }" 'src=aa '; return $? ;;
        *' src=cp refresh '*) fixed_line refresh "$REFRESH" "${MSG#* refresh }" 'src=cp '; return $? ;;
        *' src=aa hud'*|*' src=cp hud'*|*' src=stocknavi hud'*)
            local _s=${MSG#* src=} _m
            _m=${_s#* }; _m=${_m%% *}; _s=${_s%% *}
            case "$_m" in hudtrap|hudturn|hudpe|hudsub2c|hudremain|hudint) hud_line "$_s" "$_m"; return $? ;; esac
            case "$_s:$_m" in cp:hudjv|stocknavi:hudjv) hud_junction_line "$_s"; return $? ;; esac
            return 1 ;;
        *' src=stocknavi trapbar '*) trap_bar_line stocknavi; return $? ;;
        *' src=aa trapbar '*) trap_bar_line aa; return $? ;;
        *' src=cp trapbar '*) trap_bar_line cp; return $? ;;
        *' src=aa navproto '*) fixed_line navproto "$NAVPROTO" "${MSG#* navproto }" 'src=aa '; return $? ;;
        *' src=aa aaside '*) fixed_line aaside "$AASIDE" "${MSG#* aaside }" 'src=aa '; return $? ;;
        *' src=aa aactl '*) fixed_line aactl "$AACTL" "${MSG#* aactl }" 'src=aa '; return $? ;;
        *' src=aa aaaudio '*) fixed_line aaaudio "$AAAUDIO" "${MSG#* aaaudio }" 'src=aa '; return $? ;;
        *' src=aa navhold '*) fixed_line navhold "$NAVHOLD" "${MSG#* navhold }" 'src=aa '; return $? ;;
        # From the AA library itself, which has no clock, so without the t= up= head.
        'aaversion '*) fixed_line aaversion "$AAVERSION" "${MSG#aaversion }" 'src=aa '; return $? ;;
        'aaraw '*) fixed_line aaraw "$AARAW" "${MSG#aaraw }" 'src=aa '; return $? ;;
        'aakind '*) fixed_line aakind "$AAKIND" "${MSG#aakind }" 'src=aa '; return $? ;;
        'aasdp '*) fixed_line aasdp "$AASDP" "${MSG#aasdp }" 'src=aa '; return $? ;;
        *' src=aa navinit '*) fixed_line navinit "$NAVINIT" "${MSG#* navinit }" 'src=aa '; return $? ;;
        *' src=aa navstart '*) fixed_line navstart "$NAVSTART" "${MSG#* navstart }" 'src=aa '; return $? ;;
        *' src=aa navsession '*) fixed_line navsession "$NAVSESSION" "${MSG#* navsession }" 'src=aa '; return $? ;;
        *navdiag*|*navlane*|*navlegacy*|*navmain*|*navhold*|*cpdiag*|*switchdiag*|*ppowner*|*systemevent*) return 1 ;;
        *' refresh v='*) return 1 ;;
        *tbtout*|*arwin*|*cplabel*|*hudtrap*|*trapbar*|*hudturn*|*hudpe*|*hudsub2c*|*hudremain*|*hudint*|*hudjv*|*btdev*|*navproto*|*aaversion*|*aaraw*|*aakind*|*aasdp*|*navinit*|*navstart*|*navsession*|*connmask*|*connstatus*|*connselect*|*conncancel*|*conntable*|*switchother*|*cpstop*|*callsub*|*callkey*|*callstock*|*nowsub*|*sppin*|*sppstate*|*sppcheck*|*ppdev*|*connfront*|*connhold*|*connend*|*connattach*|*aaver*|*aarail*|*aaclim*|*cptheme*|*cpsess*|*cplayout*|*cpreq*|*themegate*|*aaside*|*aactl*|*aaaudio*) return 1 ;;
    esac
    case "$MSG" in *Exception*|*Error*|*'disabled for this process:'*)
        OUT='Danpung diagnostic failure <details-redacted>'; return 0 ;;
    esac
    for _w in $MSG; do
        _safe= _exact=0
        case "$_w" in
            *=*)
                _key=${_w%%=*}; _value=${_w#*=}
                case "$_key" in
                    t)
                        # stamp() currentTimeMillis: 13 digits, leading 1 until the year 2286.
                        case "$_value" in
                            1[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    up|ts)
                        # elapsedRealtime and the AA turn side. A leading zero or a 12 digit +82 form is
                        # a phone number, never one of these.
                        case "$_value" in
                            ''|*[!0-9]*|????????????*|0?*) _value='<value-redacted>'; MASKED=1 ;;
                            *) _exact=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    pid|uid|m|mode|len|n|n_L|n_N|side|ang|num|seq|arm|armed_s|ad|ah|d|dfar|dnear|k|unit|ls|lc|ld|flips|drops|replays|attr_cont|attr_none|attr_pair|repeat|ev|lanes|step|primary|generation|epoch|age)
                        log_int "$_value" || { _value='<value-redacted>'; MASKED=1; }
                        _safe="$_key=$_value" ;;
                    ep)
                        # gateTag writes strip/current, the anchor notes one number.
                        if log_int "${_value%%/*}" && { [ "$_value" = "${_value%%/*}" ] || log_int "${_value#*/}"; }; then :; else
                            _value='<value-redacted>'; MASKED=1
                        fi
                        _safe="$_key=$_value" ;;
                    lane_m)
                        # DanpungNavBridge writes this and the next key with no separator: lane_m=-1epoch=5.
                        # Both are the plain integers of every other key: no scrub below knows a dashed number.
                        _rest= _dash=0
                        case "$_value" in *epoch=*) _rest=${_value#*epoch=}; _value=${_value%%epoch=*}; _dash=1 ;; esac
                        log_int "$_value" || { _value='<value-redacted>'; MASKED=1; }
                        _safe="lane_m=$_value"
                        if [ "$_dash" -eq 1 ]; then
                            log_int "$_rest" || { _rest='<value-redacted>'; MASKED=1; }
                            _safe="$_safe epoch=$_rest"
                        fi ;;
                    pub|P)
                        # DanpungGuide.parse grammar: the 12 published integers, or - for no hint.
                        if [ "$_value" = - ] || guide_tuple "$_value"; then
                            _exact=1
                        else
                            _value='<value-redacted>'; MASKED=1
                        fi
                        _safe="$_key=$_value" ;;
                    hex|after)
                        # DanpungLane.capture: a whole lane frame, 81 bytes (43 is the short form decode knows).
                        # These skip the VIN and phone scrub below, so nothing else of this shape may pass.
                        case "$_value" in
                            *[!0-9a-f]*) _value='<value-redacted>'; MASKED=1 ;;
                            *) if [ "${#_value}" -ne 162 ] && [ "${#_value}" -ne 86 ]; then _value='<value-redacted>'; MASKED=1; fi ;;
                        esac
                        _safe="$_key=$_value" ;;
                    ar|out.ar)
                        if arrow_list "$_value"; then _exact=1; else _value='<value-redacted>'; MASKED=1; fi
                        _safe="$_key=$_value" ;;
                    from|to)
                        # DanpungTurn.hex: a signature hash, always 8 lower-case hex digits.
                        case "$_value" in
                            [0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    road)
                        # DanpungTurn.road: null or a slot 1..16, nothing taken from the name. Older builds write
                        # the name length and an unsalted hash, which a dictionary of road names can reverse.
                        case "$_value" in
                            null|[1-9]|1[0-6]) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    sig)
                        # DanpungTurn.hex, or - with no matching entry.
                        case "$_value" in
                            -|[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    b0|out.b2)
                        case "$_value" in
                            ?([0-9a-f])[0-9a-f]) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    st|out.st)
                        byte_list "$_value" || { _value='<value-redacted>'; MASKED=1; }
                        _safe="$_key=$_value" ;;
                    other)
                        frame_other "$_value" || { _value='<value-redacted>'; MASKED=1; }
                        _safe="$_key=$_value" ;;
                    remain)
                        remain_value "$_value" || { _value='<value-redacted>'; MASKED=1; }
                        _safe="$_key=$_value" ;;
                    src|act|attr|b|gate|ipc|why|M|role|tick)
                        case "$_value" in
                            aa|cp|stocknavi|phone|stock|both|auto|none|unknown|AA|CP|N|L|P|S|T|V|R|U|pass|drop|skip|skip-superseded|hold|clear|reclaim|block|allow|on|off|ok|denied|cont|pair|pair-new|noproj|enter-window|reanchor|new|keep|settle|short-reuse|deferred|send|lane|hl|error|nomatch|match|far|empty|gated|recent|early|epoch|gate-off|noclass|nohint|old|pending-direction|first|jump|class|noflip|starve|nofresh|end|resend|restore|reattach-same|reattach-epoch|[A-Z?]-\>[A-Z?]|0|1|2|3|4|5|6|7|8|9|-) ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    key)
                        case "$_value" in sys.danpung.aa|sys.danpung.cp) ;; *) _value='<value-redacted>'; MASKED=1 ;; esac
                        _safe="$_key=$_value" ;;
                    build)
                        # danpung-<x.y.z>[-rN[a]] (r6a: one lower-case letter after the revision number), nothing else
                        # has this shape. Exact: the dotted-number mask below would otherwise turn the version digits into #.
                        case "$_value" in
                            danpung-+([0-9]).+([0-9]).+([0-9])?(-r+([0-9])?([a-z]))) _exact=1 ;;
                            *) _value='<value-redacted>'; MASKED=1 ;;
                        esac
                        _safe="$_key=$_value" ;;
                    caller) _safe='caller=<symbol-redacted>' ;;
                    *) continue ;;
                esac ;;
            lanes-v*)
                _value=${_w#lanes-v}
                case "$_value" in ''|*[!0-9]*|?????*) continue ;; esac
                _safe=$_w ;;
            session|turn|dist|replay|flip|tick|turnstat|anchor|arm|disarm|epoch|resend|same-frame|rich|snapshot|short-reuse|guide|lost:)
                _safe=$_w ;;
            *)
                continue ;;
        esac
        if [ "$_exact" -eq 0 ]; then
            # Written out: see tail_stage in control.sh.
            case "$_safe" in *$MAC*) _safe=${_safe//[0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f][:-][0-9A-Fa-f][0-9A-Fa-f]/<MAC>}; MASKED=1 ;; esac
            case "$_safe" in hex=*|after=*) ;;
                *)
                    if has_vin "$_safe"; then _safe="${_safe%%=*}=<VIN>"; MASKED=1; fi
                    case "$_safe" in *$D9*|*$PH1*|*$PH2*|*[0-9].[0-9]*.[0-9]*) _safe=${_safe//[0-9]/#}; MASKED=1 ;; esac ;;
            esac
        fi
        _body="$_body${_body:+ }$_safe"
    done
    [ -n "$_body" ] || return 1
    OUT=$_body
}

# Read-only observation of existing stock/AOSP log grammar. Only fixed numeric
# categories leave this parser; device/client/path/free text is never retained.
system_emit() { OUT="systemevent v=1 domain=$1 event=$2 a=$3 b=$4 c=$5"; }
focus_value() { case "$1" in -3|-2|-1|0|1|2|3|4) return 0 ;; *) return 1 ;; esac; }
aa_system_line() {
    local _body _n _channel
    case "$MSG" in
        'AudioFocusManager : '*)
            _body=${MSG#'AudioFocusManager : '}
            case "$_body" in
                '==> onAudioFocusChange media, focus = '*) _channel=1; _n=${_body#'==> onAudioFocusChange media, focus = '} ;;
                '==> onAudioFocusChange voice, focus = '*) _channel=2; _n=${_body#'==> onAudioFocusChange voice, focus = '} ;;
                '==> onAudioFocusChange guidance, focus = '*) _channel=3; _n=${_body#'==> onAudioFocusChange guidance, focus = '} ;;
                '==> onAudioFocusChange media, GPM_DISCONNECTED') system_emit 1 2 1 0 0; return 0 ;;
                '==> onAudioFocusChange voice, GPM_DISCONNECTED') system_emit 1 2 2 0 0; return 0 ;;
                '==> onAudioFocusChange guidance, GPM_DISCONNECTED') system_emit 1 2 3 0 0; return 0 ;;
                '==> onAudioFocusRequest (MD->HU), request = '*)
                    _n=${_body#'==> onAudioFocusRequest (MD->HU), request = '}
                    diag_int "$_n" 0 8 || return 1; system_emit 1 3 "$_n" 0 0; return 0 ;;
                '==> setPhoneFocusState (HU->MD), focusState = '*)
                    _n=${_body#'==> setPhoneFocusState (HU->MD), focusState = '}
                    diag_int "$_n" 0 8 || return 1; system_emit 1 4 "$_n" 0 0; return 0 ;;
                'requestAudioFocus result = '*)
                    _n=${_body#'requestAudioFocus result = '}
                    diag_int "$_n" 0 1 || return 1; system_emit 1 5 "$_n" 0 0; return 0 ;;
                'tryGetAudioFocus: try count reaches the MAX. make AUDIOFOCUS to LOSS_TRANSIENT') system_emit 1 6 0 0 0; return 0 ;;
                '==> setPhoneFocusState (HU->MD), GPM_DISCONNECTED') system_emit 1 7 0 0 0; return 0 ;;
                'abandonAudioFocus') system_emit 1 8 0 0 0; return 0 ;;
                *) return 1 ;;
            esac
            focus_value "$_n" || return 1; system_emit 1 1 "$_channel" "$_n" 0 ;;
        'GalReceiverService : '*)
            _body=${MSG#'GalReceiverService : '}
            case "$_body" in
                'USB dbus reset success') system_emit 3 1 0 0 0 ;;
                'USB dbus reset file not found. Exception: FileNotFoundException'*) system_emit 3 2 1 0 0 ;;
                'USB dbus reset failed. Exception: IOException'*) system_emit 3 2 2 0 0 ;;
                'USB dbus reset failed. Exception: SecurityException'*) system_emit 3 2 3 0 0 ;;
                'resetVBUS USB vbus reset success') system_emit 3 3 0 0 0 ;;
                'USB vbus reset failed. e = '*) system_emit 3 4 0 0 0 ;;
                'connectWiredSession ==> START USB SESSION') system_emit 3 5 0 0 0 ;;
                '==> USB Session Disconnected, but SPP Connected! so Wireless connect available!') system_emit 3 6 1 0 0 ;;
                '==> USB Session Disconnected, but USB Cable is not UNPLUG!') system_emit 3 6 2 0 0 ;;
                '==> Wireless Session Disconnected, but Same Device is USB connected!') system_emit 3 6 3 0 0 ;;
                *) return 1 ;;
            esac ;;
        *) return 1 ;;
    esac
}
# Receiver startup, AP and RTSP events share only a bounded time window. A network event does not identify the phone.
# Tables: bit 1 = tcp, 2 = tcp6. States at filter read time: LISTEN=1, SYN_RECV=2, ESTABLISHED=4, closing=8.
CP_BOOT_SEQ=0 CP_BOOT_START=-1 CP_BOOT_DATE= CP_BOOT_PORT=0 CP_BOOT_TCP=0 CP_BOOT_TABLES=0 CP_BOOT_SAMPLED=0
# Observed milestones in one 30-second attempt. Keep the preceding failed attempt for correlation.
CP_BOOT_SEEN=0 CP_BOOT_PREV_FAIL=0 CP_BOOT_TX=0 CP_BOOT_LAST_TX=-1
cp_boot_request() {
    local _tx=${OUT##* tx=} _sec _age _previous=$CP_BOOT_LAST_TX
    _tx=${_tx%% *}
    case "$OUT" in *' rec=1 '*) ;; *) return ;; esac
    if [ "$_tx" -lt "$CP_BOOT_LAST_TX" ]; then CP_BOOT_TX=0; CP_BOOT_PREV_FAIL=0; fi
    [ "$_tx" -gt "$CP_BOOT_LAST_TX" ] || { CP_BOOT_LAST_TX=$_tx; return; }
    CP_BOOT_LAST_TX=$_tx
    case "$OUT" in *' ev=0 '*' last=1') ;; *) return ;; esac
    [ "$_previous" -ge 0 ] && [ "$CP_BOOT_START" -ge 0 ] && [ "$_tx" -gt 0 ] && [ "$_tx" -lt 9999 ] || return
    _sec=$((10#${CLOCK:0:2} * 3600 + 10#${CLOCK:3:2} * 60 + 10#${CLOCK:6:2}))
    _age=$((_sec - CP_BOOT_START))
    if [ "$DATE" != "$CP_BOOT_DATE" ]; then
        [ "$CP_BOOT_START" -ge 86370 ] && [ "$_sec" -le 30 ] && cp_next_date "$CP_BOOT_DATE" "$DATE" || return
        _age=$((_age + 86400))
    fi
    [ "$_age" -ge 0 ] && [ "$_age" -le 30 ] || return
    # Multiple distinct sends in one connect window leave phone/attempt attribution unknown.
    if [ "$CP_BOOT_TX" -eq 0 ]; then CP_BOOT_TX=$_tx; else CP_BOOT_TX=-1; fi
}
cp_boot_failure() {
    local _why=6
    if [ "$((CP_BOOT_SEEN & (1 << 9 | 1 << 16)))" -ne 0 ]; then _why=4
    elif [ "$((CP_BOOT_SEEN & (1 << 19)))" -ne 0 ]; then _why=5
    elif [ "$((CP_BOOT_SEEN & (1 << 6 | 1 << 7 | 1 << 17 | 1 << 18)))" -eq 0 ]; then _why=1
    elif [ "$((CP_BOOT_SEEN & (1 << 7 | 1 << 17 | 1 << 18)))" -eq 0 ]; then _why=2
    elif [ "$((CP_BOOT_SEEN & (1 << 17 | 1 << 18)))" -eq 0 ]; then _why=3
    fi
    OUT="$OUT fail=$_why tx=$CP_BOOT_TX prev=$CP_BOOT_PREV_FAIL seen=$CP_BOOT_SEEN"
    [ "$CP_BOOT_TX" -le 0 ] || CP_BOOT_PREV_FAIL=$_why
}
cp_boot_sockets() {
    local _path _bit _slot _local _remote _state _rest _hex
    CP_BOOT_TCP=0 CP_BOOT_TABLES=0
    [ "$CP_BOOT_PORT" -gt 0 ] || return 0
    for _bit in 1 2; do
        case "$_bit" in 1) _path=/proc/net/tcp ;; 2) _path=/proc/net/tcp6 ;; esac
        [ -r "$_path" ] || continue
        while read -r _slot _local _remote _state _rest; do
            case "$_slot" in sl) CP_BOOT_TABLES=$((CP_BOOT_TABLES | _bit)); continue ;; esac
            _hex=${_local##*:}
            case "$_hex" in [0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]) ;; *) continue ;; esac
            [ "$((16#$_hex))" -eq "$CP_BOOT_PORT" ] || continue
            case "$_state" in
                0A) CP_BOOT_TCP=$((CP_BOOT_TCP | 1)) ;;
                03) CP_BOOT_TCP=$((CP_BOOT_TCP | 2)) ;;
                01) CP_BOOT_TCP=$((CP_BOOT_TCP | 4)) ;;
                04|05|06|08|09|0B) CP_BOOT_TCP=$((CP_BOOT_TCP | 8)) ;;
            esac
        done 2>/dev/null < "$_path"
    done
}
cp_next_date() {
    local _m=$((10#${1:0:2})) _d=$((10#${1:3:2})) _m2=$((10#${2:0:2})) _d2=$((10#${2:3:2}))
    if [ "$_m" -eq "$_m2" ]; then [ "$_d2" -eq $((_d + 1)) ]; return; fi
    [ "$_d2" -eq 1 ] && [ "$_m2" -eq $((_m % 12 + 1)) ] || return 1
    case "$_m:$_d" in 1:31|2:28|2:29|3:31|4:30|5:31|6:30|7:31|8:31|9:30|10:31|11:30|12:31) return 0 ;; esac
    return 1
}
cp_boot_line() {
    local _stage _port _terminal=0 _sample=0 _sec _elapsed _bit
    case "$TAG:$MSG" in
        'CarPlay_:[ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = false'|'CarPlay_:[ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = true')
            _stage=1 ;;
        'TccCarPlay:[AirPlay] Registering Bonjour _airplay._tcp. port '*)
            _port=${MSG##*' port '}; diag_int "$_port" 1 65535 || return 1; _stage=2; _sample=1 ;;
        'TccCarPlay:[AirPlay] AirPlay servers started') _stage=3 ;;
        'TccCarPlay:[CarPlayControl] CarPlayControlClientStart: 0/0x0'|'TccCarPlay:[CarPlayControl] CarPlayControlClientStart: 0/0x0 ') _stage=4 ;;
        'TccCarPlay:[CarPlayControl] CarPlayControlClientStart: -'[1-9]*|'TccCarPlay:[CarPlayControl] CarPlayControlClientStart: '[1-9]*) _stage=5 ;;
        hostapd:*' AP-STA-CONNECTED '*) _stage=6 ;;
        dnsmasq:*'DHCPACK('*') '*) _stage=7; _sample=1 ;;
        'TccCarPlay:[AirPlay] Closing  connection from '*) _stage=8 ;;
        'TccCarPlay:[AirPlay] ### Setup session failed: '*|'TccCarPlay:[AirPlay] ### Control setup failed: '*)
            _stage=9 ;;
        'CarPlay_:[ DipoService ] displayConnectionError() mConnectionErrorCnt:'*)
            _stage=12; _terminal=1; _sample=1 ;;
        'TccCarPlay:[CarPlayControl] Created controller ['*) _stage=14 ;;
        'TccCarPlay:[CarPlayControl] Controller ['*'] Activated Service ['*) _stage=15 ;;
        'TccCarPlay:[AirPlay] ### Control pair-setup HK failed: '*|'TccCarPlay:[AirPlay] ### Control pair-verify HK failed: '*) _stage=16 ;;
        'TccCarPlay:[HTTPServer] Accepted connection from '*) _stage=17; _sample=1 ;;
        'TccCarPlay:[AirPlay] Control pair-verify '*) _stage=18; _sample=1 ;;
        'iAP2:AC : Recv -> StopLocationInformation') _stage=19 ;;
        *) return 1 ;;
    esac
    _sec=$((10#${CLOCK:0:2} * 3600 + 10#${CLOCK:3:2} * 60 + 10#${CLOCK:6:2}))
    if [ "$_stage" -eq 1 ]; then
        CP_BOOT_SEQ=$((CP_BOOT_SEQ + 1)); CP_BOOT_START=$_sec; CP_BOOT_DATE=$DATE; CP_BOOT_PORT=0; CP_BOOT_SAMPLED=0; CP_BOOT_SEEN=0; CP_BOOT_TX=0
    else
        [ "$CP_BOOT_START" -ge 0 ] || return 1
        _elapsed=$((_sec - CP_BOOT_START))
        if [ "$DATE" != "$CP_BOOT_DATE" ]; then
            [ "$CP_BOOT_START" -ge 86370 ] && [ "$_sec" -le 30 ] && cp_next_date "$CP_BOOT_DATE" "$DATE" || return 1
            _elapsed=$((_elapsed + 86400))
        fi
        [ "$_elapsed" -ge 0 ] && [ "$_elapsed" -le 30 ] || return 1
    fi
    [ "$_stage" -ne 2 ] || CP_BOOT_PORT=$_port
    CP_BOOT_TCP=0 CP_BOOT_TABLES=0
    _bit=$((1 << _stage))
    CP_BOOT_SEEN=$((CP_BOOT_SEEN | _bit))
    if [ "$_sample" -eq 1 ] && [ "$CP_BOOT_PORT" -gt 0 ] && [ "$((CP_BOOT_SAMPLED & _bit))" -eq 0 ]; then
        cp_boot_sockets
        CP_BOOT_SAMPLED=$((CP_BOOT_SAMPLED | _bit))
    fi
    OUT="cpnet v=1 seq=$CP_BOOT_SEQ stage=$_stage port=$CP_BOOT_PORT tables=$CP_BOOT_TABLES tcp=$CP_BOOT_TCP"
    if [ "$_terminal" -ne 0 ]; then cp_boot_failure; CP_BOOT_START=-1; fi
    return 0
}
CP_LINK_GEN=0 CP_LINK_ACTIVE=0 CP_LINK_ORIGIN=-1 CP_LINK_LAST=0 CP_LINK_MIN= CP_LINK_ROWS=0 CP_LINK_FAULT=-
set -A CP_LINK_COUNT --
set -A CP_LINK_FIRST --
set -A CP_LINK_END --
cp_link_begin() {
    [ "$CP_LINK_GEN" -lt 999999 ] || CP_LINK_GEN=0
    CP_LINK_GEN=$((CP_LINK_GEN+1)) CP_LINK_ACTIVE=1 CP_LINK_LAST=0 CP_LINK_ORIGIN=-1
    set -A CP_LINK_COUNT --
    set -A CP_LINK_FIRST --
    set -A CP_LINK_END --
    live_up && CP_LINK_ORIGIN=$LIVE_UP
    ll_nav_millis "$STAMP"; CP_LINK_MS=$NAV_MS; CP_ROUTE_FIRST=0
    CP_LINK_MIN= CP_LINK_ROWS=0 LIVE_DIRTY=1
}
cp_link_sample() {
    local _ev=$1 _val=$2 _elapsed=-1 _minute=${STAMP:0:11} _count
    if live_up && [ "$CP_LINK_ORIGIN" -ge 0 ] && [ "$LIVE_UP" -ge "$CP_LINK_ORIGIN" ]; then
        _elapsed=$((LIVE_UP-CP_LINK_ORIGIN))
    fi
    _count=${CP_LINK_COUNT[_ev]:-0}
    [ "$_count" -ne 0 ] || CP_LINK_FIRST[_ev]=$_elapsed
    [ "$_count" -ge 999999 ] || _count=$((_count+1))
    CP_LINK_COUNT[_ev]=$_count CP_LINK_END[_ev]=$_elapsed CP_LINK_LAST=$_ev LIVE_DIRTY=1
    case "$_ev" in 1|4|5|6|9|10|11|12|13|15|16|17|18|19) CP_LINK_FAULT="$CP_LINK_GEN,$_ev,$_val,$_elapsed,$_count" ;; esac
    if [ "$CP_LINK_MIN" != "$_minute" ]; then CP_LINK_MIN=$_minute; CP_LINK_ROWS=0; fi
    if [ "$CP_LINK_ROWS" -ge 32 ] && [ "$_count" -gt 1 ]; then return 1; fi
    CP_LINK_ROWS=$((CP_LINK_ROWS+1))
    CP_LINK_LINE="cplink v=1 gen=$CP_LINK_GEN ev=$_ev value=$_val first=${CP_LINK_FIRST[_ev]} last=$_elapsed count=$_count"
}
cp_link_observe() {
    ll_cp_link_event "$TAG" "$MSG" || return 1
    if [ "$CP_LINK_ACTIVE" -eq 0 ]; then
        case "$TAG" in TccCarPlay|CarPlay_|CarPlayService) cp_link_begin ;; *) return 1 ;; esac
    fi
    cp_link_sample "$CPL_EVENT" "$CPL_VALUE"
}
cp_active_line() {
    case "$TAG:$MSG" in
        'CarPlay_:[ u ] onRouteGuidanceUpdate => mDistanceToNextManeuver '*)
            [ "$CP_LINK_ACTIVE" -eq 1 ] && [ "${CP_ROUTE_FIRST:-0}" -eq 0 ] || return 1
            local _meters=${MSG##* } _delta
            diag_int "$_meters" 1 999999 || return 1
            ll_nav_millis "$STAMP"; _delta=$((NAV_MS-CP_LINK_MS))
            [ "$_delta" -ge 0 ] || _delta=$((_delta+86400000))
            CP_ROUTE_FIRST=1
            OUT="cproute v=1 gen=$CP_LINK_GEN first_ms=$_delta"
            return 0 ;;
    esac
    cp_link_observe || return 1
    OUT=$CP_LINK_LINE
}
cp_native_line() {
    local _event
    case "$MSG" in
        '[ CarPlayService ] connectCarPlay() TccCarPlayNativeMethod_ConnectCarPlay() : '*) _event=1 ;;
        # Printed after a failed native connect, OK included: this is the value connectCarPlay() returns.
        '[ CarPlayService ] connectCarPlay() reregisterBonjourRecord : '*) _event=5 ;;
        # Only when not OK. A stopped native is expected to give NOT_IN_USE here.
        '[ CarPlayService ] TccCarPlayNativeMethod_ReregisterBonjourRecord() : '*) _event=6 ;;
        *) return 1 ;;
    esac
    case "${MSG##*' : '}" in
        OK) CP_RETURN=0 ;; ERROR) CP_RETURN=1 ;; ALREADY_IN_USE) CP_RETURN=2 ;; BUFFER_OVER_RUN) CP_RETURN=3 ;;
        BUFFER_UNDER_RUN) CP_RETURN=4 ;; CREATE_SCREEN_FAILED) CP_RETURN=5 ;; CREATE_THREAD_FAILED) CP_RETURN=6 ;;
        DEFINES_VERSION_MISMATCHED) CP_RETURN=7 ;; HEADER_VERSION_MISMATCHED) CP_RETURN=8 ;; INVALID_ARGUMENT) CP_RETURN=9 ;;
        INVALID_HANDLE) CP_RETURN=10 ;; INVALID_SESSION) CP_RETURN=11 ;; IS_NOT_STARTED) CP_RETURN=12 ;; IS_NOT_TCC) CP_RETURN=13 ;;
        NOT_ENOUGH_MEMORY) CP_RETURN=14 ;; NOT_FOUND) CP_RETURN=15 ;; NOT_IN_USE) CP_RETURN=16 ;; NOT_INITIALIZED) CP_RETURN=17 ;;
        NOT_READY) CP_RETURN=18 ;; NOT_SUPPORTED) CP_RETURN=19 ;; UNKNOWN_ERROR) CP_RETURN=20 ;;
        *) return 1 ;;
    esac
    system_emit 15 "$_event" "$CP_RETURN" 0 0
}
cp_system_line() {
    local _body _n _rest _a _b _c
    case "$MSG" in '[ CarPlayService ] '*) _body=${MSG#'[ CarPlayService ] '} ;; *) return 1 ;; esac
    case "$_body" in
        'onSessionCreated()') system_emit 2 1 0 0 0 ;;
        'onSessionInitialized()') system_emit 2 2 0 0 0 ;;
        'onSessionFailed()') CP_BOOT_START=-1; system_emit 2 3 0 0 0 ;;
        'onSessionStarted() : transportType('*')')
            _n=${_body#'onSessionStarted() : transportType('}; _n=${_n%')'}
            diag_int "$_n" 0 2 || return 1; CP_BOOT_START=-1; CP_BOOT_PREV_FAIL=0; system_emit 2 4 "$_n" 0 0 ;;
        'onSessionFinalized() : transportType('*')')
            _n=${_body#'onSessionFinalized() : transportType('}; _n=${_n%')'}
            diag_int "$_n" 0 2 || return 1; system_emit 2 5 "$_n" 0 0 ;;
        'onAudioInputDeviceOpen()') system_emit 2 6 1 0 0 ;;
        'onAudioInputDeviceClose()') system_emit 2 6 0 0 0 ;;
        'onAudioOutputDeviceOpen()') system_emit 2 7 1 0 0 ;;
        'onAudioOutputDeviceClose()') system_emit 2 7 0 0 0 ;;
        'onAudioStreamStart() : streamType('*') audioType('*') sampleRate('*')')
            _rest=${_body#'onAudioStreamStart() : streamType('}; _a=${_rest%%') audioType('*}; _rest=${_rest#*') audioType('}
            _b=${_rest%%') sampleRate('*}; _c=${_rest#*') sampleRate('}; _c=${_c%')'}
            case "$_a" in 100|101|102) ;; *) return 1 ;; esac
            diag_int "$_b" 0 5 || return 1
            case "$_c" in 8000|16000|24000|32000|44100|48000) ;; *) return 1 ;; esac
            [ "$_body" = "onAudioStreamStart() : streamType($_a) audioType($_b) sampleRate($_c)" ] || return 1
            system_emit 2 8 "$_a" "$_b" "$_c" ;;
        'onAudioStreamStop() : streamType('*')')
            _n=${_body#'onAudioStreamStop() : streamType('}; _n=${_n%')'}
            case "$_n" in 100|101|102) ;; *) return 1 ;; esac
            system_emit 2 9 "$_n" 0 0 ;;
        'receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_ATTACHED') system_emit 3 7 1 0 0 ;;
        'receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_DETACHED') system_emit 3 7 0 0 0 ;;
        'connectCarPlay()') system_emit 2 10 0 0 0 ;;
        'disconnectCarPlay()') system_emit 2 11 0 0 0 ;;
        'startCarPlay()') system_emit 2 12 0 0 0 ;;
        'stopCarPlay()') system_emit 2 13 0 0 0 ;;
        'onScreenStarted()') system_emit 2 14 1 0 0 ;;
        'onScreenStopped()') system_emit 2 14 0 0 0 ;;
        'onScreenTimeout()') system_emit 2 15 0 0 0 ;;
        *) return 1 ;;
    esac
}
volume_enum() {
    case "$1" in
        null) VOLUME_ENUM=0 ;; removed) VOLUME_ENUM=1 ;; unmounted) VOLUME_ENUM=2 ;;
        checking) VOLUME_ENUM=3 ;; nofs) VOLUME_ENUM=4 ;; mounted) VOLUME_ENUM=5 ;;
        mounted_ro) VOLUME_ENUM=6 ;; shared) VOLUME_ENUM=7 ;; unmountable) VOLUME_ENUM=8 ;;
        bad_removal) VOLUME_ENUM=9 ;; *) return 1 ;;
    esac
}
mount_system_line() {
    local _rest _path _states _old _new _a _b _slot
    case "$MSG" in 'volume state changed for '*' ('*' -> '*')') ;; *) return 1 ;; esac
    _rest=${MSG#'volume state changed for '}; _path=${_rest%%' ('*}
    case "$_path" in /storage/usb[012]|/mnt/media_rw/usb[012]) _slot=${_path#${_path%?}} ;; *) return 1 ;; esac
    _states=${_rest#*' ('}; _states=${_states%')'}; _old=${_states%%' -> '*}; _new=${_states#*' -> '}
    [ "$MSG" = "volume state changed for $_path ($_old -> $_new)" ] || return 1
    volume_enum "$_old" || return 1; _a=$VOLUME_ENUM
    volume_enum "$_new" || return 1; _b=$VOLUME_ENUM
    system_emit 3 8 "$_slot" "$_a" "$_b"
}
bt_system_line() {
    local _rest _device _state _a _b _event
    case "$MSG" in
        'Connection state '*': '*'->'*)
            _rest=${MSG#'Connection state '}; _device=${_rest%': '*}; _state=${_rest##*': '}; _event=1 ;;
        'A2DP Playing state : device: '*' State:'*'->'*)
            _rest=${MSG#'A2DP Playing state : device: '}; _device=${_rest%' State:'*}; _state=${_rest##*' State:'}; _event=2 ;;
        *) return 1 ;;
    esac
    case "$_device" in $MAC) ;; *) return 1 ;; esac
    _a=${_state%%'->'*}; _b=${_state#*'->'}
    [ "$_state" = "$_a->$_b" ] || return 1
    if [ "$_event" -eq 1 ]; then diag_int "$_a" 0 3 && diag_int "$_b" 0 3 || return 1
    else case "$_a:$_b" in 10:10|10:11|11:10|11:11) ;; *) return 1 ;; esac; fi
    system_emit 4 "$_event" "$_a" "$_b" 0
    bt_dev 4 "$_event"
}
btcm_bool() { case "$1" in true) BTCM_B=1 ;; false) BTCM_B=0 ;; *) return 1 ;; esac; }
btcm_system_line() {
    local _rest _n _p _r _t _s
    case "$MSG" in
        '<> preConditionCheckForConnectSpp = '*) btcm_bool "${MSG#'<> preConditionCheckForConnectSpp = '}" || return 1; system_emit 18 1 "$BTCM_B" 0 0 ;;
        '<> btcmGetCountConnectedDevices:: '*) _n=${MSG#'<> btcmGetCountConnectedDevices:: '}; diag_int "$_n" 0 2 || return 1; system_emit 18 2 "$_n" 0 0 ;;
        '<> btcmSppConnect :: device is '*'vendor id = '*)
            _n=${MSG##*'vendor id = '}; diag_int "$_n" 0 65535 || return 1
            if [ "$_n" -eq 76 ]; then system_emit 18 3 "$_n" 1 0; else system_emit 18 3 "$_n" 0 0; fi; bt_dev 18 3 ;;
        '<> btcmOnlyHfpDisconnect::: '*', '*) btcm_bool "${MSG##*', '}" || return 1; system_emit 18 4 "$BTCM_B" 0 0; bt_dev 18 4 ;;
        '<> btcmOnlyHfpConnect::: '*', '*) btcm_bool "${MSG##*', '}" || return 1; system_emit 18 5 "$BTCM_B" 0 0; bt_dev 18 5 ;;
        '<> sendHFPConnectRequestForSppOpen = '*) _n=${MSG#'<> sendHFPConnectRequestForSppOpen = '}; diag_int "$_n" 0 65535 || return 1; system_emit 18 6 "$_n" 0 0 ;;
        '<> btcmSetConnectedSppDev :: device is '*' status = '*) _n=${MSG##*' status = '}; diag_int "$_n" 0 65535 || return 1; system_emit 18 8 "$_n" 0 0; bt_dev 18 8 ;;
        '<> device will disconnect so spp also Close - '*) system_emit 18 9 0 0 0; bt_dev 18 9 ;;
        '<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - '*', N: '*', P:'*', R: '*|\
        '<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - '*', N: '*', P:'*', R: '*|\
        '<> handleBtcmReceivedEvent::: AVRCP-ACTION_CONNECTION_STATE_CHANGED - '*', N: '*', P:'*', R: '*)
            case "$MSG" in *' HFP-'*) _t=10 ;; *' A2DP-'*) _t=11 ;; *) _t=12 ;; esac
            _rest=${MSG##*', N: '}; _n=${_rest%%', P:'*}; _rest=${_rest#*', P:'}; _p=${_rest%%', R: '*}; _r=${_rest#*', R: '}
            diag_int "$_n" 0 3 && diag_int "$_p" 0 3 && diag_int "$_r" 0 255 || return 1
            system_emit 18 "$_t" "$_n" "$_p" "$_r"; bt_dev 18 "$_t" ;;
        '<> btcmSppDisconnect :: device is '*) system_emit 18 13 0 0 0; bt_dev 18 13 ;;
        '<BTCM> btcmSetupConnectivityConnectionStatus: Type = '*', reason = '*', Status = '*', Address = '*)
            _rest=${MSG#'<BTCM> btcmSetupConnectivityConnectionStatus: Type = '}; _t=${_rest%%', reason = '*}
            _rest=${_rest#*', reason = '}; _r=${_rest%%', Status = '*}; _rest=${_rest#*', Status = '}; _s=${_rest%%', Address = '*}
            diag_int "$_t" 0 255 && diag_int "$_r" 0 255 && btcm_bool "$_s" || return 1
            system_emit 18 14 "$_t" "$_r" "$BTCM_B"; bt_dev 18 14 ;;
        '<> btcmNotifyBusyStatus: '*) btcm_bool "${MSG#'<> btcmNotifyBusyStatus: '}" || return 1; system_emit 18 15 "$BTCM_B" 0 0 ;;
        '<> isAvailableService: false') system_emit 18 16 0 0 0 ;;
        '<> btcmSetHiddenMode: SCAN_MODE_NONE') system_emit 18 17 0 0 0 ;;
        '<> btcmSetConnectableMode: SCAN_MODE_CONNECTABLE') system_emit 18 17 1 0 0 ;;
        '<> btcmSetDiscoverableMode: SCAN_MODE_CONNECTABLE_DISCOVERABLE::: '*) system_emit 18 17 2 0 0 ;;
        "<> btcmSetConnectableMode: It's cannot by FACTORY RESET") system_emit 18 17 1 1 0 ;;
        "<> btcmSetConnectableMode: It's cannot by NOT ACCON") system_emit 18 17 1 2 0 ;;
        "<> btcmSetConnectableMode: It's cannot by VIVS") system_emit 18 17 1 3 0 ;;
        # Danpung F3, 18.20: the result of a BTCM disconnect; the device part (stock masks only part of it) is never read.
        '<> btcmDisconnect::: '*', '*) btcm_bool "${MSG##*', '}" || return 1; system_emit 18 20 "$BTCM_B" 0 0; bt_dev 18 20 ;;
        *) return 1 ;;
    esac
}
btcm_sm_type() {
    case "$1" in
        BTCMSM_TYPE_CON_INCOMING) BTCM_T=1 ;; BTCMSM_TYPE_CON_OUTGOING) BTCM_T=2 ;; BTCMSM_TYPE_CON_AUTO) BTCM_T=3 ;;
        BTCMSM_TYPE_CON_CALL_ONLY) BTCM_T=4 ;; BTCMSM_TYPE_CON_AUDIO_ONLY) BTCM_T=5 ;; BTCMSM_TYPE_CON_LINKLOSS) BTCM_T=6 ;;
        BTCMSM_TYPE_CON_CHECKING) BTCM_T=7 ;; BTCMSM_TYPE_UNKNOWN) BTCM_T=0 ;;
        *) return 1 ;;
    esac
}
btcm_sm_line() {
    local _p='<> isPossibleStartConnection: AUTO_CONNECTION_'
    case "$MSG" in
        "${_p}NOT_AVAILABLE_AND_HIDDEN -- 2 devices are connected") system_emit 18 18 3 1 0 ;;
        "${_p}NOT_AVAILABLE_AND_HIDDEN -- CarPlay is connected. There is one connected device.") system_emit 18 18 3 2 0 ;;
        "${_p}AVAILABLE -- CarPlay is connected. There is no connected device and there is BT Audio supported device") system_emit 18 18 1 3 0 ;;
        "${_p}AVAILABLE -- There is one connected device but there is available connection.") system_emit 18 18 1 4 0 ;;
        "${_p}AVAILABLE -- There is no connected device") system_emit 18 18 1 5 0 ;;
        "${_p}NOT_AVAILABLE_AND_CONNECTABLE -- There is one connected device but also no more available device") system_emit 18 18 2 6 0 ;;
        "${_p}NOT_AVAILABLE_AND_CONNECTABLE -- There is no connected device but also no more available device") system_emit 18 18 2 7 0 ;;
        '<BTCM> Bluetooth Connection is successed to ('*' from '*)
            btcm_sm_type "${MSG##*' from '}" || return 1; system_emit 18 19 "$BTCM_T" 1 0; bt_dev 18 19 ;;
        '<BTCM> Bluetooth Connection is failed to ('*' from '*)
            btcm_sm_type "${MSG##*' from '}" || return 1; system_emit 18 19 "$BTCM_T" 0 0; bt_dev 18 19 ;;
        *) return 1 ;;
    esac
}
focus_system_line() {
    case "$MSG" in
        'AudioFocus  requestAudioFocus() from '*) system_emit 5 1 0 0 0 ;;
        'AudioFocus  abandonAudioFocus() from '*) system_emit 5 2 0 0 0 ;;
        'AudioFocus DOA client for requestAudioFocus(), aborting.') system_emit 5 3 0 0 0 ;;
        *) return 1 ;;
    esac
}
aa_pp_line() {
    case "$MSG" in
        'WirelessExplorer : [AA >> PP] Wireless ==> Connecting, name: '*) system_emit 3 7 2 1 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> Start Info, name: '*) system_emit 3 7 2 2 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> Add Info, name: '*) system_emit 3 7 2 3 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> Update Info, name: '*) system_emit 3 7 2 4 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> Connected Info, name: '*) system_emit 3 7 2 5 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> Connect Status re-update, name: '*) system_emit 3 7 2 6 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> NOT Support Info, name: '*) system_emit 3 7 2 7 0 ;;
        'WirelessExplorer : [AA >> PP] Wireless ==> RFCOMM Disconnect Info, name: '*) system_emit 3 7 2 8 0 ;;
        'GalReceiverService : [AA >> PP] Wireless ==> Disconnected Send, name: '*) system_emit 3 7 2 9 0 ;;
        'GalReceiverService : [AA >> PP] USB ==> Connecting Send, name: '*) system_emit 3 7 1 1 0 ;;
        'GalReceiverService : [AA >> PP] USB ==> Connected Send, name: '*) system_emit 3 7 1 5 0 ;;
        'GalReceiverService : [AA >> PP] USB ==> Disconnected Send, name: '*) system_emit 3 7 1 9 0 ;;
        *) return 1 ;;
    esac
}
pp_bool() { case "$1" in true) PP_BOOL=1 ;; false) PP_BOOL=0 ;; *) return 1 ;; esac; }
pp_system_line() {
    local _body _rest _a _b _c _cls
    case "$MSG" in '[ '*' ] '*) ;; *) return 1 ;; esac
    _body=${MSG#'[ '}; _body=${_body%%' ] '*}
    case "$_body" in ''|*[!A-Za-z0-9_]*) return 1 ;; esac
    _cls=$_body
    _body=${MSG#*' ] '}
    case "$_body" in
        'isCarPlayConnected is true') system_emit 6 1 1 0 0 ;;
        'isAndroidAutoConnected is true') system_emit 6 1 2 0 0 ;;
        'isMirrorLinkConnected is true') system_emit 6 1 4 0 0 ;;
        'isCarLifeConnected is true') system_emit 6 1 8 0 0 ;;
        'connectivityConnectPPHandler isConnectivityActivated return true') system_emit 6 2 0 0 0 ;;
        'connectivityConnectAnotherDevice()') system_emit 6 3 0 0 0 ;;
        'sendDisconnectPPFromBT()') system_emit 6 4 0 0 0 ;;
        'sendDisconnectPPFromBT() btAddress, deviceSerial is Null') system_emit 6 4 1 0 0 ;;
        'sendConnectPPFromBT()') system_emit 6 5 0 0 0 ;;
        'sendConnectPPFromBT() btAddress, deviceSerial is Null') system_emit 6 5 1 0 0 ;;
        'HANDLER_PHONEPROJECTION_CONNECT') system_emit 6 6 0 0 0 ;;
        'HANDLER_PHONEPROJECTION_DISCONNECT') system_emit 6 7 0 0 0 ;;
        'HANDLER_CONNECTION_TIMEOUT') system_emit 6 21 0 0 0 ;;
        'connectivityDisconnectPPHandler mPPType['*'], trans['*']')
            _rest=${_body#'connectivityDisconnectPPHandler mPPType['}; _a=${_rest%%'], trans['*}; _b=${_rest#*'], trans['}; _b=${_b%']'}
            ranged "$_a" -1 255 && ranged "$_b" -1 255 || return 1
            system_emit 6 8 "$_a" "$_b" 0 ;;
        'disconnectPP ppType = '*', transferType = '*)
            _rest=${_body#'disconnectPP ppType = '}; _a=${_rest%%', transferType = '*}; _b=${_rest#*', transferType = '}
            ranged "$_a" -1 255 && ranged "$_b" -1 255 || return 1
            system_emit 6 9 "$_a" "$_b" 0 ;;
        '[IMP.] [PP -> AA] connectPP ppType = '*|'[IMP.] [PP -> CP] connectPP ppType = '*)
            case "$_body" in *'-> AA'*) _a=2 ;; *) _a=1 ;; esac
            _rest=${_body#*'ppType = '}; _b=${_rest%%[!0-9-]*}
            ranged "$_b" -1 255 || return 1
            system_emit 6 10 "$_a" "$_b" 0 ;;
        'connectivityConnectPPHandler Not Ready TRANSFER_UNKNOWN') system_emit 6 11 0 0 0 ;;
        'connectivityConnectPPHandler Not Ready mTransferType['*']')
            _a=${_body#'connectivityConnectPPHandler Not Ready mTransferType['}; _a=${_a%']'}
            ranged "$_a" -1 255 || return 1
            system_emit 6 11 1 "$_a" 0 ;;
        'setDisconnectReason : '*)
            _a=${_body#'setDisconnectReason : '}
            ranged "$_a" -1 65535 || return 1
            system_emit 6 12 "$_a" 0 0 ;;
        'sendMessageToHandler what = '*' result:'*)
            _rest=${_body#'sendMessageToHandler what = '}; _a=${_rest%%' result:'*}; pp_bool "${_rest#*' result:'}" || return 1
            ranged "$_a" -1 255 || return 1
            system_emit 6 13 "$_a" "$PP_BOOL" 0 ;;
        'removeMessageFromHandler what = '*)
            _a=${_body#'removeMessageFromHandler what = '}
            ranged "$_a" -1 255 || return 1
            system_emit 6 14 "$_a" 0 0 ;;
        'requestWLDeviceConnectStatusUpdate ['*'], connectStatus ('*'), transferType = '*)
            _rest=${_body##*'], connectStatus ('}; _a=${_rest%%'), transferType = '*}; _b=${_rest#*'), transferType = '}
            ranged "$_a" -1 15 && ranged "$_b" -1 255 || return 1
            system_emit 6 15 "$_a" "$_b" 0 ;;
        'sendTimeOutTimer ppType['*']')
            _a=${_body#'sendTimeOutTimer ppType['}; _a=${_a%']'}
            ranged "$_a" -1 255 || return 1
            system_emit 6 16 "$_a" 0 0 ;;
        'updateDeviceWPPDeviceStatusInfo nConnect ['*']')
            _a=${_body#'updateDeviceWPPDeviceStatusInfo nConnect ['}; _a=${_a%']'}
            ranged "$_a" -1 255 || return 1
            system_emit 6 17 "$_a" 0 0 ;;
        'onBTCMBusyStatusChanged isBusy = '*)
            pp_bool "${_body#'onBTCMBusyStatusChanged isBusy = '}" || return 1
            system_emit 6 18 "$PP_BOOL" 0 0 ;;
        'requestWLDeviceConnectStatusUpdate WirelessPPUtils.getDeletingStatus() = '*)
            _a=${_body#*'getDeletingStatus() = '}
            ranged "$_a" -1 255 || return 1
            system_emit 6 19 "$_a" 0 0 ;;
        'onReceive() - com.telechips.android.iap2.start') system_emit 6 20 1 0 0 ;;
        'onReceive() - com.telechips.android.iap2.finish') system_emit 6 20 2 0 0 ;;
        'onReceive() - com.telechips.android.gpm.start') system_emit 6 20 3 0 0 ;;
        'onReceive() - com.telechips.android.gpm.finish') system_emit 6 20 4 0 0 ;;
        'onReceive() - com.daudio.app.dipo.start') system_emit 6 20 5 0 0 ;;
        'onReceive() - com.daudio.app.dipo.finish') system_emit 6 20 6 0 0 ;;
        'connectivitySppConnect') system_emit 6 22 0 0 0 ;;
        'connectivitySppConnect userType['*'], autoConnection['*']')
            _rest=${_body#'connectivitySppConnect userType['}; _a=${_rest%%'], autoConnection['*}; _b=${_rest#*'], autoConnection['}; _b=${_b%']'}
            ranged "$_a" -1 255 && ranged "$_b" -1 255 || return 1
            system_emit 6 23 "$_a" "$_b" 0 ;;
        'checkConnectionDevice same device isReady['*'], transferType['*']')
            _rest=${_body#'checkConnectionDevice same device isReady['}; _a=${_rest%%'], transferType['*}; _b=${_rest#*'], transferType['}; _b=${_b%']'}
            ranged "$_a" -1 255 && ranged "$_b" -1 255 || return 1
            system_emit 6 24 "$_a" "$_b" 0 ;;
        'checkConnectionDevice mStatus == null') system_emit 6 25 0 0 0 ;;
        'checkConnectionDevice same device ppType['*'], isInitPopup['*']')
            _rest=${_body#'checkConnectionDevice same device ppType['}; _a=${_rest%%'], isInitPopup['*}; _b=${_rest#*'], isInitPopup['}; _b=${_b%']'}
            ranged "$_a" -1 255 || return 1
            pp_bool "$_b" || return 1
            system_emit 6 26 "$_a" "$PP_BOOL" 0 ;;
        'showWirelessConnectingPopup') system_emit 6 27 0 0 0 ;;
        'canShowWirelessPopup ret = '*)
            pp_bool "${_body#'canShowWirelessPopup ret = '}" || return 1
            system_emit 6 28 "$PP_BOOL" 0 0 ;;
        'connectivityConnectionTimeout() ppType['*'], tryCount['*'], timeoutReason['*']')
            _rest=${_body#'connectivityConnectionTimeout() ppType['}; _a=${_rest%%'], tryCount['*}; _rest=${_rest#*'], tryCount['}
            _b=${_rest%%'], timeoutReason['*}; _rest=${_rest#*'], timeoutReason['}; _rest=${_rest%']'}
            ranged "$_a" -1 255 && ranged "$_b" -1 255 && ranged "$_rest" -1 255 || return 1
            system_emit 6 29 "$_a" "$_b" "$_rest" ;;
        'connectivityCloseConnectionTimeoutDialog()') system_emit 6 30 0 0 0 ;;
        'isSppConnected() ret = '*)
            pp_bool "${_body#'isSppConnected() ret = '}" || return 1
            system_emit 6 31 "$PP_BOOL" 0 0 ;;
        'onSppConnect() ret = '*)
            pp_bool "${_body#'onSppConnect() ret = '}" || return 1
            system_emit 6 32 1 "$PP_BOOL" 0 ;;
        'onSppDisconnect() ret = '*)
            pp_bool "${_body#'onSppDisconnect() ret = '}" || return 1
            system_emit 6 32 0 "$PP_BOOL" 0 ;;
        'onAllKeyForService() CUSTOM PTT Key mKeyLongCheck = '*)
            pp_bool "${_body#'onAllKeyForService() CUSTOM PTT Key mKeyLongCheck = '}" || return 1
            system_emit 6 33 "$PP_BOOL" 0 0 ;;
        '<======= showAlertDialog Start =======> isPopupType = '*)
            _a=${_body#'<======= showAlertDialog Start =======> isPopupType = '}
            ranged "$_a" -1 255 || return 1
            system_emit 6 34 "$_a" 0 0 ;;
        'onClick mTextView.getText().toString() = '*) system_emit 6 35 0 0 0 ;;
        'broadcast action = com.daudio.app.PhoneProjection.Wireless.SEND_CONNECTION_PHONEPROJECTION') system_emit 6 36 1 0 0 ;;
        'broadcast action = com.android.app.PhoneProjection.CP_FIRST_CONNECTED') system_emit 6 36 2 0 0 ;;
        'broadcast action = com.daudio.app.PhoneProjection.Wireless.connection_timeout') system_emit 6 36 3 0 0 ;;
        'broadcast action = android.bluetooth.device.action.START_SPP_CONNECT_FOR_CONNECTIVITY') system_emit 6 36 4 0 0 ;;
        # Danpung F3. The popup closing (a = 1 the wireless device popup of key 279, 2 the wired AlertDialogActivity: both
        # print this text); 6.38 (ActivityManager START) is in activity_line. The PP settings device screen's connect path,
        # which bypasses g() (CONNECTION_DESIGN 3.1): numbers and true/false only.
        'onPause() finish Activity')
            case "$_cls" in WirelessAlertDialogActivity) _a=1 ;; AlertDialogActivity) _a=2 ;; *) return 1 ;; esac
            system_emit 6 37 "$_a" 0 0 ;;
        'sendConnectPP mType = '*)
            _a=${_body#'sendConnectPP mType = '}
            ranged "$_a" -1 255 || return 1
            system_emit 6 39 "$_a" 0 0 ;;
        'sendConnectPP Not Ready transferType = '*)
            _a=${_body#'sendConnectPP Not Ready transferType = '}
            ranged "$_a" -1 255 || return 1
            system_emit 6 40 "$_a" 0 0 ;;
        'sendConnectPP not ready isExsistBTDevice() = '*)
            pp_bool "${_body#'sendConnectPP not ready isExsistBTDevice() = '}" || return 1
            system_emit 6 41 "$PP_BOOL" 0 0 ;;
        'requestWLDeviceReadyStatusUpdate ['*'], Ready ('*')')
            _a=${_body##*'], Ready ('}; _a=${_a%')'}
            ranged "$_a" -1 255 || return 1
            system_emit 6 42 "$_a" 0 0 ;;
        'connectivityConnectPP ppType['*'], Init['*'], Auto['*'], OnOff['*']')
            _rest=${_body#'connectivityConnectPP ppType['}; _a=${_rest%%'], Init['*}; _rest=${_rest#*'], Init['}
            _b=${_rest%%'], Auto['*}; _rest=${_rest#*'], Auto['}; _c=${_rest%%'], OnOff['*}; _rest=${_rest#*'], OnOff['}; _rest=${_rest%']'}
            ranged "$_a" -1 255 || return 1
            pp_bool "$_b" || return 1; _b=$PP_BOOL
            pp_bool "$_c" || return 1; _c=$PP_BOOL
            pp_bool "$_rest" || return 1
            system_emit 6 43 "$_a" "$_b" "$((_c + 2 * PP_BOOL))" ;;
        *) return 1 ;;
    esac
}
aa_gpm_line() {
    local _body _rest _a _b _c
    case "$MSG" in
        'GalReceiverService : '*)
            _body=${MSG#'GalReceiverService : '}
            case "$_body" in
                '[PP >> AA] received USB AA connectPP') system_emit 12 1 1 0 0 ;;
                '[PP >> AA] received wireless AA connectPP') system_emit 12 1 2 0 0 ;;
                '[PP >> AA] USB connectPP received, but Already Other Session StartWaiting!') system_emit 12 2 1 1 0 ;;
                '[PP >> AA] Wireless connectPP received, but Already Other Session StartWaiting!') system_emit 12 2 2 1 0 ;;
                '[PP >> AA] connectPP, But Cleaning up the AA wireless connection session, wait 5s...') system_emit 12 2 1 2 0 ;;
                '[PP >> AA] connectPP, But Cleaning up the previous AA wireless connection session, wait 5s...') system_emit 12 2 2 2 0 ;;
                '[PP >> AA] USB connectPP received, but serialNum is null or Empty!') system_emit 12 2 1 3 0 ;;
                '[PP >> AA] Wireelss connectPP received, but address is null or Empty!') system_emit 12 2 2 3 0 ;;
                'Not AA Re-connect!, Please unplug and replug USB!') system_emit 12 2 1 4 0 ;;
                '[PP >> AA] ==> disconnenctPP, connectType: '*)
                    _a=${_body#'[PP >> AA] ==> disconnenctPP, connectType: '}
                    ranged "$_a" -1 255 || return 1
                    system_emit 12 3 "$_a" 0 0 ;;
                '==> isStartConnection, mode: '*)
                    _a=${_body#'==> isStartConnection, mode: '}
                    ranged "$_a" -1 255 || return 1
                    system_emit 12 4 "$_a" 0 0 ;;
                'current AA start available') system_emit 12 5 1 0 0 ;;
                'Already AA Connected, not start connect!') system_emit 12 5 2 0 0 ;;
                'Already AA connecting, not start connect!') system_emit 12 5 3 0 0 ;;
                'Current AA Wireless Connected, but AA Wired Connection ready Swithcing Projection!!') system_emit 12 5 4 0 0 ;;
                '==> onDisconnected retry='*' errno='*' session='*)
                    _rest=${_body#'==> onDisconnected retry='}; _a=${_rest%%' errno='*}; _rest=${_rest#*' errno='}
                    _b=${_rest%%' session='*}; _c=${_rest#*' session='}
                    pp_bool "$_a" || return 1
                    ranged "$_b" -2147483647 2147483647 || return 1
                    case "$_c" in USB) _c=1 ;; Wireless) _c=2 ;; *) return 1 ;; esac
                    [ "$_c" != 2 ] || { AABT_N=0; AABT_START=-1; }
                    system_emit 12 6 "$PP_BOOL" "$_b" "$_c" ;;
                *) return 1 ;;
            esac ;;
        'GalConnectionSession : USB << setGpmStatus: '*|'GalConnectionSession : Wireless << setGpmStatus: '*)
            _a=${MSG#'GalConnectionSession : '}; _a=${_a%%' << '*}
            _b=${MSG#*'<< setGpmStatus: '}
            ranged "$_b" 0 6 || return 1
            case "$_a" in USB) _a=1 ;; *) _a=2 ;; esac
            if [ "$_a$_b" = 26 ] && [ "$AABT_START" -lt 0 ] && aabt_clock; then AABT_START=$AABT_NOW; fi
            system_emit 12 7 "$_a" "$_b" 0 ;;
        'GalConnectionManager : <<< setGpmStartMode: '*)
            _a=${MSG#'GalConnectionManager : <<< setGpmStartMode: '}
            ranged "$_a" 0 2 || return 1
            system_emit 12 8 "$_a" 0 0 ;;
        'GalConnectionManager : current Already AA Starting mode: '*', request startMode: '*)
            _rest=${MSG#'GalConnectionManager : current Already AA Starting mode: '}
            _a=${_rest%%', request startMode: '*}; _b=${_rest#*', request startMode: '}
            ranged "$_a" 0 2 && ranged "$_b" -1 255 || return 1
            system_emit 12 9 "$_a" "$_b" 0 ;;
        *) return 1 ;;
    esac
}
aabt_clock() {
    local _h _m _s _f
    _h=${CLOCK%%:*}; _f=${CLOCK#*:}; _m=${_f%%:*}; _s=${_f#*:}; _f=${_s#*.}; _s=${_s%%.*}
    case "$_h$_m$_s$_f" in ''|*[!0-9]*) return 1 ;; esac
    AABT_NOW=$(( (10#$_h * 3600 + 10#$_m * 60 + 10#$_s) * 1000 + 10#$_f ))
}
aa_link_line() {
    local _a _b
    case "$MSG" in
        'GalReceiver : pingTimeOutCallback') system_emit 13 1 0 0 0 ;;
        # The stock message goes on past a newline, so logcat gives its tail its own line, which stays rejected.
        'GalReceiver : AA ping timed out!! ['*']ms has been passed.')
            _a=${MSG#'GalReceiver : AA ping timed out!! ['}; _a=${_a%']ms has been passed.'}
            ranged "$_a" 0 2147483647 || return 1
            system_emit 13 2 "$_a" 0 0 ;;
        'GalConnectionSession : USB << AA Ping TimeOut!!') system_emit 13 3 1 0 0 ;;
        'GalConnectionSession : Wireless << AA Ping TimeOut!!') system_emit 13 3 2 0 0 ;;
        'GalReceiverService : ==> pingTimeOut, session=USB') system_emit 13 4 1 0 0 ;;
        'GalReceiverService : ==> pingTimeOut, session=Wireless') system_emit 13 4 2 0 0 ;;
        'WifiTransport : onDisconnectedCallback call onDisconnected') system_emit 13 5 0 0 0 ;;
        'GalReceiverService : MSG_REQ_BYEBYE') system_emit 13 6 0 0 0 ;;
        'GalReceiver : ByeByeResponse from phone') system_emit 13 7 0 0 0 ;;
        'GalReceiver : ByeByeRequest from phone, reason:'*)
            _a=${MSG#'GalReceiver : ByeByeRequest from phone, reason:'}
            ranged "$_a" -1 65535 || return 1
            system_emit 13 8 "$_a" 0 0 ;;
        'WirelessExplorer : isEnableWirelessConnect(), isReadyWirelessConnect ==> Not Ready!') system_emit 13 9 0 0 0 ;;
        # The address between the two fixed parts is not looked at.
        'GalReceiverService : Request Device Address('*') is not Ready Device!') system_emit 13 10 0 0 0 ;;
        'a : btcmSetupConnectivityConnectionStatus connectionStatus = '*', reason = '*)
            _a=${MSG#'a : btcmSetupConnectivityConnectionStatus connectionStatus = '}; _b=${_a#*', reason = '}; _a=${_a%%,*}
            pp_bool "$_a" || return 1
            ranged "$_b" -1 65535 || return 1
            if [ "$PP_BOOL" = 0 ]; then
                AABT_N=0; AABT_START=-1
                system_emit 14 1 0 "$_b" 0
                return 0
            fi
            AABT_N=$((AABT_N + 1)); _a=-1
            if [ "$AABT_START" -ge 0 ] && aabt_clock; then
                _a=$((AABT_NOW - AABT_START))
                [ "$_a" -ge 0 ] || _a=$((_a + 86400000))
            fi
            system_emit 14 1 1 "$_b" "$AABT_N"
            OUT="$OUT ms=$_a" ;;
        'a : isReadyForPairing = true') system_emit 14 2 1 0 0 ;;
        'a : isReadyForPairing = false :: Emergency or Valet mode') system_emit 14 2 0 1 0 ;;
        'a : isReadyForPairing = false :: MicomPower') system_emit 14 2 0 2 0 ;;
        'a : isReadyForPairing = false :: BTCM') system_emit 14 2 0 3 0 ;;
        'a : isReadyForPairing = false :: Call') system_emit 14 2 0 4 0 ;;
        'a : btcmPhoneProjectionConnectionCompleted') system_emit 14 3 0 0 0 ;;
        'a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_CONNECTED') system_emit 14 4 1 0 0 ;;
        'a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_DISCONNECTED') system_emit 14 4 0 0 0 ;;
        'a : ACTION_BTCM_HFP_STATE_CHANGED :: DISCONNECTED') system_emit 14 5 0 0 0 ;;
        'a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTING') system_emit 14 5 1 0 0 ;;
        'a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTED') system_emit 14 5 2 0 0 ;;
        'BluetoothEndpoint : ==> onPairingRequest') system_emit 14 7 0 0 0 ;;
        'a : pairingRequest') system_emit 14 8 0 0 0 ;;
        'a : ACTION_BTCM_CONNECTIVITY_POSSIBLE') system_emit 14 9 0 0 0 ;;
        'a : A second has been passed from paringRequest. Send Request Delayed Pairing') system_emit 14 10 0 0 0 ;;
        'GalReceiverService : Received ACTION_WIRELESS_SPP_CONNECT_TIMEOUT, address = '*) system_emit 14 11 0 0 0 ;;
        'GalReceiverService : MSG_SPP_CONNECT_TIMEOUT ==> address: '*', count: '*)
            _a=${MSG##*', count: '}
            ranged "$_a" -1 65535 || return 1
            system_emit 14 12 "$_a" 0 0 ;;
        'WirelessExplorer : ==> startRfcommNego, Wireless Session init try') system_emit 14 13 0 0 0 ;;
        'a : ==> Spp Connection TimeOut occur, but success re-connect!, clear SPP TimeOut!') system_emit 14 14 0 0 0 ;;
        # The device name stands in the middle: only what follows the last " status: " is read, and it must be one number.
        'a : onBTCMSppStatusChanged, device: '*' status: '*)
            _a=${MSG##*' status: '}
            ranged "$_a" -1 65535 || return 1
            system_emit 14 6 "$_a" 0 0 ;;
        *) return 1 ;;
    esac
}
aa_session_line() {
    local _cls _body _a
    case "$MSG" in *' : '*) ;; *) return 1 ;; esac
    _cls=${MSG%%' : '*}; _body=${MSG#*' : '}
    case "$_cls" in ''|*[!A-Za-z0-9_]*) return 1 ;; esac
    case "$_body" in
        # The USB start is 3.5 already (aa_system_line).
        'connectWirelessSession ==> START WIRELESS SESSION') system_emit 12 10 2 0 0 ;;
        'USB ==> initSession') system_emit 12 11 1 0 0 ;;
        'Wireless ==> initSession') system_emit 12 11 2 0 0 ;;
        '==> initConnectSession') system_emit 12 12 0 0 0 ;;
        'USB ==> init') system_emit 12 13 1 0 0 ;;
        'Wireless ==> init') system_emit 12 13 2 0 0 ;;
        "WirelessSession isn't initialized") system_emit 12 14 0 0 0 ;;
        '==> rfcommDisconnect, Start Wireless Session and Attached, but rfcommDisconnect') system_emit 12 15 0 0 0 ;;
        # The RFCOMM negotiation start is 14.13 already (aa_link_line).
        'canStartConnection = '*)
            pp_bool "${_body#'canStartConnection = '}" || return 1
            system_emit 12 16 "$PP_BOOL" 0 0 ;;
        'MSG_WIFI_TRANSPORT_INIT') system_emit 12 17 0 0 0 ;;
        'MSG_WIFI_TRANSPORT_INIT retu = '*)
            _a=${_body#'MSG_WIFI_TRANSPORT_INIT retu = '}
            ranged "$_a" -2147483647 2147483647 || return 1
            system_emit 12 17 1 "$_a" 0 ;;
        'received "com.hkmc.intent.action.GPM_CUSTOM_SHORTCUT", but already AA screen is foreground.') system_emit 12 18 0 0 0 ;;
        *) return 1 ;;
    esac
}
iap2_shape() {
    [ "$AUDIO_DROP" -eq 0 ] || return 1
    case ${#MSG} in
        ?|[12]?|3[01]) IAP2_LEN0=$((IAP2_LEN0 + 1)) ;;
        3[2-9]|[45]?|6[0-3]) IAP2_LEN1=$((IAP2_LEN1 + 1)) ;;
        6[4-9]|[789]?|1[01]?|12[0-7]) IAP2_LEN2=$((IAP2_LEN2 + 1)) ;;
        *) IAP2_LEN3=$((IAP2_LEN3 + 1)) ;;
    esac
    case "$MSG" in
        'iAP2ControlSessionHandleMsg'*) IAP2_CLASS1=$((IAP2_CLASS1 + 1)) ;;
        'iAP2Control'*) IAP2_CLASS2=$((IAP2_CLASS2 + 1)) ;;
        'information reject'*|'In identification'*) IAP2_CLASS3=$((IAP2_CLASS3 + 1)) ;;
        *) IAP2_CLASS4=$((IAP2_CLASS4 + 1)) ;;
    esac
    return 1
}
iap2_hex() {
    case "$1" in ''|*[!0-9a-f]*|0?*|?????*) return 1 ;; esac
    IAP2_N=$((16#$1))
}
iap2_native_line() {
    local _a _b _now
    while :; do
        case "$MSG" in
            *' ') MSG=${MSG%?} ;;
            *) break ;;
        esac
    done
    case "$MSG" in
        'iAP2ControlSessionHandleMsg msgType=0x'*)
            iap2_hex "${MSG#'iAP2ControlSessionHandleMsg msgType=0x'}" || return 1
            if [ "$IAP2_N" -eq 20996 ]; then IAP2_5204=$((IAP2_5204 + 1)); _b=$IAP2_5204; else IAP2_OTHER=$((IAP2_OTHER + 1)); _b=$IAP2_OTHER; fi
            _now="$DATE ${CLOCK%.*}"
            if [ "$IAP2_AT" != "$_now" ]; then IAP2_AT=$_now; IAP2_SEC=0; fi
            IAP2_SEC=$((IAP2_SEC + 1))
            if [ "$IAP2_SEC" -gt 20 ]; then IAP2_SUPPRESSED=$((IAP2_SUPPRESSED + 1)); AUDIO_DROP=1; return 1; fi
            system_emit 17 1 "$IAP2_N" "$_b" 0 ;;
        'In identification, Cmd [0x'*'] is rejected by iOS')
            _a=${MSG#'In identification, Cmd [0x'}; _a=${_a%'] is rejected by iOS'}
            iap2_hex "$_a" || return 1
            system_emit 17 2 "$IAP2_N" 0 0 ;;
        'information reject paramId '*' msgCnt '*)
            _a=${MSG#'information reject paramId '}; _b=${_a#*' msgCnt '}; _a=${_a%%' msgCnt '*}
            diag_int "$_a" 0 65535 && diag_int "$_b" 0 65535 || return 1
            system_emit 17 3 "$_a" "$_b" 0 ;;
        # Before 17.4: this form starts with the same words.
        'information reject param '*'['*']')
            _a=${MSG#'information reject param '}; _b=${_a#*'['}; _b=${_b%']'}; _a=${_a%%'['*}
            diag_int "$_a" 0 65535 && diag_int "$_b" 0 65535 || return 1
            system_emit 17 5 "$_a" "$_b" 0 ;;
        'information reject param '*)
            _a=${MSG#'information reject param '}
            diag_int "$_a" 0 65535 || return 1
            system_emit 17 4 "$_a" 0 0 ;;
        'iAP2ControlIden_Reject('*') payloadLen ='*' itemCnt '*)
            _a=${MSG#'iAP2ControlIden_Reject('}; _a=${_a%%')'*}
            diag_int "$_a" 0 99999 || return 1
            _a=${MSG#*') payloadLen ='}; _b=${_a#*' itemCnt '}; _a=${_a%%' itemCnt '*}
            diag_int "$_a" 0 65535 && diag_int "$_b" 0 65535 || return 1
            system_emit 17 6 "$_a" "$_b" 0 ;;
        *) return 1 ;;
    esac
}
DIPO_ACTIVE=- DIPO_WIRELESS=-
AABT_N=0 AABT_START=-1 AABT_NOW=0
IAP2_CR=$(print -n '\r')
dipo_system_line() {
    case "$MSG" in
        'isDiPOActivated :'*)
            pp_bool "${MSG#'isDiPOActivated :'}" || return 1
            [ "$PP_BOOL" != "$DIPO_ACTIVE" ] || return 1
            DIPO_ACTIVE=$PP_BOOL
            system_emit 7 1 "$PP_BOOL" 0 0 ;;
        'isDiPOWireless :'*)
            pp_bool "${MSG#'isDiPOWireless :'}" || return 1
            [ "$PP_BOOL" != "$DIPO_WIRELESS" ] || return 1
            DIPO_WIRELESS=$PP_BOOL
            system_emit 7 2 "$PP_BOOL" 0 0 ;;
        *) return 1 ;;
    esac
}

set -A AUDIO_CAP_AT -- none none none none
set -A AUDIO_CAP_N -- 0 0 0 0
audio_drop() { AUDIO_DROP=1; AUDIO_SUPPRESSED=$((AUDIO_SUPPRESSED + 1)); return 1; }
audio_pass() {
    # $1 none, sec (one a second), ten (one in 10 s), change (when the value differs), repeat (a repeat of the
    # same value once a second, a change always). $2 slot, $3 value. At most 20 lines a second per stock tag.
    local _now="$DATE ${CLOCK%.*}" _t=0 _s
    case "$TAG" in MicomAudioManager) _t=1 ;; CarPlay_) _t=2 ;; GalReceiver) _t=3 ;; esac
    if [ "${AUDIO_CAP_AT[_t]}" != "$_now" ]; then AUDIO_CAP_AT[_t]=$_now; AUDIO_CAP_N[_t]=0; fi
    [ "${AUDIO_CAP_N[_t]}" -lt 20 ] || { audio_drop; return 1; }
    case "$1" in
        sec)
            [ "${AUDIO_AT[$2]}" != "$_now" ] || { audio_drop; return 1; }
            AUDIO_AT[$2]=$_now ;;
        ten)
            # Time of day. A jump back or midnight only lets one line through early.
            _s=$((10#${CLOCK:0:2} * 3600 + 10#${CLOCK:3:2} * 60 + 10#${CLOCK:6:2}))
            if [ "$_s" -ge "$AUDIO_TEN" ] && [ "$((_s - AUDIO_TEN))" -lt 10 ]; then audio_drop; return 1; fi
            AUDIO_TEN=$_s ;;
        change)
            [ "${AUDIO_VAL[$2]}" != "$3" ] || { audio_drop; return 1; }
            AUDIO_VAL[$2]=$3 ;;
        repeat)
            if [ "${AUDIO_VAL[$2]}" = "$3" ] && [ "${AUDIO_AT[$2]}" = "$_now" ]; then audio_drop; return 1; fi
            AUDIO_VAL[$2]=$3; AUDIO_AT[$2]=$_now ;;
    esac
    AUDIO_CAP_N[_t]=$((AUDIO_CAP_N[_t] + 1))
}
# Stock prints NAME(n) from the number, so a pair that the table would not print is not a stock line.
named_value() {
    # $1 NAME(n), $2 highest n. Sets NAMED_N.
    NAMED_N=${1##*\(}; NAMED_N=${NAMED_N%\)}
    diag_int "$NAMED_N" 0 "$2"
}
focus_request() {
    local _name=UNKNOWN
    case "$1" in
        *'('*)
            named_value "$1" 8 || return 1
            case "$NAMED_N" in 1) _name=GAIN ;; 2) _name=GAIN_TRANSIENT ;; 3) _name=GAIN_TRANSIENT_MAY_DUCK ;; 4) _name=RELEASE ;; esac
            [ "$1" = "$_name($NAMED_N)" ] ;;
        *) NAMED_N=$1; diag_int "$1" 0 8 ;;
    esac
}
focus_state() {
    local _name=UNKNOWN
    case "$1" in
        *'('*)
            named_value "$1" 8 || return 1
            case "$NAMED_N" in
                1) _name=GAIN ;; 2) _name=GAIN_TRANSIENT ;; 3) _name=LOSS ;; 4) _name=LOSS_TRANSIENT_CAN_DUCK ;; 5) _name=LOSS_TRANSIENT ;;
                6) _name=GAIN_MEDIA_ONLY ;; 7) _name=GAIN_TRANSIENT_GUIDANCE_ONLY ;;
            esac
            [ "$1" = "$_name($NAMED_N)" ] ;;
        *) NAMED_N=$1; diag_int "$1" 0 8 ;;
    esac
}
audio_type() {
    local _name=UNKNOWN
    case "$1" in *'('*')') ;; *) return 1 ;; esac
    named_value "$1" 255 || return 1
    case "$NAMED_N" in 63) _name=AA_VR_AV ;; 18) _name=AANAVI ;; 17) _name=GSA ;; esac
    [ "$1" = "$_name($NAMED_N)" ]
}
pkg_enum() {
    case "$1" in
        ''|null) PKG=0 ;;
        com.google.android.projection.sink) PKG=1 ;;
        com.daudio.app.dipo) PKG=2 ;;
        com.mnsoft.navi) PKG=3 ;;
        com.android.bluetooth) PKG=4 ;;
        com.daudio.app.voicememo) PKG=5 ;;
        com.android.rear_care) PKG=6 ;;
        *) PKG=7 ;;
    esac
}
clamp_byte() {
    # Any integer, clamped to -1..255.
    local _d=${1#-}
    case "$_d" in ''|*[!0-9]*|0[0-9]*) return 1 ;; esac
    if [ "$1" != "$_d" ]; then CLAMPED=-1
    elif [ "${#_d}" -gt 3 ] || [ "$_d" -gt 255 ]; then CLAMPED=255
    else CLAMPED=$_d; fi
}
aa_audio_line() {
    local _body _n _c _x _y _z
    case "$MSG" in
        'AudioFocusManager : '*)
            _body=${MSG#'AudioFocusManager : '}
            case "$_body" in
                '==> onAudioFocusRequest (MD->HU), request = '*'('*)
                    focus_request "${_body#'==> onAudioFocusRequest (MD->HU), request = '}" || return 1
                    system_emit 1 3 "$NAMED_N" 0 0 ;;
                '==> setPhoneFocusState (HU->MD), focusState = '*)
                    _n=${_body#'==> setPhoneFocusState (HU->MD), focusState = '}; _c=0
                    case "$_n" in
                        *', unsolicited = false') _c=1; _n=${_n%', unsolicited = false'} ;;
                        *', unsolicited = true') _c=2; _n=${_n%', unsolicited = true'} ;;
                    esac
                    focus_state "$_n" || return 1
                    system_emit 1 4 "$NAMED_N" 0 "$_c" ;;
                'requestAudioFocus result = -1') system_emit 1 5 -1 0 0 ;;
                'abandonAudioFocus, mGuidanceFocusChangeListener, result = '*)
                    _n=${_body#'abandonAudioFocus, mGuidanceFocusChangeListener, result = '}
                    diag_int "$_n" 0 1 || return 1; system_emit 1 8 1 "$_n" 0 ;;
                'abandonAudioFocus, mVoiceFocusChangeListener, result = '*)
                    _n=${_body#'abandonAudioFocus, mVoiceFocusChangeListener, result = '}
                    diag_int "$_n" 0 1 || return 1; system_emit 1 8 2 "$_n" 0 ;;
                '==> startAudio, '*)
                    audio_type "${_body#'==> startAudio, '}" || return 1
                    audio_pass none || return 1; system_emit 1 9 "$NAMED_N" 0 0 ;;
                '==> endAudio, '*)
                    audio_type "${_body#'==> endAudio, '}" || return 1
                    audio_pass none || return 1; system_emit 1 10 "$NAMED_N" 0 0 ;;
                'canPhonePlay = '*)
                    pp_bool "${_body#'canPhonePlay = '}" || return 1
                    audio_pass repeat 1 "$PP_BOOL" || return 1; system_emit 1 11 "$PP_BOOL" 0 0 ;;
                'isPhonePlayingGuidance = '*)
                    pp_bool "${_body#'isPhonePlayingGuidance = '}" || return 1
                    audio_pass change 2 "$PP_BOOL" || return 1; system_emit 1 12 "$PP_BOOL" 0 0 ;;
                'isPhonePlayingMusic = '*)
                    pp_bool "${_body#'isPhonePlayingMusic = '}" || return 1
                    audio_pass change 3 "$PP_BOOL" || return 1; system_emit 1 13 "$PP_BOOL" 0 0 ;;
                'isCarPlayingHighPrioritySound = '*)
                    # The first value only: the rest of the line is call state.
                    _n=${_body#'isCarPlayingHighPrioritySound = '}
                    pp_bool "${_n%%,*}" || return 1
                    audio_pass change 4 "$PP_BOOL" || return 1; system_emit 1 14 "$PP_BOOL" 0 0 ;;
                '==> requestAudioFocusGainTransient '*) audio_pass none || return 1; system_emit 1 15 0 0 0 ;;
                'requestAudioFocusGainTransient but isCarPlayingHighPrioritySound state, DO NOTHING!')
                    audio_pass none || return 1; system_emit 1 15 1 0 0 ;;
                'tryGetAudioFocus: already AA GAIN AudioFocus, not run tryGetAudioFocus()')
                    audio_pass sec 5 || return 1; system_emit 1 16 1 0 0 ;;
                'tryGetAudioFocus Request by getPhoneMusicPlayCalling!')
                    audio_pass sec 6 || return 1; system_emit 1 16 2 0 0 ;;
                'tryGetAudioFocus: '[0-9]*)
                    _n=${_body#'tryGetAudioFocus: '}
                    diag_int "$_n" 0 99999999 || return 1
                    audio_pass sec 7 || return 1; system_emit 1 16 3 "$_n" 0 ;;
                'handleAudioFocusGain: FAILED  getFocusedPackageName() '*)
                    pkg_enum "${_body#'handleAudioFocusGain: FAILED  getFocusedPackageName() '}"
                    audio_pass sec 8 || return 1; system_emit 1 17 "$PKG" 0 0 ;;
                *' has an audio focus.')
                    pkg_enum "${_body%' has an audio focus.'}"
                    audio_pass change 9 "$PKG" || return 1; system_emit 1 18 "$PKG" 0 0 ;;
                '==> onAudioFocusChange AUDIOFOCUS_LOSS_TRANSIENT, mPhoneFocusState = '*)
                    focus_state "${_body#'==> onAudioFocusChange AUDIOFOCUS_LOSS_TRANSIENT, mPhoneFocusState = '}" || return 1
                    audio_pass none || return 1; system_emit 1 19 "$NAMED_N" 0 0 ;;
                'sendMusicStartEvent') audio_pass sec 10 || return 1; system_emit 1 20 0 0 0 ;;
                'MSG_CHK_PLAY !mUtils.isMediaStreamStart() = '*', isPhonePlayingMusic() = '*', mUtils.isLastMediaStatePlaying() = '*)
                    _x=${_body#'MSG_CHK_PLAY !mUtils.isMediaStreamStart() = '}
                    _y=${_x#*', isPhonePlayingMusic() = '}; _x=${_x%%,*}
                    _z=${_y#*', mUtils.isLastMediaStatePlaying() = '}; _y=${_y%%,*}
                    pp_bool "$_x" || return 1; _x=$PP_BOOL
                    pp_bool "$_y" || return 1; _y=$PP_BOOL
                    pp_bool "$_z" || return 1; _z=$PP_BOOL
                    audio_pass sec 11 || return 1; system_emit 1 21 "$_x" "$_y" "$_z" ;;
                'MSG_TRY_GET_AUDIOFOCUS: '[0-9]*)
                    _n=${_body#'MSG_TRY_GET_AUDIOFOCUS: '}
                    diag_int "$_n" 0 99999999 || return 1
                    audio_pass sec 12 || return 1; system_emit 1 22 0 0 0 ;;
                *) return 1 ;;
            esac ;;
        'GalConnectionSession : '*)
            _body=${MSG#'GalConnectionSession : '}
            case "$_body" in
                'guidanceStreamCallback = '*)
                    pp_bool "${_body#'guidanceStreamCallback = '}" || return 1
                    audio_pass none || return 1; system_emit 8 1 "$PP_BOOL" 0 0 ;;
                'mediaStreamCallback = '*)
                    pp_bool "${_body#'mediaStreamCallback = '}" || return 1
                    audio_pass none || return 1; system_emit 8 2 "$PP_BOOL" 0 0 ;;
                'playbackStartCallback: '*)
                    clamp_byte "${_body#'playbackStartCallback: '}" || return 1
                    audio_pass sec 13 || return 1; system_emit 8 3 "$CLAMPED" 0 0 ;;
                'playbackStopCallback: '*)
                    clamp_byte "${_body#'playbackStopCallback: '}" || return 1
                    audio_pass sec 14 || return 1; system_emit 8 4 "$CLAMPED" 0 0 ;;
                'AA First Music Play!') audio_pass none || return 1; system_emit 8 5 0 0 0 ;;
                '==> onVoiceSessionNotification, VOICE_SESSION_START') audio_pass none || return 1; system_emit 8 6 1 0 0 ;;
                '==> onVoiceSessionNotification, VOICE_SESSION_END') audio_pass none || return 1; system_emit 8 6 0 0 0 ;;
                'Wireless connectivity is poor')
                    if ! audio_pass ten; then POOR_DROP=$((POOR_DROP + 1)); return 1; fi
                    system_emit 8 7 "$POOR_DROP" 0 0; POOR_DROP=0 ;;
                *) return 1 ;;
            esac ;;
        'GalReceiverService : '*)
            _body=${MSG#'GalReceiverService : '}
            case "$_body" in
                'onStartMusicCommand view = '*) audio_pass sec 15 || return 1; system_emit 9 1 0 0 0 ;;
                'Current mode is not GPM mode, but the media status is playing, so send media pause to MD!')
                    audio_pass sec 16 || return 1; system_emit 9 2 0 0 0 ;;
                ' sendBroadcast OEM_SOUND_ON'|'sendBroadcast OEM_SOUND_ON') audio_pass none || return 1; system_emit 9 3 1 0 0 ;;
                ' sendBroadcast OEM_SOUND_OFF'|'sendBroadcast OEM_SOUND_OFF') audio_pass none || return 1; system_emit 9 3 0 0 0 ;;
                *) return 1 ;;
            esac ;;
        *) return 1 ;;
    esac
}
# The client's Context.toString(), a class name and a hash here, is read for its first words and never kept.
# b=18 identifies AANAVI whatever c says. The line is printed before the service answers: it says issued, not granted.
micom_audio_line() {
    local _kind _rest _ctx _n
    case "$MSG" in
        'startAudio() :  App Name : '*' AudioType : '*) _kind=1; _rest=${MSG#'startAudio() :  App Name : '} ;;
        'endAudio() :  App Name : '*' AudioType : '*) _kind=0; _rest=${MSG#'endAudio() :  App Name : '} ;;
        *) micom_dipo_line; return $? ;;
    esac
    _ctx=${_rest%' AudioType : '*}; _n=${_rest##*' AudioType : '}
    diag_int "$_n" 0 255 || return 1
    micom_client "$_ctx"
    audio_pass none || return 1
    system_emit 10 1 "$_kind" "$_n" "$CLIENT"
}
micom_client() {
    case "$1" in
        com.google.android.projection.*) CLIENT=1 ;;
        com.daudio.app.dipo*) CLIENT=2 ;;
        com.mnsoft.navi*) CLIENT=3 ;;
        *) CLIENT=7 ;;
    esac
}
micom_dipo_line() {
    local _kind=1 _n _ctx
    case "$MSG" in
        *' AudioType : '*) return 1 ;; # Not a form these calls print.
        'startDiPOMusic() :  App Name : '*) _n=14; _ctx=${MSG#'startDiPOMusic() :  App Name : '} ;;
        'endDiPOMusic() :  App Name : '*) _n=14; _kind=0; _ctx=${MSG#'endDiPOMusic() :  App Name : '} ;;
        'startDiPOCall() :  App Name : '*) _n=11; _ctx=${MSG#'startDiPOCall() :  App Name : '} ;;
        'endDiPOCall() :  App Name : '*) _n=11; _kind=0; _ctx=${MSG#'endDiPOCall() :  App Name : '} ;;
        'startDiPOsiri() :  App Name : '*) _n=12; _ctx=${MSG#'startDiPOsiri() :  App Name : '} ;;
        'endDiPOsiri() :  App Name : '*) _n=12; _kind=0; _ctx=${MSG#'endDiPOsiri() :  App Name : '} ;;
        'startDiPORing() :  App Name : '*) _n=16; _ctx=${MSG#'startDiPORing() :  App Name : '} ;;
        'endDiPORing() :  App Name : '*) _n=16; _kind=0; _ctx=${MSG#'endDiPORing() :  App Name : '} ;;
        'startDiPOAlt() :  App Name :'*) _n=13; _ctx=${MSG#'startDiPOAlt() :  App Name :'} ;;
        'endDiPOAlt() :  App Name :'*) _n=13; _kind=0; _ctx=${MSG#'endDiPOAlt() :  App Name :'} ;;
        *) return 1 ;;
    esac
    micom_client "$_ctx"
    audio_pass none || return 1
    system_emit 10 2 "$_kind" "$_n" "$CLIENT"
}
# Only these DipoService bodies are read. Everything else from this busy tag is counted and dropped unread.
carplay_audio_line() {
    local _body _n
    case "$MSG" in '[ DipoService ] '*) _body=${MSG#'[ DipoService ] '} ;; *) return 1 ;; esac
    case "$_body" in ' '*) _body=${_body#' '} ;; esac
    case "$_body" in
        '--< StartAudio : NaviSound - DIPOALT') audio_pass none || return 1; system_emit 11 1 1 1 0 ;;
        '--< StartAudio : NaviSound - DIPOALT failed') audio_pass none || return 1; system_emit 11 1 1 0 0 ;;
        '--< StartAudio : AltSound - DIPOALTSOUND') audio_pass none || return 1; system_emit 11 2 1 1 0 ;;
        '--< StartAudio : AltSound - DIPOALTSOUND failed') audio_pass none || return 1; system_emit 11 2 1 0 0 ;;
        'isDipoActivated : false') audio_pass sec 17 || return 1; system_emit 11 3 0 0 0 ;;
        'onAudioStreamStart() MUSIC == phone bug fixed.') audio_pass sec 18 || return 1; system_emit 11 4 0 0 0 ;;
        'Telematics Call is active : '*)
            pp_bool "${_body#'Telematics Call is active : '}" || return 1
            audio_pass change 19 "$PP_BOOL" || return 1; system_emit 11 5 "$PP_BOOL" 0 0 ;;
        'onDuckAudio()') audio_pass none || return 1; system_emit 11 6 1 0 0 ;;
        'onDisableBluetooth() ') system_emit 15 2 0 0 0 ;;
        'onSessionDetails() ') system_emit 15 3 0 0 0 ;;
        'sendBroadcast() ACTION_DISABLE_BLUETOOTH') system_emit 15 4 0 0 0 ;;
        'onUnDuckAudio') audio_pass none || return 1; system_emit 11 6 0 0 0 ;;
        'onChangeMainAudioMode() MainAudio: DISABLE') audio_pass repeat 22 0 || return 1; system_emit 11 7 0 0 0 ;;
        'onChangeMainAudioMode() MainAudio: ENABLE') audio_pass repeat 22 1 || return 1; system_emit 11 7 1 0 0 ;;
        'onChangeMainAudioMode() MainAudio: SAME') audio_pass repeat 22 2 || return 1; system_emit 11 7 2 0 0 ;;
        'requestAudioFocus() NOT CONTROLLER') audio_pass repeat 23 0 || return 1; system_emit 11 8 0 0 0 ;;
        'requestAudioFocus() Music') audio_pass repeat 23 1 || return 1; system_emit 11 8 1 0 0 ;;
        'requestAudioFocus() Phone') audio_pass repeat 23 2 || return 1; system_emit 11 8 2 0 0 ;;
        'requestAudioFocus() Siri') audio_pass repeat 23 3 || return 1; system_emit 11 8 3 0 0 ;;
        'requestMusicStart() mIsMusicAudioFocusGained: '*)
            pp_bool "${_body#'requestMusicStart() mIsMusicAudioFocusGained: '}" || return 1
            audio_pass repeat 24 "$PP_BOOL" || return 1; system_emit 11 9 "$PP_BOOL" 0 0 ;;
        '==========================> updateMicomAudioStatus AudioType is '*)
            # CarPlayAudioType's own values, as 2.8 has them.
            case "${_body#'==========================> updateMicomAudioStatus AudioType is '}" in
                Unknown) _n=-1 ;; Compatibility) _n=0 ;; Default) _n=1 ;; Media) _n=2 ;;
                Telephony) _n=3 ;; SpeechRecognition) _n=4 ;; Alert) _n=5 ;; *) return 1 ;;
            esac
            audio_pass repeat 25 "$_n" || return 1; system_emit 11 10 "$_n" 0 0 ;;
        'getModeManager().getCurrentMode():'*)
            _n=${_body#'getModeManager().getCurrentMode():'}
            diag_int "$_n" -1 65535 || return 1
            audio_pass repeat 26 "$_n" || return 1; system_emit 11 11 "$_n" 0 0 ;;
        'mIsMusicAudioFocusGained:'*)
            pp_bool "${_body#'mIsMusicAudioFocusGained:'}" || return 1
            audio_pass repeat 27 "$PP_BOOL" || return 1; system_emit 11 12 "$PP_BOOL" 0 0 ;;
        'onAudioStreamStart() MUSIC') audio_pass sec 28 || return 1; system_emit 11 13 0 0 0 ;;
        'onAudioStreamStart() AudioType Media but not ready main audio') audio_pass sec 29 || return 1; system_emit 11 14 0 0 0 ;;
        '=========> Don`t update Micom Update') audio_pass sec 30 || return 1; system_emit 11 15 0 0 0 ;;
        '==) endDiPOMusic()') audio_pass sec 31 || return 1; system_emit 11 16 0 0 0 ;;
        # Danpung F3, not an audio line: DiPO received the key-279 shortcut (DIPO_CUSTOM_SHORTCUT, level E, ends in a
        # space). Its skip reasons print at level D, which the logcat list does not take. Whether CarPlay was then raised
        # is 6.38 a=2 or ppowner 49 (kept).
        'ACTION_SHORTCUT_DIPO_CUSTOM ') system_emit 11 17 0 0 0 ;;
        # Domain 9: the stock navigation route and guidance-sound states DiPO reports, numbers only (no place names
        # or other text). 4 route status 0..9, 5 OEM navigation sound (1 on, 0 off), 6 OEM guidance stopped,
        # 7 turn-by-turn (1 ENABLE, 0 DISABLE; SAME is not written).
        'onChangeNaviRoute() status:'[0-9])
            _n=${_body#'onChangeNaviRoute() status:'}
            audio_pass repeat 32 "$_n" || return 1; system_emit 9 4 "$_n" 0 0 ;;
        'setOemNaviSound() true') audio_pass repeat 33 1 || return 1; system_emit 9 5 1 0 0 ;;
        'setOemNaviSound() false') audio_pass repeat 33 0 || return 1; system_emit 9 5 0 0 0 ;;
        'stopOemNaviGuide() '|'stopOemNaviGuide()') audio_pass sec 34 || return 1; system_emit 9 6 0 0 0 ;;
        'onChangeNaviMode() TurnByTurn: ENABLE') audio_pass repeat 35 1 || return 1; system_emit 9 7 1 0 0 ;;
        'onChangeNaviMode() TurnByTurn: DISABLE') audio_pass repeat 35 0 || return 1; system_emit 9 7 0 0 0 ;;
        *) return 1 ;;
    esac
}

# Native AA, domain 16. libautoreceiver prints both on the system buffer, each from one site, in these levels. A level or
# form outside this list, or any other line of this tag, is counted under rejected_tag_galreceiver and read no further.
# The repeat limit keeps the rate: c says how many lines were dropped in front of the one written.
GAL_DROP_CHANNEL=0 GAL_DROP_TYPE=0
set -A GAL_RUN_VAL -- none none none
set -A GAL_RUN_N -- 0 0 0
set -A GAL_RUN_AT -- -100 -100 -100
gal_run_pass() {
    # $1 event (1 or 2), $2 value. Sets nothing on a pass; returns 1 for a line held back.
    local _s
    _s=$((10#${CLOCK:0:2} * 3600 + 10#${CLOCK:3:2} * 60 + 10#${CLOCK:6:2}))
    if [ "${GAL_RUN_VAL[$1]}" != "$2" ]; then GAL_RUN_VAL[$1]=$2; GAL_RUN_N[$1]=0; fi
    GAL_RUN_N[$1]=$((GAL_RUN_N[$1] + 1))
    if [ "${GAL_RUN_N[$1]}" -le 3 ]; then GAL_RUN_AT[$1]=$_s; return 0; fi
    # Time of day, as audio_pass ten: midnight or a jump back lets one line through early.
    if [ "$_s" -ge "${GAL_RUN_AT[$1]}" ] && [ "$((_s - GAL_RUN_AT[$1]))" -lt 60 ]; then audio_drop; return 1; fi
    GAL_RUN_AT[$1]=$_s
}
clamp_size() {
    # %lu of a length, cut to 0..65535 as 32 bit arithmetic cannot hold every value.
    case "$1" in ''|*[!0-9]*|0[0-9]*) return 1 ;; esac
    if [ "${#1}" -gt 5 ] || [ "$1" -gt 65535 ]; then CLAMPED=65535; else CLAMPED=$1; fi
}
gal_native_line() {
    local _a _b
    case "$LEVEL:$MSG" in
        'W:Sending unexpected message on channel '*)
            _a=${MSG#'Sending unexpected message on channel '}
            ranged "$_a" 0 255 || return 1
            if ! audio_pass repeat 20 "$_a" || ! gal_run_pass 1 "$_a"; then GAL_DROP_CHANNEL=$((GAL_DROP_CHANNEL + 1)); return 1; fi
            system_emit 16 1 "$_a" 0 "$GAL_DROP_CHANNEL"; GAL_DROP_CHANNEL=0 ;;
        'E:Failed to dispatch message of type '*' size='*)
            _a=${MSG#'Failed to dispatch message of type '}; _b=${_a#*' size='}; _a=${_a%%' size='*}
            ranged "$_a" 0 65535 && clamp_size "$_b" || return 1
            if ! audio_pass repeat 21 "$_a" || ! gal_run_pass 2 "$_a"; then GAL_DROP_TYPE=$((GAL_DROP_TYPE + 1)); return 1; fi
            system_emit 16 2 "$_a" "$CLAMPED" "$GAL_DROP_TYPE"; GAL_DROP_TYPE=0 ;;
        *) return 1 ;;
    esac
}

# What the diagnostics tab shows: last values only, numbers and logcat stamps, rewritten at most once a second.
LIVE_AT=-1 LIVE_DIRTY=0 LIVE_NOW=0 LIVE_INDEX=0 LIVE_NAV=0 LIVE_NONZERO=0 LIVE_LAST_NONZERO=none
LIVE_NAVDIAG=- LIVE_MAIN=- LIVE_TBT=- LIVE_SESSION=- LIVE_PROTO=- LIVE_INIT=- LIVE_N=0 LIVE_M=0
set -A LIVE_CP -- - - - - - - -
set -A LIVE_CONN -- - - - - - - - - - - - - - - - -
LIVE_GPM=- LIVE_GPMMODE=- LIVE_DIPO=- LIVE_DIPOWL=-
NEAR_AT=-5
live_up() {
    local _rest
    LIVE_UP=
    read -r LIVE_UP _rest 2>/dev/null < /proc/uptime || return 1
    LIVE_UP=${LIVE_UP%%.*}
    case "$LIVE_UP" in ''|*[!0-9]*) return 1 ;; esac
}
# Audio events ask the sampler for one sample. why: 2 guidance stream, 3 media focus lost, 4 media stream stopped.
# The floor is only for the fork of mv: the sampler has its own 10 s rule. The bookmark has its own file (audiowant.mark).
AUDIO_WANT_AT=-5
audio_note() {
    local _why
    case "$OUT" in
        'systemevent v=1 domain=8 event=1 a=1 '*) _why=2 ;;
        'systemevent v=1 domain=1 event=1 a=1 b=-1 '*|'systemevent v=1 domain=1 event=1 a=1 b=-2 '*) _why=3 ;;
        'systemevent v=1 domain=8 event=2 a=0 '*) _why=4 ;;
        *) return 0 ;;
    esac
    live_up || return 0
    [ "$((LIVE_UP - AUDIO_WANT_AT))" -ge 2 ] || return 0
    AUDIO_WANT_AT=$LIVE_UP
    print -r -- "$LIVE_UP $_why" 2>/dev/null > "$DIR/audiowant.tmp" && mv "$DIR/audiowant.tmp" "$DIR/audiowant" 2>/dev/null
}
# Our own lines put the next maneuver within 500 m: the sampler in logd.sh looks at this file.
near_note() {
    live_up || return 0
    [ "$((LIVE_UP - NEAR_AT))" -ge 2 ] || return 0
    NEAR_AT=$LIVE_UP
    print -r -- "$LIVE_UP" 2>/dev/null > "$DIR/near.tmp" && mv "$DIR/near.tmp" "$DIR/near" 2>/dev/null
}
field_of() {
    # $1 key, then the fields. Sets FIELD.
    local _key=$1 _w
    shift
    FIELD=
    for _w in "$@"; do
        case "$_w" in "$_key="*) FIELD=${_w#*=}; return 0 ;; esac
    done
    return 1
}
live_note() {
    local _body
    # The last state of each, for the connection snapshot. No stored line changes for these.
    case "$OUT" in
        'systemevent v=1 domain=12 event=7 '*) set -- $OUT; field_of b "$@"; LIVE_GPM=$FIELD; LIVE_DIRTY=1 ;;
        'systemevent v=1 domain=12 event=8 '*) set -- $OUT; field_of a "$@"; LIVE_GPMMODE=$FIELD; LIVE_DIRTY=1 ;;
        'systemevent v=1 domain=7 event=1 '*) set -- $OUT; field_of a "$@"; LIVE_DIPO=$FIELD; LIVE_DIRTY=1 ;;
        'systemevent v=1 domain=7 event=2 '*) set -- $OUT; field_of a "$@"; LIVE_DIPOWL=$FIELD; LIVE_DIRTY=1 ;;
    esac
    case "$OUT" in
        'src=aa navdiag '*)
            _body=${OUT#src=aa navdiag }
            set -- $_body
            LIVE_NAV=$((LIVE_NAV + 1))
            field_of steps "$@"; _body="steps=$FIELD"
            field_of lanes "$@"
            case "$FIELD" in *[1-9]*) LIVE_NONZERO=$((LIVE_NONZERO + 1)); LIVE_LAST_NONZERO=$STAMP ;; esac
            _body="$_body lanes=$FIELD"
            field_of frame "$@"; _body="$_body frame=$FIELD"
            field_of gate "$@"; LIVE_NAVDIAG="$_body gate=$FIELD"
            LIVE_DIRTY=1 ;;
        'src=aa navmain '*)
            LIVE_MAIN=${OUT#src=aa navmain }
            LIVE_DIRTY=1
            set -- $LIVE_MAIN
            field_of meters "$@"
            case "$FIELD" in ''|-*) ;; *) [ "$FIELD" -gt 500 ] || near_note ;; esac
            field_of decision "$@"
            case "$FIELD" in 3|8|10|11) near_note ;; esac ;;
        'src='*' tbtout '*)
            LIVE_TBT=${OUT#src=}
            LIVE_DIRTY=1
            set -- ${OUT#* tbtout }
            field_of d10 "$@"; _body=$FIELD
            field_of unit "$@"
            case "$_body:$FIELD" in
                -*) ;;
                *:0) [ "$_body" -gt 5000 ] || near_note ;;
                *:1) [ "$_body" -gt 5 ] || near_note ;;
            esac ;;
        'cpdiag '*)
            set -- $OUT
            field_of stage "$@"
            case "$FIELD" in [1-6]) LIVE_CP[FIELD]=${OUT#cpdiag }; LIVE_DIRTY=1 ;; esac ;;
        'src=aa navsession '*)
            LIVE_SESSION=${OUT#src=aa navsession }
            set -- $LIVE_SESSION
            field_of lanestate "$@"; LIVE_N=$FIELD
            field_of state "$@"; LIVE_M=$FIELD
            LIVE_DIRTY=1 LIVE_NOW=1 ;;
        'src=aa navproto '*) LIVE_PROTO=${OUT#src=aa navproto }; LIVE_DIRTY=1 ;;
        'src=aa navinit '*) LIVE_INIT=${OUT#src=aa navinit }; LIVE_DIRTY=1 ;;
        # Audio lines would push connection lines out of the 16 slots, and so would a burst of native AA or iAP2 lines.
        # Focus events 1 to 8 stay as they were.
        'systemevent v=1 domain=8 '*|'systemevent v=1 domain=9 '*|'systemevent v=1 domain=1'[01678]' '*|\
        'systemevent v=1 domain=1 event=9 '*|'systemevent v=1 domain=1 event='[12][0-9]' '*) ;;
        'systemevent v=1 domain=6 event=18 '*) ;;
        'switchdiag '*|'ppowner '*|'systemevent '*|'connmask '*|'connstatus '*|'connselect '*|'conncancel '*|'aaver '*|'patdiag '*)
            LIVE_CONN[LIVE_INDEX]="$STAMP $OUT"
            LIVE_INDEX=$(((LIVE_INDEX + 1) & 15))
            LIVE_DIRTY=1 LIVE_NOW=1
            # Parked pattern test: the frame of this step is what A1 reads back. near_note keeps the sampler bound.
            case "$OUT" in 'patdiag v=1 ev=2 '*) near_note ;; esac ;;
        *' dist '*|'dist '*)
            case "$TAG" in DanpungLane)
                set -- $OUT
                if field_of m "$@"; then
                    case "$FIELD" in ''|*[!0-9]*) ;; *) [ "$FIELD" -gt 500 ] || near_note ;; esac
                fi ;;
            esac ;;
    esac
}
live_write() {
    local _text _i=0 _live=${2:-1}
    if [ "$_live" -eq 0 ]; then
        [ -f "$DIR/live.kv" ] || [ "$LIVE_DIRTY" -eq 1 ] || return 0
    else
        [ "$LIVE_DIRTY" -eq 1 ] || return 0
    fi
    live_up || return 0
    [ "${1:-0}" -eq 1 ] || [ "$LIVE_NOW" -eq 1 ] || [ "$LIVE_UP" -gt "$LIVE_AT" ] || return 0
    LIVE_AT=$LIVE_UP LIVE_DIRTY=0 LIVE_NOW=0
    _text="live=$_live
up=$LIVE_UP
input=$INPUT
accepted=$ACCEPTED
lane.summary=$LIVE_N/$LIVE_M
lane.navdiag_lines=$LIVE_NAV
lane.navdiag_nonzero=$LIVE_NONZERO
lane.last_nonzero=$LIVE_LAST_NONZERO
lane.navdiag=$LIVE_NAVDIAG
lane.navmain=$LIVE_MAIN
lane.tbtout=$LIVE_TBT
lane.navsession=$LIVE_SESSION
lane.navproto=$LIVE_PROTO
lane.navinit=$LIVE_INIT
lane.cp1=${LIVE_CP[1]}
lane.cp2=${LIVE_CP[2]}
lane.cp3=${LIVE_CP[3]}
lane.cp4=${LIVE_CP[4]}
lane.cp5=${LIVE_CP[5]}
lane.cp6=${LIVE_CP[6]}
state.gpm=$LIVE_GPM
state.gpmmode=$LIVE_GPMMODE
state.dipo=$LIVE_DIPO
state.dipowireless=$LIVE_DIPOWL"
    [ -z "${NAV_SUMMARY:-}" ] || _text="$_text
navaudio=$NAV_SUMMARY"
    [ -z "${CP_LINK_NATIVE:-}" ] || _text="$_text
cplink.native=$CP_LINK_NATIVE"
    if [ "$CP_LINK_GEN" -gt 0 ]; then
        _text="$_text
cplink.gen=$CP_LINK_GEN
cplink.active=$CP_LINK_ACTIVE
cplink.last_fault=$CP_LINK_FAULT
cplink.last_event=$CP_LINK_LAST"
        _i=1
        while [ "$_i" -le 20 ]; do
            if [ "${CP_LINK_COUNT[_i]:-0}" -gt 0 ]; then
                _text="$_text
cplink.$_i=${CP_LINK_FIRST[_i]},${CP_LINK_END[_i]},${CP_LINK_COUNT[_i]}"
            fi
            _i=$((_i+1))
        done
        _i=0
    fi
    while [ "$_i" -lt 16 ]; do
        _text="$_text
conn.$_i=${LIVE_CONN[(LIVE_INDEX + _i) & 15]}"
        _i=$((_i + 1))
    done
    print -r -- "$_text" 2>/dev/null > "$DIR/live.kv.tmp" && mv "$DIR/live.kv.tmp" "$DIR/live.kv" 2>/dev/null
}

# Fixed path inventories, real byte accounting (LC_ALL=C), no dynamic path from input.
append_long_stream() {
    # $2 = 1: the btdev companion of the input line just saved; it goes into events-first.txt only with its row.
    local _stream=$1 _companion=${2:-0} _stem _base _count _line_cap _byte_cap _i _j _index _src _dst _size _need _rows
    case "$_stream" in
        nav) _stem=navlog.txt; _base=0; _count=8; _line_cap=$NAV_LINE_CAP; _byte_cap=$NAV_BYTE_CAP ;;
        event) _stem=events.txt; _base=8; _count=4; _line_cap=$EVENT_LINE_CAP; _byte_cap=$EVENT_BYTE_CAP ;;
        *) return 1 ;;
    esac
    _size=$((${#SAVED} + 1))
    [ "$_size" -le "$_byte_cap" ] || return 1
    _i=0
    while [ "$_i" -lt "$_count" ]; do
        _dst="$DIR/$_stem"; [ "$_i" -eq 0 ] || _dst="$_dst.$_i"
        [ ! -L "$_dst" ] && { [ ! -e "$_dst" ] || [ -f "$_dst" ]; } || return 1
        _i=$((_i + 1))
    done
    if [ "${STREAM_LINES[_base]}" -ge "$_line_cap" ] || [ "$((STREAM_BYTES[_base] + _size))" -gt "$_byte_cap" ]; then
        _index=$((_base + _count - 1))
        case "$_stream" in
            nav) NAV_DROP=$((NAV_DROP + STREAM_LINES[_index])); NAV_DROP_BYTES=$((NAV_DROP_BYTES + STREAM_BYTES[_index])); NAV_ROTATIONS=$((NAV_ROTATIONS + 1)) ;;
            event) EVENT_DROP=$((EVENT_DROP + STREAM_LINES[_index])); EVENT_DROP_BYTES=$((EVENT_DROP_BYTES + STREAM_BYTES[_index])); EVENT_ROTATIONS=$((EVENT_ROTATIONS + 1)) ;;
        esac
        _i=$((_count - 1))
        _dst="$DIR/$_stem.$_i"
        [ ! -e "$_dst" ] || rm -f "$_dst" 2>/dev/null || return 1
        while [ "$_i" -gt 0 ]; do
            _j=$((_i - 1)); _src="$DIR/$_stem"; [ "$_j" -eq 0 ] || _src="$_src.$_j"
            _dst="$DIR/$_stem.$_i"
            [ ! -e "$_src" ] || mv "$_src" "$_dst" 2>/dev/null || return 1
            STREAM_LINES[_base+_i]=${STREAM_LINES[_base+_j]}
            STREAM_BYTES[_base+_i]=${STREAM_BYTES[_base+_j]}
            STREAM_FIRST[_base+_i]=${STREAM_FIRST[_base+_j]}
            STREAM_LAST[_base+_i]=${STREAM_LAST[_base+_j]}
            _i=$_j
        done
        print -n 2>/dev/null > "$DIR/$_stem" || return 1
        STREAM_LINES[_base]=0; STREAM_BYTES[_base]=0; STREAM_FIRST[_base]=none; STREAM_LAST[_base]=none
    fi
    print -r -- "$SAVED" 2>/dev/null >> "$DIR/$_stem" || return 1
    [ "${STREAM_LINES[_base]}" -ne 0 ] || STREAM_FIRST[_base]="$DATE $CLOCK"
    STREAM_LAST[_base]="$DATE $CLOCK"
    STREAM_LINES[_base]=$((STREAM_LINES[_base] + 1)); STREAM_BYTES[_base]=$((STREAM_BYTES[_base] + _size))
    case "$_stream" in
        nav) NAV_ACCEPTED=$((NAV_ACCEPTED + 1)); NAV_BYTES=$((NAV_BYTES + _size)) ;;
        event)
            EVENT_ACCEPTED=$((EVENT_ACCEPTED + 1)); EVENT_BYTES=$((EVENT_BYTES + _size))
            if [ "$_companion" -eq 1 ]; then
                # Room for both lines was checked when the row was taken; no second head_sig_take of the same $OUT.
                [ "$HEAD_TAKEN" -eq 1 ] || return 0
                HEAD_TAKEN=0
                [ -f "$DIR/events-first.txt" ] && [ ! -L "$DIR/events-first.txt" ] || return 1
                print -r -- "$SAVED" 2>/dev/null >> "$DIR/events-first.txt" || return 1
                HEAD_LAST="$DATE $CLOCK"; HEAD_LINES=$((HEAD_LINES + 1)); HEAD_BYTES=$((HEAD_BYTES + _size))
                if [ "$HEAD_LINES" -ge 256 ] || [ "$HEAD_BYTES" -ge 524288 ]; then HEAD_CLOSED=1; fi
                return 0
            fi
            HEAD_TAKEN=0 _need=$_size _rows=1
            if [ -n "$EXTRA" ]; then
                # The companion line is "$DATE $CLOCK $PID $TID $LEVEL $TAG: $EXTRA" (main loop); both must fit or neither.
                _rows=2 _need=$((_size + ${#DATE} + ${#CLOCK} + ${#PID} + ${#TID} + ${#LEVEL} + ${#TAG} + ${#EXTRA} + 8))
            fi
            if [ "$HEAD_CLOSED" -eq 0 ]; then
                if [ "$HEAD_LINES" -ge 256 ] || [ "$((HEAD_BYTES + _size))" -gt 524288 ]; then
                    HEAD_CLOSED=1
                elif [ "$((HEAD_LINES + _rows))" -gt 256 ] || [ "$((HEAD_BYTES + _need))" -gt 524288 ]; then
                    # A pair that does not fit whole is left out; a later single row may still take the last place.
                    :
                elif head_sig_take; then
                    [ -f "$DIR/events-first.txt" ] && [ ! -L "$DIR/events-first.txt" ] || return 1
                    print -r -- "$SAVED" 2>/dev/null >> "$DIR/events-first.txt" || return 1
                    [ "$HEAD_LINES" -ne 0 ] || HEAD_FIRST="$DATE $CLOCK"
                    HEAD_LAST="$DATE $CLOCK"; HEAD_LINES=$((HEAD_LINES + 1)); HEAD_BYTES=$((HEAD_BYTES + _size))
                    [ "$_rows" -eq 1 ] || HEAD_TAKEN=1
                    if [ "$_rows" -eq 1 ] && { [ "$HEAD_LINES" -ge 256 ] || [ "$HEAD_BYTES" -ge 524288 ]; }; then HEAD_CLOSED=1; fi
                fi
            fi ;;
    esac
}

head_sig_take() {
    local _sig _d _e _a
    case "$OUT" in 'systemevent v=1 domain='*' event='*) ;; *) return 0 ;; esac
    set -- $OUT
    field_of domain "$@" || return 0; _d=$FIELD
    field_of event "$@" || return 0; _e=$FIELD
    if field_of a "$@"; then _a=$FIELD; else _a=-; fi
    _sig="$_d.$_e.$_a"
    case "$HEAD_SEEN3" in *" $_sig "*) HEAD_SIG_DROPPED=$((HEAD_SIG_DROPPED + 1)); return 1 ;; esac
    case "$HEAD_SEEN2" in *" $_sig "*) HEAD_SEEN3="$HEAD_SEEN3$_sig "; return 0 ;; esac
    case "$HEAD_SEEN1" in *" $_sig "*) HEAD_SEEN2="$HEAD_SEEN2$_sig "; return 0 ;; esac
    HEAD_SEEN1="$HEAD_SEEN1$_sig "
}

long_stream_kind() {
    STREAM_KIND=event
    case "$TAG" in
        DanpungLane)
            STREAM_KIND=nav
            case "$OUT" in *'diagnostic failure'*|*' session '*|session\ *) STREAM_KIND=event ;; esac ;;
        DanpungCpLanes)
            STREAM_KIND=nav
            case "$OUT" in cp_capability\ *|themegate\ *|cpdiag\ *' stage=1 '*|cpdiag\ *' stage=3 '*|cpdiag\ *' stage=8 '*|cpdiag\ *' stage=9 '*|cpdiag\ *' stage=10 '*|cpdiag\ *' stage=12 '*|cpdiag\ *' stage=13 '*|cpdiag\ *' stage=15 '*|*'diagnostic failure'*) STREAM_KIND=event ;; esac ;;
    esac
}

crash_sync() {
    # A crash record may be the last thing written before the unit dies.
    local _up _rest
    read -r _up _rest 2>/dev/null < /proc/uptime || return 0
    _up=${_up%%.*}
    [ "$((_up - SYNC_AT))" -ge 5 ] || return 0
    SYNC_AT=$_up; CRASH_SYNCS=$((CRASH_SYNCS + 1))
    sync
}

TAG=
while IFS= read -r LINE || [ -n "$LINE" ]; do
    INPUT=$((INPUT + 1))
    if [ "$((INPUT & 255))" -eq 0 ]; then
        stats >/dev/null 2>&1
        live_write 1
    fi
    TAG=
    case "$LINE" in *' iAP2:'*"$IAP2_CR"|*' iAP2 '*"$IAP2_CR") LINE=${LINE%?} ;; esac
    if [ "${#LINE}" -gt 2048 ]; then OVERSIZE=$((OVERSIZE + 1)); REJECTED=$((REJECTED + 1)); reject_tag; continue; fi
    case "$LINE" in *$CONTROL*) REJECTED=$((REJECTED + 1)); reject_tag; continue ;; esac
    case "$LINE" in *': '*) ;; *) REJECTED=$((REJECTED + 1)); reject_tag; continue ;; esac
    PREFIX=${LINE%%: *}; MSG=${LINE#*: }
    while :; do
        case "$MSG" in ' '*|$'\t'*) MSG=${MSG#?} ;; *) break ;; esac
    done
    set -- $PREFIX
    if [ "$#" -ne 6 ]; then REJECTED=$((REJECTED + 1)); reject_tag; continue; fi
    DATE=$1 CLOCK=$2 PID=$3 TID=$4 LEVEL=$5 TAG=$6
    case "$DATE" in [0-1][0-9]-[0-3][0-9]) ;; *) REJECTED=$((REJECTED + 1)); reject_tag; continue ;; esac
    case "$CLOCK" in [0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]) ;; *) REJECTED=$((REJECTED + 1)); reject_tag; continue ;; esac
    if ! number "$PID" || ! number "$TID"; then REJECTED=$((REJECTED + 1)); reject_tag; continue; fi
    STAMP="$DATE $CLOCK"
    if [ -n "$EPOCH_TOKEN" ]; then
        ll_epoch_live
        case "$?" in 0) ;; 2) REATTACH=1 REATTACH_DAY=$DATE; break ;; *) SKIPPED=$((SKIPPED + 1)); continue ;; esac
        SKIP_ACTIVE=0
    else
        [ "$TAG" != DanpungLogEpoch ] || continue
        if [ -n "$SKIP_FLOOR_DAY" ]; then
            _skip_inc=0
            [ "$SKIP_LEFT" -gt 0 ] || _skip_inc=1
            ll_skip_live "$DATE" "$_skip_inc"
            case "$?" in 0|3) ;; 2) REATTACH=1 REATTACH_DAY=$DATE; break ;; *) SKIPPED=$((SKIPPED + 1)); continue ;; esac
        fi
    fi
    OUT= MASKED=0 AUDIO_DROP=0 HUD_DROP=0 EXTRA=
    NAV_EMIT=0
    case "$TAG:$MSG" in
        CarPlayService:*onSession*|CarPlayService:*onAudioStream*|CarPlay_:*DIPOALT*|TccCarPlay:*'Alt:'*|TccCarPlay:*'Alt audio setting up '*|TccCarPlay:*'ThreadPlayback()'*|TccCarPlay:*'danpung-nav-audio v=1 '*|TccCarPlay:*'danpung-nav-audio v=2 '*|TccCarPlay:*'danpung-nav-audio v=3 '*)
            if ll_nav_event "$TAG" "$MSG" "$STAMP" "$PID/$TID"; then LIVE_DIRTY=1; fi ;;
    esac
    _classifier=$TAG:$LEVEL
    case "$MSG" in *cpuisync*|*aacompact*|*danpung-info-appear*|*danpung-appearance*) _classifier=display_diag ;; esac
    case "$_classifier" in
        display_diag) display_diag "$TAG" "$LEVEL" "$MSG" && OUT=$DISPLAY_DIAG ;;
        AndroidRuntime:E|AndroidRuntime:F) java_line ;;
        libc:F) libc_line ;;
        DEBUG:I|DEBUG:W|DEBUG:E|DEBUG:F) debug_line ;;
        dalvikvm:W|dalvikvm:E|dalvikvm:F) dalvik_line ;;
        ActivityManager:I|ActivityManager:W|ActivityManager:E|ActivityManager:F) pp_proc_note; activity_line || activity_start_line ;;
        AAProjection:V|AAProjection:D|AAProjection:I|AAProjection:W|AAProjection:E|AAProjection:F) aa_audio_line || aa_pp_line || aa_gpm_line || aa_system_line || aa_link_line || aa_session_line ;;
        CarPlayService:V|CarPlayService:D|CarPlayService:I|CarPlayService:W|CarPlayService:E|CarPlayService:F) cp_system_line || cp_native_line ;;
        MountService:D|MountService:I|MountService:W|MountService:E) mount_system_line ;;
        A2dpStateMachine:D|A2dpStateMachine:I|A2dpStateMachine:W|A2dpStateMachine:E) bt_system_line ;;
        MediaFocusControl:I|MediaFocusControl:W|MediaFocusControl:E) focus_system_line ;;
        BTCMService:I) btcm_system_line ;;
        BTCMStateMachine:I) btcm_sm_line ;;
        DanpungMedia:I) case "$MSG" in
            'media v=2 '*' dir='*' phone_titles='*) fixed_line media "$MEDIA dir:0:2 phone_titles:0:999999" "${MSG#media }" ;;
            'media v=2 '*) fixed_line media "$MEDIA" "${MSG#media }" ;; *) false ;; esac ;;
        DanpungPPSwitch:V|DanpungPPSwitch:D|DanpungPPSwitch:I|DanpungPPSwitch:W|DanpungPPSwitch:E|DanpungPPSwitch:F) switch_line ;;
        DanpungBt:I) ll_bt_guard_event "$MSG" && OUT="btguard v=1 ev=$BT_GUARD_EVENT" ;;
        DanpungPPOwner:V|DanpungPPOwner:D|DanpungPPOwner:I|DanpungPPOwner:W|DanpungPPOwner:E|DanpungPPOwner:F) owner_line || owner_auto_line || owner_keepbt_line || owner_fallback_line || owner_cpstop_line || owner_call_line || owner_aaclim_line || owner_cplayout_line ;;
        PhoneProjection:D|PhoneProjection:I|PhoneProjection:W|PhoneProjection:E) pp_system_line ;;
        DiPOManager:E) dipo_system_line ;;
        DanpungPattern:I) pattern_line ;;
        MicomAudioManager:D|MicomAudioManager:I|MicomAudioManager:W|MicomAudioManager:E|MicomAudioManager:F) micom_audio_line ;;
        CarPlay_:I|CarPlay_:W|CarPlay_:E|CarPlay_:F) carplay_audio_line || cp_active_line || cp_boot_line ;;
        TccCarPlay:I|TccCarPlay:W|TccCarPlay:E|TccCarPlay:F)
            case "$MSG" in *'danpung-cp-link '*)
                if ll_cp_link_message "$MSG"; then OUT="danpung-cp-link $LL_CP_LINK_MESSAGE"; else false; fi ;;
                *) cp_active_line || cp_boot_line ;;
            esac ;;
        hostapd:I|hostapd:W|hostapd:E|dnsmasq:I) cp_active_line || cp_boot_line ;;
        DanpungLane:V|DanpungLane:D|DanpungLane:I|DanpungLane:W|DanpungLane:E|DanpungLane:F|\
        DanpungCpLanes:V|DanpungCpLanes:D|DanpungCpLanes:I|DanpungCpLanes:W|DanpungCpLanes:E|DanpungCpLanes:F) own_line ;;
        GalReceiver:W|GalReceiver:E) gal_native_line ;;
        iAP2:D) cp_boot_line ;;
        iAP2:E) iap2_native_line || iap2_shape ;;
        *) false ;;
    esac
    _classified=$?
    if [ "$NAV_EMIT" -eq 1 ]; then
        if [ -n "$OUT" ] && [ "$_classified" -eq 0 ]; then EXTRA="navaudio v=1 $NAV_SUMMARY"
        else OUT="navaudio v=1 $NAV_SUMMARY"; _classified=0; fi
    fi
    if [ "$_classified" -ne 0 ] || [ -z "$OUT" ]; then
        [ "$AUDIO_DROP" -eq 0 ] && [ "$HUD_DROP" -eq 0 ] || continue
        REJECTED=$((REJECTED + 1)); reject_tag; continue
    fi
    SAVED="$DATE $CLOCK $PID $TID $LEVEL $TAG: $OUT"
    if [ "${#SAVED}" -gt 2048 ]; then OVERSIZE=$((OVERSIZE + 1)); REJECTED=$((REJECTED + 1)); reject_tag; continue; fi
    if [ "$STAMP" = "$LAST_STAMP" ]; then LAST_LINES=$((LAST_LINES + 1)); else LAST_STAMP=$STAMP; LAST_LINES=1; fi
    if [ "$SKIP_ACTIVE" -eq 1 ]; then
        # Same millisecond as the previous segment's last line: this many are already saved.
        if [ "$SKIP_LEFT" -gt 0 ]; then SKIP_LEFT=$((SKIP_LEFT - 1)); SKIPPED=$((SKIPPED + 1)); continue; fi
        SKIP_ACTIVE=0
    fi
    case "$OUT" in
        'danpung-cp-link v='[12]' '*) CP_LINK_NATIVE=$LL_CP_LINK_MESSAGE; LIVE_DIRTY=1 ;;
        'systemevent v=1 domain=2 event=4 '*) cp_link_begin ;;
        'systemevent v=1 domain=2 event=5 '*|'systemevent v=1 domain=2 event=3 '*) CP_LINK_ACTIVE=0; LIVE_DIRTY=1 ;;
        'systemevent v=1 domain=2 event=14 '*|'systemevent v=1 domain=2 event=15 '*)
            if cp_link_observe; then EXTRA=$CP_LINK_LINE; fi ;;
    esac
    [ "$MASKED" -eq 0 ] || REDACTED=$((REDACTED + 1))
    ACCEPTED=$((ACCEPTED + 1))
    long_stream_kind
    # The session facts of DIAG_LINES are few and must outlast the navigation ring.
    case "$OUT" in 'aacompact v=1 '*|'src=aa navproto '*|'src=aa aaversion '*|'src=aa aaraw '*|'src=aa aakind '*|'src=aa aasdp '*|'src=aa navinit '*|'src=aa navstart '*|'src=aa aaaudio '*) STREAM_KIND=event ;; esac
    append_long_stream "$STREAM_KIND" || failed
    if [ -n "$EXTRA" ]; then
        # The companion of this input line (btdev): saved right after it, counted as accepted, not in last_stamp_lines.
        SAVED="$DATE $CLOCK $PID $TID $LEVEL $TAG: $EXTRA"
        ACCEPTED=$((ACCEPTED + 1))
        append_long_stream event 1 || failed
    fi
    HEAD_TAKEN=0
    live_note
    live_write
    case "$OUT" in 'systemevent v=1 '*) SYSTEM_ACCEPTED=$((SYSTEM_ACCEPTED + 1)); audio_note ;; esac
    case "$TAG" in AndroidRuntime|libc|DEBUG) crash_sync ;; esac
done
live_write 1 0
stats || failed
[ ! -e "$DIR/filter.done" ] && [ ! -L "$DIR/filter.done" ] || failed
print -r -- ok 2>/dev/null > "$DIR/filter.done.tmp" && mv "$DIR/filter.done.tmp" "$DIR/filter.done" 2>/dev/null || failed
if [ "$REATTACH" -eq 1 ]; then
    ll_request_reattach reattach.request "$REATTACH_DAY" >/dev/null 2>&1
    exit 76
fi
exit 0
