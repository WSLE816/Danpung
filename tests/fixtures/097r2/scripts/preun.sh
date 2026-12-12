#!/system/bin/sh
# Danpung LivePatch preuninstall hook.
# Pure KitKat mksh + toolbox only. ZERO writes under /system.
# Runs on both `nemesis install --update` and real `uninstall`/`wipe`.
export PATH=/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
export LC_ALL=C
umask 077

LP_APP=/data/nemesis/apps/danpung
LP_NEMESIS=/system/xbin/nemesis
LP_CONF_DIR=/data/nemesis/danpung-control
LP_ADB_SAVED=$LP_CONF_DIR/adb.saved
LP_ADB_LEGACY=/data/nemesis/wireless.carplay.aa.adb
LP_DIPO_FILES=/data/data/com.daudio.app.dipo/files
LP_GPM_FILES=/data/data/com.google.android.projection.sink/files
LP_APPS="HKMC_GPM HKMC_DiPO HKMC_Navi_ExSL Iap2ServerApp PhoneProjection Bluetooth HKMC_BtSettings"

# All 38 persist.danpung.* properties (20 public + lane_log alias + 17 retired).
LP_PERSIST_PROPS="persist.danpung.lane.mode persist.danpung.cp.lanes persist.danpung.lane.log persist.danpung.delete.aa persist.danpung.owner.r4bridge persist.danpung.lane.src persist.danpung.lane.hl persist.danpung.lane.dist persist.danpung.lane.gauge persist.danpung.turn.split persist.danpung.log persist.danpung.lane.dim persist.danpung.lane.gate persist.danpung.tbt.standard persist.danpung.ar.dist persist.danpung.cp.keepbt persist.danpung.cp.navaudio persist.danpung.media.autopopup persist.danpung.aa.version persist.danpung.detail.log persist.danpung.ar.speed persist.danpung.ar.low.kmh persist.danpung.ar.low.m persist.danpung.ar.high.kmh persist.danpung.ar.high.m persist.danpung.dist.round persist.danpung.bt.relisten persist.danpung.switch.keep persist.danpung.switch.autoenter persist.danpung.switch.autoplay persist.danpung.aa.climate persist.danpung.aa.dpi persist.danpung.aa.buffer persist.danpung.aa.seat_c persist.danpung.cp.climate persist.danpung.cp.reardefrost persist.danpung.cp.theme persist.danpung.cp.appearance"

# Runtime sys.danpung.* properties cleared on full removal.
LP_SYS_PROPS="sys.danpung.aa sys.danpung.aaclimate sys.danpung.ar.aa sys.danpung.ar.cp sys.danpung.cc.guard sys.danpung.cp sys.danpung.cp.stopping sys.danpung.cpappear sys.danpung.cpappear.set sys.danpung.cpc.guard sys.danpung.cplayout sys.danpung.cplayout0 sys.danpung.cpreq sys.danpung.cpreq0 sys.danpung.cpsess sys.danpung.cpsess0 sys.danpung.cpstd.guard sys.danpung.cptheme sys.danpung.cptheme.guard sys.danpung.cpretry sys.danpung.d.carplay sys.danpung.d.climate sys.danpung.doff_cleared sys.danpung.grt.ap sys.danpung.main sys.danpung.navpcm sys.danpung.ppswitch sys.danpung.themegate"

# 4 iAP2 debug properties (LL_IAP2_PROPS).
LP_IAP2_PROPS="persist.iap2.debug.dbg persist.iap2.debug.data persist.iap2.dbg.control persist.iap2.data.control"

# NEMESIS 1.17.2 queue.c execs install --update; util.c forks directly into
# sh <hook>. NEMESIS_JOB alone also exists during a real queued uninstall.
LP_IS_UPDATE=0
if [ -r "/proc/$PPID/cmdline" ]; then
    while IFS= read -r -d '' _a || [ -n "$_a" ]; do
        if [ "$_a" = --update ]; then
            LP_IS_UPDATE=1
            break
        fi
    done 2>/dev/null < "/proc/$PPID/cmdline"
fi

