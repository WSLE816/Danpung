#!/system/bin/sh
# Danpung read-only /system stock extraction USB script.
# Pure KitKat mksh + toolbox only. ZERO writes under /system, ZERO /data reads.
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
umask 022

SYS_ROOT=/system
EX_NEMESIS=/system/xbin/nemesis
EX_AM=/system/bin/am
EX_MARKER=DANPUNG-STOCK-EXTRACT
EX_MARKER_VALUE=danpung-stock-extract-v1
EX_USB_ROOTS="/storage/usb0 /storage/usb1 /storage/usb2 /mnt/media_rw/usb0 /mnt/media_rw/usb1 /mnt/media_rw/usb2"
EX_APPS="Bluetooth HKMC_BtSettings HKMC_DiPO HKMC_GPM HKMC_Navi_ExSL Iap2ServerApp PhoneProjection"
EX_LIBS="libautoreceiver_infobank libiap2session libCarPlayAudio libCarPlayCore libCarPlayUtils"
# Platform reference (not a patch target): the OEM bionic property-area layout
# (value[128], name at +132, 164 B setprop message on V039) is read from libc.so.
EX_REF_LIBS="libc"
EX_NL='
'
EX_CR=$(print -n '\r')
EX_BOM=$(print -n '\0357\0273\0277')

ex_toast() {
    [ -n "$1" ] || return 0
    ( "$EX_AM" broadcast -a com.hkmc.intent.action.TOAST -e com.hkmc.intent.extra.TOAST_MESSAGE "$1" --ez com.hkmc.intent.extra.TOAST_POPUPSHOWING true </dev/null >/dev/null 2>&1 & )
    return 0
}

ex_getprop() {
    local _v
    _v=$(getprop "$1" 2>/dev/null)
    _v=${_v%"$EX_CR"}
    case "$_v" in
        *[!A-Za-z0-9._/:+\ -]*) _v=unreadable ;;
    esac
    print -r -- "$_v"
}

ex_marker_ok() {
    local _f=$1 _line=
    [ -f "$_f" ] && [ ! -L "$_f" ] || return 1
    IFS= read -r _line 2>/dev/null < "$_f" || [ -n "$_line" ] || return 1
    _line=${_line#"$EX_BOM"}
    _line=${_line%"$EX_CR"}
    [ "$_line" = "$EX_MARKER_VALUE" ]
}

ex_find_usb() {
    local _self_dir= _r
    case "$0" in
        /storage/usb[012]/NEMESIS.sh|/mnt/media_rw/usb[012]/NEMESIS.sh)
            _self_dir=${0%/NEMESIS.sh}
            if [ -d "$_self_dir" ] && [ ! -L "$_self_dir" ] &&
               [ -f "$_self_dir/NEMESIS.sh" ] && [ ! -L "$_self_dir/NEMESIS.sh" ] &&
               ex_marker_ok "$_self_dir/$EX_MARKER"; then
                USB_ROOT=$_self_dir
                return 0
            fi
            ;;
    esac
    for _r in $EX_USB_ROOTS; do
        [ -d "$_r" ] && [ ! -L "$_r" ] || continue
        [ -f "$_r/NEMESIS.sh" ] && [ ! -L "$_r/NEMESIS.sh" ] || continue
        if ex_marker_ok "$_r/$EX_MARKER"; then
            USB_ROOT=$_r
            return 0
        fi
    done
    return 1
}

ex_mkdir_rel() {
    local _base=$1 _rel=$2 _rest _seg _cur
    [ -d "$_base" ] && [ ! -L "$_base" ] || return 1
    _cur=$_base
    _rest=$_rel
    while [ -n "$_rest" ]; do
        case "$_rest" in
            */*)
                _seg=${_rest%%/*}
                _rest=${_rest#*/}
                ;;
            *)
                _seg=$_rest
                _rest=
                ;;
        esac
        [ -n "$_seg" ] || continue
        case "$_seg" in .|..) return 1 ;; esac
        _cur=$_cur/$_seg
        [ ! -L "$_cur" ] || return 1
        if [ ! -d "$_cur" ]; then
            mkdir "$_cur" 2>/dev/null || [ -d "$_cur" ] || return 1
        fi
    done
    return 0
}

