#!/system/bin/sh
export LC_ALL=C
umask 077
set -f
_bin=${0%/*}
[ "$_bin" != "$0" ] || _bin=.
. "$_bin/common.sh" || exit 64
case "$#:${4-}" in 1:|2:|4:1|4:2) ;; *) exit 64 ;; esac
DIR=$1
SKIP_ARG=${2:-}
SKIP_STAMP=${SKIP_ARG%%\|*}
SKIP_INCLUSIVE=0
case "$SKIP_ARG" in *'|0') SKIP_INCLUSIVE=1 ;; esac
EPOCH_TOKEN=${3-} EPOCH_LEFT=${4-} EPOCH_FLOOR=$SKIP_STAMP
EPOCH_CHECK_UP= EPOCH_CHECK_DAY= EPOCH_TODAY=
EPOCH_NOW= EPOCH_NOW_UP=
EPOCH_WALL_MAX=${EPOCH_FLOOR%.*} EPOCH_WALL_UP= EPOCH_LIVE=0 EPOCH_LIVE_UP= EPOCH_LIVE_CC=0 EPOCH_LIVE_WALL_S= EPOCH_LIVE_FLOOR_CS=0 EPOCH_SAW_OTHER_DAY=0 EPOCH_ROLLED_BACK=0
REATTACH=0 REATTACH_DAY=
FAULT_DIR=
case "$DIR" in "$LL_SEG"/s[0-9][0-9][0-9][0-9][0-9][0-9])
    [ ! -L "$LL_FAULTS" ] && [ -d "$LL_FAULTS" ] && FAULT_DIR=$LL_FAULTS ;;
esac
case "$DIR" in /*) ;; *) exit 64 ;; esac
case "$DIR" in *..*|*$'\n'*) exit 64 ;; esac
[ -d "$DIR" ] && [ ! -L "$DIR" ] || exit 64
for _name in detail.txt detail.txt.1 detail.txt.2 detail.txt.3 detail.txt.4 detail.txt.5 detail.txt.6 detail.txt.7 detail.stats detail.stats.tmp detail.done detail.done.tmp sessions.txt sessions.txt.1; do
    [ ! -L "$DIR/$_name" ] || exit 64
done
rm -f "$DIR/detail.done" 2>/dev/null

FILE_CAP=2097152 FILE_LINES_CAP=32768 FILE_COUNT=8
RATE=60 BURST=3000 IAP_RATE=30 IAP_BURST=1500
SESS_CAP=1024
INPUT=0 STORED=0 STORED_BYTES=0 ROTATIONS=0 RING_LINES=0 RING_BYTES=0 RATE_DROPPED=0 WITHHELD=0 MASKED=0 DUMPS=0 AM_DROPPED=0 SHAPE=0 CUT=0 SKIPPED=0 WRITE_FAILED=0 SESS=0 MAX_LAG=0 RESTARTS=0
IAP_DROPPED=0 BLANK=0 SESS_EXEMPT=0 NAMED=0
SIGNALS=0 SIGNAL_REPEATS=0 SESS_ROWS=0
HUD_AV_MINUTE= HUD_AV_DROPPED=0
RECONNECT_MINUTE= RECONNECT_DROPPED=0
# Ten event counters per stream class (unknown, 100, 101, 102), local to this segment.
PCM_NEXT=0 PCM_SLOT=0 PCM_KEYS=40 PCM_DIRTY=0 PCM_MINUTE=
_i=0
while [ "$_i" -lt "$PCM_KEYS" ]; do PCM_TOTAL[_i]=0; _i=$((_i+1)); done
FIRST_STAMP=none LAST_STAMP=none PROCESSED_STAMP=none
set -A FILE_L -- 0 0 0 0 0 0 0 0
set -A FILE_B -- 0 0 0 0 0 0 0 0
# A restart in the same segment goes on: the option can be turned off and on during a recording.
if [ -f "$DIR/detail.stats" ]; then
    while IFS='=' read -r _key _value; do
        case "$_key" in
            first_stamp) FIRST_STAMP=$_value ;;
            last_stamp) LAST_STAMP=$_value ;;
            processed_stamp) PROCESSED_STAMP=$_value ;;
            file_lines) set -A FILE_L -- $_value ;;
            file_bytes) set -A FILE_B -- $_value ;;
            pcm_counts_v1)
                set -- $_value
                if [ "$#" -eq "$PCM_KEYS" ]; then
                    _i=0
                    for _n in "$@"; do
                        case "$_n" in ''|*[!0-9]*|???????????*|0?*) ;; *) PCM_TOTAL[_i]=$_n ;; esac
                        _i=$((_i+1))
                    done
                fi ;;
        esac
        case "$_value" in ''|*[!0-9]*) continue ;; esac
        case "$_key" in
            input_lines) INPUT=$_value ;; stored_lines) STORED=$_value ;; stored_bytes) STORED_BYTES=$_value ;;
            rotations) ROTATIONS=$_value ;; rotated_out_lines) RING_LINES=$_value ;; rotated_out_bytes) RING_BYTES=$_value ;;
            rate_dropped) RATE_DROPPED=$_value ;; withheld_lines) WITHHELD=$_value ;; masked_lines) MASKED=$_value ;;
            dump_dropped) DUMPS=$_value ;; am_dropped) AM_DROPPED=$_value ;; shape_rejected) SHAPE=$_value ;;
            cut_lines) CUT=$_value ;; skipped_lines) SKIPPED=$_value ;; write_failed) WRITE_FAILED=$_value ;;
            session_lines) SESS=$_value ;; max_lag_s) MAX_LAG=$_value ;; restarts) RESTARTS=$_value ;;
            hud_av_dropped) HUD_AV_DROPPED=$_value ;;
            rate_dropped_iap2) IAP_DROPPED=$_value ;; blank_dropped) BLANK=$_value ;; session_exempt) SESS_EXEMPT=$_value ;; name_lines) NAMED=$_value ;;
            signal_lines) SIGNALS=$_value ;; signal_repeats) SIGNAL_REPEATS=$_value ;;
        esac
    done 2>/dev/null < "$DIR/detail.stats"
    RESTARTS=$((RESTARTS + 1))
    if [ "$LAST_STAMP" != none ]; then
        if [ -z "$SKIP_STAMP" ] || ll_stamp_before "$SKIP_STAMP" "$LAST_STAMP"; then
            SKIP_STAMP=$LAST_STAMP SKIP_INCLUSIVE=0
        fi
    fi
    if [ "$PROCESSED_STAMP" != none ]; then
        if [ -z "$SKIP_STAMP" ] || ll_stamp_before "$SKIP_STAMP" "$PROCESSED_STAMP"; then
            SKIP_STAMP=$PROCESSED_STAMP SKIP_INCLUSIVE=0
        fi
    fi
fi
SKIP_ACTIVE=0 SKIP_FLOOR_DAY=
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
else
    case "$SKIP_STAMP" in
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9])
            SKIP_FLOOR_DAY=${SKIP_STAMP%% *}
            # A wall clock older than the stamp on the same day means it moved backward before start.
            _now=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
            ll_skip_arm_startup "$_now" ;;
    esac
fi

H='[0-9A-Fa-f][0-9A-Fa-f]'
MAC="$H[:_-]$H[:_-]$H[:_-]$H[:_-]$H[:_-]$H"
PMAC="$H[:_-][0-9A-Fa-f*][*]"
PMAC2="[*][*][:_-][0-9A-Fa-f*][0-9A-Fa-f*][:_-]"
D9='[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]'
HEX16=$H$H$H$H$H$H$H$H
# 0x and 12 hex digits: a 48-bit id, the shape of an AirPlay device id (D=0x...). A 32-bit pointer has 8 and stays.
X12="0[xX]$H$H$H$H$H$H"
# An IPv6 link-local address: its interface id can be the EUI-64 of a MAC (ff:fe in the middle).
LL6='[fF][eE]80:'
SERIAL='[sS][eE][rR][iI][aA][lL]'
BB='[A-Za-z0-9+/][A-Za-z0-9+/][A-Za-z0-9+/][A-Za-z0-9+/]'
B64=$BB$BB$BB$BB$BB$BB$BB$BB$BB$BB
PAIRS="$H $H $H $H $H $H $H $H"
SPACED_MAC="$H $H $H $H $H $H"
LCASE=
typeset -l LCASE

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
stats() {
    # $1 = 1: measure the lag (the read loop, right after a line arrived), $2 = that line's logcat stamp.
    # finish passes nothing.
    local _measure=${1:-0} _stamp=${2:-none} _stat _rest _ut=0 _st=0 _now _h _m _s _a _lag
    [ ! -L "$DIR/detail.stats.tmp" ] || return 1
    # Builtin read in this process: /proc/self is this filter, not a child.
    if IFS= read -r _stat 2>/dev/null < /proc/self/stat; then
        _rest=${_stat##*) }
        set -- $_rest
        if [ "$#" -ge 13 ]; then shift 11; _ut=$1; _st=$2; fi
    fi
    if [ "$_measure" -eq 1 ] && [ "$_stamp" != none ]; then
        _now=$(date '+%H %M %S' 2>/dev/null)
        set -- $_now
        if [ "$#" -eq 3 ]; then
            _a=${_stamp#* }
            _h=${_a%%:*}; _a=${_a#*:}; _m=${_a%%:*}; _a=${_a#*:}; _s=${_a%%.*}
            _lag=$(((10#$1 * 3600 + 10#$2 * 60 + 10#$3) - (10#$_h * 3600 + 10#$_m * 60 + 10#$_s)))
            [ "$_lag" -ge -60 ] || _lag=$((_lag + 86400))
            # More than an hour is the wall clock being set, not a lag: the rate limit keeps the filter far closer than that.
            [ "$_lag" -le "$MAX_LAG" ] || [ "$_lag" -gt 3600 ] || MAX_LAG=$_lag
        fi
    fi
    print -r -- "version=1
input_lines=$INPUT
stored_lines=$STORED
stored_bytes=$STORED_BYTES
rotations=$ROTATIONS
rotated_out_lines=$RING_LINES
rotated_out_bytes=$RING_BYTES
rate_dropped=$RATE_DROPPED
rate_dropped_iap2=$IAP_DROPPED
rate_limit=$RATE/$BURST
iap2_rate_limit=$IAP_RATE/$IAP_BURST
blank_dropped=$BLANK
session_exempt=$SESS_EXEMPT
signal_lines=$SIGNALS
signal_repeats=$SIGNAL_REPEATS
pcm_counts_v1=${PCM_TOTAL[*]}
navaudio=${NAV_SUMMARY:--}
hud_av_dropped=$HUD_AV_DROPPED
reconnect_dropped=$RECONNECT_DROPPED
withheld_lines=$WITHHELD
masked_lines=$MASKED
name_lines=$NAMED
dump_dropped=$DUMPS
am_dropped=$AM_DROPPED
shape_rejected=$SHAPE
cut_lines=$CUT
skipped_lines=$SKIPPED
write_failed=$WRITE_FAILED
session_lines=$SESS
max_lag_s=$MAX_LAG
restarts=$RESTARTS
first_stamp=$FIRST_STAMP
last_stamp=$LAST_STAMP
processed_stamp=$PROCESSED_STAMP
filter_utime=$_ut
filter_stime=$_st
file_lines=${FILE_L[*]}
file_bytes=${FILE_B[*]}
file_limit=$FILE_COUNT
file_byte_limit=$FILE_CAP
file_line_limit=$FILE_LINES_CAP" 2>/dev/null > "$DIR/detail.stats.tmp" && mv "$DIR/detail.stats.tmp" "$DIR/detail.stats" 2>/dev/null
}
finish() {
    [ "$PCM_DIRTY" -eq 0 ] || pcm_flush
    exec 4>&- 2>/dev/null
    stats >/dev/null 2>&1
}
trap 'finish; exit 143' TERM
trap 'finish; exit 130' INT
trap '' HUP

open_ring() {
    exec 4>>"$DIR/detail.txt"
}
rotate() {
    local _i=$((FILE_COUNT - 1)) _j _src
    exec 4>&-
    RING_LINES=$((RING_LINES + FILE_L[_i])); RING_BYTES=$((RING_BYTES + FILE_B[_i])); ROTATIONS=$((ROTATIONS + 1))
    rm -f "$DIR/detail.txt.$_i" 2>/dev/null
    while [ "$_i" -gt 0 ]; do
        _j=$((_i - 1)); _src=$DIR/detail.txt; [ "$_j" -eq 0 ] || _src=$_src.$_j
        [ ! -e "$_src" ] || mv "$_src" "$DIR/detail.txt.$_i" 2>/dev/null
        FILE_L[_i]=${FILE_L[_j]}; FILE_B[_i]=${FILE_B[_j]}
        _i=$_j
    done
    FILE_L[0]=0; FILE_B[0]=0
    open_ring
}
# The value after a serial key: what a phone or accessory serial is. Already masked words, booleans and null stay.
mask_value() {
    local _v=$1 _lead= _rest
    case "$_v" in '['*|'('*|'"'*|"'"*) _lead=${_v:0:1}; _v=${_v:1} ;; esac
    LCASE=$_v
    case "$LCASE" in ''|'<'*|true|false|null|none|true[!A-Za-z0-9._-]*|false[!A-Za-z0-9._-]*|null[!A-Za-z0-9._-]*) MV=$1; return 1 ;; esac
    _rest=${_v##+([A-Za-z0-9._-])}
    if [ "${#_rest}" -ge "${#_v}" ]; then MV=$1; return 1; fi
    MV="$_lead<SERIAL>$_rest"
    return 0
}
mask_line() {
    local _w _out= _next=0 _k _t
    HITS=0
    for _w in $LINE; do
        if [ "${#_w}" -gt 64 ]; then
            case "$_w" in *$MAC*|*$PMAC*|*$PMAC2*|*[!*][*][*][*]*|*$D9*|*$HEX16*|*$X12*|*$LL6*|*$SERIAL[=:]*) _w='<MASKED>'; HITS=$((HITS + 1)) ;; *) [ "$_next" -eq 0 ] || { _w='<MASKED>'; HITS=$((HITS + 1)); } ;; esac
            _next=0
        else
            case "$_w" in *$MAC*) _w=${_w//[0-9A-Fa-f][0-9A-Fa-f][:_-][0-9A-Fa-f][0-9A-Fa-f][:_-][0-9A-Fa-f][0-9A-Fa-f][:_-][0-9A-Fa-f][0-9A-Fa-f][:_-][0-9A-Fa-f][0-9A-Fa-f][:_-][0-9A-Fa-f][0-9A-Fa-f]/<MAC>}; HITS=$((HITS + 1)) ;; esac
            # A MAC shown in part: the whole run of hex, stars and separators, so no visible byte stays.
            case "$_w" in *$PMAC*) _w=${_w//[0-9A-Fa-f][0-9A-Fa-f][:_-]*([0-9A-Fa-f:_-])[*]*([0-9A-Fa-f*:_-])/<MAC>}; HITS=$((HITS + 1)) ;; esac
            case "$_w" in *$PMAC2*) _w=${_w//*([0-9A-Fa-f*:_-])[*][*][:_-][0-9A-Fa-f*][0-9A-Fa-f*][:_-]*([0-9A-Fa-f*:_-])/<MAC>}; HITS=$((HITS + 1)) ;; esac
            # After the MAC forms, so AB:C*** is a <MAC>, not a name.
            case "$_w" in *[!*][*][*][*]*) if star_name "$_w"; then _w=$MV; HITS=$((HITS + 1)); fi ;; esac
            # Hex first: a key that begins with digits would leave its tail behind a digit mask.
            case "$_w" in *$HEX16*) _w=${_w//[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])/<HEX>}; HITS=$((HITS + 1)) ;; esac
            case "$_w" in *$X12*) _w=${_w//0[xX][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])/0x<ID>}; HITS=$((HITS + 1)) ;; esac
            # The whole address, its zone (%wlan0) and port stay.
            case "$_w" in *$LL6*) _w=${_w//[fF][eE]80:*([0-9A-Fa-f:.])/<IPV6LL>}; HITS=$((HITS + 1)) ;; esac
            case "$_w" in *$D9*) _w=${_w//[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*([0-9])/<NUM>}; HITS=$((HITS + 1)) ;; esac
            if [ "$_next" -eq 1 ]; then
                case "$_w" in
                    '='|':') ;;
                    *) _next=0; if mask_value "$_w"; then _w=$MV; HITS=$((HITS + 1)); fi ;;
                esac
            else
                case "$_w" in
                    *$SERIAL*)
                        LCASE=$_w
                        # A key as "serial", "serial:", "serial=" or a property "[ro.serialno]:".
                        _k=${LCASE%[:=]}
                        case "$_k" in *']'|*'"'|*"'") _k=${_k%?} ;; esac
                        case "$_k" in
                            *serial|*serialno|*serial_no|*serialnumber|*serial_number) _next=1 ;;
                            *serial*([a-z_])[=:]?*)
                                # serial=VALUE in one word: the part after the key's separator.
                                _t=${LCASE##*serial*([a-z_])[=:]}
                                if mask_value "${_w:$((${#_w} - ${#_t}))}"; then _w="${_w:0:$((${#_w} - ${#_t}))}$MV"; HITS=$((HITS + 1)); fi ;;
                        esac ;;
                esac
            fi
        fi
        _out="$_out${_out:+ }$_w"
    done
    [ "$HITS" -eq 0 ] || LINE=$_out
    case "$LINE" in *$MAC*|*$PMAC*|*$PMAC2*|*$D9*|*$HEX16*|*$X12*|*$LL6*) return 1 ;; esac
    return 0
}
# A name the stock apps cut to its first letters and *** (BTCM devName = Gala***): the letters go too, the stars with them.
# A bracket, double quote or separator in front stays. A word with no letters before the stars (*** as a banner) stays.
star_name() {
    local _a=${1%%'***'*} _n= _c _z
    while [ -n "$_a" ]; do
        _c=${_a:$((${#_a} - 1))}
        # No apostrophe here: a name has one ("Kim's").
        case "$_c" in '('|'['|'{'|'<'|'='|':'|','|';'|'"'|'*'|'/') break ;; esac
        _n=$_c$_n; _a=${_a:0:$((${#_a} - 1))}
    done
    [ -n "$_n" ] || return 1
    _z=${1#*'***'}
    while :; do case "$_z" in '*'*) _z=${_z#?} ;; *) break ;; esac; done
    MV="$_a<NAME>$_z"
    return 0
}
# $1 the text just before a device name, $2 the text just after it ('' = the line end; not found = the rest of the line).
# $3 last: the last $2; pair: the last $2 before the first ')', for the BTCM "(name, address)". Empty, null or done stays.
name_cut() {
    local _a _n
    case "$LINE" in *"$1"*) ;; *) return 1 ;; esac
    _a=${LINE#*"$1"}
    case "$3" in
        last) _n=${_a%"$2"*} ;;
        pair) _n=${_a%%\)*}; _n=${_n%"$2"*} ;;
        *) if [ -n "$2" ]; then _n=${_a%%"$2"*}; else _n=$_a; fi ;;
    esac
    case "$_n" in ''|null|'<NAME>') return 1 ;; esac
    LINE="${LINE:0:$((${#LINE} - ${#_a}))}<NAME>${_a:${#_n}}"
    NHITS=$((NHITS + 1))
    return 0
}
mask_btcm_service() {
    local _msg _gap _after _n
    LCASE=$LINE
    case "$LCASE" in
        *removefactorydevice*|*'device name'*)
            _msg=${LINE#*' BTCMService: '}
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
                        *[!' 	:,()-']*) return 1 ;;
                    esac
                    _after=${LINE#*'device name is '}
                    case "$_after" in
                        ''|null|'<NAME>') return 0 ;;
                    esac
                    LINE="${LINE:0:$((${#LINE} - ${#_after}))}<NAME>"
                    NHITS=$((NHITS + 1))
                    return 0 ;;
                *) return 1 ;;
            esac ;;
        *)
            case "$LINE" in *'; ('*)
                _after=${LINE#*'; ('}
                case "$_after" in
                    *')')
                        _n=${_after%')'}
                        case "$_n" in
                            ''|null|'<NAME>') ;;
                            *) LINE="${LINE:0:$((${#LINE} - ${#_after}))}<NAME>)"; NHITS=$((NHITS + 1)) ;;
                        esac ;;
                    ''|null|'<NAME>') ;;
                    *) LINE="${LINE:0:$((${#LINE} - ${#_after}))}<NAME>"; NHITS=$((NHITS + 1)) ;;
                esac ;;
            esac
            return 0 ;;
    esac
}
mask_names() {
    local _d
    case "$LINE" in
        *' BTCMStateMachine: '*)
            # "(name, address)": the known lead-ins first, then the first " (" of a line with a ", AB:" after it.
            name_cut ' to (' ', ' pair || name_cut ' disconnected (' ', ' pair || name_cut 'h/u (' ', ' pair || {
                case "$LINE" in *' ('*', '[0-9A-Fa-f][0-9A-Fa-f][:_-]*) name_cut ' (' ', ' pair ;; esac; } ;;
        *' BTCMService: '*) mask_btcm_service || return 1 ;;
        *' LocalBluetoothManager: '*)
            case "$LINE" in
                *'devName = '*) name_cut 'devName = ' ' address' ;;
                *'setConnectionFlag() :: '*' + '*) name_cut ' + ' '' ;;
            esac ;;
        *' AAProjection: '*)
            case "$LINE" in
                *'onBTCMSpp'*', device: '*' status: '*) name_cut ', device: ' ' status: ' ;;
                *'onBTCMSpp'*', device: '*' length: '*) name_cut ', device: ' ' length: ' ;;
                *'onBTCMSpp'*', device: '*) name_cut ', device: ' '' ;;
                *'UPDATE_DEVICE_NAME: '*) name_cut 'UPDATE_DEVICE_NAME: ' ', isDeviceNameTrim' ;;
                *'Update DeviceInfo, Name = '*) name_cut 'Update DeviceInfo, Name = ' '' ;;
                *'deleted deviceName = '*) name_cut 'deleted deviceName = ' '' ;;
                *'[AA >> PP] '*', name: '*) name_cut ', name: ' '' ;;
            esac ;;
        *' PhoneProjection: '*)
            case "$LINE" in
                *'connectedDeviceName = '*) name_cut 'connectedDeviceName = ' ', '; name_cut 'connectionDeviceName = ' ', ' ;;
                *'requestWLDeviceConnectStatusUpdate ['*) name_cut 'requestWLDeviceConnectStatusUpdate [' '], connectStatus' ;;
                *'requestWLDeviceConnectStatusUpdate: '*) name_cut 'requestWLDeviceConnectStatusUpdate: ' '' ;;
                *'requestWLDeviceReadyStatusUpdate ['*) name_cut 'requestWLDeviceReadyStatusUpdate [' '], Ready' ;;
                *'getWLDevName['*|*'getConnectingDeviceName['*) name_cut 'getWLDevName[' ']'; name_cut 'getConnectingDeviceName[' ']' ;;
                *'getWLDevName = '*) name_cut 'getWLDevName = ' ', devInfo' ;;
                *'isFromBT['*'], ['*) name_cut '], [' '], trans[' ;;
                *'addDeviceStatusInfo ('*) name_cut 'addDeviceStatusInfo (' '), device' ;;
                *'not exist DeviceStatusInfo: '*) name_cut 'not exist DeviceStatusInfo: ' '' ;;
                *'Update name['*) name_cut 'Update name[' '], trans' ;;
                *'DeviceStatusInfo name ['*) name_cut 'DeviceStatusInfo name [' ']' ;;
                *'insertWLDevice, device = '*) name_cut 'insertWLDevice, device = ' '' ;;
                *'updateWLDevice, device: '*) name_cut 'updateWLDevice, device: ' ', ret =' ;;
                *'setConnectingDeviceName: '*) name_cut 'setConnectingDeviceName: ' '' ;;
                *'showInitPopupBroadcast name: '*) name_cut 'showInitPopupBroadcast name: ' ', ppType' ;;
            esac ;;
        *' CarPlay_: '*|*' TccCarPlay:'*)
            case "$LINE" in
                *'showConnectedOSD deviceName : '*) name_cut 'showConnectedOSD deviceName : ' '' ;;
                *'mWiredDeviceName '*) name_cut 'mWiredDeviceName ' '' ;;
                *'AirPlay session started: '[Ff]'rom='*) name_cut 'rom=' ' D=' ;;
                *' name('*) name_cut ' name(' ') ' ;;
                *'connecting to '*'.local.'*) name_cut 'connecting to ' '.local.' ;;
                *'resolved to: '*'.local.'*) name_cut 'resolved to: ' '.local.' ;;
            esac ;;
        *' Iap2Service: '*)
            case "$LINE" in
                *'mDeviceName '*) name_cut 'mDeviceName ' '' ;;
                *'send Device info name '*) name_cut 'send Device info name ' '' ;;
            esac ;;
        *' dnsmasq'*)
            case "$LINE" in
                *'lease_set_hostname '*) name_cut 'lease_set_hostname ' ', ' ;;
                *'DHCPACK('*)
                    # DHCPACK(iface) address MAC host name: the name is what follows the third word.
                    _d=${LINE#*'DHCPACK('}
                    set -- $_d
                    if [ "$#" -ge 4 ]; then LINE="${LINE%%'DHCPACK('*}DHCPACK($1 $2 $3 <NAME>"; NHITS=$((NHITS + 1)); fi ;;
            esac ;;
    esac
    return 0
}
# Free text may include commas, spaces or a forged second field. Rebuild from a
# numeric allowlist instead of guessing where the destination or device name ends.
private_fields() {
    ll_private_detail_numbers "$LCASE"
    LINE="${LINE%%: *}: <WITHHELD>$LL_DETAIL_NUMBERS"
    WITHHELD=$((WITHHELD+1))
}
sess_number() {
    local _n=${1##+([ $'\t'])} _sign=
    case "$_n" in -*) _n=${_n#-}; _sign=- ;; esac
    case "$_n" in
        ''|*[!0-9]*|??????*) SESS_VALUE=-1 ;;
        *) SESS_VALUE=$_sign$_n ;;
    esac
}
# Session lifecycle in numbers, the stock end reason where stock prints one. CP prints none: the order of its events is all there is.
# Read before the budget, on the cut but not yet masked line: only numbers and the stamp leave it.
fault_put() {
    [ -n "$FAULT_DIR" ] || return 0
    local _family _id _row
    case "$1/$2" in
        cp/end) _family=cp-end; _id=1 ;; aa/end) _family=aa-end; _id=2 ;;
        cp/audio) _family=audio; _id=3 ;; cp/transport) _family=transport; _id=4 ;;
        wifi/link|wifi/ap) _family=wifi; _id=5 ;; usb/bus) _family=usb; _id=6 ;;
        proc/exit) _family=proc; _id=7 ;; *) return 0 ;;
    esac
    _row="$STAMP seg=${DIR##*/} proto=$1 ev=$2 why=$3 a=${4:-0} b=${5:-0} c=${6:-0}${7:+ w=$7}"
    ll_fault_append "$_family" "$_id" "$_row" || return 1
    if [ "${STAMP:0:14}" != "$FAULT_SECOND" ]; then
        [ ! -L "$DIR/fault.mark" ] && print -r -- "$STAMP" 2>/dev/null > "$DIR/fault.mark" || return 1
        FAULT_SECOND=${STAMP:0:14}
    fi
}
sess_put() {
    fault_put "$@" || WRITE_FAILED=$((WRITE_FAILED + 1))
    if [ "$SESS_ROWS" -ge "$SESS_CAP" ]; then
        mv "$DIR/sessions.txt" "$DIR/sessions.txt.1" 2>/dev/null || { WRITE_FAILED=$((WRITE_FAILED + 1)); return 1; }
        SESS_ROWS=0
    fi
    print -r -- "$STAMP sess v=1 proto=$1 ev=$2 why=$3 a=${4:-0} b=${5:-0} c=${6:-0}${8:+ m=$8}${7:+ w=$7}${9:+ $9}" 2>/dev/null >> "$DIR/sessions.txt" || { WRITE_FAILED=$((WRITE_FAILED + 1)); return 1; }
    SESS=$((SESS + 1)); SESS_ROWS=$((SESS_ROWS + 1))
}
# Both cluster tags carry unrestricted title/artist text. Only constant event codes,
# an enumerated mode or booleans and the logcat worker may leave this function.
hud_av_mode() {
    case "$1" in
        NAVIGATION) _HUD_MODE=96 ;; DIPO) _HUD_MODE=115 ;; GPM) _HUD_MODE=116 ;;
        'BLUETOOTH STREAMING') _HUD_MODE=54 ;; FM1) _HUD_MODE=2 ;; FM2) _HUD_MODE=3 ;;
        AM) _HUD_MODE=4 ;; 'USB Audio') _HUD_MODE=49 ;; 'QQ MUSIC') _HUD_MODE=56 ;;
        'MUSIC STREAMING') _HUD_MODE=130 ;;
        GENIE|'GENIE STREAMING'|'GENIE MUSIC') _HUD_MODE=131 ;;
        MELON|'MELON STREAMING'|'MELON MUSIC') _HUD_MODE=132 ;;
        FLO|'JIOSAAVN STREAMING') _HUD_MODE=133 ;;
        VIBE|'VIBE STREAMING'|'VIBE MUSIC') _HUD_MODE=134 ;;
        [0-9]|[0-9][0-9]|[0-9][0-9][0-9]) _HUD_MODE=$((10#$1)) ;;
        *) _HUD_MODE=-1 ;;
    esac
}
hud_av_len() {
    case "$1" in
        [0-9]|[0-9][0-9]|[0-9][0-9][0-9]|[0-9][0-9][0-9][0-9]) _HUD_LEN=$((10#$1)) ;;
        *) _HUD_LEN=-1 ;;
    esac
}
hud_av_note() {
    local _tag=$1 _level=$2 _body=$3 _worker=$4 _why _id _a=-1 _b=-1 _c=-1 _proto=av _tail _pre _post _mode= _cap=60 _HUD_MODE=-1 _HUD_LEN=-1
    case "$_tag/$_level/$_body" in
        'ClusterManager/D/ClusterManager.java('*')::onUpdateClusterWithArtistInfo - onUpdateClusterWithArtistInfo::mode = '*', track = '*', seconds = '*', title = '*', artist = '*', isUserInput = '*|\
        'ClusterManager/D/ClusterManager.java('*')::onUpdateClusterInfo - onUpdateClusterInfo::mode = '*', track = '*', seconds = '*', isUserInput = '*)
            _why=caller _id=0 _a=${_body##*', isUserInput = '} ;;
        'ClusterService/D/updateClusterWithArtistInfo::mode = '*',seconds = '*', title = '*', artist = '*', user input = '*|\
        'ClusterService/D/updateClusterInfo::mode = '*',seconds = '*', title = '*', user input = '*)
            _why=accepted _id=2 _a=${_body##*', user input = '} ;;
        'ClusterService/E/updateClusterWithArtistInfo::mode = '*', current mode = '*|'ClusterService/E/updateClusterInfo::mode = '*', current mode = '*)
            _why=mode _id=4
            hud_av_mode "${_body#*', current mode = '}"
            _b=$_HUD_MODE ;;
        'ClusterService/W/updateClusterWithArtistInfo()::mode = '*', power off('*') or av off('*')'|'ClusterService/W/updateClusterInfo()::mode = '*', power off('*') or av off('*')')
            _why=off _id=5 _tail=${_body#*', power off('}
            case "$_tail" in
                'true) or av off(true)') _b=1 _c=1 ;; 'true) or av off(false)') _b=1 _c=0 ;;
                'false) or av off(true)') _b=0 _c=1 ;; *) return ;;
            esac ;;
        'ClusterService/D/updateClusterWithArtistInfo()::with HU_UserInput(0x01)'|'ClusterService/D/updateClusterInfo()::with HU_UserInput(0x01)')
            # No source mode in this message; even AA can take this branch.
            _why=hu_bit _id=6 _a=1 ;;
        'ClusterService/D/updateClusterWithArtistInfo::call status('*') / TMU call status('*')'|'ClusterService/D/updateClusterInfo::call status('*') / TMU call status('*')')
            _why=call _id=7 _tail=${_body#*'::call status('}
            case "$_tail" in
                'true) / TMU call status(true)') _b=1 _c=1 ;; 'true) / TMU call status(false)') _b=1 _c=0 ;;
                'false) / TMU call status(true)') _b=0 _c=1 ;; *) return ;;
            esac ;;
        'ClusterService/'[DIWE]'/updateFileNameWithArtist::Parameters('*') are same as previous data.'|\
        'ClusterService/'[DIWE]'/updateFileNameWithFolder::Parameters('*') are same as previous data.')
            _why=tp_same _id=27 _a=1 _b=1 ;;
        'ClusterService/'[DIWE]'/updateFilename::Parameters('*') are same as previous data.'|\
        'ClusterService/'[DIWE]'/updateFilename::hasMusicStreamingSignals.. Parameters('*') are same as previous data.')
            _why=tp_same _id=27 _a=1 _b=2 ;;
        'ClusterService/'[DIWE]'/updateFileNameWithArtist::filename is '*', length is '*)
            _why=tp_hud_begin _id=28 _b=202
            case "$_body" in
                *',  artistName is '*)
                    _pre=${_body%',  artistName is '*} _post=${_body##*',  artistName is '}
                    case "$_pre" in *', length is '*) hud_av_len "${_pre##*', length is '}"; _a=$_HUD_LEN ;; esac
                    case "$_post" in *', length is '*) hud_av_len "${_post##*', length is '}"; _c=$_HUD_LEN ;; esac ;;
                *', artist is '*)
                    _pre=${_body%', artist is '*} _post=${_body##*', artist is '}
                    case "$_pre" in *', length is '*) hud_av_len "${_pre##*', length is '}"; _a=$_HUD_LEN ;; esac
                    case "$_post" in *', artistLength is '*) hud_av_len "${_post##*', artistLength is '}"; _c=$_HUD_LEN ;; esac ;;
                *)
                    hud_av_len "${_body##*', length is '}"; _a=$_HUD_LEN ;;
            esac ;;
        'ClusterService/'[DIWE]'/updateFileNameWithFolder::filename is '*', length is '*)
            _why=tp_hud_begin _id=28 _b=203
            case "$_body" in
                *',  folder is '*)
                    _pre=${_body%',  folder is '*} _post=${_body##*',  folder is '}
                    case "$_pre" in *', length is '*) hud_av_len "${_pre##*', length is '}"; _a=$_HUD_LEN ;; esac
                    case "$_post" in *', length is '*) hud_av_len "${_post##*', length is '}"; _c=$_HUD_LEN ;; esac ;;
                *)
                    hud_av_len "${_body##*', length is '}"; _a=$_HUD_LEN ;;
            esac ;;
        'ClusterService/'[DIWE]'/updateFilename::filename is '*', length is '*)
            _why=tp_clu_begin _id=34 _b=-1
            hud_av_len "${_body##*', length is '}"; _a=$_HUD_LEN ;;
        'ClusterService/'[DIWE]'/updateFileNameWithArtist::sendClearTP() will be called'|\
        'ClusterService/'[DIWE]'/updateFileNameWithFolder::sendClearTP() will be called')
            _why=tp_clear _id=29 _a=1 _b=1 ;;
        'ClusterService/'[DIWE]'/updateFilename::sendClearTP() will be called')
            _why=tp_clear _id=29 _a=1 _b=2 ;;
        'ClusterService/'[DIWE]'/'*'Ignore invalid TP Mode('*'CurrentMode('*)
            _why=tp_mode _id=26
            _tail=${_body#*'Ignore invalid TP Mode('}
            _a=${_tail%%'CurrentMode('*}
            _a=${_a%%[.),]*}
            hud_av_mode "$_a"
            _a=$_HUD_MODE
            _tail=${_tail#*'CurrentMode('}
            hud_av_mode "${_tail%%')'*}"
            _b=$_HUD_MODE ;;
        'ClusterService/'[DIWE]'/'*'convertString is Zero!!!'*)
            _why=tp_zero _id=30 _a=1 ;;
        'ClusterService/'[DIWE]'/'*"PIO / OPIO model doesn't send TP / userInput."*)
            _why=tp_reg _id=31 _a=1 ;;
        'ClusterService/'[DIWE]'/'*'isTPModeValidity'*'----> true'*)
            _why=tp_valid _id=35 _a=1 ;;
        'ClusterService/'[DIWE]'/'*'isTPModeValidity'*'----> false'*)
            _why=tp_invalid _id=32 _a=0 ;;
        'ClusterService/'[DIWE]'/'*'sendTPPacket::funcID('*)
            _why=tp_err _id=33
            case "$_body" in
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UHUD_202)'*) _a=202 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UHUD_203)'*) _a=203 ;;
                *'sendTPPacket::funcID(TP_HU_HFname_HUD_73)'*) _a=73 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_44)'*) _a=44 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_45)'*) _a=45 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_46)'*) _a=46 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_14)'*) _a=14 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_198)'*) _a=198 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_39)'*) _a=39 ;;
                *'sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_10)'*) _a=10 ;;
                *) _a=-2 ;;
            esac ;;
        'ClusterService/'[DIWE]'/'*'sendILPacket::funcID('*)
            _why=tp_err _id=33 _a=6 ;;
        'ClusterService/'[DIWE]'/'*'Cluster protocol is null.'*)
            _why=tp_err _id=33 _a=-3 ;;
        'ClusterService/'[DIWE]'/'*'Micom is not initialized!!'*)
            _why=tp_err _id=33 _a=-4 ;;
        *) return ;;
    esac
    case "$_why" in
        caller|accepted|mode|off)
            _tail=${_body#*'::mode = '}
            case "${_tail%%,*}" in
                DIPO) _proto=cp ;;
                'USB Audio') _proto=stock _mode=49 _id=$((_id + 8)) ;;
                'BLUETOOTH STREAMING') _proto=stock _mode=54 _id=$((_id + 14)) ;;
                GPM) _proto=aa _id=$((_id + 20)) ;;
                'QQ MUSIC') _proto=stock _mode=56 _id=$((_id + 36)) ;;
                'MUSIC STREAMING') _proto=stock _mode=130 _id=$((_id + 42)) ;;
                GENIE|'GENIE STREAMING'|'GENIE MUSIC') _proto=stock _mode=131 _id=$((_id + 48)) ;;
                MELON|'MELON STREAMING'|'MELON MUSIC') _proto=stock _mode=132 _id=$((_id + 54)) ;;
                FLO|'JIOSAAVN STREAMING') _proto=stock _mode=133 _id=$((_id + 60)) ;;
                VIBE|'VIBE STREAMING'|'VIBE MUSIC') _proto=stock _mode=134 _id=$((_id + 66)) ;;
                *) return ;;
            esac ;;
    esac
    case "$_why" in
        caller|accepted) case "$_a" in true) _a=1 _id=$((_id + 1)) ;; false) _a=0 ;; *) return ;; esac ;;
    esac
    case "$_why:$_a" in
        caller:0|accepted:0) _cap=12 ;;
        tp_valid:*) _cap=120 ;;
    esac
    if [ "$HUD_AV_MINUTE" != "${STAMP:0:11}" ]; then
        HUD_AV_MINUTE=${STAMP:0:11}
        set -A HUD_AV_COUNTS --
    fi
    if [ "${HUD_AV_COUNTS[_id]:-0}" -ge "$_cap" ]; then HUD_AV_DROPPED=$((HUD_AV_DROPPED + 1)); return; fi
    HUD_AV_COUNTS[_id]=$((HUD_AV_COUNTS[_id]+1))
    sess_put "$_proto" hud_av "$_why" "$_a" "$_b" "$_c" "$_worker" "$_mode"
}
# A worker identifier is local to a filter invocation. The only association is a
# playback Start on the exact logcat PID/TID. Reset on native Stop or session end.
# Eight slots bound both lookup work and memory during churn. Eviction loses attribution.
pcm_worker() {
    local _key=$1 _new=$2 _i=0
    PCM_SLOT=-1 PCM_WORKER=- PCM_TYPE=-1
    case "$_key" in *[!0-9/]*|/*|*/|*/*/*) return ;; esac
    while [ "$_i" -lt 8 ]; do
        if [ "${PCM_THREAD[_i]}" = "$_key" ]; then PCM_SLOT=$_i; break; fi
        _i=$((_i+1))
    done
    if [ "$PCM_SLOT" -lt 0 ] || [ "$_new" = start ]; then
        if [ "$PCM_SLOT" -lt 0 ]; then PCM_SLOT=$((PCM_NEXT % 8)); fi
        PCM_NEXT=$((PCM_NEXT + 1))
        PCM_THREAD[PCM_SLOT]=$_key PCM_ID[PCM_SLOT]=$PCM_NEXT PCM_BOUND[PCM_SLOT]=-1
    fi
    PCM_WORKER=$RESTARTS.${PCM_ID[PCM_SLOT]}
    PCM_TYPE=${PCM_BOUND[PCM_SLOT]}
}

# Preserve individual prompts and the first fault per worker within a bounded
# minute budget, plus the final suppressed observation and its count. Do not let routine
# Start/Stop/Buffering rows evict the independent audio failure journal.
pcm_flush() {
    local _id=0 _saved=$STAMP
    while [ "$_id" -lt "$PCM_KEYS" ]; do
        if [ -n "${PCM_LAST[_id]}" ]; then
            STAMP=${PCM_LAST[_id]}
            sess_put cp pcm_sum "${PCM_REASON[_id]}" "${PCM_VALUE[_id]}" "${PCM_KIND[_id]}" "${PCM_ENDCOUNT[_id]}" "${PCM_W[_id]}"
            PCM_LAST[_id]=
        fi
        _id=$((_id+1))
    done
    STAMP=$_saved PCM_DIRTY=0
}

pcm_note() {
    local _tag=$1 _body=$2 _key=$3 _type=-1 _val=-1 _worker=- _group=pcm _slot _id _why _event _raw _word _ms _frames _tail
    case "$_tag" in
        CarPlay_|CarPlayService)
            case "$_body" in
                *'[ DipoService ] --< StartAudio : NaviSound - DIPOALT') _event=0 _why=navi_start _type=101 _val=1 ;;
                *'[ DipoService ] --< StartAudio : NaviSound - DIPOALT failed') _event=0 _why=navi_start _type=101 _val=0 ;;
                '[ CarPlayService ] onAudioStreamStart() : streamType('*') audioType('*') sampleRate('*')')
                    # logfilter retains the original typed callback independently (domain 2, event 8).
                    # It can bind this emitter only; playback on another TID stays unclassified.
                    ll_audio_callback_type "$_body" || return 1
                    _type=$LL_AUDIO_TYPE
                    pcm_worker "$_key" lookup
                    if [ "$PCM_SLOT" -ge 0 ]; then
                        if [ "$PCM_TYPE" != -1 ] && [ "$PCM_TYPE" != "$_type" ]; then pcm_worker "$_key" start; fi
                        PCM_BOUND[PCM_SLOT]=$_type
                    fi
                    return 0 ;;
                '[ CarPlayService ] onAudioStreamStop() : streamType('*')')
                    # Stop callbacks can come from another thread. Invalidate matching typed workers.
                    ll_audio_callback_type "$_body" || return 1
                    _type=$LL_AUDIO_TYPE
                    _slot=0
                    while [ "$_slot" -lt 8 ]; do
                        case "${PCM_THREAD[_slot]}" in "${_key%/*}/"*)
                            [ "${PCM_BOUND[_slot]}" != "$_type" ] || PCM_BOUND[_slot]=-1 ;;
                        esac
                        _slot=$((_slot+1))
                    done
                    return 0 ;;
                *) return 1 ;;
            esac ;;
        TccCarPlay)
            _body=${_body##+([ $'	'])}
            case "$_body" in
                '[AirPlay] Alt: Buffering complete, '*' ticks late'|'Alt: Buffering complete, '*' ticks late')
                    _event=1 _why=alt_late _type=101
                    _body=${_body#'[AirPlay] '}; _raw=${_body#'Alt: Buffering complete, '}; _ms=${_raw%% *}
                    _raw=${_raw#*' ms ('}; _frames=${_raw%%')'*}; _raw=${_raw#*'), '}; _raw=${_raw%' ticks late'}
                    case "$_ms" in ''|*[!0-9]*|??????*) return 1 ;; esac
                    case "$_frames" in ''|*[!0-9]*|??????????*) return 1 ;; esac
                    [ "$_body" = "Alt: Buffering complete, $_ms ms ($_frames), $_raw ticks late" ] || return 1
                    _word=${_raw#[+-]}
                    case "$_word" in ''|*[!0-9]*|?????????????????????*) return 1 ;; esac
                    _val=${_word##+(0)}; _val=${_val:-0}
                    if [ "${#_val}" -eq 20 ] && [[ "$_val" > 18446744073709551615 ]]; then return 1; fi
                    case "$_raw:$_val" in -*:0) ;; -*) _val=-$_val ;; esac ;;
                *)
                    _body=${_body#'[TccCarPlayAudioTinyALSA] '}
                    case "$_body" in
                        'TccCarPlayAudioTinyALSA_ThreadPlayback() Start : Stream Type('*') channels('*|'TccCarPlayAudioTinyALSA_ThreadPlayback() Stop : Stream Type('*')')
                            _type=${_body#*'Stream Type('}; _type=${_type%%')'*}
                            case "$_type" in 100|101|102) ;; *) _type=-1 ;; esac
                            case "$_body" in *' Start : '*)
                                _event=2 _why=worker_start; pcm_worker "$_key" start
                                [ "$PCM_SLOT" -lt 0 ] || PCM_BOUND[PCM_SLOT]=$_type ;;
                            *)  _event=3 _why=worker_stop; pcm_worker "$_key" stop
                                [ "$PCM_SLOT" -lt 0 ] || PCM_THREAD[PCM_SLOT]= ;;
                            esac
                            _worker=$PCM_WORKER _val=0 ;;
                        'AudioStreamEventWait() : streamType('*') '*' usec with '*'/0x'*)
                            _type=${_body#*'streamType('}; _type=${_type%%')'*}
                            case "$_type" in 100|101|102) ;; *) _type=-1 ;; esac
                            _tail=${_body#*' usec with '}; _tail=${_tail%%+([ $'\t'])}
                            _word=${_tail##*'/0x'}
                            case "$_word" in ''|*[!0-9a-fA-F]*|?????????*) return 1 ;; esac
                            _frames=${_word##+(0)}
                            _raw=${_tail%%/*}
                            [ "$_tail" = "$_raw/0x$_word" ] || return 1
                            _word=${_raw#[+-]}
                            case "$_word" in ''|*[!0-9]*|???????????*) return 1 ;; esac
                            _val=${_word##+(0)}
                            if [ -z "$_val" ]; then
                                [ -z "$_frames" ] || return 1
                                case "$_raw" in -*) return 1 ;; esac
                                [ "$_type" -eq 101 ] || return 0
                                _ms=${_body#*'streamType('}; _ms=${_ms#*') '}; _ms=${_ms%%' usec with '*}
                                case "$_ms" in ''|*[!0-9]*|??????????*) return 1 ;; esac
                                _val=${_ms##+(0)}; _val=${_val:-0}
                                _event=4 _why=wait_usec _group=pcm
                            else
                                [ -n "$_frames" ] || return 1
                                if [ "${#_val}" -eq 10 ]; then
                                    _word=2147483647; case "$_raw" in -*) _word=2147483648 ;; esac
                                    [[ "$_val" > "$_word" ]] && return 1
                                fi
                                case "$_raw" in -*) _val=-$_val ;; esac
                                _event=4 _why=wait_status _group=audio
                            fi ;;
                        'TccCarPlayAudioTinyALSA_ThreadPlayback() : '*|'pcm_write failed retry('*')')
                            _body=${_body#'TccCarPlayAudioTinyALSA_ThreadPlayback() : '}
                            case "$_body" in
                                'pcm_write failed retry('*')')
                                    _why=pcm_write _val=${_body#*'retry('}; _val=${_val%')'}
                                    case "$_val" in 0) _event=7 ;; 1) _event=8 ;; *) _event=9 _val=-1 ;; esac ;;
                                'retry pcm_open('*')... count('*')'|'pcm_open retry')
                                    _event=5 _why=pcm_open_retry
                                    case "$_body" in *'count('*')') _raw=${_body##*'count('}; _raw=${_raw%')'}
                                        case "$_raw" in [0-9]) _val=$_raw ;; esac ;; esac ;;
                                'pcm device open fail('*) _event=6 _why=pcm_open_fail ;;
                                'pcm device open failed('*) _event=6 _why=pcm_open_fail ;;
                                *) return 1 ;;
                            esac
                            pcm_worker "$_key" lookup; _type=$PCM_TYPE _worker=$PCM_WORKER _group=audio ;;
                        *) return 1 ;;
                    esac ;;
            esac ;;
        *) return 1 ;;
    esac
    case "$_type" in 100|101|102) _slot=$((_type - 99)) ;; *) _slot=0 ;; esac
    _id=$((_slot * 10 + _event))
    # wait_usec(101) uses unused slot 1 (alt_late hardcodes type=101 -> 21) so slot 24 stays strictly wait_status(101) errors.
    [ "$_why" != wait_usec ] || _id=1
    if [ "${PCM_TOTAL[_id]}" -lt 2147483647 ]; then PCM_TOTAL[_id]=$((PCM_TOTAL[_id] + 1)); fi
    if [ "${PCM_SEEN[_id]}" != "${STAMP:0:11}" ]; then
        PCM_SEEN[_id]=${STAMP:0:11} PCM_SAMPLES[_id]=0
    fi
    if [ "${PCM_SAMPLES[_id]}" -eq 0 ] || { [ "${PCM_SAMPLES[_id]}" -lt 20 ] &&
            { [ "$_group" = pcm ] || [ "$_worker" != "${PCM_PREV_W[_id]}" ]; }; }; then
        sess_put cp "$_group" "$_why" "$_val" "$_type" "${PCM_TOTAL[_id]}" "$_worker" || return 0
        PCM_SAMPLES[_id]=$((PCM_SAMPLES[_id]+1)) PCM_PREV_W[_id]=$_worker
        SIGNALS=$((SIGNALS+1))
    else
        PCM_LAST[_id]=$STAMP PCM_VALUE[_id]=$_val PCM_REASON[_id]=$_why PCM_KIND[_id]=$_type PCM_W[_id]=$_worker
        PCM_ENDCOUNT[_id]=${PCM_TOTAL[_id]} PCM_DIRTY=1
        SIGNAL_REPEATS=$((SIGNAL_REPEATS+1))
    fi
    PCM_MINUTE=${STAMP:0:11}
    return 0
}

# Only the first identical signal of its class in a logcat minute needs a slot. Session lifecycle
# records above stay independent. No free-form error/peer/process name is an argument to sess_put.
signal_put() {
    local _id=$1 _minute=${STAMP:0:11}
    if [ "${SIGNAL_LAST[_id]}" = "$_minute" ]; then
        SIGNAL_REPEATS=$((SIGNAL_REPEATS + 1)); return
    fi
    sess_put "$2" "$3" "$4" "${5:-0}" || return 1
    SIGNAL_LAST[_id]=$_minute
    SIGNALS=$((SIGNALS + 1))
}
signal_note() {
    local _tag _body _code _v
    set -- ${LINE:19}
    _tag=${4%:}
    _body=${LINE#*: }
    pcm_note "$_tag" "$_body" "$1/$2" && return
    if ll_cp_link_event "$_tag" "$_body"; then
        case "$CPL_EVENT" in
            1) signal_put 72 cp transport screen_timeout; return ;;
            2) signal_put 73 cp screen stopped; return ;;
            3) signal_put 74 cp screen started; return ;;
            4) signal_put 75 cp transport screen_len; return ;;
            5) signal_put 76 cp transport screen_body; return ;;
            6) signal_put 77 cp transport screen_dead; return ;;
            7) signal_put 78 cp transport keepalive_start; return ;;
            8) signal_put 79 cp transport keepalive_stop; return ;;
            9) signal_put 2 cp transport keepalive; return ;;
            10) signal_put 80 cp transport idle_audio "$CPL_VALUE"; return ;;
            12) signal_put 81 cp transport peer_teardown; return ;;
            16) signal_put 82 cp transport keepalive_failed; return ;;
            17) signal_put 83 wifi link excessive_missing_acks; return ;;
            18) signal_put 84 wifi link sta_inactivity; return ;;
        esac
    fi
    case "$_tag" in
        TccCarPlay|CarPlayService|CarPlay_)
            case "$_body" in
                *) LCASE=$_body
                   case "$LCASE" in
                       *keepalive*timeout*|*keepalive*'timed out'*|*keepalive*fail*|*keep-alive*timeout*|*keep-alive*'timed out'*|*keep-alive*fail*) signal_put 2 cp transport keepalive ;;
                       *rtsp*timeout*|*rtsp*'timed out'*|*rtsp*fail*|*rtsp*error*) signal_put 3 cp transport rtsp ;;
                       *socket*'timed out'*|*socket*error*|*socket*fail*|*'connection reset by peer'*|*'broken pipe'*) signal_put 4 cp transport socket ;;
                       *'closing  connection from '*) signal_put 5 cp transport closing ;;
                   esac ;;
            esac ;;
        hostapd|WifiMonitor|wpa_supplicant)
            case "$_body" in
                *AP-STA-DISCONNECTED*|*CTRL-EVENT-DISCONNECTED*) signal_put 6 wifi link peer_down ;;
                *AP-STA-CONNECTED*|*CTRL-EVENT-CONNECTED*) signal_put 7 wifi link peer_up ;;
                *AP-DISABLED*) signal_put 8 wifi ap disabled ;;
                *AP-ENABLED*) signal_put 9 wifi ap enabled ;;
            esac ;;
        WifiService|WifiStateMachine|PhoneProjection|AAProjection)
            case "$_body" in
                *WIFI_AP_STATE_CHANGED*) signal_put 10 wifi ap state_notice ;;
                *'wlan0: link down'*|*'wlan0 link down'*) signal_put 11 wifi link down ;;
            esac ;;
        UsbHostManager|UsbDeviceManager|MountService|PhoneProjectionService)
            case "$_body" in
                *USB_DEVICE_DETACHED*|*'USB device removed'*|*'USB disconnect'*|*'Removed device '*) signal_put 12 usb bus detach ;;
                *'USB reset'*|*'reset USB device'*|*'reset high-speed USB device'*) signal_put 13 usb bus reset ;;
                *USB_DEVICE_ATTACHED*|*'Added device '*) signal_put 14 usb bus attach ;;
            esac ;;
        ActivityManager)
            case "$_body" in
                'Process '*' has died'*) _v=${_body#Process }; _v=${_v%% *} ;;
                *) return ;;
            esac
            case "$_v" in
                com.daudio.app.dipo) _code=1 ;; com.google.android.projection.sink) _code=2 ;;
                com.tcc.iap2server) _code=3 ;; com.daudio.app.phoneprojection) _code=4 ;;
                com.android.bluetooth) _code=5 ;; *) return ;;
            esac
            signal_put "$((14 + _code))" proc exit died "$_code" ;;
    esac
}
# Bounded, allowlisted media and reconnection evidence. Never write a focus client, device or song.
reconnect_put() {
    local _id=$1
    shift
    if [ "$RECONNECT_MINUTE" != "${STAMP:0:11}" ]; then
        RECONNECT_MINUTE=${STAMP:0:11}
        set -A RECONNECT_ROWS --
    fi
    if [ "${RECONNECT_ROWS[_id]:-0}" -ge 24 ]; then RECONNECT_DROPPED=$((RECONNECT_DROPPED + 1)); return; fi
    RECONNECT_ROWS[_id]=$((RECONNECT_ROWS[_id]+1))
    sess_put "$@"
}
reconnect_note() {
    local _tag=$1 _body=$2 _code _state _change _source
    case "$_tag/$_body" in
        'DanpungMedia/media v=2 '*) media_note "$_body" ;;
        'DanpungMedia/media v=1 src='[12]' kind='[0-3]' input='[01]' auto='[01])
            set -- $_body
            case "$3" in src=1) _source=aa ;; src=2) _source=cp ;; esac
            _code=${4#kind=}
            if [ "$_source" = cp ]; then _state=$((24+_code)); else _state=$((20+_code)); fi
            reconnect_put "$_state" "$_source" media_input classified "$_code" "${5#input=}" "${6#auto=}" ;;
        'DanpungPPOwner/cp auto arm gen='*) reconnect_put 2 cp auto armed ;;
        'DanpungPPOwner/cp recovery hold screen') reconnect_put 3 cp auto hold_screen ;;
        'DanpungPPOwner/cp recovery hold vehicle audio mode='*)
            _code=${_body##*mode=}
            case "$_code" in -1|2|3|4|49|54|96|115|116) reconnect_put 4 cp auto hold_source "$_code" ;; esac ;;
        'DanpungPPOwner/cp recovery hold paused') reconnect_put 5 cp auto hold_paused ;;
        'DanpungPPOwner/cp auto enter fallback Z(0) gen='*) reconnect_put 6 cp auto enter ;;
        'DanpungPPOwner/cp auto enter already_fg gen='*) reconnect_put 7 cp auto foreground ;;
        'DanpungPPOwner/cp auto enter teardown gen='*|'DanpungPPOwner/cp auto enter blocked gen='*) reconnect_put 8 cp auto enter_blocked ;;
        'DanpungPPOwner/cp auto play sent gen='*' main='[01]) reconnect_put 9 cp auto play "${_body##* main=}" ;;
        'DanpungPPOwner/cp auto play noop_playing gen='*) reconnect_put 10 cp auto playing ;;
        'DanpungPPOwner/cp auto play focus_denied gen='*) reconnect_put 11 cp auto focus_denied ;;
        'DanpungPPOwner/cp auto play teardown gen='*|'DanpungPPOwner/cp auto play blocked gen='*) reconnect_put 12 cp auto play_blocked ;;
        'BTCMService/<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - '*', N: '*', P:'*', R: '*|\
        'BTCMService/<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - '*', N: '*', P:'*', R: '*)
            case "$_body" in *' HFP-'*) _code=hfp ;; *) _code=a2dp ;; esac
            _state=${_body##*', N: '}; _state=${_state%%', P:'*}
            case "$_state" in [0-3]) reconnect_put 13 bt profile "$_code" "$_state" ;; esac ;;
        'CarPlay_/[ DipoService ] onChangeScreenMode() Screen: '*)
            _state=${_body#*'Screen: '}; _state=${_state%% *}
            case "$_state" in ENABLE) _code=1 ;; DISABLE) _code=0 ;; SAME) _code=2 ;; *) return ;; esac
            reconnect_put 14 cp screen mode "$_code" ;;
        'CarPlay_/[ DipoService ] onPlayStartCommand() start DipoActivity') reconnect_put 15 cp screen play_command ;;
        'CarPlay_/[ DipoService ] requestMusicStart() mIsMusicAudioFocusGained: '*)
            case "${_body##* }" in true) _code=1 ;; false) _code=0 ;; *) return ;; esac
            reconnect_put 16 cp focus held "$_code" ;;
        'CarPlay_/[ DipoService ] '*mMusicAudioFocusListener*AudioManager.AUDIOFOCUS_LOSS*) reconnect_put 17 cp focus lost ;;
        'MediaFocusControl/'*'AudioFocus  requestAudioFocus() from '*|'MediaFocusControl/'*'AudioFocus  abandonAudioFocus() from '*)
            case "$_body" in *' requestAudioFocus() from '*) _change=request ;; *) _change=abandon ;; esac
            case "${_body#*'AudioFocus() from '}" in
                *com.daudio.app.dipo.*) _code=2 ;; *com.google.android.projection.sink.*) _code=1 ;;
                *com.mnsoft.navi.*) _code=3 ;; *com.android.bluetooth.*) _code=4 ;;
                *com.daudio.app.radio.*) _code=8 ;; *) _code=7 ;;
            esac
            reconnect_put 18 av focus "$_change" "$_code" ;;
    esac
}

# Fail closed on extra fields, free text, oversized values and noncanonical numeric forms.
# Every private string has already been discarded before a session row can be written.
media_note() {
    local _body=$1 _source _key _value _fields= _kind _why _input _auto _id _extra=
    [ "${#_body}" -le 224 ] || return
    set -- $_body
    case "$#" in 16) ;; 18) _extra='dir phone_titles' ;; *) return ;; esac
    shift 2
    for _key in src raw_src changed active state has_pos dur_ok key_ms kind why input auto keys titles $_extra; do
        _value=${1#*=}
        [ "$1" = "$_key=$_value" ] || return
        case "$_key:$_value" in
            src:1) _source=aa ;; src:2) _source=cp ;;
            raw_src:-1|raw_src:[012]|state:-1|state:[0-4]) ;;
            changed:[01]|active:[01]|has_pos:[01]|dur_ok:[01]) ;;
            input:[01]) _input=$_value ;; auto:[01]) _auto=$_value ;;
            kind:[0-4]) _kind=$_value ;; why:[0-9]|why:1[0-8]) _why=$_value ;;
            key_ms:-1) ;;
            dir:[012]) ;;
            key_ms:*|keys:*|titles:*|phone_titles:*)
                case "$_value" in ''|*[!0-9]*|0?*|???????*) return ;; esac
                [ "$_key" != key_ms ] || [ "${#_value}" -le 5 ] || return ;;
            *) return ;;
        esac
        _fields="${_fields:+$_fields }$_key=$_value"
        shift
    done
    _id=$((32 + _why))
    [ "$_source" = cp ] || _id=$((_id+20))
    reconnect_put "$_id" "$_source" media_input decision "$_kind" "$_input" "$_auto" '' '' "$_fields"
}
sess_note() {
    local _v _a _b _c
    set -- ${LINE:19}
    case "${4%:}" in CarPlayService|CarPlay_|AAProjection|GalReceiver|PhoneProjection) ;; *) return 1 ;; esac
    case "$LINE" in
        *'[ CarPlayService ] onSessionCreated()'*|*'[ CarPlayService ] onSessionStarted()'*) set -A PCM_THREAD -- ;;
        *'[ CarPlayService ] onSessionFailed()'*|*'[ CarPlayService ] onSessionFinalized()'*)
            if ll_nav_end_matches "$1/$2" "${LINE#*: }"; then set -A PCM_THREAD --; fi ;;
    esac
    case "$LINE" in
        *'[ CarPlayService ] onSessionCreated()'*) sess_put cp created - ;;
        *'[ CarPlayService ] onSessionInitialized()'*) sess_put cp initialized - ;;
        *'[ CarPlayService ] onSessionFailed()'*) sess_put cp end failed ;;
        *'[ CarPlayService ] onSessionStarted() : transportType('*)
            _v=${LINE##*transportType\(}; sess_number "${_v%%\)*}"; sess_put cp start - "$SESS_VALUE" ;;
        *'[ CarPlayService ] onSessionFinalized() : transportType('*)
            _v=${LINE##*transportType\(}; sess_number "${_v%%\)*}"; sess_put cp end finalized "$SESS_VALUE" ;;
        *'[ CarPlayService ] onSessionFinalized()'*) sess_put cp end finalized -1 ;;
        *'[ CarPlayService ] startCarPlay()'*) sess_put cp request start ;;
        *'[ CarPlayService ] stopCarPlay()'*) sess_put cp request stop ;;
        *'[ CarPlayService ] connectCarPlay()') sess_put cp request connect ;;
        *'[ CarPlayService ] disconnectCarPlay()'*) sess_put cp request disconnect ;;
        *'GalReceiver : ByeByeRequest from phone, reason:'*)
            sess_number "${LINE##*reason:}"; sess_put aa end byebye_phone "$SESS_VALUE" ;;
        *'GalReceiver : ByeByeResponse from phone'*) sess_put aa end byebye_answered ;;
        *'GalReceiverService : MSG_REQ_BYEBYE'*) sess_put aa end byebye_unit ;;
        *'GalReceiver : AA ping timed out!! ['*)
            _v=${LINE##*out!! \[}; sess_number "${_v%%\]*}"; sess_put aa end ping "$SESS_VALUE" ;;
        *'==> onDisconnected retry='*' errno='*' session='*)
            _v=${LINE##*errno=}; sess_number "${_v%% *}"; _a=$SESS_VALUE
            case "$LINE" in *' retry=true '*) _b=1 ;; *) _b=0 ;; esac
            case "$LINE" in *' session=USB'*) _c=1 ;; *' session=Wireless'*) _c=2 ;; *) _c=0 ;; esac
            sess_put aa end disconnect "$_a" "$_b" "$_c" ;;
        *'Wireless << setGpmStatus: '*)
            sess_number "${LINE##*setGpmStatus: }"; sess_put aa status gpm "$SESS_VALUE" 2 ;;
        *'USB << setGpmStatus: '*)
            sess_number "${LINE##*setGpmStatus: }"; sess_put aa status gpm "$SESS_VALUE" 1 ;;
        *) return 1 ;;
    esac
    return 0
}

open_ring || exit 74
# Statistics can lag the last write if the unit lost power. Bound the real file
# on reattach independently of the persisted cumulative statistics.
if [ -f "$DIR/sessions.txt" ]; then
    while IFS= read -r _row; do SESS_ROWS=$((SESS_ROWS + 1)); [ "$SESS_ROWS" -lt "$SESS_CAP" ] || break; done < "$DIR/sessions.txt"
fi
# What the current file holds is not known after a restart without statistics: it starts over as the next one.
if [ -s "$DIR/detail.txt" ] && [ "${FILE_L[0]}" -eq 0 ]; then FILE_L[0]=1; rotate; fi
TOKENS=$BURST IAP_TOKENS=$IAP_BURST SEC= SEC_T=0 ALT_EXEMPT_SEC=0 NEED_STATS=0
NONBLANK="*[! "$'\t'"-]*"
while IFS= read -r LINE || [ -n "$LINE" ]; do
    INPUT=$((INPUT + 1))
    # Every 256 input lines the statistics are written at the next live line, measured against its own stamp.
    [ "$((INPUT & 255))" -ne 0 ] || NEED_STATS=1
    case "$LINE" in
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]' '*) ;;
        *) SHAPE=$((SHAPE + 1)); continue ;;
    esac
    STAMP=${LINE:0:18}
    _day=${STAMP%% *}
    if [ -n "$EPOCH_TOKEN" ]; then
        ll_epoch_live
        case "$?" in 0) ;; 2) REATTACH=1 REATTACH_DAY=$_day; break ;; *) SKIPPED=$((SKIPPED + 1)); continue ;; esac
    else
        case "$LINE" in *' DanpungLogEpoch: '*) continue ;; esac
        if [ -n "$SKIP_FLOOR_DAY" ]; then
            ll_skip_live "$_day" "$SKIP_INCLUSIVE"
            case "$?" in 0) ;; 2) REATTACH=1 REATTACH_DAY=$_day; break ;; *) SKIPPED=$((SKIPPED + 1)); continue ;; esac
        fi
    fi
    if [ "$NEED_STATS" -eq 1 ]; then NEED_STATS=0; stats 1 "$STAMP" >/dev/null 2>&1; fi
    PROCESSED_STAMP=$STAMP
    _display_diag=0
    case "$LINE" in *cpuisync*|*aacompact*|*danpung-info-appear*|*danpung-appearance*)
        # 잘린 줄이나 임의 접두가 상세 원문 저장 경로로 돌아가지 않도록 먼저 검사한다.
        [ "${#LINE}" -le 512 ] || { SHAPE=$((SHAPE + 1)); continue; }
        set -- ${LINE%%: *}
        if [ "$#" -ne 6 ] || ! display_uint "$3" 9999999 || ! display_uint "$4" 9999999 ||
                ! display_diag "$6" "$5" "${LINE#*: }"; then
            SHAPE=$((SHAPE + 1)); continue
        fi
        LINE="$STAMP $3 $4 $5 $6: $DISPLAY_DIAG"; _display_diag=1 ;;
        *DanpungLane*)
            # 이 태그의 기존 차선 메시지는 자유 텍스트를 포함할 수 있다.
            set -- ${LINE%%: *}
            case "$6" in DanpungLane|DanpungLane:*) SHAPE=$((SHAPE + 1)); continue ;; esac ;;
    esac
    case "$LINE" in *TccCarPlay:*danpung-cp-link*)
        set -- ${LINE:19:64}
        if [ "${4%:}" = TccCarPlay ] && ll_cp_link_message "${LINE#*: }"; then
            sess_put cp link summary 0 0 0 '' '' "$LL_CP_LINK_MESSAGE"
        fi
        continue ;;
    esac
    case "$LINE" in
        *CarPlayService:*onSession*|*CarPlayService:*onAudioStream*|*CarPlay_:*DIPOALT*|*TccCarPlay:*'Alt:'*|*TccCarPlay:*'Alt audio setting up '*|*TccCarPlay:*'ThreadPlayback()'*|*TccCarPlay:*'danpung-nav-audio v=1 '*|*TccCarPlay:*'danpung-nav-audio v=2 '*|*TccCarPlay:*'danpung-nav-audio v=3 '*)
            set -- ${LINE:19:64}
            if ll_nav_event "${4%:}" "${LINE#*: }" "$STAMP" "$1/$2" && [ "$NAV_EMIT" -eq 1 ]; then
                sess_put cp navaudio summary 0 0 0 '' '' "$NAV_SUMMARY"
            fi ;;
    esac
    if [ "$PCM_DIRTY" -ne 0 ] && [ "$PCM_MINUTE" != "${STAMP:0:11}" ]; then pcm_flush; fi
    # 원문에는 자유 텍스트와 피어 주소가 들어갈 수 있다. 절단 전에 코드만 저장한다.
    case "${LINE:19:64}" in *DanpungBt*)
        set -- ${LINE:19:64}
        if [ "${4%:}" = DanpungBt ]; then
            if [ "$3" = I ] && ll_bt_guard_event "${LINE#*: }"; then
                signal_put "$((86+BT_GUARD_EVENT))" bt guard fired "$BT_GUARD_EVENT"
            fi
            continue
        fi ;;
    esac
    LCASE=$LINE
    case "$LCASE" in *'airplay session ended:'*|*'### failure: -6722'*|*'teardown '*|*'received teardown'*)
        set -- ${LINE:19:64}
        case "${4%:}" in TccCarPlay|CarPlay_)
            if ll_cp_link_event "${4%:}" "${LINE#*: }"; then
                case "$CPL_EVENT" in
                    12) signal_put 81 cp transport peer_teardown; continue ;;
                    19|20)
                        # 같은 분에 재연결된 두 세션의 종료 사유도 각각 보존한다.
                        _why=session_ended
                        [ "$CPL_EVENT" != 19 ] || _why=session_died
                        sess_put cp transport "$_why" "$CPL_VALUE" && SIGNALS=$((SIGNALS+1))
                        continue ;;
                esac
            fi
            case "$LCASE" in *'airplay session ended:'*|*'### failure: -6722'*) continue ;; esac ;;
        esac ;;
    esac
    case "${LINE:19:64}" in *DanpungPPOwner*|*DanpungMedia*|*BTCMService*|*CarPlay_:*|*MediaFocusControl*)
        set -- ${LINE:19:64}
        reconnect_note "${4%:}" "${LINE#*: }"
        case "${4%:}" in DanpungPPOwner|DanpungMedia|MediaFocusControl) continue ;; esac ;;
    esac
    # Consume every message from these tags before truncation, string matching or raw storage.
    case "${LINE:19:64}" in *' ClusterService:'*|*' ClusterManager:'*|*' ClusterManager '*|*' ClusterService '*)
        set -- ${LINE:19:64}
        case "${4%:}" in
            ClusterManager|ClusterService)
                case "$1" in ''|*[!0-9]*|????????*) continue ;; esac
                case "$2" in ''|*[!0-9]*|????????*) continue ;; esac
                hud_av_note "${4%:}" "$3" "${LINE#*: }" "$1.$2"
                continue ;;
        esac ;;
    esac
    # The stock AA/DiPO media writers include free-form song and artist strings.
    # Inspect before truncation; withholding the record also covers spoofed delimiters.
    if ll_private_detail_field "$LCASE"; then
        private_fields
    else case "$LCASE" in
        *title*|*artist*|*album*|*songinfo*|*mediainfo*|*metadata*|*musicinfo*|*splitscreenmusic*|*avwidget*filename*|*trackname*|*songname*|*musicname*)
            WITHHELD=$((WITHHELD+1)); continue ;;
    esac; fi
    # 절단 경계에 걸친 식별자도 감추되 숫자 전용 세션·신호 추출은 보존한다.
    _private_id=0
    ll_private_detail_identity "${LINE:19}" && _private_id=1
    _cut=0
    if [ "${#LINE}" -gt 512 ]; then LINE=${LINE:0:512}; _cut=1; fi
    # Session lines before the budget: sessions.txt gets their numbers and the line itself costs no token, so no flood takes them.
    _sess=0
    case "$LINE" in *CarPlayService*|*ByeBye*|*'ping timed out'*|*onDisconnected*|*setGpmStatus*) sess_note && _sess=1 ;; esac
    case "$LCASE" in
        *'screen stream timeout'*|*'sender went dead.'*|*'onscreen'*'()'*|*'keep alive'*|*'keep-alive'*|*keepalive*|*'idle timeout after '*|*'teardown '*|\
        *'threadplayback()'*|*'pcm_write failed'*|*'audiostreameventwait()'*|*'alt: buffering complete,'*|*'startaudio : navisound - dipoalt'*|*'onaudiostreamstart()'*|*'onaudiostreamstop()'*|*rtsp*|*socket*|*'reset by peer'*|*'broken pipe'*|*'closing  connection'*|\
        *ap-sta-*|*ctrl-event-*|*ap-enabled*|*ap-disabled*|*'disconnected due to excessive missing acks'*|*'disassociated due to inactivity'*|*wifi_ap_state_changed*|*'link down'*|*' has died'*|*usbhostmanager*|*usbdevicemanager*)
            signal_note ;;
    esac
    # These additional sources are numeric-only, even for a line that did not match a signal.
    case "$LINE" in *UsbHostManager*|*UsbDeviceManager*|*WifiService*)
        set -- ${LINE:19}
        case "${4%:}" in UsbHostManager|UsbDeviceManager|WifiService) continue ;; esac ;;
    esac
    # Refill by the logcat seconds that passed since the last new second, not by one a new second: a quiet 15 s earns 15 s.
    # A clock that went back, or a jump of more than a day, counts as one second. Runs once a logcat second, not once a line.
    if [ "${LINE:0:14}" != "$SEC" ]; then
        _t=$((10#${LINE:6:2} * 3600 + 10#${LINE:9:2} * 60 + 10#${LINE:12:2})) _el=1
        if [ -n "$SEC" ]; then
            _el=$((_t - SEC_T))
            [ "${LINE:0:5}" = "${SEC:0:5}" ] || _el=$((_el + 86400))
            [ "$_el" -ge 1 ] && [ "$_el" -le 86400 ] || _el=1
        fi
        SEC=${LINE:0:14} SEC_T=$_t ALT_EXEMPT_SEC=0
        [ "$_el" -le "$BURST" ] || _el=$BURST
        TOKENS=$((TOKENS + _el * RATE)); [ "$TOKENS" -le "$BURST" ] || TOKENS=$BURST
        IAP_TOKENS=$((IAP_TOKENS + _el * IAP_RATE)); [ "$IAP_TOKENS" -le "$IAP_BURST" ] || IAP_TOKENS=$IAP_BURST
    fi
    # Drop per-byte SPP write dumps before the rate-limit bucket so they never starve CarPlay_/DipoService logs.
    case "$LINE" in
        *' '[VDIWEF]' HfDeviceBTCMSppApi'*': Valid byte:'*) DUMPS=$((DUMPS + 1)); continue ;;
    esac
    # Preserve bounded CarPlay Alt-audio and appearance (day/night) milestones (up to 16/s together) so TBT bursts
    # cannot rate-drop them: the Core's ### danpung-appearance result and the stock SetNightMode/setNightMode lines.
    if [ "$_sess" -eq 0 ] && [ "$ALT_EXEMPT_SEC" -lt 16 ]; then
        case "$LINE" in
            *' '[VDIWEF]' CarPlayService:'*'onAudioStream'*'streamType(101)'*|\
            *' '[VDIWEF]' CarPlay_:'*'NaviSound - DIPOALT'*|\
            *' '[VDIWEF]' TccCarPlay:'*'Alt audio setting up '*|\
            *' '[VDIWEF]' TccCarPlay:'*'Alt: '*|\
            *' '[VDIWEF]' TccCarPlay:'*'Stream Type(101)'*|\
            *' '[VDIWEF]' TccCarPlay:'*'AudioStreamEventWait() : streamType(101)'*|\
            *' '[VDIWEF]' TccCarPlay:'*'danpung-nav-audio v='*|\
            *' '[VDIWEF]' TccCarPlay:'*'Jitter Buffer Discard Excess'*|\
            *' '[VDIWEF]' TccCarPlay: ### danpung-appearance '*|*' '[VDIWEF]' TccCarPlay: ### danpung-info-appear '*|\
            *' I DanpungTheme: cpuisync v=1 '*|*' I DanpungLane: aacompact v=1 '*|\
            *' '[VDIWEF]' '*'SetNightMode'*|*' '[VDIWEF]' '*'setNightMode'*)
                ALT_EXEMPT_SEC=$((ALT_EXEMPT_SEC + 1))
                _sess=1 ;;
        esac
    fi
    # One token a line from its bucket. Nothing more is read of a line that has none.
    if [ "$_sess" -eq 1 ]; then
        SESS_EXEMPT=$((SESS_EXEMPT + 1))
    else
        case "$LINE" in
            *' '[VDIWEF]' iAP2    :'*|*' '[VDIWEF]' iAP2:'*)
                # An empty or dashes-only iAP2 line (the stock trace's spacers) carries nothing and costs nothing.
                _m=${LINE#*' iAP2'}; _m=${_m#*:}
                case "$_m" in $NONBLANK) ;; *) BLANK=$((BLANK + 1)); continue ;; esac
                if [ "$IAP_TOKENS" -le 0 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); IAP_DROPPED=$((IAP_DROPPED + 1)); continue; fi
                IAP_TOKENS=$((IAP_TOKENS - 1)) ;;
            *)
                if [ "$TOKENS" -le 0 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); continue; fi
                TOKENS=$((TOKENS - 1)) ;;
        esac
    fi
    [ "$_cut" -eq 0 ] || CUT=$((CUT + 1))
    # A stock iAP2 hex dump holds the Wi-Fi passphrase and link keys in hex and in text. Nothing sets those properties; this holds if anything does.
    case "$LINE" in
        *'< Dump '*|*' '[0-9A-F][0-9A-F][0-9A-F][0-9A-F]':  '[0-9A-F][0-9A-F]' '*|*$PAIRS*) DUMPS=$((DUMPS + 1)); continue ;;
    esac
    LCASE=$LINE
    if [ "$_private_id" -eq 1 ] || ll_private_network_text "$LCASE"; then
        LINE="$STAMP <WITHHELD>"
        LCASE=$LINE
        WITHHELD=$((WITHHELD + 1))
    fi
    case "$LCASE" in
        *wifimacaddress*|*$SPACED_MAC*|\
        *linkkey*|*link_key*|*'link key'*|*privatekey*|*private_key*|*'private key'*|*secret*|*-----begin*|*authtoken*|*auth_token*|\
        *access_token*|*refresh_token*|*session_key*|*sessionkey*|*imei[=:' ']*|*imsi[=:' ']*|*iccid[=:' ']*|*meid[=:' ']*|\
        *0x4301*|*msgtype[=:' ']*17153*|*messageid[=:' ']*17153*|*cpc-airplay*|*danpung-theme.reply*|\
        *deviceid[=:' ']*|*publickey[=:' ']*|*' pi='*|*' pi:'*|*' pi '*|*$B64*)
            LINE="${LINE%%: *}: <WITHHELD>"
            WITHHELD=$((WITHHELD + 1)) ;;
    esac
    case "$LINE" in
        *' ActivityManager: '*)
            case "$LINE" in
                *': Start proc '*|*': START u'*|*': Process '*' has died'*|*': Killing '*|*': ANR in '*|*': Force finishing '*|*': Scheduling restart '*|*': No longer want '*|*': <WITHHELD>') ;;
                *) AM_DROPPED=$((AM_DROPPED + 1)); continue ;;
            esac ;;
    esac
    NHITS=0 HITS=0
    case "$LINE" in
        *' BTCM'*|*' LocalBluetoothManager: '*|*' AAProjection: '*|*' PhoneProjection: '*|*' CarPlay_: '*|*' TccCarPlay:'*|*' Iap2Service: '*|*' dnsmasq'*)
            if ! mask_names; then
                LINE="${LINE%%: *}: <WITHHELD>"
                WITHHELD=$((WITHHELD + 1))
            elif [ "$NHITS" -ne 0 ]; then
                NAMED=$((NAMED + 1))
            fi ;;
    esac
    case "$LINE" in
        *$MAC*|*$PMAC*|*$PMAC2*|*[!*][*][*][*]*|*$D9*|*$HEX16*|*$X12*|*$LL6*|*$SERIAL*)
            # 검증된 외관 완료 행의 serial은 전송 순번이다.
            if [ "$_display_diag" -eq 0 ] && ! mask_line; then
                LINE="$STAMP <WITHHELD mask failed>"
                WITHHELD=$((WITHHELD + 1))
            fi ;;
    esac
    [ "$((HITS + NHITS))" -eq 0 ] || MASKED=$((MASKED + 1))
    SIZE=$((${#LINE} + 1))
    if [ "$((FILE_B[0] + SIZE))" -gt "$FILE_CAP" ] || [ "${FILE_L[0]}" -ge "$FILE_LINES_CAP" ]; then rotate || { WRITE_FAILED=$((WRITE_FAILED + 1)); continue; }; fi
    if print -ru4 -- "$LINE" 2>/dev/null; then
        STORED=$((STORED + 1)); STORED_BYTES=$((STORED_BYTES + SIZE))
        FILE_L[0]=$((FILE_L[0] + 1)); FILE_B[0]=$((FILE_B[0] + SIZE))
        [ "$FIRST_STAMP" != none ] || FIRST_STAMP=$STAMP
    else
        WRITE_FAILED=$((WRITE_FAILED + 1))
    fi
    LAST_STAMP=$STAMP
done
finish
print -r -- ok 2>/dev/null > "$DIR/detail.done.tmp" && mv "$DIR/detail.done.tmp" "$DIR/detail.done" 2>/dev/null
if [ "$REATTACH" -eq 1 ]; then
    ll_request_reattach reattach.detail "$REATTACH_DAY" >/dev/null 2>&1
    exit 76
fi
exit 0