# 2. Always stop child processes cleanly (dp-usbwifi-provider, dp-logd, legacy service names, pattern.sh).
if [ -f "$LP_APP/dp-usbwifi/service.sh" ] && [ ! -L "$LP_APP/dp-usbwifi/service.sh" ]; then
    /system/bin/sh "$LP_APP/dp-usbwifi/service.sh" stop </dev/null >/dev/null 2>&1 || true
elif [ -f "$LP_APP/kr-grt-usbwifi/service.sh" ] && [ ! -L "$LP_APP/kr-grt-usbwifi/service.sh" ]; then
    /system/bin/sh "$LP_APP/kr-grt-usbwifi/service.sh" stop </dev/null >/dev/null 2>&1 || true
fi
if [ -x "$LP_NEMESIS" ]; then
    "$LP_NEMESIS" service stop danpung/dp-usbwifi-provider >/dev/null 2>&1 || true
    "$LP_NEMESIS" service stop danpung/dp-logd >/dev/null 2>&1 || true
    "$LP_NEMESIS" service stop danpung/dp-native-health >/dev/null 2>&1 || true
    "$LP_NEMESIS" service stop danpung/dp-climate >/dev/null 2>&1 || true
    "$LP_NEMESIS" service stop danpung/grt-usbwifi-provider >/dev/null 2>&1 || true
    "$LP_NEMESIS" service stop danpung/logd >/dev/null 2>&1 || true
fi
setprop sys.danpung.grt.ap "" 2>/dev/null || true

if [ -f "$LP_APP/dp-manager/control.sh" ] && [ ! -L "$LP_APP/dp-manager/control.sh" ]; then
    /system/bin/sh "$LP_APP/dp-manager/control.sh" stop-for-uninstall </dev/null >/dev/null 2>&1 || true
elif [ -f "$LP_APP/kr-control/control.sh" ] && [ ! -L "$LP_APP/kr-control/control.sh" ]; then
    /system/bin/sh "$LP_APP/kr-control/control.sh" stop-for-uninstall </dev/null >/dev/null 2>&1 || true
fi

lp_stop_pidfile() {
    local _pf=$1 _expect=$2 _pid _a
    [ -f "$_pf" ] && [ ! -L "$_pf" ] || return 0
    IFS= read -r _pid 2>/dev/null < "$_pf" || return 0
    _pid=${_pid%% *}
    case "$_pid" in ''|*[!0-9]*) return 0 ;; esac
    [ -r "/proc/$_pid/cmdline" ] || return 0
    while IFS= read -r -d '' _a || [ -n "$_a" ]; do
        case "$_a" in
            *"$_expect"*)
                kill "$_pid" 2>/dev/null || true
                return 0
                ;;
        esac
    done 2>/dev/null < "/proc/$_pid/cmdline"
}
lp_stop_pidfile /data/nemesis/danpung-log/run/pattern.pid pattern
lp_stop_pidfile /data/nemesis/danpung-log/run/logd.pid logd
lp_stop_pidfile /data/nemesis/danpung-log/run/connsnap.pid logd

# On --update, preserve settings, guards, properties, ADB state, and runtime files.
if [ "$LP_IS_UPDATE" = 1 ]; then
    exit 0
fi

