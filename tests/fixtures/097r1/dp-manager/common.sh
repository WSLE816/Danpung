# Danpung log v2 shared helpers. Sourced from a fixed path by control.sh and logd.sh.
# Android 4.4 mksh: no wc tail sed tr head awk cut sort find xargs expr basename printf busybox.
# (/data/nemesis/danpung-log) keep their existing paths so upgrades migrate cleanly.
# Reduce native messages to enums; addresses and free text never leave this function.
LL_CP_LINK_FIELDS='v gen ka_prof ka_err lp_neg first_end end_err scr_phase scr_exp scr_got scr_err grace_try grace_ok grace_fail grace_cancel dt_scr_end_ms dt_rtsp_ms dt_aud_ms dt_scr_ms'
# Shared wire/disk contract. Check decimal magnitudes lexically before the R43
# arithmetic parser could wrap. Only the three OEM status fields accept INT_MIN.
ll_cp_link_fields_ok() {
    local _line=$1 _key _v _digits _limit _glob=0
    [ "${#_line}" -le 512 ] || return 1
    case "$-" in *f*) ;; *) set -f; _glob=1 ;; esac
    set -- $_line
    [ "$_glob" -eq 0 ] || set +f
    [ "$#" -eq 19 ] && [ "$*" = "$_line" ] || return 1
    for _key in $LL_CP_LINK_FIELDS; do
        _v=${1#*=}; [ "$1" = "$_key=$_v" ] || return 1; shift
        case "$_key" in
            v) [ "$_v" = 1 ] || return 1; continue ;;
            ka_prof) case "$_v" in [0-3]) continue ;; *) return 1 ;; esac ;;
            lp_neg) case "$_v" in [01]) continue ;; *) return 1 ;; esac ;;
            first_end) case "$_v" in [0-4]) continue ;; *) return 1 ;; esac ;;
            scr_phase) case "$_v" in [0-5]) continue ;; *) return 1 ;; esac ;;
            gen) [ "$_v" != 0 ] || return 1 ;;
            dt_*) [ "$_v" != -1 ] || continue ;;
        esac
        _digits=$_v _limit=2147483647
        case "$_key:$_v" in *_err:-*) _digits=${_v#-}; _limit=2147483648; [ "$_digits" != 0 ] || return 1 ;; esac
        case "$_digits" in ''|*[!0-9]*|0?*|???????????*) return 1 ;; esac
        if [ "${#_digits}" -eq 10 ] && [[ "$_digits" > "$_limit" ]]; then return 1; fi
    done
    return 0
}
ll_cp_link_message() {
    local _msg=${1##+([ $'\t'])}
    case "$_msg" in '[AirPlay] '*) _msg=${_msg#'[AirPlay] '} ;; esac
    case "$_msg" in 'danpung-cp-link '*) ;; *) return 1 ;; esac
    _msg=${_msg#'danpung-cp-link '}; _msg=${_msg%%+([ $'\t'])}
    ll_cp_link_fields_ok "$_msg" || return 1
    LL_CP_LINK_MESSAGE=$_msg
}
ll_cp_link_event() {
    local _body _n
    typeset -l _body
    _body=$2
    CPL_EVENT=0 CPL_VALUE=0
    case "$1" in
        CarPlayService)
            case "$_body" in
                '[ carplayservice ] onscreentimeout()') CPL_EVENT=1 ;;
                '[ carplayservice ] onscreenstopped()') CPL_EVENT=2 ;;
                '[ carplayservice ] onscreenstarted()') CPL_EVENT=3 ;;
                *) return 1 ;;
            esac ;;
        TccCarPlay|CarPlay_)
            case "$_body" in
                *'screen stream timeout - len'*) CPL_EVENT=4 ;;
                *'screen stream timeout - body'*) CPL_EVENT=5 ;;
                *'sender went dead. stopping.'*) CPL_EVENT=6 ;;
                *'keep alive'*timeout*|*'keep-alive'*timeout*|*keepalive*timeout*|*'keep alive'*'timed out'*|*'keep-alive'*'timed out'*|*keepalive*'timed out'*) CPL_EVENT=9 ;;
                *'keep alive'*fail*|*'keep-alive'*fail*|*keepalive*fail*) CPL_EVENT=16 ;;
                *'keep alive'*start*|*'keep-alive'*start*|*keepalive*start*|*start*'keep alive'*|*start*'keep-alive'*|*start*keepalive*) CPL_EVENT=7 ;;
                *'keep alive thread exit'*|*'keep alive finalized'*|*'keep alive'*stop*|*'keep-alive'*stop*|*keepalive*stop*|*stop*'keep alive'*|*stop*'keep-alive'*|*stop*keepalive*) CPL_EVENT=8 ;;
                *'idle timeout after '*' seconds with no audio'*)
                    _n=${_body##*'idle timeout after '}; _n=${_n%%' seconds with no audio'*}
                    case "$_n" in ''|*[!0-9]*|??????*) return 1 ;; esac
                    CPL_VALUE=$((10#$_n)); CPL_EVENT=10 ;;
                *'closing  connection from '*|*'control socket closed'*|*'connection reset by peer'*|*'broken pipe'*) CPL_EVENT=11 ;;
                *'recv teardown '*|*'received teardown'*|*'rtsp request: teardown '*|*'rtsp request teardown '*|*'] teardown '*rtsp/*) CPL_EVENT=12 ;;
                *) return 1 ;;
            esac ;;
        hostapd|WifiMonitor|wpa_supplicant)
            case "$1/$_body" in
                hostapd/*'disconnected due to excessive missing acks'*) CPL_EVENT=17 ;;
                hostapd/*'disassociated due to inactivity'*) CPL_EVENT=18 ;;
                *ap-sta-disconnected*|*ctrl-event-disconnected*) CPL_EVENT=13 ;;
                *ap-sta-connected*|*ctrl-event-connected*) CPL_EVENT=14 ;;
                *ap-disabled*) CPL_EVENT=15 ;; *) return 1 ;; esac ;;
        *) return 1 ;;
    esac
}
# Off-thread audio summaries shared by the basic and detail collectors. A codec
# is observed in SETUP; the setting alone does not identify a negotiated codec.
ll_nav_reset() {
    NAV_MODE=-1 NAV_POLICY=-1 NAV_WAKE=-1 NAV_CODEC=-1 NAV_HZ=-1 NAV_CH=-1 NAV_STARTS=0 NAV_REBUF=0
    NAV_GRACE=-1 NAV_RETRY0=0 NAV_RETRY1=0 NAV_FIRST=-1 NAV_MIN=-1 NAV_MAX=-1
    NAV_WORKER= NAV_NATIVE_REBUF=-1 NAV_PART=-1 NAV_FULL=-1 NAV_INIT_MS=-1 NAV_SUMMARY=
}
ll_nav_value() {
    NAV_SUMMARY="gen=$NAV_GEN mode=$NAV_MODE codec=$NAV_CODEC hz=$NAV_HZ ch=$NAV_CH alt_starts=$NAV_STARTS alt_rebuf=$NAV_REBUF alt_grace=$NAV_GRACE alt_pcm_retry0=$NAV_RETRY0 alt_pcm_retry1=$NAV_RETRY1 alt_first_buf_min_ms=$NAV_MIN alt_first_buf_max_ms=$NAV_MAX native_rebuf=$NAV_NATIVE_REBUF policy=$NAV_POLICY wake=$NAV_WAKE part=$NAV_PART full=$NAV_FULL init_ms=$NAV_INIT_MS"
}
ll_nav_millis() {
    local _stamp=$1
    NAV_MS=$(((10#${_stamp:6:2}*3600+10#${_stamp:9:2}*60+10#${_stamp:12:2})*1000+10#${_stamp:15:3}))
}
# V039 logs the stream type on the thread that handled Start. A Stop may come
# from a control thread in the same process. Only accept the complete numeric callback.
ll_audio_callback_type() {
    local _body=$1 _type _tail _kind _hz
    _type=${_body#*'streamType('}; _type=${_type%%')'*}
    case "$_type" in 100|101|102) ;; *) return 1 ;; esac
    case "$_body" in
        '[ CarPlayService ] onAudioStreamStop() : streamType('*) [ "$_body" = "[ CarPlayService ] onAudioStreamStop() : streamType($_type)" ] || return 1 ;;
        '[ CarPlayService ] onAudioStreamStart() : streamType('*)
            _tail=${_body#*') audioType('}; _kind=${_tail%%')'*}
            _hz=${_tail#*') sampleRate('}; _hz=${_hz%')'}
            case "$_kind/$_hz" in [0-5]/@(8000|16000|24000|32000|44100|48000)) ;; *) return 1 ;; esac
            [ "$_body" = "[ CarPlayService ] onAudioStreamStart() : streamType($_type) audioType($_kind) sampleRate($_hz)" ] || return 1 ;;
        *) return 1 ;;
    esac
    LL_AUDIO_TYPE=$_type
}
ll_nav_end_matches() {
    local _sender=$1 _body=$2
    [ -z "$NAV_SESSION_SENDER" ] && return 0
    [ "${_sender%/*}" = "${NAV_SESSION_SENDER%/*}" ] || return 1
    [ "$_sender" != "$NAV_RETIRED_SENDER" ] || [ "$_sender" = "$NAV_SESSION_SENDER" ] || return 1
    case "$_body" in *'transportType('[01]')') [ "${_body##*'transportType('}" = "$NAV_TRANSPORT" ] ;; *) return 0 ;; esac
}
ll_nav_event() {
    local _body=${2##+([ $'\t'])} _v _c _rate _ch _delta _g _r _m _p _w
    NAV_EMIT=0
    case "$1/$_body" in
        'CarPlayService/[ CarPlayService ] onSessionStarted() : transportType('[01]')')
            NAV_RETIRED_SENDER=
            [ "${NAV_ACTIVE:-0}" -ne 1 ] || NAV_RETIRED_SENDER=$NAV_SESSION_SENDER
            NAV_SESSION_SENDER=$4 NAV_TRANSPORT=${_body##*'transportType('}
            NAV_GEN=$((${NAV_GEN:-0}+1)); ll_nav_reset; NAV_ACTIVE=1 ;;
        'CarPlayService/[ CarPlayService ] onSessionFinalized()'*)
            [ "${NAV_ACTIVE:-0}" -eq 1 ] || return 1
            ll_nav_end_matches "$4" "$_body" || return 1
            NAV_EMIT=1 NAV_ACTIVE=0 NAV_WORKER= NAV_FIRST=-1 ;;
        *) [ "${NAV_ACTIVE:-0}" -eq 1 ] || return 1
           [ "${4%/*}" = "${NAV_SESSION_SENDER%/*}" ] || return 1
           case "$1/$_body" in
            'CarPlayService/[ CarPlayService ] onAudioStreamStart() '*)
                ll_audio_callback_type "$_body" || return 1
                if [ "$LL_AUDIO_TYPE" -eq 101 ]; then NAV_WORKER=$4
                elif [ "$NAV_WORKER" = "$4" ]; then NAV_WORKER=
                else return 1; fi ;;
            'CarPlayService/[ CarPlayService ] onAudioStreamStop() '*)
                ll_audio_callback_type "$_body" && [ "$LL_AUDIO_TYPE" -eq 101 ] || return 1
                [ -n "$NAV_WORKER" ] || return 1
                NAV_WORKER= NAV_FIRST=-1 NAV_EMIT=1 ;;
            'CarPlay_/'*'[ DipoService ] --< StartAudio : NaviSound - DIPOALT')
                ll_nav_millis "$3"; NAV_FIRST=$NAV_MS NAV_STARTS=$((NAV_STARTS+1)) ;;
            'TccCarPlay/[AirPlay] Alt audio setting up '*)
                _v=${_body#*'Alt audio setting up '}; _v=${_v%% *}
                _c=${_v%%/*}; _v=${_v#*/}; _rate=${_v%%/*}; _ch=${_v#*/}
                case "$_rate/$_ch" in 44100/[12]|48000/[12]|16000/1|24000/1) ;; *) return 1 ;; esac
                case "$_c" in OPUS|Opus) NAV_CODEC=1 ;; PCM|LPCM) NAV_CODEC=2 ;; AAC-LC) NAV_CODEC=3 ;; *) NAV_CODEC=-1 ;; esac
                NAV_HZ=$_rate NAV_CH=$_ch ;;
            'TccCarPlay/[AirPlay] Alt: Re-buffering:'*) NAV_REBUF=$((NAV_REBUF+1)) ;;
            'TccCarPlay/[AirPlay] Alt: Buffering complete,'*)
                [ "$NAV_FIRST" -ge 0 ] || return 1
                ll_nav_millis "$3"; _delta=$((NAV_MS-NAV_FIRST)); NAV_FIRST=-1
                [ "$_delta" -ge 0 ] || _delta=$((_delta+86400000))
                [ "$_delta" -le 120000 ] || return 1
                if [ "$NAV_MIN" -lt 0 ] || [ "$_delta" -lt "$NAV_MIN" ]; then NAV_MIN=$_delta; fi
                if [ "$_delta" -gt "$NAV_MAX" ]; then NAV_MAX=$_delta; fi ;;
            'TccCarPlay/'*'ThreadPlayback() Start : Stream Type(101)'*) NAV_WORKER=$4 ;;
            'TccCarPlay/'*'ThreadPlayback() Start : Stream Type('*)
                [ "$NAV_WORKER" = "$4" ] || return 1; NAV_WORKER= ;;
            'TccCarPlay/'*'ThreadPlayback() : pcm_write failed retry('[01]')'*)
                [ "$NAV_WORKER" = "$4" ] || return 1
                case "$_body" in *'retry(0)'*) NAV_RETRY0=$((NAV_RETRY0+1)) ;; *) NAV_RETRY1=$((NAV_RETRY1+1)) ;; esac ;;
            'TccCarPlay/'*'ThreadPlayback() Stop : Stream Type(101)'*)
                [ "$NAV_WORKER" = "$4" ] || return 1
                NAV_WORKER=
                NAV_FIRST=-1 NAV_EMIT=1 ;;
            'TccCarPlay/'*'danpung-nav-audio v=3 policy='*|'TccCarPlay/'*'danpung-nav-audio v=2 policy='*|'TccCarPlay/'*'danpung-nav-audio v=1 mode='*)
                _v=${_body#*'danpung-nav-audio '}
                _v=${_v%%+([ $'\t'])}
                set -- $_v
                _p=-1 _m=-1 _c=-1 _w=-1 _pt=-1 _fl=-1 _im=-1
                case "$1:$#" in
                    v=3:11)
                        _p=${2#policy=} _c=${3#codec=}
                        _rate=${4#hz=} _ch=${5#ch=} _r=${6#rebuf=} _g=${7#grace=} _w=${8#wake=}
                        _pt=${9#part=} _fl=${10#full=} _im=${11#init_ms=}
                        [ "$_v" = "v=3 policy=$_p codec=$_c hz=$_rate ch=$_ch rebuf=$_r grace=$_g wake=$_w part=$_pt full=$_fl init_ms=$_im" ] || return 1
                        case "$_w" in ''|*[!0-9]*|???????*) return 1 ;; esac
                        case "$_pt" in ''|*[!0-9]*|???????*) return 1 ;; esac
                        case "$_fl" in ''|*[!0-9]*|???????*) return 1 ;; esac
                        case "$_im" in ''|*[!0-9]*|???????*) return 1 ;; esac
                        [ "$((10#$_im))" -le 120000 ] || return 1
                        case "$_p/$_c/$_rate/$_ch" in [01]/[012]/*|2/1/48000/1) ;; *) return 1 ;; esac ;;
                    v=2:8)
                        _p=${2#policy=} _c=${3#codec=}
                        _rate=${4#hz=} _ch=${5#ch=} _r=${6#rebuf=} _g=${7#grace=} _w=${8#wake=}
                        [ "$_v" = "v=2 policy=$_p codec=$_c hz=$_rate ch=$_ch rebuf=$_r grace=$_g wake=$_w" ] || return 1
                        case "$_w" in ''|*[!0-9]*|???????*) return 1 ;; esac
                        case "$_p/$_c/$_rate/$_ch" in [01]/[012]/*|2/1/48000/1) ;; *) return 1 ;; esac ;;
                    v=1:6)
                        _m=${2#mode=} _rate=${3#hz=} _ch=${4#ch=} _r=${5#rebuf=} _g=${6#grace=}
                        [ "$_v" = "v=1 mode=$_m hz=$_rate ch=$_ch rebuf=$_r grace=$_g" ] || return 1
                        case "$_m" in [012]) ;; *) return 1 ;; esac ;;
                    *) return 1 ;;
                esac
                case "$_rate/$_ch" in 48000/[12]|44100/[12]|16000/1|24000/1) ;; *) return 1 ;; esac
                case "$_r" in ''|*[!0-9]*|???????*) return 1 ;; esac
                case "$_g" in ''|*[!0-9]*|???????*) return 1 ;; esac
                NAV_MODE=$_m NAV_POLICY=$_p NAV_HZ=$_rate NAV_CH=$_ch NAV_EMIT=1
                if [ "$_p" -ge 0 ]; then
                    case "$_c" in 1|2) NAV_CODEC=$_c ;; *) NAV_CODEC=-1 ;; esac
                    [ "$NAV_WAKE" -ge 0 ] || NAV_WAKE=0
                    NAV_WAKE=$((NAV_WAKE+10#$_w))
                fi
                [ "$NAV_GRACE" -ge 0 ] || NAV_GRACE=0
                [ "$NAV_NATIVE_REBUF" -ge 0 ] || NAV_NATIVE_REBUF=0
                NAV_GRACE=$((NAV_GRACE+10#$_g)); NAV_NATIVE_REBUF=$((NAV_NATIVE_REBUF+10#$_r))
                if [ "$_im" -ge 0 ]; then
                    [ "$NAV_PART" -ge 0 ] || NAV_PART=0
                    [ "$NAV_FULL" -ge 0 ] || NAV_FULL=0
                    NAV_PART=$((NAV_PART+10#$_pt)); NAV_FULL=$((NAV_FULL+10#$_fl)); NAV_INIT_MS=$((10#$_im))
                fi ;;
            *) return 1 ;;
           esac ;;
    esac
    ll_nav_value
}
LL_ID=danpung
LL_SERVICE=$LL_ID/dp-logd
LL_APP=/data/nemesis/apps/$LL_ID
LL_BIN=$LL_APP/dp-manager
LL_LP_TARGETS=$LL_BIN/livepatch-targets.txt
LL_LP_OUT=/data/nemesis/livepatch/out
LL_LP_TABLE=/data/nemesis/livepatch/table
LL_LP_PKG_STATUS=/data/nemesis/livepatch/pkg/$LL_ID/status
LL_ROOT=/data/nemesis/danpung-log
LL_RUN=$LL_ROOT/run
LL_SEG=$LL_ROOT/seg
LL_SPOOL=$LL_ROOT/spool
LL_FAULTS=$LL_ROOT/faults
LL_BEFORE=$LL_ROOT/before
LL_SESSION=$LL_ROOT/session
LL_SEQ=$LL_ROOT/seq
LL_MARKS=$LL_ROOT/marks.txt
LL_MARKS_SAVE=$LL_ROOT/marks.save
LL_SCENARIO=$LL_ROOT/scenario.state
LL_LOST=$LL_ROOT/lost
LL_PAUSED=$LL_RUN/paused
LL_STOP_WALL=$LL_RUN/stop.wall
LL_NEMESIS=/system/xbin/nemesis
LL_CONF_DIR=/data/nemesis/danpung-control
LL_CONF=$LL_CONF_DIR/settings.conf
LL_TXN=$LL_CONF_DIR/settings.txn
LL_TXN_OLD=$LL_CONF_DIR/settings.txn.old
LL_TXN_NEW=$LL_CONF_DIR/settings.txn.new
LL_SETTINGS_LOCK=$LL_CONF_DIR/settings.lock
# Dev mode, set at install from DANPUNG-DEV.ini (post.sh) or from USB in the app (control.sh dev-from-usb). Valid only
# for the installed BUILD, so a file another build left reads as release. "배포판으로 전환" (dev-off) removes it.
LL_DEV_MODE=$LL_CONF_DIR/dev.mode
# Read by the AA library in the sink app at each link start: the app's uid needs the 755 folder and a 644 file.
LL_AA_FILE=$LL_CONF_DIR/aa_version
# The native tap, in every build, does nothing until it sees this file. Its output goes under the AA app's own files:
# the one place that process is known to write.
LL_RAW_FLAG=$LL_CONF_DIR/aaraw.on
LL_RAW_FILE=/data/data/com.google.android.projection.sink/files/danpung-aa-raw
# C1: the climate setting's native gate. Theme can also require the shared protocol through its independent flag.
# Written from cp_climate; DiPO's uid needs the 755 folder and a 644 file.
LL_CPC_FLAG=$LL_CONF_DIR/cpclimate.on
# C2: the theme gate is independent of climate. Runtime identity and reply files stay in DiPO's private directory.
LL_THEME_FLAG=$LL_CONF_DIR/cptheme.on
LL_THEME_FILES=/data/data/com.daudio.app.dipo/files
# AA Car Control layout: preset 1..7 (no file is preset 1) or custom v2:<fanMode>:<leftCsv>:<rightCsv>.
# Available in both release and dev modes; preserved across update/uninstall and reset to 1 only by defaults. 755 dir + 644 file for GPM uid.
LL_CC_LAYOUT=$LL_CONF_DIR/cc.layout
# The session guard's state in the AA app's own files (DanpungCcGuard: one line of numbers, and its rename partner).
# The AA process sees the aa_climate property only at a session start, so the app's "off, then on" would not reach a
# guard that stopped the declaration: set aa_climate and the defaults remove the two files here.
LL_CC_FILES=/data/data/com.google.android.projection.sink/files
LL_CC_GUARD=danpung-cc-guard
# The broad CP and connection capture has the same switch: this flag stands, a logger runs, the app's detail_log is on.
# Its own logcat, for the numeric pipeline must neither see these lines nor share a fate with them. Tag notes: docs/technical/manager-operations.md.
# E1: HfDeviceBTCMSppApi is the stock Bluetooth app's SPP listener (start, accept, close, which side closed); DanpungBt is our bt_relisten line.
LL_DETAIL_TAGS='CarPlay_:D TccCarPlay:V CarPlayService:V DiPOManager:V iAP2:V Iap2Service:V Iap2EaNative:V EV6CPWL:V EV6CPWL.iap:V
 PhoneProjection:V AAProjection:V GalReceiver:V BTCMStateMachine:V BTCMService:V A2dpStateMachine:V HeadsetStateMachine:V
 HfDeviceBTCMSppApi:V DanpungBt:V DanpungClimate:V DanpungTheme:V
 LocalBluetoothManager:V BTUtils:V BluetoothEventManager:V WifiMonitor:V WifiStateMachine:V wpa_supplicant:V hostapd:V dnsmasq:V Tethering:V
 MicomAudioManager:V MediaFocusControl:V AudioService:V ActivityManager:I WifiService:I UsbHostManager:I UsbDeviceManager:I
 ClusterManager:D ClusterService:D DanpungPPOwner:I DanpungMedia:I'
# Stock text lines of each iAP2 control message: names and numbers. Read at the next iAP2ClientStart, so no broadcast into the iAP2 server.
# Never persist.iap2.debug.log or persist.iap2.dump.*: those write every link byte to logcat, Wi-Fi passphrase and link keys included.
LL_IAP2_PROPS='persist.iap2.debug.dbg persist.iap2.debug.data persist.iap2.dbg.control persist.iap2.data.control'
LL_IAP2_SAVED=$LL_RUN/iap2.saved
LL_BUDGET_KIB=65536
LL_MAX_SEGMENTS=200
# Under pressure a closed segment with at most this much navigation and event text goes before any other.
LL_SPARSE_KIB=8
LL_SPOOL_MAX=8
LL_FREE_FLOOR_MIB=64
LL_MARKS_MAX=256

# ':' is a special builtin: a failed redirect on it ends the whole shell and no error handler runs.
# stderr goes first so that a failed open prints nothing; the same order holds for every redirect here.
ll_touch() { print -n 2>/dev/null > "$1"; }
# Input is one lower-case log line. Match the key itself, including quoted,
# tab-separated and vendor-prefixed forms, before any part of the value is kept.
# Match before truncation, candidate-file copying or rate limiting. Both callers
# supply a lowercase copy and discard every free-form value in a matching row.
ll_private_detail_field() {
    case "$1" in
        *destination*name*|*cross*road*name*|*after*maneuver*road*name*|*maneuver*description*|*showdevicechangebroadcast*|*connection*name*|*connecteddevice*name*) return 0 ;;
        *) return 1 ;;
    esac
}
ll_private_detail_numbers() {
    local _text=${1#*: } _key _v _label _count=0 _glob=0
    LL_DETAIL_NUMBERS=
    _text=${_text//[,\;\|=:\{\}\[\]]/ }
    case "$-" in *f*) ;; *) set -f; _glob=1 ;; esac
    set -- $_text
    [ "$_glob" -eq 0 ] || set +f
    while [ "$#" -gt 1 ] && [ "$_count" -lt 16 ]; do
        _key=$1; shift
        case "$_key" in
            distance|mdistanceremaing|mdistanceremaining|mdistancetonextmaneuver) _label=distance ;;
            direction|mdirection|turn|turncode|mturncode|mmaneuvertype) _label=$_key ;;
            pptype|transfertype|status|mrouteguidancestate) _label=$_key ;;
            *) continue ;;
        esac
        _v=$1
        case "$_v" in ''|*[!0-9]*|????????*) continue ;; esac
        LL_DETAIL_NUMBERS="$LL_DETAIL_NUMBERS $_label=$_v"; _count=$((_count+1)); shift
    done
}
ll_private_network_text() {
    case "$1" in
        *ssid*|*psk*|*passphrase*|*password*|*passwd*|*presharedkey*|*pre_shared_key*|*pre-shared*|*wep_key*|*sae_*|*wlx[0-9a-f][0-9a-f]*)
            return 0 ;;
        *.*.*.*)
            case "$1" in *+([0-9]).+([0-9]).+([0-9]).+([0-9])*) return 0 ;; esac ;;
    esac
    case "$1" in
        *::*)
            case " $1 " in
                *[!a-z0-9_:]*([0-9a-f:])::*([0-9a-f:])[!a-z0-9_:]*|*:+([0-9a-f])*([0-9a-f:])::*([0-9a-f:])[!a-z0-9_:]*|*:::+([0-9a-f:])[!a-z0-9_:]*) return 0 ;;
            esac ;;
    esac
    case "$1" in
        *:*:*:*:*:*:*:*)
            case "$1" in *+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f])*) return 0 ;; esac ;;
    esac
    return 1
}
ll_getprop() { getprop "$1" 2>/dev/null; }
ll_boot_ok() { [ "$(ll_getprop sys.boot_completed)" = 1 ]; }
ll_onebin_model() {
    local _t1 _t2 _m1= _m2= _td _m= _d _root= _hits=0 _bad_dir=0 _found= _glob=0
    _t1=$(ll_getprop ro.mobis.targetdir)
    _t2=$(ll_getprop ro.mobis.onebindir)
    if [ -n "$_t1" ]; then
        _td=$_t1
        while [ "${_td%/}" != "$_td" ]; do _td=${_td%/}; done
        case "$_td" in
            /system/onebin/?*) _m1=${_td#/system/onebin/} ;;
            ''|*/*) _m1=unreadable ;;
            *) _m1=$_td ;;
        esac
        case "$_m1" in car_region|.|..|*[!A-Za-z0-9._-]*) _m1=unreadable ;; esac
        [ "${#_m1}" -le 32 ] || _m1=unreadable
    fi
    if [ -n "$_t2" ]; then
        _td=$_t2
        while [ "${_td%/}" != "$_td" ]; do _td=${_td%/}; done
        case "$_td" in
            /system/onebin/?*) _m2=${_td#/system/onebin/} ;;
            ''|*/*) _m2=unreadable ;;
            *) _m2=$_td ;;
        esac
        case "$_m2" in car_region|.|..|*[!A-Za-z0-9._-]*) _m2=unreadable ;; esac
        [ "${#_m2}" -le 32 ] || _m2=unreadable
    fi
    if [ -n "$_t1" ] && [ -n "$_t2" ]; then
        if [ "$_m1" = unreadable ] || [ "$_m2" = unreadable ]; then
            print -r -- unreadable
        elif [ "$_m1" != "$_m2" ]; then
            print -r -- ambiguous
        else
            print -r -- "$_m1"
        fi
        return 0
    elif [ -n "$_t1" ]; then
        print -r -- "$_m1"
        return 0
    elif [ -n "$_t2" ]; then
        print -r -- "$_m2"
        return 0
    fi
    case "$-" in *f*) set +f; _glob=1 ;; esac
    for _d in /system/onebin/*; do
        _root=${_d%/*}
        [ -d "$_d" ] && [ ! -L "$_d" ] || continue
        _found=${_d##*/}
        case "$_found" in car_region|''|.|..) continue ;; esac
        case "$_found" in *[!A-Za-z0-9._-]*) _bad_dir=1; continue ;; esac
        _hits=$((_hits + 1))
        _m=$_found
    done
    [ "$_glob" -eq 0 ] || set -f
    if [ -n "$_root" ] && [ -L "$_root" ]; then
        _m=unreadable
    elif [ "$_hits" -eq 0 ]; then
        if [ "$_bad_dir" -ne 0 ]; then
            _m=unreadable
        elif [ -n "$_root" ] && [ -d "$_root" ] && [ ! -r "$_root" ]; then
            _m=unreadable
        else
            _m=none
        fi
    elif [ "$_hits" -eq 1 ] && [ "$_bad_dir" -eq 0 ] && [ "${#_m}" -le 32 ]; then
        :
    else
        _m=ambiguous
    fi
    print -r -- "$_m"
}
ll_climate_scope() {
    local _p _m _i
    if [ "$#" -ge 1 ]; then _p=$1; else _p=$(ll_getprop ro.build.product); fi
    if [ "$#" -ge 2 ]; then _m=$2; else _m=$(ll_onebin_model); fi
    if [ "$#" -ge 3 ]; then _i=$3; else _i=$(ll_getprop ro.build.version.incremental); fi
    case "$_p" in ''|.|..|*[!A-Za-z0-9._-]*) _p=none ;; esac
    [ "${#_p}" -le 64 ] || _p=none
    case "$_m" in ''|.|..|*[!A-Za-z0-9._-]*) _m=none ;; esac
    [ "${#_m}" -le 32 ] || _m=none
    case "$_i" in ''|.|..|*[!A-Za-z0-9._-]*) _i=none ;; esac
    [ "${#_i}" -le 64 ] || _i=none
    print -r -- "$_p|$_m|$_i"
}
ll_product_tier() {
    local _p _m _head _var _rest _vtag _vrem _vsub _vdate _vnum _newer
    _p=${1:-$(ll_getprop ro.build.product)}
    case "$_p" in ''|*[!A-Z0-9_.]*) print -r -- unsupported; return 0 ;; esac
    case "$_p" in *.*) _head=${_p%%.*}; _rest=${_p#*.} ;; *) print -r -- unsupported; return 0 ;; esac
    case "$_head" in ''|*[!A-Z0-9_]*) print -r -- unsupported; return 0 ;; esac
    case "$_rest" in KOR.*) _rest=${_rest#KOR.} ;; *) print -r -- unsupported; return 0 ;; esac
    case "$_rest" in *.*) _var=${_rest%%.*}; _rest=${_rest#*.} ;; *) print -r -- unsupported; return 0 ;; esac
    case "$_var" in ''|*[!A-Z0-9_]*) print -r -- unsupported; return 0 ;; esac
    case "$_rest" in
        V039.[0-9][0-9][0-9].[0-9][0-9][0-9][0-9][0-9][0-9]|\
        V0[4-9][0-9].[0-9][0-9][0-9].[0-9][0-9][0-9][0-9][0-9][0-9]|\
        V[1-9][0-9][0-9].[0-9][0-9][0-9].[0-9][0-9][0-9][0-9][0-9][0-9]) ;;
        *) print -r -- unsupported; return 0 ;;
    esac
    _vtag=${_rest%%.*}; _vrem=${_rest#*.}
    _vsub=${_vrem%%.*}; _vdate=${_vrem#*.}
    _vnum=${_vtag#V}
    _newer=0
    if [ "$((10#$_vnum))" -gt 39 ]; then
        _newer=1
    elif [ "$((10#$_vdate))" -gt 260902 ]; then
        _newer=1
    elif [ "$((10#$_vdate))" -eq 260902 ] && [ "$((10#$_vsub))" -gt 1 ]; then
        _newer=1
    fi
    _m=${2:-$(ll_onebin_model)}
    case "$_m" in
        none) ;;
        ''|_*|*[!a-z0-9_]*) print -r -- unsupported; return 0 ;;
        *_kr) [ "${#_m}" -le 32 ] || { print -r -- unsupported; return 0; } ;;
        *) print -r -- unsupported; return 0 ;;
    esac
    case "$_p" in
        NEEV.KOR.*|AX1.KOR.*|CEEV.KOR.*|NX4.KOR.*|ECOHMC.KOR.*|ECOHMCSE.KOR.*|HYUNDAI.KOR.*) ;;
        *)
            case "$_m" in
                none|neev_kr|ax1_kr|nx4_kr|ceev_kr) print -r -- unsupported; return 0 ;;
            esac ;;
    esac
    case "$_p" in
        NEEV.KOR.0000.V039.001.260902|NEEV.KOR.S5W_M.V039.001.260902)
            case "$_m" in neev_kr|none) print -r -- verified ;; *) print -r -- unsupported ;; esac
            return 0 ;;
        AX1.KOR.0000.V039.001.260902|AX1.KOR.S5W_M.V039.001.260902)
            case "$_m" in ax1_kr|none) print -r -- verified ;; *) print -r -- unsupported ;; esac
            return 0 ;;
        CEEV.KOR.0000.V039.001.260902|CEEV.KOR.S5W_M.V039.001.260902)
            case "$_m" in ceev_kr|none) print -r -- verified ;; *) print -r -- unsupported ;; esac
            return 0 ;;
        NX4.KOR.0000.V039.001.260902|NX4.KOR.S5W_M.V039.001.260902)
            case "$_m" in nx4_kr|none) print -r -- verified ;; *) print -r -- unsupported ;; esac
            return 0 ;;
        ECOHMC.KOR.0000.V039.001.260902|ECOHMC.KOR.S5W_M.V039.001.260902)
            case "$_m" in
                neev_kr) print -r -- verified ;;
                none|ax1_kr|nx4_kr|ceev_kr) print -r -- unsupported ;;
                *_kr) print -r -- compat ;;
                *) print -r -- unsupported ;;
            esac
            return 0 ;;
        ECOHMCSE.KOR.0000.V039.001.260902|ECOHMCSE.KOR.S5W_M.V039.001.260902)
            case "$_m" in
                ceev_kr) print -r -- verified ;;
                none|neev_kr|ax1_kr|nx4_kr) print -r -- unsupported ;;
                *_kr) print -r -- compat ;;
                *) print -r -- unsupported ;;
            esac
            return 0 ;;
        HYUNDAI.KOR.0000.V039.001.260902|HYUNDAI.KOR.S5W_M.V039.001.260902)
            case "$_m" in
                ax1_kr|nx4_kr) print -r -- verified ;;
                none|neev_kr|ceev_kr) print -r -- unsupported ;;
                *_kr) print -r -- compat ;;
                *) print -r -- unsupported ;;
            esac
            return 0 ;;
        NEEV.KOR.0000.V040.001.261103)
            case "$_m" in neev_kr) print -r -- verified ;; *) print -r -- unsupported ;; esac
            return 0 ;;
        NEEV.KOR.*|AX1.KOR.*|CEEV.KOR.*|NX4.KOR.*|ECOHMC.KOR.*|ECOHMCSE.KOR.*|HYUNDAI.KOR.*)
            [ "$_newer" -eq 1 ] || { print -r -- unsupported; return 0; }
            case "$_head:$_m" in
                NEEV:neev_kr|NEEV:none|AX1:ax1_kr|AX1:none|\
                CEEV:ceev_kr|CEEV:none|NX4:nx4_kr|NX4:none) print -r -- compat ;;
                ECOHMC:ax1_kr|ECOHMC:nx4_kr|ECOHMC:ceev_kr|\
                ECOHMCSE:neev_kr|ECOHMCSE:ax1_kr|ECOHMCSE:nx4_kr|\
                HYUNDAI:neev_kr|HYUNDAI:ceev_kr) print -r -- unsupported ;;
                ECOHMC:*_kr|ECOHMCSE:*_kr|HYUNDAI:*_kr) print -r -- compat ;;
                *) print -r -- unsupported ;;
            esac ;;
        *) print -r -- compat ;;
    esac
}
ll_product_ok() {
    case "$(ll_product_tier)" in verified|compat) return 0 ;; esac
    return 1
}
ll_root_ok() { case "$(id 2>/dev/null)" in uid=0\(*) return 0 ;; esac; return 1; }
# 1.6 is no file, the library's own default. mv: the library sees the old value or the new one, whole.
ll_dev_on() {
    local _line _build
    [ -f "$LL_DEV_MODE" ] && [ ! -L "$LL_DEV_MODE" ] && [ ! -L "$LL_CONF_DIR" ] || return 1
    [ ! -L "$LL_APP" ] && [ ! -L "$LL_APP/BUILD" ] || return 1
    IFS= read -r _line 2>/dev/null < "$LL_DEV_MODE" || return 1
    IFS= read -r _build 2>/dev/null < "$LL_APP/BUILD" || return 1
    _build=${_build%% *}
    [ -n "$_build" ] && [ "$_line" = "v=1 build=$_build" ]
}
ll_aa_write() {
    local _tmp=$LL_AA_FILE.tmp.$$
    [ ! -L "$LL_CONF_DIR" ] && [ ! -d "$LL_AA_FILE" ] || return 1
    if [ "$1" = 1.6 ]; then
        rm -f "$LL_AA_FILE" 2>/dev/null
        [ ! -e "$LL_AA_FILE" ] && [ ! -L "$LL_AA_FILE" ]
        return
    fi
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    print -r -- "$1" 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null
    mv "$_tmp" "$LL_AA_FILE" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
# C1: on writes the CarPlay climate gate flag, anything else removes it. The library reads it at each CarPlay session.
ll_cpc_all_off_clear() {
    local _name _file
    if [ ! -f "$LL_CPC_FLAG" ] && [ ! -f "$LL_THEME_FLAG" ] && [ -d "$LL_THEME_FILES" ] && [ ! -L "$LL_THEME_FILES" ]; then
        for _name in danpung-cpc.ready danpung-cpc.ready.tmp danpung-cpc.caps danpung-cpc.caps.tmp cpc-vs-0.key cpc-vs-0.key.tmp cpc-vs-1.key cpc-vs-1.key.tmp cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp; do
            _file=$LL_THEME_FILES/$_name
            [ ! -f "$_file" ] && [ ! -L "$_file" ] || rm -f "$_file" 2>/dev/null || return 1
        done
    fi
    return 0
}
ll_cpc_flag() {
    local _tmp=$LL_CPC_FLAG.tmp.$$
    [ ! -L "$LL_CONF_DIR" ] && [ ! -d "$LL_CPC_FLAG" ] || return 1
    if [ "$1" != on ]; then
        rm -f "$LL_CPC_FLAG" 2>/dev/null || return 1
        ll_cpc_all_off_clear || return 1
        [ ! -e "$LL_CPC_FLAG" ] && [ ! -L "$LL_CPC_FLAG" ]
        return
    fi
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    print -r -- on 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null
    mv "$_tmp" "$LL_CPC_FLAG" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
# Remove the gate before runtime files so an in-flight native call stops using them. The Java writer also checks
# the gate around its atomic rename. Exact owned names only; neither cleanup nor USB collection reads their contents.
ll_theme_flag() {
    local _tmp=$LL_THEME_FLAG.tmp.$$ _name _file _had_theme=0
    [ ! -L "$LL_CONF_DIR" ] && [ ! -d "$LL_THEME_FLAG" ] || return 1
    if [ "$1" != on ]; then
        if [ -e "$LL_THEME_FLAG" ] || [ -L "$LL_THEME_FLAG" ]; then _had_theme=1; fi
        rm -f "$LL_THEME_FLAG" 2>/dev/null || return 1
        if [ -d "$LL_THEME_FILES" ] && [ ! -L "$LL_THEME_FILES" ]; then
            for _name in danpung-theme.ready danpung-theme.ready.tmp danpung-theme.reply danpung-theme.reply.tmp cpc-airplay cpc-airplay.tmp cpc-airplay.keep cpc-vs-3.key cpc-vs-3.key.tmp danpung-theme.gate danpung-theme.gate.tmp; do
                _file=$LL_THEME_FILES/$_name
                [ ! -f "$_file" ] && [ ! -L "$_file" ] || rm -f "$_file" 2>/dev/null || return 1
            done
            if [ "$_had_theme" = 1 ] || [ ! -f "$LL_CPC_FLAG" ]; then
                for _name in cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp; do
                    _file=$LL_THEME_FILES/$_name
                    [ ! -f "$_file" ] && [ ! -L "$_file" ] || rm -f "$_file" 2>/dev/null || return 1
                done
            fi
        fi
        ll_cpc_all_off_clear || return 1
        [ ! -e "$LL_THEME_FLAG" ] && [ ! -L "$LL_THEME_FLAG" ]
        return
    fi
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null || return 1
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    print -r -- on 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LL_THEME_FLAG" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
# Strict shared AA CarControl layout validator: preset 1..7 or v2:<stepper|compact>:<leftCsv|->:<rightCsv|->.
# Pure mksh parameter expansion (zero heredocs, zero external commands). Mirrors ClimateLayoutSpec.isValidSpec().
ll_cc_layout_valid() {
    local _s=$1 _rest _fan _left _right _side _tok _seen=" " _count=0
    case "$_s" in
        1|2|3|4|5|6|7) return 0 ;;
    esac
    [ "${#_s}" -le 200 ] || return 1
    case "$_s" in
        v2:*:*:*) ;;
        *) return 1 ;;
    esac
    case "$_s" in
        *[!A-Za-z0-9_,:-]*) return 1 ;;
    esac
    _rest=${_s#v2:}
    _fan=${_rest%%:*}; _rest=${_rest#*:}
    case "$_fan" in
        stepper|compact) ;;
        *) return 1 ;;
    esac
    case "$_rest" in
        *:*:*) return 1 ;;
        *:*) ;;
        *) return 1 ;;
    esac
    _left=${_rest%%:*}
    _right=${_rest#*:}
    [ -n "$_left" ] && [ -n "$_right" ] || return 1
    for _side in "$_left" "$_right"; do
        [ "$_side" != - ] || continue
        case ",$_side," in *,,*) return 1 ;; esac
        _rest="$_side,"
        while [ -n "$_rest" ]; do
            _tok=${_rest%%,*}
            _rest=${_rest#*,}
            case "$_tok" in
                TEMP_DRV|TEMP_PASS|FAN_SPEED|FAN_DIR|AC|AUTO|RECIRC|DUAL|FRONT_DEF|REAR_DEF|\
                SMART_SEAT_DRV|SMART_SEAT_PASS|HEAT_DRV|HEAT_PASS|VENT_DRV|VENT_PASS|HEAT_RL|HEAT_RR|STEER_HEAT|POWER) ;;
                *) return 1 ;;
            esac
            case "$_seen" in *" $_tok "*) return 1 ;; esac
            _seen="$_seen$_tok "
            _count=$((_count + 1))
        done
    done
    [ "$_count" -ge 1 ] && [ "$_count" -le 20 ] || return 1
    case "$_seen" in
        *" SMART_SEAT_DRV "*)
            case "$_seen" in *" HEAT_DRV "*|*" VENT_DRV "*) return 1 ;; esac ;;
    esac
    case "$_seen" in
        *" SMART_SEAT_PASS "*)
            case "$_seen" in *" HEAT_PASS "*|*" VENT_PASS "*) return 1 ;; esac ;;
    esac
    return 0
}
ll_cc_layout_write() {
    local _tmp=$LL_CC_LAYOUT.tmp.$$
    [ ! -L "$LL_CONF_DIR" ] && [ ! -L "$LL_CC_LAYOUT" ] && { [ ! -e "$LL_CC_LAYOUT" ] || [ -f "$LL_CC_LAYOUT" ]; } || return 1
    ll_cc_layout_valid "$1" || return 1
    if [ "$1" = 1 ]; then
        rm -f "$LL_CC_LAYOUT" 2>/dev/null
        [ ! -e "$LL_CC_LAYOUT" ] && [ ! -L "$LL_CC_LAYOUT" ]
        return
    fi
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null || return 1
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    (set -C; print -r -- "$1" > "$_tmp") 2>/dev/null || return 1
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LL_CC_LAYOUT" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    sync
}
# The layout the next AA session declares, as the AA app reads the file: 1..7 or valid v2:...; invalid/absent reads as 1.
ll_cc_layout() {
    local _v= _cr
    _cr=$(print -n '\r')
    if [ -f "$LL_CC_LAYOUT" ] && [ ! -L "$LL_CC_LAYOUT" ]; then
        IFS= read -r _v 2>/dev/null < "$LL_CC_LAYOUT"
        _v=${_v%"$_cr"}
    fi
    if ll_cc_layout_valid "$_v"; then print -r -- "$_v"; else print -r -- 1; fi
}
ll_setprop_checked() {
    local _prop=$1 _want=$2 _try=0 _got= _rok=0
    setprop "$_prop" "$_want" 2>/dev/null || return 1
    if _got=$(getprop "$_prop" 2>/dev/null); then _rok=1; fi
    while { [ "$_rok" != 1 ] || [ "$_got" != "$_want" ]; } && [ "$_try" -lt 5 ]; do
        sleep 1
        _try=$((_try + 1))
        _rok=0
        if _got=$(getprop "$_prop" 2>/dev/null); then _rok=1; fi
    done
    [ "$_rok" = 1 ] && [ "$_got" = "$_want" ]
}
ll_guard_dir_ok() {
    local _dir=$1 _p
    while :; do case "$_dir" in ?*/) _dir=${_dir%/} ;; *) break ;; esac; done
    case "$_dir" in
        ''|/|/system|/system/*|*..*) return 1 ;;
        /*) ;;
        *) return 1 ;;
    esac
    case "$_dir" in
        /data/data/com.google.android.projection.sink/files|/data/data/com.daudio.app.dipo/files) ;;
        /data/data/*) return 1 ;;
    esac
    _p=$_dir
    while [ -n "$_p" ] && [ "$_p" != / ]; do
        [ ! -L "$_p" ] || return 1
        _p=${_p%/*}
    done
    if [ -e "$_dir" ] && [ ! -d "$_dir" ]; then return 1; fi
    return 0
}
# Fixed names only; missing AA or DiPO data folders are fine. Verifies allowed parent/no-symlink policy,
# empty readback on sys.danpung.cc.guard / guarded sys.danpung.aaclimate, and final absence of all 3 guard files.
ll_cc_guard_clear() {
    local _name _f _rc=0 _cur= _rok=0
    if _cur=$(getprop sys.danpung.cc.guard 2>/dev/null); then _rok=1; fi
    if [ "$_rok" != 1 ]; then
        _rc=1
    elif [ -n "$_cur" ]; then
        ll_setprop_checked sys.danpung.cc.guard "" || _rc=1
    fi
    _rok=0 _cur=
    if _cur=$(getprop sys.danpung.aaclimate 2>/dev/null); then _rok=1; fi
    if [ "$_rok" != 1 ]; then
        _rc=1
    else
        case "$_cur" in
            'v1;3;'*|'v2;4;'*) ll_setprop_checked sys.danpung.aaclimate "" || _rc=1 ;;
        esac
    fi
    if ! ll_guard_dir_ok "$LL_CC_FILES"; then
        _rc=1
    elif [ -d "$LL_CC_FILES" ]; then
        for _name in "$LL_CC_GUARD" "$LL_CC_GUARD.new"; do
            _f=$LL_CC_FILES/$_name
            if [ -f "$_f" ] || [ -L "$_f" ]; then
                rm -f "$_f" 2>/dev/null || _rc=1
            fi
            if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
        done
    fi
    if ! ll_guard_dir_ok "$LL_THEME_FILES"; then
        _rc=1
    elif [ -d "$LL_THEME_FILES" ]; then
        _f=$LL_THEME_FILES/danpung-aa-climate.guard
        if [ -f "$_f" ] || [ -L "$_f" ]; then
            rm -f "$_f" 2>/dev/null || _rc=1
        fi
        if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
    fi
    return $_rc
}
# guard: 1 when the session guard's file exists, then its failed-session count n and b (1 = the declaration is held
# back until aa_climate is set again); - when the line is not the guard's own. Numbers only.
ll_cc_files_line() {
    local _g=0 _n=- _b=- _line= _f=$LL_CC_FILES/$LL_CC_GUARD
    if [ -f "$_f" ] && [ ! -L "$_f" ]; then
        _g=1
        IFS= read -r _line 2>/dev/null < "$_f"
        case "$_line" in
            'v=1 n='[0-9]' m='[01]' b='[01]|'v=1 n='[0-9][0-9]' m='[01]' b='[01]) _n=${_line#v=1 n=}; _n=${_n%% *}; _b=${_line##*b=} ;;
        esac
    fi
    print -r -- "layout=$(ll_cc_layout) guard=$_g n=$_n b=$_b"
}
# The value the next AA link asks. Whatever the library would refuse reads as 1.6, as it does there.
ll_aa_version() {
    local _v=
    if [ -f "$LL_AA_FILE" ] && [ ! -L "$LL_AA_FILE" ]; then IFS= read -r _v 2>/dev/null < "$LL_AA_FILE"; fi
    case "$_v" in 1.6|6.1) print -r -- "$_v" ;; *) print -r -- 1.6 ;; esac
}
# Config key: 1 = always-on, anything else including unset = off.
ll_mode() { if [ "$(ll_getprop persist.danpung.lane.log)" = 1 ]; then echo on; else echo off; fi; }
ll_config_value() { if [ "$(ll_getprop persist.danpung.lane.log)" = 1 ]; then echo 1; else echo 0; fi; }
ll_set_effective() {
    local _try=0
    setprop persist.danpung.log "$1" 2>/dev/null
    while [ "$(ll_getprop persist.danpung.log)" != "$1" ]; do
        [ "$_try" -lt 5 ] || return 1
        sleep 1; _try=$((_try + 1))
    done
}
ll_path_clean() {
    local _p
    for _p in /data /data/nemesis /data/nemesis/apps "$LL_APP" "$LL_BIN" "$LL_ROOT" "$LL_RUN" "$LL_SEG" "$LL_SPOOL" "$LL_FAULTS" "$LL_BEFORE"; do
        [ ! -L "$_p" ] || return 1
    done
}
ll_dirs() {
    local _p
    ll_path_clean || return 1
    for _p in "$LL_ROOT" "$LL_RUN" "$LL_SEG" "$LL_SPOOL" "$LL_FAULTS" "$LL_BEFORE"; do
        if [ ! -d "$_p" ]; then
            mkdir "$_p" 2>/dev/null || [ -d "$_p" ] || return 1
        fi
        chmod 700 "$_p" 2>/dev/null
    done
}
# A persist key outlives a power cut, so what it held waits on /data until logd or a stop puts it back. 4.4 keeps a persist key once set; stock reads anything but t or T as off.
# logd turns these on and control.sh turns them off, with no lock between the two. touched stands from before the first t until a
# restore has read all four back: a t then can only be ours, so it is never kept as what stood before (stock default f, diagnosis 30).
LL_IAP2_TOUCHED=$LL_RUN/iap2.touched
ll_iap2_on() {
    local _p _v _tmp=$LL_IAP2_SAVED.tmp
    [ ! -f "$LL_IAP2_SAVED" ] || return 0
    if ! for _p in $LL_IAP2_PROPS; do
        _v=$(ll_getprop "$_p")
        case "$_v" in t|T) _v=f ;; esac
        print -r -- "$_p=$_v"
    done 2>/dev/null > "$_tmp"; then
        rm -f "$_tmp" 2>/dev/null
        return 1
    fi
    mv "$_tmp" "$LL_IAP2_SAVED" 2>/dev/null || return 1
    ll_touch "$LL_IAP2_TOUCHED"
    sync
    for _p in $LL_IAP2_PROPS; do
        # A stop that ran since the mv has put them back and removed the file: a t now would stand behind it.
        [ -f "$LL_RAW_FLAG" ] && [ -f "$LL_IAP2_SAVED" ] || break
        setprop "$_p" t 2>/dev/null
    done
    [ -f "$LL_RAW_FLAG" ] && [ -f "$LL_IAP2_SAVED" ] && return 0
    ll_touch "$LL_IAP2_TOUCHED"
    ll_iap2_off
    return 1
}
ll_iap2_off() {
    local _k _v _p
    if [ -f "$LL_IAP2_SAVED" ] && [ ! -L "$LL_IAP2_SAVED" ]; then
        while IFS='=' read -r _k _v; do
            case "$_k" in persist.iap2.debug.dbg|persist.iap2.debug.data|persist.iap2.dbg.control|persist.iap2.data.control) ;; *) continue ;; esac
            setprop "$_k" f 2>/dev/null
        done 2>/dev/null < "$LL_IAP2_SAVED"
        rm -f "$LL_IAP2_SAVED" 2>/dev/null
    elif [ ! -e "$LL_IAP2_TOUCHED" ]; then
        return 0
    fi
    # Read back after the file is gone: an on that raced this restore set its t before this point, or sees the file gone and undoes it.
    for _p in $LL_IAP2_PROPS; do
        _v=$(ll_getprop "$_p")
        case "$_v" in t|T) setprop "$_p" f 2>/dev/null ;; esac
    done
    rm -f "$LL_IAP2_TOUCHED" 2>/dev/null
}
# The producer goes first: the filter drains on EOF and writes its own closing statistics.
ll_stop_detail() {
    local _tries=0
    ll_stop_owned_file "$LL_RUN/connsnap.pid" 2
    ll_stop_owned_file "$LL_RUN/conndump.pid" 2
    ll_stop_owned_file "$LL_RUN/connsvc.pid" 2
    ll_stop_owned_file "$LL_RUN/detailp.pid" 2 || return 1
    while [ "$_tries" -lt 15 ]; do
        ll_owned_file "$LL_RUN/detailf.pid" || return 0
        sleep 1; _tries=$((_tries + 1))
    done
    ll_stop_owned_file "$LL_RUN/detailf.pid" 2
}
# The flag first: what is about to start reads it, so nothing begins behind the stop.
ll_aaraw_off() {
    local _rc=1
    if [ -e "$LL_RAW_FLAG" ] || [ -L "$LL_RAW_FLAG" ]; then
        rm -f "$LL_RAW_FLAG" 2>/dev/null
        _rc=0
    fi
    ll_stop_detail
    ll_iap2_off
    return "$_rc"
}
# The app's detail_log, off by default: these logs hold route and destination text and are never published.
# Only logd calls this, so the flag stands only while a logger runs and an option turned on while idle creates nothing.
ll_aaraw_sync() {
    local _tmp=$LL_RAW_FLAG.tmp.$$
    if [ "$(ll_getprop persist.danpung.detail.log)" != 1 ]; then
        ll_aaraw_off
        return 0
    fi
    [ ! -f "$LL_RAW_FLAG" ] || return 0
    [ ! -L "$LL_CONF_DIR" ] || return 1
    if [ ! -d "$LL_CONF_DIR" ]; then mkdir "$LL_CONF_DIR" 2>/dev/null || return 1; fi
    chmod 755 "$LL_CONF_DIR" 2>/dev/null
    rm -f "$_tmp" 2>/dev/null
    if print -r -- on 2>/dev/null > "$_tmp" && chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LL_RAW_FLAG" 2>/dev/null; then
        # set detail_log off, or logd's TERM trap, may have removed the flag while this one was on its way.
        [ "$(ll_getprop persist.danpung.detail.log)" = 1 ] && [ ! -e "$LL_RUN/stop.request" ] || { ll_aaraw_off; return 0; }
        return 0
    fi
    rm -f "$_tmp" 2>/dev/null
    return 1
}
ll_read_boot() {
    IFS= read -r LL_BOOT 2>/dev/null < /proc/sys/kernel/random/boot_id || return 1
    case "$LL_BOOT" in ''|*[!a-fA-F0-9-]*) return 1 ;; esac
    [ "${#LL_BOOT}" -eq 36 ]
}
ll_uptime() {
    local _up _rest
    LL_UP=0
    read -r _up _rest 2>/dev/null < /proc/uptime || return 1
    LL_UP=${_up%%.*}
    LL_UP_RAW=$_up
    case "$LL_UP" in ''|*[!0-9]*) LL_UP=0; return 1 ;; esac
}

# --- process identity: pid + /proc starttime + boot id, as in the crash kit ---
ll_pid_token() {
    local _stat _rest
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    [ -d "/proc/$1" ] || return 1
    IFS= read -r _stat 2>/dev/null < "/proc/$1/stat" || return 1
    [ "${_stat%% *}" = "$1" ] || return 1
    _rest=${_stat##*) }
    [ "$_rest" != "$_stat" ] || return 1
    set -f; set -- $_rest; set +f
    [ "$#" -ge 20 ] || return 1
    case "$1" in Z|X|x) return 1 ;; esac
    shift 19
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    print -r -- "$1"
}
ll_write_self() {
    # $1 file: this process's owned record.
    local _stat _pid _token
    # Builtin read in this shell: /proc/self names this pipeline stage, $$ would not.
    IFS= read -r _stat < /proc/self/stat || return 1
    _pid=${_stat%% *}
    _token=$(ll_pid_token "$_pid") && ll_read_boot || return 1
    print -r -- "$_pid $_token $LL_BOOT" 2>/dev/null > "$1"
}
ll_register_self() {
    ll_write_self "$LL_RUN/$1.pid.tmp" && mv "$LL_RUN/$1.pid.tmp" "$LL_RUN/$1.pid"
}
# 0 = a live process still matches the record. 1 = nothing of ours; a bad, stale or
# reused record is never a reason to block, it just cannot be signalled.
ll_owned_file() {
    local _line
    OWN_PID=
    [ -f "$1" ] && [ ! -L "$1" ] || return 1
    IFS= read -r _line 2>/dev/null < "$1" || return 1
    ll_record_live "$_line"
}
# $1 the text of one record: the same judgement for a line a caller has to keep and compare.
ll_record_live() {
    local _current
    OWN_PID=
    set -f; set -- $1; set +f
    [ "$#" -eq 3 ] || return 1
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    case "$2" in ''|*[!0-9]*) return 1 ;; esac
    ll_read_boot || return 1
    [ "$3" = "$LL_BOOT" ] || return 1
    _current=$(ll_pid_token "$1") || return 1
    [ "$_current" = "$2" ] || return 1
    OWN_PID=$1 OWN_TOKEN=$2
}
ll_owned() { ll_owned_file "$LL_RUN/$1.pid"; }
# A collect owns the store from before it stops the logger until its flush is done.
ll_collecting() { [ -e "$LL_RUN/lock/collecting" ] && ll_owned_file "$LL_RUN/lock/owner"; }
# Until the collect says resume, nothing may record. After it a logger may run in new segments, but only
# the collect touches the store: the logger neither prunes nor writes anything it copies.
ll_store_held() { ll_collecting && [ ! -e "$LL_RUN/lock/resume" ]; }
# On-mode stop: no logger until the next boot, whatever else runs in this one.
ll_paused() {
    local _v=
    IFS= read -r _v 2>/dev/null < "$LL_PAUSED" || return 1
    [ -n "$_v" ] && [ "$_v" = "$LL_BOOT" ]
}
ll_stop_owned_file() {
    # $1 record, $2 seconds to wait after TERM.
    local _tries=0
    ll_owned_file "$1" || return 0
    kill -TERM "$OWN_PID" 2>/dev/null
    while [ "$_tries" -lt "$2" ]; do
        ll_owned_file "$1" || return 0
        sleep 1; _tries=$((_tries + 1))
    done
    ll_owned_file "$1" || return 0
    kill -KILL "$OWN_PID" 2>/dev/null
    sleep 1
    ! ll_owned_file "$1"
}
# Stop an owned pipeline: TERM the producer so the filter sees EOF and drains by itself.
ll_stop_pipeline() {
    local _dir=${1:-$LL_RUN} _tries=0
    [ "$_dir" != "$LL_RUN" ] || ll_stop_detail
    ll_stop_owned_file "$_dir/sampler.pid" 3
    ll_stop_owned_file "$_dir/dump.pid" 3
    ll_stop_owned_file "$_dir/producer.pid" 3 || return 1
    while [ "$_tries" -lt 15 ]; do
        ll_owned_file "$_dir/filter.pid" || return 0
        sleep 1; _tries=$((_tries + 1))
    done
    LL_DRAIN_TIMEOUT=1
    ll_stop_owned_file "$_dir/filter.pid" 3
}

# Dedicated atomic mkdir settings lock (separate from collect $LOCK so collect never deadlocks settings).
LL_SLOCK_HELD=0
LL_SLOCK_MINE=
LL_SLOCK_FAIL=0
LL_SLOCK_LINE=
ll_slock_owner_read() {
    LL_SLOCK_LINE=
    [ -f "$1/owner" ] && [ ! -L "$1/owner" ] || return 1
    IFS= read -r LL_SLOCK_LINE 2>/dev/null < "$1/owner"
    [ -n "$LL_SLOCK_LINE" ]
}
ll_slock_write_owner() {
    local _tmp=$1/owner.tmp.$$
    ll_write_self "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    mv "$_tmp" "$1/owner" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    ll_slock_owner_read "$1"
}
ll_slock_evict() {
    local _lock=$1 _ev=$2 _dead=$3 _allow_blank=$4 _rc=1 _eline
    if mkdir "$_ev" 2>/dev/null; then
        chmod 700 "$_ev" 2>/dev/null
        ll_slock_write_owner "$_ev" >/dev/null 2>&1 || true
        if [ -n "$_dead" ]; then
            if ll_slock_owner_read "$_lock" && [ "$LL_SLOCK_LINE" = "$_dead" ] && ! ll_record_live "$LL_SLOCK_LINE"; then
                mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null && _rc=0
            fi
        elif [ "$_allow_blank" -eq 1 ] && [ -d "$_lock" ] && [ ! -L "$_lock" ] && ! ll_slock_owner_read "$_lock"; then
            mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null && _rc=0
        fi
        mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
    elif [ -d "$_ev" ] && [ ! -L "$_ev" ]; then
        if ll_slock_owner_read "$_ev"; then
            _eline=$LL_SLOCK_LINE
            if ! ll_record_live "$_eline" && ll_slock_owner_read "$_ev" && [ "$LL_SLOCK_LINE" = "$_eline" ]; then
                mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
            fi
        elif [ "$_allow_blank" -eq 1 ]; then
            mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
        fi
    fi
    return $_rc
}
ll_settings_lock() {
    local _max=${1:-10} _lock=$LL_CONF_DIR/settings.lock _ev=$LL_CONF_DIR/settings.lock.evict _tries=0 _blank=0 _evicts=0 _miss=0 _line
    LL_SLOCK_FAIL=0
    [ "$LL_SLOCK_HELD" -eq 0 ] || return 0
    if [ -L "$LL_CONF_DIR" ] || { [ -e "$LL_CONF_DIR" ] && [ ! -d "$LL_CONF_DIR" ]; }; then
        LL_SLOCK_FAIL=1; return 2
    fi
    if [ ! -d "$LL_CONF_DIR" ]; then
        mkdir "$LL_CONF_DIR" 2>/dev/null || [ -d "$LL_CONF_DIR" ] || { LL_SLOCK_FAIL=1; return 2; }
        chmod 755 "$LL_CONF_DIR" 2>/dev/null
    fi
    if [ -L "$_lock" ] || { [ -e "$_lock" ] && [ ! -d "$_lock" ]; }; then
        LL_SLOCK_FAIL=1; return 2
    fi
    while :; do
        if mkdir "$_lock" 2>/dev/null; then
            chmod 700 "$_lock" 2>/dev/null
            if ll_slock_write_owner "$_lock"; then
                LL_SLOCK_HELD=1
                LL_SLOCK_MINE=$LL_SLOCK_LINE
                return 0
            fi
            rm -rf "$_lock" 2>/dev/null
            LL_SLOCK_FAIL=1; return 2
        fi
        if [ -L "$_lock" ] || { [ -e "$_lock" ] && [ ! -d "$_lock" ]; }; then
            LL_SLOCK_FAIL=1; return 2
        fi
        if [ ! -e "$_lock" ]; then
            if [ "$_miss" -lt 2 ]; then
                _miss=$((_miss + 1))
                continue
            fi
            LL_SLOCK_FAIL=1; return 2
        fi
        _miss=0
        if ll_slock_owner_read "$_lock"; then
            _blank=0
            _line=$LL_SLOCK_LINE
            if ! ll_record_live "$_line"; then
                if [ "$_evicts" -lt 3 ] && ll_slock_evict "$_lock" "$_ev" "$_line" 0; then
                    _evicts=$((_evicts + 1))
                    continue
                fi
            fi
        else
            _blank=$((_blank + 1))
            if [ "$_blank" -ge 3 ] && [ "$_evicts" -lt 3 ] && ll_slock_evict "$_lock" "$_ev" "" 1; then
                _blank=0
                _evicts=$((_evicts + 1))
                continue
            fi
        fi
        [ "$_tries" -lt "$_max" ] || return 1
        _tries=$((_tries + 1))
        sleep 1
    done
}
ll_settings_unlock() {
    local _lock=$LL_CONF_DIR/settings.lock
    [ "$LL_SLOCK_HELD" -eq 1 ] || return 0
    if ll_slock_owner_read "$_lock" && [ "$LL_SLOCK_LINE" = "$LL_SLOCK_MINE" ]; then
        mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null
    fi
    LL_SLOCK_HELD=0
    LL_SLOCK_MINE=
}

# name=pid:start for what we watch, - for not running. Numbers only: a new start time means that process restarted.
ll_procs() {
    local _list _rest _line _out= _pid _name _token _short _nl='
'
    _list=$(ps 2>/dev/null)
    for _short in sink:com.google.android.projection.sink pp:com.daudio.app.phoneprojection dipo:com.daudio.app.dipo \
      iap2:com.tcc.iap2server navi:com.mnsoft.navi manager:com.nemesis.manager \
      bt:com.android.bluetooth btsettings:com.android.btsettings; do
        _name=${_short#*:} _pid=-
        _rest=$_list$_nl
        while [ -n "$_rest" ]; do
            _line=${_rest%%"$_nl"*}
            _rest=${_rest#*"$_nl"}
            case "$_line" in *" $_name") ;; *) continue ;; esac
            set -f; set -- $_line; set +f
            _pid=$2
            break
        done
        if [ "$_pid" != - ] && _token=$(ll_pid_token "$_pid"); then _pid="$_pid:$_token"; else _pid=-; fi
        _out="$_out${_out:+ }${_short%%:*}=$_pid"
    done
    print -r -- "$_out"
}

# A1. What the cluster service last received, only while recording and while our own lines put a maneuver within
# 500 m or a parked pattern step just began (the filter's `near`). The raw dump never leaves this pipe: grep keeps four lines of the TBT block, the
# names become the numbers NavigationCluster took (Navigation$DisplayType, Navigation$Scale), and a line is written
# only when a value changes. A stuck dumpsys holds this child alone; logd and the filter go on.
CLUSTER_LINES=4096
# The left stage of a pipe and nothing else: it replaces that stage. A TERM to the sampler does not reach a child of
# its $(...), so the dump leaves a record for ll_stop_pipeline. The IFS is for ll_pid_token: the audio readers set their own.
LL_DUMP_RECORD=dump.pid
ll_dump() {
    local _identity
    IFS=$' \t\n'
    ll_write_self "$LL_RUN/$LL_DUMP_RECORD" || return 1
    if [ "$LL_DUMP_RECORD" = conndump.pid ]; then
        # A hung Bluetooth binder query must not stop link and resource samples
        # indefinitely. Act on this exact process even if a new segment starts.
        IFS= read -r _identity < "$LL_RUN/$LL_DUMP_RECORD" || return 1
        ( sleep 4
          ll_record_live "$_identity" || exit 0
          kill -TERM "$OWN_PID" 2>/dev/null
          sleep 1
          ll_record_live "$_identity" && kill -KILL "$OWN_PID" 2>/dev/null
        ) </dev/null >/dev/null 2>&1 &
    fi
    exec dumpsys "$1" 2>/dev/null
}
display_type() {
    case "$1" in
        'NO SYMBOL') DT=0 ;; 'NO INFO') DT=1 ;; 'DIRECTION TO DESTINATION') DT=2 ;; ARRIVED) DT=3 ;; 'NEAR DESTINATION') DT=4 ;;
        'ARRIVED DESTINATION OFF MAP') DT=5 ;; 'OFF ROAD') DT=6 ;; 'OFF MAP') DT=7 ;; 'NO ROUTE GUIDANCE(COMPASS)') DT=8 ;;
        'CALC ROUTE') DT=9 ;; 'RECALC ROUTE') DT=10 ;; 'FOLLOW STREET') DT=11 ;; 'CHANGE LANE') DT=12 ;; TURN) DT=13 ;;
        'TURN ON MAIN ROAD') DT=14 ;; 'TURN COMBINATION 1') DT=15 ;; 'TURN COMBINATION 2') DT=16 ;; 'EXIT RIGHT') DT=17 ;;
        'EXIT LEFT') DT=18 ;; 'EXIT RIGHT COMBINATION 1') DT=19 ;; 'EXIT RIGHT COMBINATION 2') DT=20 ;;
        'EXIT LEFT COMBINATION 1') DT=21 ;; 'EXIT LEFT COMBINATION 2') DT=22 ;; 'SERVICE ROAD RIGHT') DT=23 ;;
        'SERVICE ROAD LEFT') DT=24 ;; FORK-2) DT=25 ;; FORK-3) DT=26 ;; 'ROUNDABOUT Trs RIGHT') DT=27 ;;
        'ROUNDABOUT Trs LEFT') DT=28 ;; 'SQUARE Trs RIGHT') DT=29 ;; 'SQUARE Trs LEFT') DT=30 ;; 'U TURN') DT=31 ;;
        'EXIT ROUNABOUT Trs RIGHT') DT=32 ;; 'EXIT ROUNDABOUT Trs LEFT') DT=33 ;; 'PREPARE TURN') DT=34 ;;
        'PREPARE ROUNDABOUT') DT=35 ;; 'PREPARE EXIT') DT=36 ;; 'PREPARE SQUARE') DT=37 ;; 'PREPARE U TURN') DT=38 ;;
        'EXIT RIGHT RAMP UP') DT=39 ;; 'EXIT RIGHT RAMP DOWN') DT=40 ;; 'EXIT LEFT RAMP UP') DT=41 ;;
        'EXIT LEFT RAMP DOWN') DT=42 ;; 'OVERPASS RIGHT') DT=43 ;; 'OVERPASS LEFT') DT=44 ;; 'UNDERPASS RIGHT') DT=45 ;;
        'UNDERPASS LEFT') DT=46 ;;
        # Navigation$DisplayType has no name past 46 (AA sends 65, 67, 70, 112) and prints the byte in lower-case hex.
        'Unknown display type(0x'[0-9a-f][0-9a-f]')') DT=${1#*\(0x}; DT=$((16#${DT%\)})) ;;
        *) DT=-1 ;;
    esac
}
cluster_values() {
    # block's BarGraphLevel (the trap record's bar, not the TBT one), -1 when that line is missing or not a number.
    # spaces for 10..90), so only the text up to the first space is the value. r6a and r6c read -1 on every line.
    # No here-document: mksh keeps one in a temp file. ll_pid_token undoes the sampler's set -f.
    local _line _v _i _f _type=-1 _side=-1 _d10=-1 _unit=-1 _bar=-1 _tbar=-1 _seen=0 IFS=$'
'
    CLUSTER_NOW=
    set -f
    for _line in $1; do
        case "$_line" in
            '    Display Type  = '*) display_type "${_line#*= }"; _type=$DT; _seen=1 ;;
            '    CombisideStreet= '*)
                _v=${_line#*= }
                case "$_v" in [0-9A-Fa-f][0-9A-Fa-f]) _side=$((16#$_v)) ;; esac ;;
            '    Distance      = '*)
                _v=${_line#*= }
                case "${_v#* }" in METER) _unit=0 ;; 'KILO METER') _unit=1 ;; MILE) _unit=2 ;; esac
                _v=${_v%% *}; _i=${_v%%.*}; _f=${_v#*.}; _f=${_f%"${_f#?}"}
                case "$_i:$_f" in
                    *[!0-9:]*|:*|*:|?????????*) ;;
                    *) _d10=$((10#$_i * 10 + _f)) ;;
                esac ;;
            '    BarGraph Level= '*)
                _v=${_line#*= }
                case "$_v" in ''|*[!0-9]*|????*) ;; *) _bar=$_v ;; esac ;;
            '    BarGraphLevel = '*)
                _v=${_line#*= }; _v=${_v%% *}
                case "$_v" in ''|*[!0-9]*|0?*|????*) ;; *) [ "$_tbar" -ne -1 ] || _tbar=$_v ;; esac ;;
        esac
    done
    [ "$_seen" -eq 0 ] || CLUSTER_NOW="type=$_type side=$_side d10=$_d10 unit=$_unit bar=$_bar tbar=$_tbar"
}
# Audio. No trigger, no dumpsys. Triggers: audiowant.mark from a bookmark (why 1), audiowant from the filter (why 2..4),
# each one line "<uptime> <why>" put in place by rename. A bookmark has its own file because a rename from the filter
# in the same second would replace it. The dumps reach only this process: grep keeps the lines below, the text around
# the values is cut before use, and audio.txt gets numbers. Group, stream and client names are never kept.
AUDIO_LINES=1024
AU_AT=-100 AU_UNDER_AT=-100 AU_LINES=0 AU_LAST= AU_MARK_SEEN= AU_WANT_SEEN= AU_NOW= AU_F=-1 AU_GROUPS=0
au_int() {
    # $1 text, $2 highest value. Sets AU_F, -1 when it is not a plain number in range.
    AU_F=-1
    case "$1" in ''|*[!0-9]*|0[0-9]*|???????*) return 0 ;; esac
    [ "$1" -gt "$2" ] || AU_F=$1
}
au_key() {
    # $1 line, $2 key with its separator, $3 highest value. The key may share its line with other fields.
    local _v=${1#*"$2"}
    au_int "${_v%%' '*}" "$3"
}
au_type() {
    # "[..stack] : i[k] , AudioType : t, Name : s": nothing after the type is looked at.
    local _v=${1#*'] , AudioType : '}
    au_int "${_v%%,*}" 255
}
au_slots() {
    # $1 a [Group Volume] line. Sets AU_SLOTS. Group names stand before each run of slot[k]=v and are not read.
    local _rest=$1 _n=0 _v
    AU_SLOTS=
    while [ "$_n" -lt 8 ]; do
        case "$_rest" in *'slot['*) ;; *) break ;; esac
        _rest=${_rest#*'slot['}
        _v=${_rest#*']='}
        au_int "${_v%%,*}" 255
        AU_SLOTS="$AU_SLOTS${AU_SLOTS:+,}$AU_F"
        _n=$((_n + 1))
    done
}
audio_clear() {
    AU_VOL=-1 AU_MUTE=-1 AU_NAVIMODE=-1 AU_GVLS=-1 AU_NAVIADJ=-1 AU_STACKN=-1 AU_STACKFIRST=-1 AU_STACKLAST=-1
    AU_NAVIN=-1 AU_NAVIFIRST=-1 AU_NAVILAST=-1 AU_FOCUSN=-1 AU_TOP=-1 AU_GROUPS=0
    set -A AU_INDEX -- -1 -1 -1 -1 -1
    set -A AU_MUTES -- -1 -1 -1 -1 -1
}
audio_fields() {
    AU_NOW="vol=$AU_VOL mute=$AU_MUTE navimode=$AU_NAVIMODE gvls=$AU_GVLS naviadj=$AU_NAVIADJ stackn=$AU_STACKN stackfirst=$AU_STACKFIRST stacklast=$AU_STACKLAST navin=$AU_NAVIN navifirst=$AU_NAVIFIRST navilast=$AU_NAVILAST music=${AU_INDEX[0]}/${AU_MUTES[0]} dipo=${AU_INDEX[1]}/${AU_MUTES[1]} dipoalt=${AU_INDEX[2]}/${AU_MUTES[2]} navi=${AU_INDEX[3]}/${AU_MUTES[3]} gvlstts=${AU_INDEX[4]}/${AU_MUTES[4]} focusn=$AU_FOCUSN focustop=$AU_TOP"
}
audio_micom() {
    local _kept _line IFS=$'\n'
    _kept=$(ll_dump com.hkmc.micom.audiosetup | grep -e '  mVolume: ' -e '  mIsNaviModeOn: ' -e '  mIsGvlsModeOn: ' -e '  mIsNaviVolumeAdjustable: ' -e '\[AudioStack\]' -e '\[NaviAudioStack\]' -e '\[Audio stack\] : i\[' -e '\[Navi stack\] : i\[' -e 'slot\[' 2>/dev/null)
    for _line in $_kept; do
        # These fields can share a line, so each is looked for on its own.
        case "$_line" in *'  mVolume: '*) au_key "$_line" '  mVolume: ' 99999; AU_VOL=$AU_F ;; esac
        case "$_line" in *'  mMute: '*) au_key "$_line" '  mMute: ' 99999; AU_MUTE=$AU_F ;; esac
        case "$_line" in *'  mIsNaviModeOn: '*) au_key "$_line" '  mIsNaviModeOn: ' 255; AU_NAVIMODE=$AU_F ;; esac
        case "$_line" in *'  mIsGvlsModeOn: '*) au_key "$_line" '  mIsGvlsModeOn: ' 255; AU_GVLS=$AU_F ;; esac
        case "$_line" in *'  mIsNaviVolumeAdjustable: '*) au_key "$_line" '  mIsNaviVolumeAdjustable: ' 255; AU_NAVIADJ=$AU_F ;; esac
        case "$_line" in
            *'[AudioStack]'*) AU_STACKN=0 ;;
            *'[NaviAudioStack]'*) AU_NAVIN=0 ;;
            *'[Audio stack] : i['*)
                [ "$AU_STACKN" -ge 0 ] || AU_STACKN=0
                au_type "$_line"
                [ "$AU_STACKN" -ne 0 ] || AU_STACKFIRST=$AU_F
                AU_STACKLAST=$AU_F
                [ "$AU_STACKN" -ge 64 ] || AU_STACKN=$((AU_STACKN + 1)) ;;
            *'[Navi stack] : i['*)
                [ "$AU_NAVIN" -ge 0 ] || AU_NAVIN=0
                au_type "$_line"
                [ "$AU_NAVIN" -ne 0 ] || AU_NAVIFIRST=$AU_F
                AU_NAVILAST=$AU_F
                [ "$AU_NAVIN" -ge 64 ] || AU_NAVIN=$((AU_NAVIN + 1)) ;;
            *'slot['*)
                if [ "$AU_GROUPS" -lt 16 ]; then
                    au_slots "$_line"
                    AU_GROUP[AU_GROUPS]=$AU_SLOTS
                    AU_GROUPS=$((AU_GROUPS + 1))
                fi ;;
        esac
    done
}
ll_pkg_enum() {
    # The same list as pkg_enum in logfilter.sh, which cannot source this file.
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
audio_android() {
    # The stack is printed bottom first, so the last entry is the top. Only its package is read, never the client.
    local _kept _line _s= _v IFS=$'\n'
    _kept=$(ll_dump audio | grep -e '^Audio Focus stack entries' -e '^  source:' -e '^- STREAM_MUSIC:' -e '^- STREAM_DiPO:' -e '^- STREAM_DiPOALT:' -e '^- STREAM_NAVI:' -e '^- STREAM_GVLS_TTS:' -e '^   Mute count: ' -e '^   Current: ' 2>/dev/null)
    for _line in $_kept; do
        case "$_line" in
            'Audio Focus stack entries'*) AU_FOCUSN=0 ;;
            '  source:'*)
                [ "$AU_FOCUSN" -ge 0 ] || AU_FOCUSN=0
                [ "$AU_FOCUSN" -ge 64 ] || AU_FOCUSN=$((AU_FOCUSN + 1))
                AU_TOP=-1
                case "$_line" in
                    *' -- pack: '*) _v=${_line#*' -- pack: '}; ll_pkg_enum "${_v%%' -- '*}"; AU_TOP=$PKG ;;
                esac ;;
            '- STREAM_MUSIC:') _s=0 ;;
            '- STREAM_DiPO:') _s=1 ;;
            '- STREAM_DiPOALT:') _s=2 ;;
            '- STREAM_NAVI:') _s=3 ;;
            '- STREAM_GVLS_TTS:') _s=4 ;;
            # Streams not on the list keep their count and index lines in the pipe too: _s is empty for those.
            '   Mute count: '*)
                [ -n "$_s" ] || continue
                au_int "${_line#'   Mute count: '}" 255
                AU_MUTES[_s]=$AU_F ;;
            '   Current: '*)
                [ -n "$_s" ] || continue
                _v=${_line#'   Current: '}; _v=${_v#*': '}
                au_int "${_v%%,*}" 255
                AU_INDEX[_s]=$AU_F
                _s= ;;
        esac
    done
}
audio_under() {
    # Stdin: dumpsys media.audio_flinger. Prints the sum of the last column under each UndFrmCnt header, -1 with no header.
    local _line _on=0 _sum=-1
    while IFS= read -r _line; do
        case "$_line" in *UndFrmCnt*) _on=1; [ "$_sum" -ge 0 ] || _sum=0; continue ;; esac
        [ "$_on" -eq 1 ] || continue
        set -- $_line
        if [ "$#" -lt 2 ]; then _on=0; continue; fi
        shift $(($# - 1))
        case "$1" in ''|*[!0-9]*|0[0-9]*|??????????*) _on=0; continue ;; esac
        [ "$_sum" -ge 1000000000 ] || _sum=$((_sum + $1))
    done
    print -r -- "$_sum"
}
audio_write() {
    # $1 segment, $2 line.
    if [ "$AU_LINES" -ge "$AUDIO_LINES" ]; then
        mv "$1/audio.txt" "$1/audio.txt.1" 2>/dev/null
        AU_LINES=0
    fi
    print -r -- "$2" 2>/dev/null >> "$1/audio.txt"
    AU_LINES=$((AU_LINES + 1))
}
audio_sample() {
    # $1 segment, $2 why. A bookmark always writes, so that it shows a source was absent. An automatic sample
    # writes only a change, and nothing at all when no field was read.
    local _dir=$1 _why=$2 _up _empty _under=-1 _i=0
    ll_uptime
    _up=$LL_UP_RAW
    audio_clear
    audio_fields
    _empty=$AU_NOW
    audio_micom
    audio_android
    audio_fields
    if [ "$_why" = 1 ]; then
        ll_uptime
        if [ "$((LL_UP - AU_UNDER_AT))" -ge 30 ]; then
            AU_UNDER_AT=$LL_UP
            _under=$(ll_dump media.audio_flinger | audio_under)
            case "$_under" in ''|*[!0-9-]*) _under=-1 ;; esac
        fi
    fi
    ll_uptime
    AU_AT=$LL_UP
    if [ "$_why" != 1 ]; then
        [ "$AU_NOW" != "$_empty" ] && [ "$AU_NOW" != "$AU_LAST" ] || return 0
    fi
    AU_LAST=$AU_NOW
    audio_write "$_dir" "up=$_up audiodump v=1 why=$_why $AU_NOW under=$_under"
    [ "$_why" = 1 ] || return 0
    while [ "$_i" -lt "$AU_GROUPS" ]; do
        audio_write "$_dir" "up=$_up audiogroup v=1 k=$_i slots=${AU_GROUP[_i]}"
        _i=$((_i + 1))
    done
}
audio_poll() {
    # One new line, one sample, never a window or a timer. A bookmark waits for its 2 s; an automatic trigger inside
    # 10 s of the last sample is dropped. Uptime is in whole seconds here, so "more than" keeps each gap a real one.
    local _dir=$1 _line=
    IFS= read -r _line 2>/dev/null < "$_dir/audiowant.mark"
    case "$_line" in
        *[0-9]' 1')
            if [ "$_line" != "$AU_MARK_SEEN" ]; then
                ll_uptime
                if [ "$((LL_UP - AU_AT))" -gt 2 ]; then
                    AU_MARK_SEEN=$_line
                    audio_sample "$_dir" 1
                fi
            fi ;;
    esac
    _line=
    IFS= read -r _line 2>/dev/null < "$_dir/audiowant"
    [ -n "$_line" ] && [ "$_line" != "$AU_WANT_SEEN" ] || return 0
    AU_WANT_SEEN=$_line
    case "$_line" in *[0-9]' 2'|*[0-9]' 3'|*[0-9]' 4') ;; *) return 0 ;; esac
    ll_uptime
    [ "$((LL_UP - AU_AT))" -gt 10 ] || return 0
    audio_sample "$_dir" "${_line##* }"
}
sampler_loop() {
    # $1 segment. Leaves by itself: a KILL of the supervisor must not leave this behind.
    local _dir=$1 _near= _last= _kept _lines=0
    set -f
    while :; do
        [ ! -e "$LL_RUN/stop.request" ] && ll_owned filter || exit 0
        _near=
        IFS= read -r _near 2>/dev/null < "$_dir/near"
        ll_uptime
        case "$_near" in
            ''|*[!0-9]*) ;;
            *)
                if [ "$((LL_UP - _near))" -le 5 ]; then
                    _kept=$(ll_dump com.hkmc.micom.cluster | grep -e '^    Display Type  = ' -e '^    CombisideStreet= ' -e '^    Distance      = ' -e '^    BarGraph Level= ' -e '^    BarGraphLevel = ' 2>/dev/null)
                    cluster_values "$_kept"
                    if [ -n "$CLUSTER_NOW" ] && [ "$CLUSTER_NOW" != "$_last" ]; then
                        _last=$CLUSTER_NOW
                        if [ "$_lines" -ge "$CLUSTER_LINES" ]; then
                            mv "$_dir/cluster.txt" "$_dir/cluster.txt.1" 2>/dev/null
                            _lines=0
                        fi
                        print -r -- "up=$LL_UP_RAW clusterdump v=2 $_last" 2>/dev/null >> "$_dir/cluster.txt"
                        print -r -- "up=$LL_UP_RAW $_last" 2>/dev/null > "$LL_RUN/cluster.last"
                        _lines=$((_lines + 1))
                    fi
                fi ;;
        esac
        audio_poll "$_dir"
        sleep 1
    done
}
# Connection snapshot while the detail stream records: its own process, so that a stuck dumpsys holds neither the audio nor the cluster sample.
# A line every CONN_EVERY seconds at most and only when something changed; CONN_ALIVE seconds with no change writes one anyway. Free space is shown and changes no line.
# Read-only. Addresses are never written: the leases and the neighbour table only give a count, routes only a count and the default's interface.
CONN_LINES=2048 CONN_EVERY=5 CONN_ALIVE=60 CONN_BT_EVERY=30
conn_prop() {
    # A property value, only as plain short text.
    CONN_V=$(ll_getprop "$1")
    case "$CONN_V" in
        '') CONN_V=- ;;
        *[!A-Za-z0-9._-]*|?????????????????*) CONN_V='?' ;;
    esac
}
conn_live() {
    # The state fields of the numeric filter's hand-over file. Sets CONN_GPM CONN_MODE CONN_DIPO CONN_WL.
    local _key _value
    CONN_GPM=- CONN_MODE=- CONN_DIPO=- CONN_WL=-
    while IFS='=' read -r _key _value; do
        case "$_key" in
            state.gpm) CONN_GPM=$_value ;; state.gpmmode) CONN_MODE=$_value ;;
            state.dipo) CONN_DIPO=$_value ;; state.dipowireless) CONN_WL=$_value ;;
        esac
    done 2>/dev/null < "$1/live.kv"
    case "$CONN_GPM$CONN_MODE$CONN_DIPO$CONN_WL" in *[!0-9-]*) CONN_GPM='?' CONN_MODE='?' CONN_DIPO='?' CONN_WL='?' ;; esac
}
conn_iflabel() {
    case "$1" in
        wlan[0-9]|wlan[0-9][0-9]|eth[0-9]|p2p[0-9]|lo|-|'?') CONN_IFLABEL=$1 ;;
        wlx*) CONN_IFLABEL=wlx ;; *) CONN_IFLABEL=other ;;
    esac
}
conn_routes() {
    # Sets CONN_ROUTES and CONN_DEFAULT: the table's rows and the interface of the default route, - without one.
    local _if _dest _rest _n=0 _first=1
    CONN_DEFAULT=-
    while read -r _if _dest _rest; do
        if [ "$_first" -eq 1 ]; then _first=0; continue; fi
        _n=$((_n + 1))
        if [ "$_dest" = 00000000 ]; then conn_iflabel "$_if"; CONN_DEFAULT=$CONN_IFLABEL; fi
    done 2>/dev/null < /proc/net/route
    CONN_ROUTES=$_n
}
conn_count() {
    # $1 file, $2 header rows to leave out. Rows, nothing of what they say.
    local _line _n=0
    while IFS= read -r _line; do _n=$((_n + 1)); done 2>/dev/null < "$1"
    _n=$((_n - $2))
    [ "$_n" -ge 0 ] || _n=0
    CONN_N=$_n
}
conn_ifaces() {
    local _d _name _state _dev
    CONN_IF= CONN_USB_NET=0
    set +f
    for _d in /sys/class/net/*; do
        _name=${_d##*/}
        case "$_name" in lo|'*') continue ;; esac
        if [ -d "$_d/device" ]; then
            _dev=$(cd -P "$_d/device" 2>/dev/null && pwd -P)
            case "$_dev/" in */usb[0-9]*/*) CONN_USB_NET=$((CONN_USB_NET + 1)) ;; esac
        fi
        _state=
        IFS= read -r _state 2>/dev/null < "$_d/operstate"
        case "$_state" in up|down|unknown|dormant|lowerlayerdown|notpresent|testing) ;; *) _state='?' ;; esac
        conn_iflabel "$_name"
        CONN_IF="$CONN_IF${CONN_IF:+,}$CONN_IFLABEL:$_state"
    done
    set -f
    [ -n "$CONN_IF" ] || CONN_IF=-
}
# ProviderCore.discovery(): publish the status and generation, and whether the
# monotonic ready lease has expired. Epoch and credentials are never emitted.
conn_lease() {
    local _raw _now _until _fraction _up=${LL_UP_RAW:-}
    CONN_LEASE='-'
    _raw=$(ll_getprop sys.danpung.grt.ap)
    case "$_raw" in 1\;*) ;; *) return ;; esac
    case "$_raw" in *[!0-9\;]*|*';;'*|*';') return ;; esac
    local IFS=';'
    set -- $_raw
    [ "$#" -eq 5 ] || return
    case "$2" in [0-9]|10) ;; *) return ;; esac
    case "$4" in ???????????*) return ;; esac
    CONN_LEASE="$2/$4/-"
    [ "$2" = 0 ] || return
    case "$_up" in *.*) ;; *) return ;; esac
    _fraction=${_up#*.}000; _now="${_up%%.*}${_fraction:0:3}"; _until=$5
    case "$_now" in *[!0-9]*) return ;; esac
    while [ "${#_now}" -gt 1 ] && [ "${_now:0:1}" = 0 ]; do _now=${_now:1}; done
    if [ "${#_now}" -gt "${#_until}" ] || { [ "${#_now}" -eq "${#_until}" ] && [[ ! "$_now" < "$_until" ]]; }; then
        CONN_LEASE="$2/$4/0"
    else
        CONN_LEASE="$2/$4/1"
    fi
}
conn_values() {
    # $1 segment. Sets CONN_NOW.
    local _p _svc= _lp= _wifi
    conn_live "$1"
    for _p in sys.launcher3.pp.gpm sys.launcher3.pp.dipo; do conn_prop "$_p"; _lp="$_lp${_lp:+/}$CONN_V"; done
    conn_prop persist.wifi.state; _wifi=$CONN_V
    conn_prop persist.sys.iap2.wifi; _wifi="$_wifi/$CONN_V"
    conn_prop wifi.interface; conn_iflabel "$CONN_V"; _wifi="$_wifi/$CONN_IFLABEL"
    for _p in hostapd dnsmasq wpa_supplicant bluetoothd; do conn_prop "init.svc.$_p"; _svc="$_svc${_svc:+/}$CONN_V"; done
    conn_ifaces
    conn_routes
    conn_count /proc/net/arp 1
    _p=$CONN_N
    conn_count /data/misc/dhcp/dnsmasq.leases 0
    conn_lease
    CONN_PROCS=$(ll_procs)
    CONN_NOW="gpm=$CONN_GPM gpmmode=$CONN_MODE dipo=$CONN_DIPO dipowireless=$CONN_WL launcher=$_lp wifi=$_wifi svc=$_svc if=$CONN_IF usbnet=$CONN_USB_NET lease=$CONN_LEASE arp=$_p leases=$CONN_N routes=$CONN_ROUTES default=$CONN_DEFAULT $CONN_PROCS"
}
conn_write() {
    # $1 segment, $2 line.
    if [ "$CONN_COUNT" -ge "$CONN_LINES" ]; then
        mv "$1/conn.txt" "$1/conn.txt.1" 2>/dev/null || return 1
        CONN_COUNT=0
    fi
    print -r -- "$2" 2>/dev/null >> "$1/conn.txt" || return 1
    CONN_COUNT=$((CONN_COUNT + 1))
}
ll_fault_append() {
    local _file=$LL_FAULTS/fault-$1.txt _id=$2 _out=$3 _n _row
    [ -d "$LL_FAULTS" ] && [ ! -L "$LL_FAULTS" ] || return 1
    [ "${#_out}" -lt 128 ] || return 1
    [ ! -L "$_file" ] && [ ! -L "$_file.1" ] || return 1
    _n=${FAULT_ROWS[_id]}
    if [ -z "$_n" ]; then
        _n=0
        if [ -f "$_file" ]; then
            while IFS= read -r _row; do _n=$((_n + 1)); [ "$_n" -lt 512 ] || break; done < "$_file"
        fi
    fi
    if [ "$_n" -ge 512 ]; then mv "$_file" "$_file.1" 2>/dev/null || return 1; _n=0; fi
    print -r -- "$_out" 2>/dev/null >> "$_file" || return 1
    FAULT_ROWS[_id]=$((_n + 1))
}
conn_resources() {
    # One bounded, aggregate sample per minute. Do not read any fd targets or command lines.
    local _dir=$1 _field _role _token _pid _rss _fds _threads _v _k _tail _out= _mib
    CONN_HEALTH="up=$LL_UP_RAW usb=$CONN_USB_NET lease=$CONN_LEASE"
    for _field in $CONN_PROCS; do
        _role=${_field%%=*}; _token=${_field#*=}; _pid=${_token%%:*}
        case "$_role" in sink|pp|dipo|iap2) ;; *) continue ;; esac
        case "$_pid" in ''|*[!0-9]*) continue ;; esac
        _rss=- _fds=- _threads=-
        while read -r _k _v _tail; do
            case "$_v" in ''|*[!0-9]*) continue ;; esac
            case "$_k" in VmRSS:) _rss=$_v ;; Threads:) _threads=$_v ;; esac
        done 2>/dev/null < "/proc/$_pid/status"
        if [ -r "/proc/$_pid/fd" ] && [ -x "/proc/$_pid/fd" ]; then
            set +f; set -- /proc/"$_pid"/fd/[0-9]*; set -f
            case "$1" in *'*') _fds=0 ;; *) _fds=$# ;; esac
        fi
        [ "$(ll_pid_token "$_pid")" = "${_token#*:}" ] || continue
        _out="$_out $_role=$_pid/${_token#*:}/$_fds/$_rss/$_threads"
        case "$_role" in dipo|iap2|sink)
            _mib=-
            [ "$_rss" = - ] || _mib=$((_rss / 1024))
            CONN_HEALTH="$CONN_HEALTH ${_role:0:1}=$_pid/$_fds/$_mib" ;;
        esac
    done
    case ",$CONN_IF," in *,wlan0:up,*) _v=1 ;; *,wlan0:down,*) _v=0 ;; *,wlan0:*) _v=2 ;; *) _v=-1 ;; esac
    CONN_HEALTH="$CONN_HEALTH w=$_v"
    if [ "${#CONN_HEALTH}" -gt 88 ]; then
        # Keep the sampled FD/RSS/PID triples on long uptimes. The full numeric
        # lease generation remains in conn.txt alongside this sample.
        CONN_HEALTH="u=$LL_UP n=$CONN_USB_NET l=${CONN_LEASE%%/*}/${CONN_LEASE##*/} ${CONN_HEALTH#*lease=* }"
    fi
    conn_write "$_dir" "up=$LL_UP_RAW resources v=1$_out"
}
conn_fault_context() {
    # Group a burst between samples. The incident pages retain individual causes.
    local _dir=$1 _basis="$CONN_USB_NET/$CONN_LEASE/$CONN_IF/$CONN_PROCS" _mark= _at _reason=0
    [ ! -s "$_dir/fault.mark" ] || IFS= read -r _mark < "$_dir/fault.mark"
    case "$_mark" in [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]) ;; *) _mark= ;; esac
    if [ -n "$_mark" ] && [ "$_mark" != "$CONN_MARK" ]; then _reason=1; fi
    if [ -n "$CONN_BASIS" ] && [ "$CONN_BASIS" != "$_basis" ]; then _reason=$((_reason + 2)); fi
    CONN_MARK=$_mark CONN_BASIS=$_basis
    if [ "$_reason" -ne 0 ]; then
        if [ ! -e "$_dir/fault.context" ] && [ ! -L "$_dir/fault.context" ]; then ll_touch "$_dir/fault.context"; fi
        if [ "$((_reason & 1))" -ne 0 ]; then _at=$_mark; else _at=$(date '+%m-%d %H:%M:%S' 2>/dev/null); fi
        [ -z "$CONN_HEALTH" ] || ll_fault_append context 8 "$_at ${_dir##*/} r=$_reason pre $CONN_HEALTH"
        conn_resources "$_dir"
        ll_fault_append context 8 "$_at ${_dir##*/} r=$_reason post $CONN_HEALTH"
        CONN_RESOURCE_AT=$LL_UP
    elif [ "$((LL_UP - CONN_RESOURCE_AT))" -ge "$CONN_ALIVE" ]; then
        conn_resources "$_dir"
        CONN_RESOURCE_AT=$LL_UP
    fi
}
conn_bt_summary() {
    local _line _n=0 _enabled=-1 _state=-1 _linked=0 _cut=0
    typeset -l _normalized
    while IFS= read -r _line; do
        if [ "$_n" -ge 256 ]; then _cut=1; break; fi
        _n=$((_n + 1))
        [ "${#_line}" -le 256 ] || continue
        _normalized=${_line##+([ $'\t'])}
        case "$_normalized" in
            'enabled: true'|'menable=true') _enabled=1 ;;
            'enabled: false'|'menable=false') _enabled=0 ;;
            'state: off'|'state: state_off'|'state: 10') _state=10 ;;
            'state: turning_on'|'state: state_turning_on'|'state: 11') _state=11 ;;
            'state: on'|'state: state_on'|'state: 12') _state=12 ;;
            'state: turning_off'|'state: state_turning_off'|'state: 13') _state=13 ;;
            'connectionstate: connected'|'connectionstate: 2'|'connection state: connected') _linked=1 ;;
        esac
    done
    print -r -- "enabled=$_enabled state=$_state connected_seen=$_linked cut=$_cut"
}
conn_bt() {
    local _summary
    _summary=$(ll_dump bluetooth_manager | conn_bt_summary)
    [ -n "$_summary" ] && [ "$_summary" != "$CONN_BT_LAST" ] || return 0
    CONN_BT_LAST=$_summary
    conn_write "$1" "up=$LL_UP_RAW btdump v=2 $_summary"
}
# One line at a scenario's start or end. $1 segment, $2 scenario, $3 step, $4 result. It runs in the app's call, so no dumpsys: nothing here can hang a button.
# conn_loop writes the same file. A rotation by it costs nothing, because each print opens the name anew.
ll_scenario_snap() {
    set -f
    conn_values "$1"
    set +f
    ll_free_mib
    print -r -- "up=$LL_UP_RAW scensnap v=1 n=$2 step=$3 result=$4 $CONN_NOW free_mib=$LL_FREE" 2>/dev/null >> "$1/conn.txt"
}
# Replaces the stage, like ll_dump: this tool may hang on a service, and it leaves a record so that a stop ends it.
conn_lister() {
    [ ! -e "$LL_RUN/stop.request" ] && [ -f "$LL_RAW_FLAG" ] || exit 0
    ll_write_self "$LL_RUN/connsvc.pid" || exit 1
    exec "$@" 2>/dev/null
}
conn_services() {
    # Once a segment: the names of the services this unit can dump, so that the next round does not guess. Names only.
    local _line _n=0
    { ( conn_lister service list ); ( conn_lister dumpsys -l ); } 2>/dev/null | while IFS= read -r _line; do
        [ "$_n" -lt 256 ] || break
        print -r -- "${_line:0:120}"
        _n=$((_n + 1))
    done 2>/dev/null > "$1/services.txt"
}
conn_loop() {
    # $1 segment. Leaves by itself: a KILL of the supervisor must not leave this behind.
    local _dir=$1 _last= _bt_at=-100 _alive=-100 _sync=0 _row
    CONN_COUNT=0 CONN_BT_LAST= CONN_RESOURCE_AT=-100 CONN_BASIS= CONN_MARK= CONN_HEALTH=
    if [ -f "$_dir/conn.txt" ]; then
        while IFS= read -r _row; do CONN_COUNT=$((CONN_COUNT + 1)); [ "$CONN_COUNT" -lt "$CONN_LINES" ] || break; done < "$_dir/conn.txt"
    fi
    LL_DUMP_RECORD=conndump.pid
    set -f
    # In the background: a stuck service must not keep the snapshots from starting.
    conn_services "$_dir" &
    while :; do
        [ ! -e "$LL_RUN/stop.request" ] && [ -f "$LL_RAW_FLAG" ] && ll_owned filter || exit 0
        ll_uptime
        conn_values "$_dir"
        if [ "$CONN_NOW" != "$_last" ] || [ "$((LL_UP - _alive))" -ge "$CONN_ALIVE" ]; then
            _last=$CONN_NOW _alive=$LL_UP
            ll_free_mib
            conn_write "$_dir" "up=$LL_UP_RAW connsnap v=1 $CONN_NOW free_mib=$LL_FREE"
        fi
        conn_fault_context "$_dir"
        if [ "$((LL_UP - _bt_at))" -ge "$CONN_BT_EVERY" ]; then
            _bt_at=$LL_UP
            conn_bt "$_dir"
        fi
        # What a power cut takes is the page cache of the last seconds, and the end of a connection is what this log is for.
        _sync=$((_sync + 1))
        if [ "$_sync" -ge 3 ]; then _sync=0; sync; fi
        sleep "$CONN_EVERY"
    done
}
# --- segments ---
# The sampler's files count: a bookmark in a quiet segment leaves only audio.txt. procs.txt does not, every segment writes it.
# Nor does a segment with a ring gap count as empty: seg.meta is what the next REPORT counts it from.
ll_seg_empty() {
    local _f _key _value
    [ ! -f "$1/fault.context" ] || return 1
    [ ! -s "$1/sessions.txt" ] && [ ! -s "$1/sessions.txt.1" ] || return 1
    for _f in navlog.txt navlog.txt.1 navlog.txt.2 navlog.txt.3 navlog.txt.4 navlog.txt.5 navlog.txt.6 navlog.txt.7 events.txt events.txt.1 events.txt.2 events.txt.3 audio.txt audio.txt.1 cluster.txt cluster.txt.1 detail.txt detail.txt.1 detail.txt.2 detail.txt.3 detail.txt.4 detail.txt.5 detail.txt.6 detail.txt.7; do
        [ ! -s "$1/$_f" ] || return 1
    done
    while IFS='=' read -r _key _value; do
        [ "$_key=$_value" != ring_gap=1 ] || return 1
    done 2>/dev/null < "$1/seg.meta"
    return 0
}
ll_seg_clean() {
    local _v=
    IFS= read -r _v 2>/dev/null < "$1/filter.done"
    [ "$_v" = ok ]
}
# Toolbox ls -l: mode owner group size date time name. An unreadable size counts as a full file.
# Prints the KiB of the directory and of its navigation and event text.
ll_dir_kib() {
    local _line _n _kib=0 _data=0 _list _rest _nl='
'
    _list=$(ls -l "$1" 2>/dev/null)
    _rest=$_list$_nl
    while [ -n "$_rest" ]; do
        _line=${_rest%%"$_nl"*}
        _rest=${_rest#*"$_nl"}
        [ -n "$_line" ] || continue
        set -f; set -- $_line; set +f
        case "$1" in -*) ;; *) continue ;; esac
        _n=$4
        case "$_n" in ''|*[!0-9]*) _kib=$((_kib + 2048)); _data=$((_data + 2048)); continue ;; esac
        # Sizes add up in KiB: an old 32 bit mksh could not sum the bytes.
        _kib=$((_kib + _n / 1024 + 1))
        case "$7" in navlog.txt*|events.txt*|detail.txt*) _data=$((_data + _n / 1024 + 1)) ;; esac
    done
    print -r -- "$_kib $_data"
}
ll_seg_kib() {
    # $1 dir, $2 = 1 when closed: a closed segment cannot grow, so remember its size.
    local _v= _d=
    if [ "$2" = 1 ]; then
        read -r _v _d 2>/dev/null < "$1/seg.kib"
        case "$_v:$_d" in *[!0-9:]*|:*|*:) ;; *) print -r -- "$_v"; return 0 ;; esac
    fi
    set -f; set -- "$1" "$2" $(ll_dir_kib "$1"); set +f
    [ "$2" != 1 ] || print -r -- "$3 $4" 2>/dev/null > "$1/seg.kib"
    print -r -- "$3"
}
# Parked wake boots leave a line or two, and the power usually goes before the filter can close:
# statistics say nothing here, sizes do. Reads what ll_seg_kib remembered for a closed segment.
ll_seg_sparse() {
    local _v= _d=
    [ ! -f "$1/fault.context" ] || return 1
    [ ! -s "$1/sessions.txt" ] && [ ! -s "$1/sessions.txt.1" ] || return 1
    read -r _v _d 2>/dev/null < "$1/seg.kib"
    case "$_d" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_d" -le "$LL_SPARSE_KIB" ]
}
ll_lost_read() {
    local _rest
    LOST_SEGS=0 LOST_KIB=0 LOST_SPARSE=0
    read -r LOST_SEGS LOST_KIB LOST_SPARSE _rest 2>/dev/null < "$LL_LOST"
    case "$LOST_SEGS" in ''|*[!0-9]*) LOST_SEGS=0 ;; esac
    case "$LOST_KIB" in ''|*[!0-9]*) LOST_KIB=0 ;; esac
    case "$LOST_SPARSE" in ''|*[!0-9]*) LOST_SPARSE=0 ;; esac
}
ll_lost_write() {
    print -r -- "$LOST_SEGS $LOST_KIB $LOST_SPARSE" 2>/dev/null > "$LL_LOST.tmp" && mv "$LL_LOST.tmp" "$LL_LOST" 2>/dev/null
}
# $1 = active segment path or empty. Empty closed segments go at once. Under pressure sparse closed
# segments go next, oldest first, so that parked wake boots cannot push a drive out of a nearly empty
# store. Then the detail text of closed segments, oldest first: up to 16 MiB a segment, and the numeric record outweighs it.
# Only then the oldest closed segment. The count is a guard on the copy and scan work, not a budget.
ll_prune() {
    # Eight pairs of 512 x 128-byte pages fit in 1 MiB; allow another 64 KiB
    # for allocation. Reserve this for the active journal and each staged copy.
    local _active=$1 _d _kib _kept _total=1088 _count=0 _pass _page
    for _d in "$LL_SPOOL"/*; do
        [ -d "$_d" ] || continue
        for _page in "$_d"/fault-*.txt*; do
            if [ -f "$_page" ]; then _total=$((_total + 1088)); break; fi
        done
    done
    for _d in "$LL_SEG"/s*; do
        [ -d "$_d" ] || continue
        if [ "$_d" != "$_active" ] && ll_seg_empty "$_d"; then
            rm -rf "$_d" 2>/dev/null
            continue
        fi
        if [ "$_d" = "$_active" ]; then _kib=$(ll_seg_kib "$_d" 0); else _kib=$(ll_seg_kib "$_d" 1); fi
        _total=$((_total + _kib)); _count=$((_count + 1))
    done
    [ "$_total" -gt "$LL_BUDGET_KIB" ] || [ "$_count" -gt "$LL_MAX_SEGMENTS" ] || return 0
    ll_lost_read
    for _pass in sparse detail oldest; do
        for _d in "$LL_SEG"/s*; do
            [ -d "$_d" ] && [ "$_d" != "$_active" ] || continue
            [ "$_total" -gt "$LL_BUDGET_KIB" ] || [ "$_count" -gt "$LL_MAX_SEGMENTS" ] || break 2
            if [ "$_pass" = sparse ]; then
                ll_seg_sparse "$_d" || continue
                LOST_SPARSE=$((LOST_SPARSE + 1))
            fi
            if [ "$_pass" = detail ]; then
                [ -f "$_d/detail.txt" ] || [ -f "$_d/detail.txt.1" ] || continue
                _kib=$(ll_seg_kib "$_d" 1)
                rm -f "$_d/detail.txt" "$_d/detail.txt.1" "$_d/detail.txt.2" "$_d/detail.txt.3" "$_d/detail.txt.4" "$_d/detail.txt.5" "$_d/detail.txt.6" "$_d/detail.txt.7" "$_d/seg.kib" 2>/dev/null
                _kept=$(ll_seg_kib "$_d" 1)
                _total=$((_total - _kib + _kept))
                LOST_KIB=$((LOST_KIB + _kib - _kept))
                ll_mark evict "seg=${_d##*/} kib=$((_kib - _kept)) pass=detail"
                continue
            fi
            _kib=$(ll_seg_kib "$_d" 1)
            rm -rf "$_d" 2>/dev/null
            _total=$((_total - _kib)); _count=$((_count - 1))
            LOST_SEGS=$((LOST_SEGS + 1)); LOST_KIB=$((LOST_KIB + _kib))
            ll_mark evict "seg=${_d##*/} kib=$_kib pass=$_pass"
        done
    done
    ll_lost_write
}
# Free MiB on /data, or -1 when the output is not understood. Toolbox forms:
#   /data  991.9M  270.7M  721.2M  4096       and older  /data: 991M total, 270M used, 721M available (block size 4096)
ll_free_mib() {
    local _out _rest _line _v= _int _frac _prev _nl='
'
    LL_FREE=-1
    _out=$(df /data 2>/dev/null)
    _rest=$_out$_nl
    while [ -n "$_rest" ]; do
        _line=${_rest%%"$_nl"*}
        _rest=${_rest#*"$_nl"}
        [ -n "$_line" ] || continue
        set -f; set -- $_line; set +f
        case "$1" in
            /data)
                [ "$#" -ge 4 ] && _v=$4 ;;
            /data:)
                _prev=
                for _int in "$@"; do
                    case "$_int" in available*) _v=$_prev ;; esac
                    _prev=$_int
                done ;;
        esac
    done
    _int=${_v%%[.KkMmGgTt]*}
    _frac=${_v#"$_int"}; _frac=${_frac#.}; _frac=${_frac%%[KkMmGgTt]*}; _frac=${_frac%"${_frac#?}"}
    case "$_int" in ''|*[!0-9]*) return 0 ;; esac
    case "$_frac" in *[!0-9]*) return 0 ;; esac
    case "$_v" in
        *[Kk]) LL_FREE=$((_int / 1024)) ;;
        *[Mm]) LL_FREE=$_int ;;
        *[Gg]) LL_FREE=$((_int * 1024 + ${_frac:-0} * 102)) ;;
        *[Tt]) LL_FREE=1048576 ;;
    esac
}
ll_next_mark() {
    local _n=0
    [ -f "$LL_MARKS" ] || return 0
    while IFS= read -r LL_MARK_LINE; do _n=$((_n + 1)); done < "$LL_MARKS"
    LL_MARK_COUNT=$_n
}
ll_mark() {
    # $1 kind, $2 numeric details. Never user text. Bounded: keeps the newest half when full.
    local _wall _skip _line
    LL_MARK_COUNT=0
    ll_next_mark
    if [ "$LL_MARK_COUNT" -ge "$LL_MARKS_MAX" ]; then
        _skip=$((LL_MARK_COUNT - LL_MARKS_MAX / 2))
        ll_touch "$LL_MARKS.tmp"
        while IFS= read -r _line; do
            if [ "$_skip" -gt 0 ]; then _skip=$((_skip - 1)); continue; fi
            print -r -- "$_line" >> "$LL_MARKS.tmp"
        done < "$LL_MARKS"
        mv "$LL_MARKS.tmp" "$LL_MARKS" 2>/dev/null
    fi
    ll_uptime
    _wall=$(date '+%Y-%m-%d_%H:%M:%S' 2>/dev/null)
    print -r -- "kind=$1 up=$LL_UP_RAW wall=$_wall $2" 2>/dev/null >> "$LL_MARKS"
}
# Remember where the newest same-boot segment ended, so the next one neither repeats nor loses lines.
ll_record_last() {
    local _d _newest= _boot= _stamp=none _lines=0 _key _value _f _line _s _rstamp=none _rlines=0
    for _d in "$LL_SEG"/s*; do [ -d "$_d" ] && _newest=$_d; done
    [ -n "$_newest" ] && [ -f "$_newest/seg.meta" ] || return 0
    ll_read_boot || return 0
    while IFS='=' read -r _key _value; do
        case "$_key" in boot_id) _boot=$_value ;; esac
    done < "$_newest/seg.meta"
    [ "$_boot" = "$LL_BOOT" ] || return 0
    if [ -f "$_newest/filter.stats" ]; then
        while IFS='=' read -r _key _value; do
            case "$_key" in
                last_stamp) _stamp=$_value ;;
                last_stamp_lines) _lines=$_value ;;
            esac
        done < "$_newest/filter.stats"
    fi
    if ! ll_seg_clean "$_newest"; then
        # The periodic statistics may lag a killed filter; the active ring files do not. Both count
        # the same lines, so they are never added. A rotation can hide lines of that millisecond from
        # the ring, so for an equal stamp the larger count stands.
        for _f in navlog.txt events.txt; do
            [ -f "$_newest/$_f" ] || continue
            while IFS= read -r _line; do
                _s=${_line:0:18}
                if [ "$_rstamp" = none ] || [[ "$_s" > "$_rstamp" ]]; then
                    _rstamp=$_s; _rlines=1
                elif [ "$_s" = "$_rstamp" ]; then
                    _rlines=$((_rlines + 1))
                fi
            done < "$_newest/$_f"
        done
        if [ "$_rstamp" != none ]; then
            if [ "$_stamp" = none ] || [[ "$_rstamp" > "$_stamp" ]]; then
                _stamp=$_rstamp; _lines=$_rlines
            elif [ "$_rstamp" = "$_stamp" ] && [ "$_rlines" -gt "$_lines" ]; then
                _lines=$_rlines
            fi
        fi
    fi
    [ "$_stamp" != none ] || return 0
    print -r -- "$LL_BOOT $_stamp|$_lines" 2>/dev/null > "$LL_RUN/last.stamp.tmp" &&
      mv "$LL_RUN/last.stamp.tmp" "$LL_RUN/last.stamp" 2>/dev/null
}
# When the logger was stopped to be restarted in this boot. Only such a restart can lose lines without
# anyone having asked for a pause, so nothing else writes this.
ll_note_stop() {
    local _wall
    _wall=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
    case "$_wall" in
        [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9]) ;;
        *) return 0 ;;
    esac
    print -r -- "$LL_BOOT $_wall" 2>/dev/null > "$LL_STOP_WALL"
}
ll_first_stamp() {
    # Reads a logcat dump, prints the stamp of its first line and leaves: the dump ends on the closed pipe.
    local _a _b _rest _n=0
    while [ "$_n" -lt 4 ] && read -r _a _b _rest; do
        case "$_a $_b" in
            [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9])
                print -r -- "$_a $_b"
                return 0 ;;
        esac
        _n=$((_n + 1))
    done
}
# Sets LL_GAP=1 when a buffer no longer reaches back to the stop: what the app wrote in between may have
# been overwritten. Each buffer on its own and with no tag filter: the merged, filtered view shows the old
# lines of the slow system buffer long after the busy main buffer has wrapped, and a quiet tag says nothing.
ll_ring_gap() {
    local _line= _b _old _wall _now
    LL_GAP=0
    IFS= read -r _line 2>/dev/null < "$LL_STOP_WALL" || return 0
    rm -f "$LL_STOP_WALL"
    case "$_line" in "$LL_BOOT "*) ;; *) return 0 ;; esac
    _wall=${_line#* }
    # A clock that moved backward makes the stamps incomparable.
    _now=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
    if [[ "$_now" < "$_wall" ]]; then return 0; fi
    for _b in main system; do
        _old=$(logcat -d -v threadtime -b "$_b" 2>/dev/null | ll_first_stamp)
        [ -n "$_old" ] || continue
        if [[ "$_old" > "$_wall.999" ]]; then LL_GAP=1; fi
    done
}
ll_skip_value() {
    local _line=
    LL_SKIP=
    IFS= read -r _line 2>/dev/null < "$LL_RUN/last.stamp" || return 0
    ll_read_boot || return 0
    case "$_line" in "$LL_BOOT "*) LL_SKIP=${_line#* } ;; esac
}
