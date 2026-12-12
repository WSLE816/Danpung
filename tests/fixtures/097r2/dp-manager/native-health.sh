#!/system/bin/sh
# Record only allowlisted component/reason pairs. Discard all original log text.
export PATH=/system/bin:/system/xbin
umask 077
dir=/data/nemesis/danpung-native
DCORE=/data/nemesis/apps/danpung/bin/DCore
control=/data/nemesis/danpung-control
next_crash=0

# safe off 후 첫 부팅에는 킬스위치를 평가하기 전에 USB가 남긴 표시를 회수한다.
clear_safemode() {
    local _status _first _nl='
'
    [ -f "$control/D.off.safemode" ] && [ ! -L "$control/D.off.safemode" ] || return
    _status=$(/system/xbin/nemesis livepatch status 2>/dev/null) || return
    _first=${_status%%"$_nl"*}
    case " $_first " in
        *' safe=0 '*) rm -f "$control/D.off.safemode" && setprop sys.danpung.doff_cleared 1 ;;
    esac
}

health_enabled() {
    local _name
    for _name in D.off D.off.safemode DCore.off DHealth.off; do
        [ ! -e "$control/$_name" ] && [ ! -L "$control/$_name" ] || return 1
    done
}

health_retryable() {
    local _saved _count _extra
    HEALTH_COUNT=0
    [ ! -L "$1" ] || return 1
    [ -e "$1" ] || return 0
    [ -f "$1" ] && read -r _saved _count _extra < "$1" || return 1
    [ "$_saved" = "$2" ] || return 0
    [ -z "$_extra" ] || return 1
    case "$_count" in 0|1) HEALTH_COUNT=$_count ;; *) return 1 ;; esac
}

supervise_health() {
    local _path _boot _rc _child= STOP=0 _retried=0
    local _fuse=$control/dcrash.health _tmp=$control/.dcrash.health.new.$$
    for _path in /data /data/nemesis "$control"; do [ ! -L "$_path" ] || return; done
    clear_safemode
    health_enabled || return
    for _path in /data/nemesis/apps /data/nemesis/apps/danpung "${DCORE%/*}" "$DCORE"; do
        [ ! -L "$_path" ] || return
    done
    [ -f "$DCORE" ] || return
    [ -x "$DCORE" ] || chmod 0755 "$DCORE" 2>/dev/null
    [ -x "$DCORE" ] || return
    { [ -d "$control" ] || mkdir "$control"; } && chmod 755 "$control" || return
    IFS= read -r _boot < /proc/sys/kernel/random/boot_id || return
    case "$_boot" in *[!a-fA-F0-9-]*) return ;; esac
    [ "${#_boot}" -eq 36 ] && health_retryable "$_fuse" "$_boot" || return

    # 전경 명령이 끝날 때까지 지연되는 mksh 트랩은 서비스의 200 ms 정지를 놓친다.
    trap 'STOP=1; [ -n "$_child" ] && kill -TERM "$_child" 2>/dev/null' HUP INT TERM
    while health_enabled; do
        [ "$STOP" = 0 ] || exit 0
        "$DCORE" health &
        _child=$!
        if [ "$STOP" = 1 ]; then kill -TERM "$_child" 2>/dev/null; exit 0; fi
        wait "$_child"
        _rc=$?
        _child=
        [ "$STOP" = 0 ] || exit 0
        case "$_rc" in
            0) exit 0 ;;
            75|126|127) break ;;
        esac
        # 자식이 실행되는 동안 d-reset이 해제한 이전 카운트를 되살리지 않는다.
        health_retryable "$_fuse" "$_boot" || break
        HEALTH_COUNT=$((HEALTH_COUNT + 1))
        [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || break
        if ! { print -r -- "$_boot $HEALTH_COUNT" > "$_tmp" && chmod 644 "$_tmp" && mv "$_tmp" "$_fuse"; }; then
            rm -f "$_tmp"
            break
        fi
        [ "$HEALTH_COUNT" -lt 2 ] && [ "$_retried" = 0 ] || break
        _retried=1
    done
    trap - HUP INT TERM
    [ "$STOP" = 0 ] || exit 0
}

# 재시작 예산을 소모하지 않도록 위임·실패·비활성화 시 같은 PID로 셸 감시를 이어간다.
supervise_health