# 완전 제거는 관리 라이브러리가 이미 사라져도 네 앱의 정규 퓨즈 파일을 정리한다.
# 검사한 디렉터리에서 상대 이름만 지워 링크나 뒤이은 경로 교체를 따르지 않는다.
lp_remove_app_guards() (
    local _root=${DANPUNG_DATA_ROOT:-/data/data} _dir _path _guard _suffix
    case "$_root" in /|/system|/system/*|*..*) return 1 ;; /*) ;; *) return 1 ;; esac
    _dir=$_root/$1/files
    CDPATH= cd -P "$_dir" 2>/dev/null || return 0
    case "$PWD" in /system/*|"/$1/files") return 1 ;; esac
    _path=$_dir
    while [ -n "$_path" ] && [ "$_path" != / ]; do
        [ ! -L "$_path" ] || return 0
        _path=${_path%/*}
    done
    [ . -ef "$_dir" ] || return 1
    # iAP2 쪽 DCarPlay 기록은 전용 접두사를 사용한다. 앱의 다른 파일은 보존한다.
    if [ "$1" = com.tcc.iap2server ] && [ "$2" = d_carplay ]; then
        for _guard in d_carplay.*; do
            [ -f "$_guard" ] || [ -L "$_guard" ] || continue
            rm -f "$_guard" || return 1
        done
        return 0
    fi
    for _guard in "$2.loading" "$2.starts" "$2.sess_guard"; do
        for _suffix in '' .tmp .new; do
            [ ! -L "$_guard$_suffix" ] && [ -f "$_guard$_suffix" ] || continue
            rm -f "$_guard$_suffix" || return 1
        done
    done
    # 갱신·실행 중 복구는 이 inode를 공유한다. 완전 제거에서만 정규 잠금 파일을 정리한다.
    if [ ! -L "$2.lock" ] && [ -f "$2.lock" ]; then
        rm -f "$2.lock" || return 1
    fi
)
for _pkg in com.google.android.projection.sink com.daudio.app.dipo com.tcc.iap2server com.mnsoft.navi; do
    lp_remove_app_guards "$_pkg" d_lanes || exit 1
done
lp_remove_app_guards com.daudio.app.dipo d_carplay || exit 1
lp_remove_app_guards com.tcc.iap2server d_carplay || exit 1
lp_remove_app_guards com.google.android.projection.sink d_aa || exit 1

# 3. Real uninstall / wipe only: restore ADB network setting (port BEFORE enable; delete saved record only after confirmed restore).
lp_adb_restore() {
    local _f=$1 _dir=${1%/*} _p _k _want_port=0 _want_enable=0 _ok=1 _try _got _rok _open=0
    [ ! -L /data ] && [ ! -L /data/nemesis ] && [ ! -L "$_dir" ] || return 1
    _p=$_dir
    while [ -n "$_p" ] && [ "$_p" != / ]; do
        [ ! -L "$_p" ] || return 1
        _p=${_p%/*}
    done
    [ ! -L "$_f" ] && [ -f "$_f" ] && [ -s "$_f" ] || return 0
    {
        _open=1
        while IFS= read -r _k || [ -n "$_k" ]; do
            case "$_k" in
                port) _want_port=1 ;;
                enable) _want_enable=1 ;;
            esac
        done
    } 2>/dev/null < "$_f"
    [ "$_open" = 1 ] || return 1
    if [ "$_want_port" = 1 ]; then
        if [ -L /data/property ]; then
            _ok=0
        else
            setprop persist.adb.tcp.port "" 2>/dev/null || _ok=0
            rm -f /data/property/persist.adb.tcp.port 2>/dev/null || _ok=0
            _try=0 _rok=0 _got=
            if _got=$(getprop persist.adb.tcp.port 2>/dev/null); then _rok=1; fi
            while { [ "$_rok" != 1 ] || [ -n "$_got" ]; } && [ "$_try" -lt 3 ]; do
                sleep 1
                _try=$((_try + 1))
                _rok=0
                if _got=$(getprop persist.adb.tcp.port 2>/dev/null); then _rok=1; fi
            done
            if [ "$_rok" != 1 ] || [ -n "$_got" ] || [ -e /data/property/persist.adb.tcp.port ] || [ -L /data/property/persist.adb.tcp.port ]; then
                _ok=0
            fi
        fi
    fi
    if [ "$_want_enable" = 1 ]; then
        setprop persist.service.adb.tcp.enable 1 2>/dev/null || _ok=0
        _try=0 _rok=0 _got=
        if _got=$(getprop persist.service.adb.tcp.enable 2>/dev/null); then _rok=1; fi
        while { [ "$_rok" != 1 ] || [ "$_got" != 1 ]; } && [ "$_try" -lt 3 ]; do
            sleep 1
            _try=$((_try + 1))
            _rok=0
            if _got=$(getprop persist.service.adb.tcp.enable 2>/dev/null); then _rok=1; fi
        done
        if [ "$_rok" != 1 ] || [ "$_got" != 1 ]; then
            _ok=0
        fi
    fi
    if [ "$_ok" = 1 ]; then
        rm -f "$_f" 2>/dev/null || true
    fi
}
lp_adb_restore "$LP_ADB_SAVED"
lp_adb_restore "$LP_ADB_LEGACY"

# 4. Clear the 38 settings entries, legacy files and runtime properties, then restore the iAP2 flags.
lp_clear_persist() {
    local _p=$1 _cur= _file=/data/property/$1 _file_only=0
    [ ! -L /data/property ] || return 1
    # The glob below may also find old filenames outside the ASCII property alphabet.
    case "$_p" in *[!A-Za-z0-9._-]*) _file_only=1 ;; esac
    if [ "${#_p}" -gt 31 ] || [ "$_file_only" = 1 ]; then
        if [ ! -L /data/property ] && [ ! -L "$_file" ] && [ -f "$_file" ]; then rm -f "$_file" 2>/dev/null; fi
        return $?
    fi
    if _cur=$(getprop "$_p" 2>/dev/null) && [ -z "$_cur" ] && [ ! -e "/data/property/$_p" ] && [ ! -L "/data/property/$_p" ]; then
        return 0
    fi
    setprop "$_p" "" 2>/dev/null || true
    rm -f "/data/property/$_p" 2>/dev/null || true
}
for _p in $LP_PERSIST_PROPS; do
    lp_clear_persist "$_p"
done
# Dormant diagnostic filename outside the settings contract (33 bytes).
if [ ! -L /data/property ] && [ ! -L /data/property/persist.danpung.cp.skip_usb_reset ] && [ -f /data/property/persist.danpung.cp.skip_usb_reset ]; then
    rm -f /data/property/persist.danpung.cp.skip_usb_reset 2>/dev/null || true
fi
if [ ! -L /data/property ] && [ -d /data/property ]; then
    for _pf in /data/property/persist.leafia.*; do
        [ ! -L "$_pf" ] && [ -f "$_pf" ] || continue
        lp_clear_persist "${_pf##*/}"
    done