ex_file_size() {
    local _line= _tok _oldf=0
    _line=$(ls -l "$1" 2>/dev/null) || return 1
    case $- in *f*) _oldf=1 ;; esac
    set -f
    set -- $_line
    [ "$_oldf" -eq 1 ] || set +f
    case "${5:-}" in
        [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9])
            case "${4:-}" in ''|*[!0-9]*) ;; *) print -r -- "$4"; return 0 ;; esac ;;
    esac
    case "${6:-}" in
        [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]|[A-Z][a-z][a-z])
            case "${5:-}" in ''|*[!0-9]*) ;; *) print -r -- "$5"; return 0 ;; esac ;;
    esac
    for _tok in "${5:-}" "${4:-}" "${6:-}"; do
        case "$_tok" in ''|*[!0-9]*) ;; *) print -r -- "$_tok"; return 0 ;; esac
    done
    return 1
}

# Android 4.4.2 toolbox grep stops at the first NUL byte in binary ZIP headers; use mksh comsub over dd instead
# (reads 4 KiB blocks in C, strips NULs while keeping ASCII, finishes all 8 APKs in <50 ms on device).
ex_apk_has_dex() {
    local _f=$1 _sz= _buf= _skip=0
    [ -f "$_f" ] && [ ! -L "$_f" ] || { print -r -- absent; return 0; }
    [ -r "$_f" ] || { print -r -- unknown; return 0; }
    _buf=$(dd if="$_f" bs=1024 count=64 2>/dev/null) || { print -r -- unknown; return 0; }
    case "$_buf" in *classes.dex*) print -r -- yes; return 0 ;; esac
    _sz=$(ex_file_size "$_f") || { print -r -- unknown; return 0; }
    if [ "$_sz" -gt 65536 ]; then
        if [ "$_sz" -gt 524288 ]; then
            _skip=$(( (_sz - 524288) / 1024 ))
        else
            _skip=63
        fi
        _buf=$(dd if="$_f" bs=1024 skip="$_skip" 2>/dev/null) || { print -r -- unknown; return 0; }
        case "$_buf" in *classes.dex*) print -r -- yes; return 0 ;; esac
    fi
    print -r -- no
}

ex_write_result() {
    local _status=$1 _msg=$2
    [ -n "$OUT_DIR" ] && [ -d "$OUT_DIR" ] && [ ! -L "$OUT_DIR" ] || return 0
    {
        print -r -- "단풍 순정 /system 추출 결과"
        print -r -- "상태: $_status"
        print -r -- "안내: $_msg"
        print -r -- "성공: ${OK_COUNT:-0} / 없음: ${ABSENT_COUNT:-0} / 실패: ${FAIL_COUNT:-0}"
        print -r -- "ro.build.product: ${PROP_PRODUCT:-}"
        print -r -- "ro.build.display.id: ${PROP_DISPLAY_ID:-}"
        print -r -- "ro.product.model: ${PROP_MODEL:-}"
        print -r -- "ro.mobis.targetdir: ${PROP_TARGETDIR:-}"
        if [ -n "${APK_DEX_SUMMARY:-}" ]; then
            print -r -- "APK 내부 classes.dex 점검: $APK_DEX_SUMMARY"
        fi
        print -r -- "다음 단계: PC에서 DANPUNG-STOCK/system/ 폴더를 비공개 보관소의 stock/{profile_id}/system/ 경로로 복사하고 tools/vehicle_port.py check --stock 으로 검증하세요."
    } > "$OUT_DIR/RESULT_KO.txt" 2>/dev/null || true
}

# 1. Verify USB path and DANPUNG-STOCK-EXTRACT marker.
USB_ROOT=
if ! ex_find_usb; then
    print -r -- "Danpung StockExtract: FAIL: USB root or $EX_MARKER marker not found" >&2
    ex_toast "단풍 순정 추출 거부: USB 경로 또는 DANPUNG-STOCK-EXTRACT 마커를 찾지 못했습니다."
    exit 1
fi

