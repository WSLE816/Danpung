#!/system/bin/sh
# Record only allowlisted component/reason pairs. Discard all original log text.
export PATH=/system/bin:/system/xbin
umask 077
dir=/data/nemesis/danpung-native
next_crash=0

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
/system/bin/logcat -v threadtime -b main -b system AndroidRuntime:E linker:W dalvikvm:W DanpungNative:W DanpungNativeEpoch:I EV6AAC:I '*:S' |&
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