fi
for _p in $LP_SYS_PROPS; do
    setprop "$_p" "" 2>/dev/null || true
done
for _p in $LP_IAP2_PROPS; do
    setprop "$_p" f 2>/dev/null || true
done

# 5. Remove DiPO and GPM runtime files (fixed names + lane/raw logs; symlink-safe).
if [ ! -L /data/data ] && [ ! -L "${LP_DIPO_FILES%/*}" ] && [ ! -L "$LP_DIPO_FILES" ] && [ -d "$LP_DIPO_FILES" ]; then
    if [ "$LP_IS_UPDATE" = 0 ]; then
        for _name in danpung-cpc.link danpung-cpc.link.prev danpung-cpc.link.tmp danpung-cpc.link.prev.tmp \
            danpung-cpc.detected danpung-cpc.detected.tmp; do
            _f="$LP_DIPO_FILES/$_name"
            if [ -f "$_f" ] || [ -L "$_f" ]; then rm -f "$_f" 2>/dev/null || true; fi
        done
    fi
    for _name in \
        danpung-cpc.ready danpung-cpc.ready.tmp danpung-cpc.caps danpung-cpc.caps.tmp danpung-cpc.guard \
        danpung-cpc.screen danpung-cpc.screen.tmp danpung-cpc.seats danpung-cpc.seats.prev danpung-cpc.seats.tmp \
        danpung-cpc.info danpung-cpc.setup danpung-cpc.streams danpung-cpc.identity danpung-theme.latch \
        .danpung-cpc.info.tmp .danpung-cpc.setup.tmp .danpung-cpc.streams.tmp .danpung-cpc.identity.tmp \
        .danpung-theme.latch.tmp .danpung-cpc.link.prev.tmp \
        cpc-vs-0.key cpc-vs-0.key.tmp cpc-vs-1.key cpc-vs-1.key.tmp \
        danpung-theme.ready danpung-theme.ready.tmp \
        danpung-theme.appearance danpung-theme.appearance.tmp \
        danpung-theme.reply danpung-theme.reply.tmp danpung-theme.req \
        cpc-airplay cpc-airplay.tmp cpc-airplay.keep \
        cpc-vs-3.key cpc-vs-3.key.tmp \
        cpc-session.latch cpc-session.latch.tmp \
        cpc-session.infofirst cpc-session.infofirst.tmp \
        danpung-theme.gate danpung-theme.gate.tmp \
        cpstd.guard danpung-aa-climate.guard; do
        _f="$LP_DIPO_FILES/$_name"
        [ ! -L "$_f" ] && [ -f "$_f" ] && rm -f "$_f" 2>/dev/null || true
    done
    for _f in "$LP_DIPO_FILES"/danpung-lane.log*; do
        [ ! -L "$_f" ] && [ -f "$_f" ] && rm -f "$_f" 2>/dev/null || true
    done