native_app() {
    case "$1" in
        com.daudio.app.dipo) component=carplay ;;
        com.tcc.iap2server) component=iap2 ;;
        com.google.android.projection.sink) component=aa ;;
        com.android.bluetooth) component=bt ;;
        *) return 1 ;;
    esac
}

# KitKat prints the app name and exception on separate AndroidRuntime rows.
# Keep only fixed app codes for the eight latest fatal blocks, even if /proc has gone.
track_crash() {
    local i=0 now app
    crash_app=
    case "$pid" in ''|*[!0-9]*) return ;; esac
    case "$tid" in ''|*[!0-9]*) return ;; esac
    while [ "$i" -lt 8 ] && [ "${crash_pid[i]}" != "$pid" ]; do (( i++ )); done
    now=$((10#${clock:0:2} * 3600000 + 10#${clock:3:2} * 60000 + 10#${clock:6:2} * 1000 + 10#${clock:9:3}))
    case "$message" in
        'FATAL EXCEPTION: '*)
            if [ "$i" -eq 8 ]; then i=$next_crash; next_crash=$(((i + 1) % 8)); fi
            crash_pid[i]=$pid; crash_tid[i]=$tid; crash_day[i]=$day; crash_time[i]=$now
            crash_owner[i]=pending
            return ;;
    esac
    [ "$i" -lt 8 ] || return
    if [ "${crash_day[i]}" != "$day" ] || (( now < crash_time[i] || now - crash_time[i] > 2000 )); then
        crash_pid[i]=
        return
    fi
    case "$message" in
        'Process: '*)
            if [ "${crash_owner[i]}" = pending ] && [ "${crash_tid[i]}" = "$tid" ]; then
                app=${message#'Process: '}; app=${app%%,*}
                if [ "$message" = "Process: $app, PID: $pid" ] && native_app "$app"; then
                    crash_owner[i]=$component
                    return
                fi
            fi
            crash_owner[i]=unknown ;;
        'FATAL EXCEPTION'*) crash_owner[i]=unknown ;;
        *)
            [ "${crash_tid[i]}" = "$tid" ] || return
            case "$message" in
                *.*Exception:*|*.*Error:*|'Caused by: '*|'Suppressed: '*) crash_app=${crash_owner[i]} ;;
                'at '*|'... '*) ;;
                *) crash_pid[i]= ;;
            esac ;;
    esac
}