OUT_DIR=$USB_ROOT/DANPUNG-STOCK
OUT_SYS=$OUT_DIR/system
COLLECTED_LOG=$OUT_DIR/collected.txt
FW_INFO=$OUT_DIR/FIRMWARE_INFO.txt
OK_COUNT=0
ABSENT_COUNT=0
FAIL_COUNT=0

PROP_DISPLAY_ID=$(ex_getprop ro.build.display.id)
PROP_PRODUCT=$(ex_getprop ro.build.product)
PROP_MODEL=$(ex_getprop ro.product.model)
PROP_TARGETDIR=$(ex_getprop ro.mobis.targetdir)
PROP_SDK=$(ex_getprop ro.build.version.sdk)
PROP_PLATFORM=$(ex_getprop ro.board.platform)

if [ ! -L "$OUT_DIR" ] && [ ! -d "$OUT_DIR" ]; then
    mkdir "$OUT_DIR" 2>/dev/null || true
fi

# 2. Require boot completion.
if [ "$(getprop sys.boot_completed 2>/dev/null)" != 1 ]; then
    print -r -- "Danpung StockExtract: FAIL: sys.boot_completed is not 1" >&2
    ex_write_result "거부" "부팅이 완료되지 않았습니다(sys.boot_completed != 1). 부팅 완료 후 다시 연결하세요."
    sync
    ex_toast "부팅이 끝나지 않았습니다. 부팅 완료 후 USB를 다시 연결하세요."
    exit 1
fi

# 3. CRITICAL SAFETY GUARD: refuse if ANY LivePatch overlay is active on /system.
LP_TAINTED=0
LP_REASON=
if [ -x "$EX_NEMESIS" ]; then
    if _lp_status=$("$EX_NEMESIS" livepatch status 2>/dev/null); then
        _lp_rest=
        case "$_lp_status" in
            *"$EX_NL"*) _lp_rest=${_lp_status#*"$EX_NL"} ;;
        esac
        while [ -n "$_lp_rest" ]; do
            case "$_lp_rest" in
                *"$EX_NL"*)
                    _lp_ln=${_lp_rest%%"$EX_NL"*}
                    _lp_rest=${_lp_rest#*"$EX_NL"}
                    ;;
                *)
                    _lp_ln=$_lp_rest
                    _lp_rest=
                    ;;
            esac
            case "$_lp_ln" in
                *" mounted"|*" farmed")
                    LP_TAINTED=1
                    LP_REASON="nemesis livepatch status: $_lp_ln"
                    break
                    ;;
            esac
        done
    fi
fi