fi

if [ ! -L /data/data ] && [ ! -L "${LP_GPM_FILES%/*}" ] && [ ! -L "$LP_GPM_FILES" ] && [ -d "$LP_GPM_FILES" ]; then
    for _name in danpung-cc-guard danpung-cc-guard.new; do
        _f="$LP_GPM_FILES/$_name"
        [ ! -L "$_f" ] && [ -f "$_f" ] && rm -f "$_f" 2>/dev/null || true
    done
    for _f in "$LP_GPM_FILES"/danpung-aa-raw* "$LP_GPM_FILES"/danpung-lane.log*; do
        [ ! -L "$_f" ] && [ -f "$_f" ] && rm -f "$_f" 2>/dev/null || true
    done
fi

# 6. Clear runtime flags in danpung-control while PRESERVING settings.conf, dpi216.migrated, keepbt0.migrated, cptheme1.migrated, cc.layout (regular file), danpung-log/, and any unconfirmed adb.saved.
if [ ! -L /data ] && [ ! -L /data/nemesis ] && [ ! -L "${LP_CONF_DIR%/*}" ] && [ ! -L "$LP_CONF_DIR" ] && [ -d "$LP_CONF_DIR" ]; then
    for _name in cp_nav_audio aa_version aaraw.on cpclimate.on cptheme.on cpstd.guard cptheme.guard dev.mode cg.mode cg.nice d.build d_climate.detected d_climate.detected.tmp d_climate.addr d_climate.addr.tmp D.off.safemode settings.txn settings.txn.old settings.txn.new; do
        _f="$LP_CONF_DIR/$_name"
        if [ -f "$_f" ] || [ -L "$_f" ]; then
            rm -f "$_f" 2>/dev/null || true
        fi
    done
    for _f in "$LP_CONF_DIR"/D*.off "$LP_CONF_DIR"/dcrash.*; do
        if [ -f "$_f" ] || [ -L "$_f" ]; then rm -f "$_f" 2>/dev/null || true; fi
    done
    # Preserve regular layouts and presets through update/removal; unlink only unsafe symlinks.
    for _name in cc.layout cpcc.layout cc.preset.1 cc.preset.2 cc.preset.3 cpcc.preset.1 cpcc.preset.2 cpcc.preset.3; do
        if [ -L "$LP_CONF_DIR/$_name" ]; then rm -f "$LP_CONF_DIR/$_name" 2>/dev/null || true; fi
    done
fi

# 7. Clear stale dalvik-cache entries for the 7 patched apps so stock odex loads cleanly.
if [ ! -L /data ]; then
    for _d in /data/dalvik-cache /data/dalvik-cache/arm; do
        [ ! -L "$_d" ] && [ -d "$_d" ] || continue
        [ "$_d" != /data/dalvik-cache/arm ] || [ ! -L /data/dalvik-cache ] || continue
        for _app in $LP_APPS; do
            for _c in "$_d"/system@app@"$_app"*; do
                [ ! -L "$_c" ] && [ -f "$_c" ] || continue
                rm -f "$_c" 2>/dev/null || true
            done
        done
    done
fi

sync
exit 0