classify_native() {
    local tag=$1 message=$2 command=
    case "$tag" in
        AndroidRuntime|linker|dalvikvm|DanpungNative|EV6AAC) ;;
        *) return 1 ;;
    esac
    case "$message" in
        *UnsatisfiedLinkError*|*'Native method not found'*|*'No implementation found for native'*) reason=jni ;;
        *'cannot locate symbol'*|*'undefined symbol'*|*'missing symbols'*) reason=symbol ;;
        *'could not load library'*|*'dlopen failed'*|*'libopus.so not found'*|*'FDK providers unavailable'*) reason=load ;;
        *'iap2 journal unavailable'*|*'iap2 previous handoff unresolved'*) reason=journal ;;
        *) return 1 ;;
    esac
    case "$tag:$message" in
        DanpungNative:*) component=iap2 ;;
        EV6AAC:*) component=codec ;;
        *libCarPlay*|*CarPlayAndroid*|*libev6aac.so*) component=carplay ;;
        *libiap2*|*libIap2Acc*) component=iap2 ;;
        *libautoreceiver_infobank*) component=aa ;;
        *libbluetooth_jni*) component=bt ;;
        *)
            if [ "$reason" = jni ]; then
                # Dalvik renders the same stock JNI owner as a Java name or a DEX descriptor.
                case " $message" in
                    *[!a-zA-Z0-9_./$]com.daudio.app.dipo.[a-zA-Z_]*|*[!a-zA-Z0-9_./$]Lcom/daudio/app/dipo/*) component=carplay; return 0 ;;
                    *[!a-zA-Z0-9_./$]com.google.android.projection.[a-zA-Z_]*|*[!a-zA-Z0-9_./$]Lcom/google/android/projection/*) component=aa; return 0 ;;
                    *[!a-zA-Z0-9_./$]com.android.bluetooth.[a-zA-Z_]*|*[!a-zA-Z0-9_./$]Lcom/android/bluetooth/*) component=bt; return 0 ;;
                    *[!a-zA-Z0-9_./$]com.tcc.iap2.[a-zA-Z_]*|*[!a-zA-Z0-9_./$]Lcom/tcc/iap2/*) component=iap2; return 0 ;;
                    *[!a-zA-Z0-9_./$]com.tcc.iap2server.Iap2Service.[a-zA-Z_]*|\
                    *[!a-zA-Z0-9_./$]com/tcc/iap2server/Iap2Service.[a-zA-Z_]*|\
                    *[!a-zA-Z0-9_./$]Lcom/tcc/iap2server/Iap2Service\;*) component=iap2; return 0 ;;
                esac
            fi
            if [ "$tag" = AndroidRuntime ] && [ -n "$crash_app" ]; then
                case "$crash_app" in pending|unknown) return 1 ;; esac
                component=$crash_app
                return 0
            fi
            case "$pid" in ''|*[!0-9]*) return 1 ;; esac
            IFS= read -r -d '' command 2>/dev/null < "/proc/$pid/cmdline"
            native_app "$command" || return 1 ;;
    esac
}

record_native() {
    local file=$dir/$component.$reason last= tmp=$dir/runtime.new
    [ ! -L "$file" ] || return 1
    if [ -f "$file" ]; then IFS= read -r last 2>/dev/null < "$file"; fi
    # First observation per boot and category, including after a service restart.
    case "$last" in "v2 $generation $boot "*) return 0 ;; esac
    [ ! -L "$tmp" ] && { [ ! -e "$tmp" ] || [ -f "$tmp" ]; } || return 1
    print -r -- "v2 $generation $boot $day $clock" > "$tmp" && chmod 600 "$tmp" && mv "$tmp" "$file" && sync && return 0
    rm -f "$tmp"
    return 1
}

[ ! -L /data/nemesis ] && [ ! -L "$dir" ] || exit 1
# 단독 복구 환경에서도 네이티브 오류 감시는 계속한다.
sched_common=/data/nemesis/apps/danpung/dp-manager/common.sh
sched_loaded=0
if [ -f "$sched_common" ]; then
    for path in /data/nemesis/apps /data/nemesis/apps/danpung "${sched_common%/*}" "$sched_common"; do
        [ ! -L "$path" ] || exit 1
    done
    . "$sched_common"
    sched_loaded=1
    ll_sched_bg
fi
[ -d "$dir" ] || mkdir "$dir" || exit 1
chmod 700 "$dir" || exit 1
IFS= read -r boot 2>/dev/null < /proc/sys/kernel/random/boot_id || exit 1
case "$boot" in ''|*[!a-fA-F0-9-]*) exit 1 ;; esac
[ "${#boot}" -eq 36 ] || exit 1
[ -f "$dir/generation" ] && [ ! -L "$dir/generation" ] &&
    read -r version generation installed_boot extra < "$dir/generation" || exit 1
case "$generation:$installed_boot" in *[!a-f0-9:-]*) exit 1 ;; esac
[ "$version" = v2 ] && [ -z "$extra" ] && [ "${#generation}" -eq 36 ] && [ "${#installed_boot}" -eq 36 ] || exit 1
setprop sys.danpung.native.gen "$generation" || exit 1
admitted=1
[ "$boot" != "$installed_boot" ] || admitted=0
( [ "$sched_loaded" = 0 ] || ll_sched_bg; exec /system/bin/logcat -v threadtime -b main -b system AndroidRuntime:E linker:W dalvikvm:W DanpungNative:W DanpungNativeEpoch:I EV6AAC:I '*:S' ) |&
reader=$!
trap 'kill "$reader" 2>/dev/null; wait "$reader" 2>/dev/null; exit 0' HUP INT TERM
if [ "$admitted" = 0 ]; then log -p i -t DanpungNativeEpoch "$generation:reader:$$"; fi
while read -p -r day clock pid tid priority tag message; do
    case "$day" in [0-9][0-9]-[0-9][0-9]) ;; *) continue ;; esac
    case "$clock" in [0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]) ;; *) continue ;; esac
    tag=${tag%:}
    message=${message#': '}
    if [ "$tag" = DanpungNativeEpoch ]; then
        case "$message" in "$generation"|"$generation:reader:$$") admitted=1 ;; esac
        continue
    fi
    [ "$admitted" = 1 ] || continue
    if [ "$tag" = AndroidRuntime ]; then track_crash; fi
    classify_native "$tag" "$message" && record_native
done
wait "$reader"