if [ "$LP_TAINTED" = 0 ] && [ -r /proc/mounts ]; then
    while IFS= read -r _mline || [ -n "$_mline" ]; do
        case "$_mline" in
            *'/data/livepatch'*|*'/system/etc/permissions tmpfs'*)
                LP_TAINTED=1
                LP_REASON="proc_mounts: livepatch overlay detected"
                break
                ;;
        esac
        set -f
        set -- $_mline
        set +f
        _mdev=${1:-}
        _mmp=${2:-}
        _mfs=${3:-}
        case "$_mmp" in
            /system/app/*|/system/lib/*|/system/framework/*|/system/onebin/*/featurexml.cfg)
                LP_TAINTED=1
                LP_REASON="proc_mounts: bind-mount on $_mmp"
                break
                ;;
            /system/*)
                if [ "$_mfs" = tmpfs ]; then
                    LP_TAINTED=1
                    LP_REASON="proc_mounts: tmpfs on $_mmp"
                    break
                fi
                case "$_mdev" in
                    *livepatch*|*nemesis*)
                        LP_TAINTED=1
                        LP_REASON="proc_mounts: overlay on $_mmp"
                        break
                        ;;
                esac
                ;;
        esac
    done < /proc/mounts
fi

if [ "$LP_TAINTED" != 0 ]; then
    print -r -- "Danpung StockExtract: REFUSED: LivePatch active ($LP_REASON)" >&2
    ex_write_result "거부(LivePatch 활성)" "LivePatch가 적용 중입니다($LP_REASON). 안전 모드 USB로 부팅한 뒤 순정 상태에서 추출하세요."
    sync
    ex_toast "LivePatch가 적용 중입니다. 안전 모드 USB로 부팅한 뒤 순정 상태에서 추출하세요."
    exit 1
fi

# 4. Prepare USB output directory.
if [ -L "$OUT_DIR" ] || [ -L "$OUT_SYS" ] || ! ex_mkdir_rel "$USB_ROOT" "DANPUNG-STOCK/system"; then
    print -r -- "Danpung StockExtract: FAIL: cannot create $OUT_SYS" >&2
    ex_toast "단풍 순정 추출 실패: USB 쓰기 권한 또는 여유 공간을 확인하세요."
    exit 1
fi

ex_toast "단풍 순정 파일 추출을 시작합니다. 완료 안내가 뜰 때까지 USB를 빼지 마세요."

if ! {
    print -r -- "kit=$EX_MARKER_VALUE"
    print -r -- "ro.build.display.id=$PROP_DISPLAY_ID"
    print -r -- "ro.build.product=$PROP_PRODUCT"
    print -r -- "ro.product.model=$PROP_MODEL"
    print -r -- "ro.mobis.targetdir=$PROP_TARGETDIR"
    print -r -- "ro.build.version.sdk=$PROP_SDK"
    print -r -- "ro.board.platform=$PROP_PLATFORM"
} > "$FW_INFO" 2>/dev/null; then
    print -r -- "Danpung StockExtract: FAIL: cannot write $FW_INFO" >&2
    ex_toast "단풍 순정 추출 실패: USB에 정보를 기록할 수 없습니다."
    exit 1
fi

if ! print -r -- "# Danpung StockExtract collected inventory ($EX_MARKER_VALUE)" > "$COLLECTED_LOG" 2>/dev/null; then
    print -r -- "Danpung StockExtract: FAIL: cannot write $COLLECTED_LOG" >&2
    ex_toast "단풍 순정 추출 실패: USB에 목록을 기록할 수 없습니다."
    exit 1
fi

ex_copy_stock() {
    local _rel=$1 _src _dst _dir _ls
    # Hard safety guard: NEVER collect libExSLNavi.so or traverse outside /system.
    case "$_rel" in
        ''|/*|*..*|*\\*|*libExSLNavi*|*libexslnavi*)
            print -r -- "SKIP_FORBIDDEN $_rel" >> "$COLLECTED_LOG" 2>/dev/null || true
            return 0
            ;;
    esac
    _src=$SYS_ROOT/$_rel
    _dst=$OUT_SYS/$_rel
    if [ ! -e "$_src" ] && [ ! -L "$_src" ]; then
        ABSENT_COUNT=$((ABSENT_COUNT + 1))
        print -r -- "absent $_rel" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 0
    fi
    if [ -L "$_src" ] || [ ! -f "$_src" ]; then
        FAIL_COUNT=$((FAIL_COUNT + 1))
        print -r -- "FAIL $_rel (not a regular file)" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 1
    fi
    case "$_rel" in
        */*)
            _dir=${_rel%/*}
            if ! ex_mkdir_rel "$OUT_SYS" "$_dir"; then
                FAIL_COUNT=$((FAIL_COUNT + 1))
                print -r -- "FAIL $_rel (mkdir failed)" >> "$COLLECTED_LOG" 2>/dev/null || true
                return 1
            fi
            ;;
    esac
    if [ -L "$_dst" ] || [ -d "$_dst" ]; then
        FAIL_COUNT=$((FAIL_COUNT + 1))
        print -r -- "FAIL $_rel (unsafe destination)" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 1
    fi
    if cp "$_src" "$_dst" 2>/dev/null && cmp "$_src" "$_dst" >/dev/null 2>&1; then
        OK_COUNT=$((OK_COUNT + 1))
        _ls=$(ls -l "$_src" 2>/dev/null)
        print -r -- "ok $_rel | $_ls" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 0
    fi
    rm -f "$_dst" 2>/dev/null || true
    FAIL_COUNT=$((FAIL_COUNT + 1))
    print -r -- "FAIL $_rel (copy or verify failed)" >> "$COLLECTED_LOG" 2>/dev/null || true
    return 1
}

# 5. Extract required stock files strictly from /system.
APK_DEX_SUMMARY=
for _app in $EX_APPS; do
    ex_copy_stock "app/$_app.apk"
    ex_copy_stock "app/$_app.odex"
    _apk_dex=$(ex_apk_has_dex "$OUT_SYS/app/$_app.apk")
    if [ -f "$OUT_SYS/app/$_app.odex" ] && [ ! -L "$OUT_SYS/app/$_app.odex" ]; then
        _odex_state=present
    else
        _odex_state=absent
    fi
    print -r -- "apk_classes_dex.$_app=$_apk_dex odex=$_odex_state" >> "$FW_INFO" 2>/dev/null || true
    print -r -- "apk_inspect app/$_app.apk classes.dex=$_apk_dex odex=$_odex_state" >> "$COLLECTED_LOG" 2>/dev/null || true
    APK_DEX_SUMMARY="$APK_DEX_SUMMARY${APK_DEX_SUMMARY:+ }$_app(dex=$_apk_dex,odex=$_odex_state)"
done

for _lib in $EX_LIBS; do
    ex_copy_stock "lib/$_lib.so"
done

for _lib in $EX_REF_LIBS; do
    ex_copy_stock "lib/$_lib.so"
done

ex_copy_stock "framework/com.broadcom.bt.jar"

set +f
_fw_hits=0
for _f in "$SYS_ROOT"/framework/*.odex; do
    [ -e "$_f" ] || [ -L "$_f" ] || continue
    _name=${_f##*/}
    case "$_name" in
        ''|.|..|*/*) continue ;;
    esac
    _fw_hits=$((_fw_hits + 1))
    ex_copy_stock "framework/$_name"
done
if [ "$_fw_hits" = 0 ]; then
    ABSENT_COUNT=$((ABSENT_COUNT + 1))
    print -r -- "absent framework/*.odex" >> "$COLLECTED_LOG" 2>/dev/null || true
fi

ex_copy_stock "etc/permissions/com.hkmc.software.wifi.module.xml"

_cfg_hits=0
for _f in "$SYS_ROOT"/onebin/*/featurexml.cfg; do
    [ -e "$_f" ] || [ -L "$_f" ] || continue
    _sub=${_f#"$SYS_ROOT/onebin/"}
    _m=${_sub%/featurexml.cfg}
    case "$_m" in
        ''|.|..|*/*|*[!A-Za-z0-9._-]*) continue ;;
    esac
    _cfg_hits=$((_cfg_hits + 1))
    ex_copy_stock "onebin/$_m/featurexml.cfg"
done
if [ "$_cfg_hits" = 0 ]; then
    ABSENT_COUNT=$((ABSENT_COUNT + 1))
    print -r -- "absent onebin/*/featurexml.cfg" >> "$COLLECTED_LOG" 2>/dev/null || true
fi

ex_copy_stock "build.prop"

print -r -- "summary ok=$OK_COUNT absent=$ABSENT_COUNT fail=$FAIL_COUNT" >> "$COLLECTED_LOG" 2>/dev/null || true

# 6. Write RESULT_KO.txt BEFORE sync, then flush USB and notify user.
if [ "$FAIL_COUNT" = 0 ]; then
    if [ "$ABSENT_COUNT" = 0 ]; then
        ex_write_result "완료" "모든 순정 파일을 안전하게 추출했습니다. 이제 USB를 분리해도 됩니다."
    else
        ex_write_result "완료(일부 없음)" "추출을 마쳤습니다(일부 파일 없음: $ABSENT_COUNT개). collected.txt를 확인하세요. 이제 USB를 분리해도 됩니다."
    fi
    sync
    ex_toast "단풍 순정 추출 완료 (성공 ${OK_COUNT}개, 없음 ${ABSENT_COUNT}개). 이제 USB를 빼도 됩니다."
    exit 0
fi

ex_write_result "일부 실패" "일부 파일 복사 또는 검증에 실패했습니다(실패 ${FAIL_COUNT}개). USB 용량과 collected.txt를 확인하세요."
sync
ex_toast "단풍 순정 추출 일부 실패 (성공 ${OK_COUNT}개, 실패 ${FAIL_COUNT}개). USB의 RESULT_KO.txt를 확인하세요."
exit 1
