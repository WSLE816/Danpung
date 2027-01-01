#!/system/bin/sh
# Read-only OEM inputs. All output, including temporary files, goes to the USB.
# The only application data sources are two fixed navigation library filenames.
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
EX_NAV_LIBS="libExSLNavi.so libExSLAndroidJNI.so"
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

# Check every component before inspecting a leaf. Missing optional directories
# return 1, unsafe paths return 2 (also catches a dangling symlink).
ex_dir_chain() {
    local _path=$1 _part _current=
    case "$_path" in /*) _path=${_path#/} ;; *) return 2 ;; esac
    while [ -n "$_path" ]; do
        _part=${_path%%/*}
        case "$_part" in ''|.|..) return 2 ;; esac
        _current=$_current/$_part
        [ ! -L "$_current" ] || return 2
        [ -e "$_current" ] || return 1
        [ -d "$_current" ] && [ -x "$_current" ] || return 2
        case "$_path" in */*) _path=${_path#*/} ;; *) break ;; esac
    done
    return 0
}

ex_find_usb() {
    local _self_dir= _r
    case "$0" in
        /storage/usb[012]/NEMESIS.sh|/mnt/media_rw/usb[012]/NEMESIS.sh)
            _self_dir=${0%/NEMESIS.sh}
            if ex_dir_chain "$_self_dir" &&
               [ -f "$_self_dir/NEMESIS.sh" ] && [ ! -L "$_self_dir/NEMESIS.sh" ] &&
               ex_marker_ok "$_self_dir/$EX_MARKER"; then
                USB_ROOT=$_self_dir
                return 0
            fi
            ;;
    esac
    for _r in $EX_USB_ROOTS; do
        ex_dir_chain "$_r" || continue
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
    ex_dir_chain "$_base" || return 1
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
            mkdir "$_cur" 2>/dev/null || return 1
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
    ex_dir_chain "$OUT_DIR" || return 1
    [ ! -e "$OUT_DIR/RESULT_KO.txt" ] && [ ! -L "$OUT_DIR/RESULT_KO.txt" ] || return 1
    {
        print -r -- "단풍 /system 파일 수집 결과"
        print -r -- "상태: $_status"
        print -r -- "안내: $_msg"
        print -r -- "성공: ${OK_COUNT:-0} / 없음: ${ABSENT_COUNT:-0} / 실패: ${FAIL_COUNT:-0}"
        print -r -- "내비 라이브러리 별도 확인 · 성공 $NAV_OK / 없음 $NAV_ABSENT / 실패 $NAV_FAIL"
        print -r -- "복사 성공은 순정 여부를 보증하지 않습니다."
        if [ "$EX_PATCHED" -gt 0 ]; then
            print -r -- "패치 적용 경로에서 복사한 파일 $EX_PATCHED개가 포함돼 있습니다. collected.txt의 patched 표시를 확인하세요."
            print -r -- "순정 파일이 더 필요하다는 안내를 받으면 기존 결과를 PC에 보관하고 패치가 적용되지 않은 상태에서 빈 USB로 다시 수집하세요."
        fi
        if [ "$EX_UNKNOWN" != 0 ]; then
            print -r -- "일부 적용 상태를 읽지 못했습니다. 개발자가 원본과 대조해야 합니다."
        fi
        print -r -- "ro.build.product: ${PROP_PRODUCT:-}"
        print -r -- "ro.build.display.id: ${PROP_DISPLAY_ID:-}"
        print -r -- "ro.product.model: ${PROP_MODEL:-}"
        print -r -- "ro.mobis.targetdir: ${PROP_TARGETDIR:-}"
        if [ -n "${APK_DEX_SUMMARY:-}" ]; then
            print -r -- "APK 내부 classes.dex 점검: $APK_DEX_SUMMARY"
        fi
        print -r -- "DANPUNG-STOCK 폴더를 개발자에게 비공개로 전달하세요. 개발자가 수집 목록과 적용 상태를 확인합니다."
    } > "$OUT_DIR/RESULT_KO.txt" 2>/dev/null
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
NAV_OK=0
NAV_ABSENT=0
NAV_FAIL=0

# 2. Check boot before reserving a fresh directory so a retry works.
if [ "$(getprop sys.boot_completed 2>/dev/null)" != 1 ]; then
    print -r -- "Danpung StockExtract: FAIL: sys.boot_completed is not 1" >&2
    ex_toast "부팅이 끝나지 않았습니다. 부팅 완료 후 USB를 다시 연결하세요."
    exit 1
fi


# A fresh, exclusively created directory prevents stale results, links and
# pre-existing metadata files from being reused after a partial collection.
if ! mkdir "$OUT_DIR" 2>/dev/null || ! ex_dir_chain "$OUT_DIR"; then
    print -r -- "Danpung StockExtract: REFUSED: fresh output directory required" >&2
    ex_toast "단풍 순정 추출 거부: 기존 DANPUNG-STOCK 폴더를 보관하고 빈 USB를 사용하세요."
    exit 1
fi

PROP_DISPLAY_ID=$(ex_getprop ro.build.display.id)
PROP_PRODUCT=$(ex_getprop ro.build.product)
PROP_MODEL=$(ex_getprop ro.product.model)
PROP_TARGETDIR=$(ex_getprop ro.mobis.targetdir)
PROP_SDK=$(ex_getprop ro.build.version.sdk)
PROP_PLATFORM=$(ex_getprop ro.board.platform)

# 3. Observe the environment for the reviewer. No mode or package is
# required. Never run pkg-list: it also reseeds NEMESIS core packages.
EX_PACKAGES_DB=/data/nemesis/packages.db
EX_STOCK_VIEW=/data/nemesis/livepatch/stock/system
EX_FARMS=" "
# File mounts cover regular /system entries as well as links. Keep the paths
# actually read from the live tree separate from the read-only farm inputs.
EX_DIRECT=" "
EX_ACTIVE=" "
EX_PATCHED=0
EX_UNKNOWN=0
ex_origins() {
    local _file
    for _file in $EX_DIRECT; do
        case "$EX_ACTIVE" in
            *" $_file "*|*" ${_file%/*} "*)
                print -r -- "patched $_file"
                EX_PATCHED=$((EX_PATCHED + 1)) ;;
        esac
    done
    print -r -- "origins patched=$EX_PATCHED unknown=$EX_UNKNOWN"
}
ex_packages() {
    local _size _row _id _n=0 _bad=0 _other=0
    ex_dir_chain "${EX_PACKAGES_DB%/*}" && [ ! -L "$EX_PACKAGES_DB" ] &&
        [ -f "$EX_PACKAGES_DB" ] && [ -r "$EX_PACKAGES_DB" ] || return 1
    _size=$(ex_file_size "$EX_PACKAGES_DB") || return 1
    [ "$_size" -gt 0 ] && [ "$_size" -le 262144 ] || return 1
    while IFS= read -r _row || [ -n "$_row" ]; do
        case "$_row" in
            ''|'#'*) continue ;;
            *'|'*'|'*'|'*) _id=${_row%%\|*} ;;
            *) _bad=$((_bad + 1)); continue ;;
        esac
        case "$_id" in
            ''|.|*..*|*[!A-Za-z0-9._-]*) _bad=$((_bad + 1)); continue ;;
        esac
        [ "${#_id}" -le 95 ] || { _bad=$((_bad + 1)); continue; }
        _n=$((_n + 1))
        case "$_id" in
            usb-handler|nemesis.update-monitor) ;;
            *) _other=$((_other + 1)) ;;
        esac
        print -r -- "nemesis_id $_id"
    done < "$EX_PACKAGES_DB" || return 1
    [ "$_n" -gt 0 ] || return 1
    print -r -- "packages rows=$_n noncore=$_other unreadable=$_bad"
}

ex_mounts() {
    local _dev _mp _fs _opts _end _n=0 _seen=0 _tag
    [ -r /proc/mounts ] || return 1
    while IFS=' ' read -r _dev _mp _fs _opts _end; do
        _seen=1
        case "$_mp" in
            "$EX_STOCK_VIEW"/app|"$EX_STOCK_VIEW"/lib|"$EX_STOCK_VIEW"/framework|"$EX_STOCK_VIEW"/etc/permissions|"$EX_STOCK_VIEW"/onebin/*)
                _tag=${_mp#"$EX_STOCK_VIEW"/}
                case "$_tag" in
                    onebin/*/*|onebin/.|onebin/|*..*|*[!A-Za-z0-9._/-]*) continue ;;
                esac
                case ",$_opts," in
                    *,ro,*)
                        EX_FARMS="$EX_FARMS$_tag "
                        print -r -- "mount stock_view=$_tag" ;;
                esac ;;
            /system/*)
                _n=$((_n + 1))
                case "$_mp" in
                    *..*|*[!A-Za-z0-9._/-]*) continue ;;
                    /system/app|/system/lib|/system/framework|/system/etc/permissions|/system/app/*|/system/lib/*|/system/framework/*|/system/etc/permissions/*|/system/onebin/*/featurexml.cfg)
                        EX_ACTIVE="$EX_ACTIVE${_mp#/system/} "
                        print -r -- "mount target=$_mp" ;;
                esac ;;
        esac
    done < /proc/mounts || return 1
    [ "$_seen" = 1 ] || return 1
    print -r -- "mounts system_children=$_n"
}

ex_livepatch() {
    local _rest _line _state _target _active=0 _idle=0 _bad=0
    [ -x "$EX_NEMESIS" ] || return 1
    _rest=$("$EX_NEMESIS" livepatch status 2>/dev/null) || return 1
    [ -n "$_rest" ] || return 1
    while [ -n "$_rest" ]; do
        _line=${_rest%%"$EX_NL"*}
        if [ "$_line" = "$_rest" ]; then _rest=; else _rest=${_rest#*"$EX_NL"}; fi
        _line=${_line%"$EX_CR"}
        case "$_line" in
            wrapper=*|'') continue ;;
            *" mounted"|*" farmed") _active=$((_active + 1)) ;;
            *" unmounted") _idle=$((_idle + 1)) ;;
            *) _bad=$((_bad + 1)); continue ;;
        esac
        _target=${_line% *}
        _state=${_line##* }
        case "$_target" in
            *..*|*[!A-Za-z0-9._/-]*) continue ;;
            /system/app/*|/system/lib/*|/system/framework/*|/system/etc/permissions/*|/system/onebin/*/featurexml.cfg)
                case "$_state" in
                    mounted|farmed) EX_ACTIVE="$EX_ACTIVE${_target#/system/} " ;;
                esac
                print -r -- "livepatch $_state $_target" ;;
        esac
    done
    if [ "$_bad" != 0 ]; then EX_UNKNOWN=1; fi
    print -r -- "livepatch active=$_active inactive=$_idle unreadable=$_bad"
}

# If a farm presents a symlink, use only its matching, read-only NEMESIS
# stock view. Do not resolve the link or follow its actual destination.
ex_source() {
    local _rel=$1 _dir=${1%/*}
    EX_SOURCE=$SYS_ROOT/$_rel
    if [ -L "$EX_SOURCE" ]; then
        case "$EX_FARMS" in
            *" $_dir "*)
                ex_dir_chain "$EX_STOCK_VIEW/$_dir" || return 0
                if [ ! -L "$EX_STOCK_VIEW/$_rel" ] && [ -f "$EX_STOCK_VIEW/$_rel" ]; then
                    EX_SOURCE=$EX_STOCK_VIEW/$_rel
                    print -r -- "stock_view $_rel" >> "$COLLECTED_LOG" 2>/dev/null || true
                fi ;;
        esac
    fi
    return 0
}

# 4. Prepare USB output directory.
if [ -L "$OUT_DIR" ] || [ -L "$OUT_SYS" ] || ! ex_mkdir_rel "$USB_ROOT" "DANPUNG-STOCK/system"; then
    print -r -- "Danpung StockExtract: FAIL: cannot create $OUT_SYS" >&2
    ex_toast "단풍 순정 추출 실패: USB 쓰기 권한 또는 여유 공간을 확인하세요."
    exit 1
fi

ex_toast "차량 파일을 수집합니다. 완료 안내까지 USB를 빼지 마세요."

if ! {
    print -r -- "kit=$EX_MARKER_VALUE"
    print -r -- "inventory=observed-v2"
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

# Only bounded, structured observations go to the inventory. An unavailable
# observer does not change the outcome of any copy.
{
    ex_mounts || { EX_UNKNOWN=1; print -r -- "mounts unknown"; }
    ex_packages || print -r -- "packages unknown"
} >> "$COLLECTED_LOG" 2>/dev/null || true

ex_copy_stock() {
    local _rel=$1 _src _dst _dir _ls
    # Navigation libraries never belong to the ordinary /system profile.
    case "$_rel" in
        ''|/*|*..*|*\\*|*libExSLNavi*|*libexslnavi*|*libExSLAndroidJNI*)
            print -r -- "SKIP_FORBIDDEN $_rel" >> "$COLLECTED_LOG" 2>/dev/null || true
            return 0
            ;;
    esac
    ex_source "$_rel"
    _src=$EX_SOURCE
    _dst=$OUT_SYS/$_rel
    ex_dir_chain "${_src%/*}"
    if [ "$?" -eq 2 ]; then
        FAIL_COUNT=$((FAIL_COUNT + 1))
        print -r -- "FAIL $_rel (unsafe parent)" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 1
    fi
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
    if [ -L "$_dst" ] || [ -e "$_dst" ]; then
        FAIL_COUNT=$((FAIL_COUNT + 1))
        print -r -- "FAIL $_rel (unsafe destination)" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 1
    fi
    if cp "$_src" "$_dst" 2>/dev/null && cmp "$_src" "$_dst" >/dev/null 2>&1; then
        OK_COUNT=$((OK_COUNT + 1))
        if [ "$_src" = "$SYS_ROOT/$_rel" ]; then
            case "$_rel" in
                *[!A-Za-z0-9._/-]*) EX_UNKNOWN=1 ;;
                *) EX_DIRECT="$EX_DIRECT$_rel " ;;
            esac
        fi
        _ls=$(ls -l "$_src" 2>/dev/null)
        print -r -- "ok $_rel | $_ls" >> "$COLLECTED_LOG" 2>/dev/null || true
        return 0
    fi
    rm -f "$_dst" 2>/dev/null || true
    FAIL_COUNT=$((FAIL_COUNT + 1))
    print -r -- "FAIL $_rel (copy or verify failed)" >> "$COLLECTED_LOG" 2>/dev/null || true
    return 1
}

# Only two public filenames in the six OEM loader locations. Do not iterate
# over application data or copy encrypted installation packages.
ex_nav_elf() {
    local _file=$1 _prefix _ok=1
    # ELFCLASS32, ELFDATA2LSB, EV_CURRENT. All seven bytes are nonzero.
    _prefix=$(dd if="$_file" bs=1 count=7 2>/dev/null) || return 1
    [ "$_prefix" = "$(print -n '\0177ELF\01\01\01')" ] || return 1
    # Type ET_DYN and machine EM_ARM contain embedded zeros. Compare the
    # bytes as files because mksh command substitution strips NULs.
    local _expected=$OUT_DIR/.elf-expected _actual=$OUT_DIR/.elf-actual
    ex_dir_chain "$OUT_DIR" || return 1
    [ ! -e "$_expected" ] && [ ! -L "$_expected" ] &&
        [ ! -e "$_actual" ] && [ ! -L "$_actual" ] || return 1
    if print -n '\03\00\050\00\01\00\00\00' > "$_expected" &&
       dd if="$_file" of="$_actual" bs=1 skip=16 count=8 2>/dev/null &&
       cmp "$_actual" "$_expected" >/dev/null 2>&1; then
        _ok=0
    fi
    rm -f "$_expected" "$_actual" 2>/dev/null || return 1
    return "$_ok"
}

ex_nav_copy() {
    local _dir=$1 _label=$2 _lib=$3 _src _target _tmp _size _rc
    case "$_lib" in libExSLNavi.so|libExSLAndroidJNI.so) ;; *) return 2 ;; esac
    ex_dir_chain "$_dir"
    _rc=$?
    [ "$_rc" = 0 ] || return "$_rc"
    _src=$_dir/$_lib
    [ ! -L "$_src" ] || return 2
    [ -e "$_src" ] || return 1
    [ -f "$_src" ] && [ -r "$_src" ] || return 2
    _size=$(ex_file_size "$_src") || return 2
    case "$_size" in ''|0*|*[!0-9]*|??????????*) return 2 ;; esac
    [ "$_size" -ge 52 ] && [ "$_size" -le 134217728 ] || return 2
    ex_nav_elf "$_src" || return 2
    ex_mkdir_rel "$OUT_DIR" "stock-extras/$_label" || return 2
    _target=$OUT_DIR/stock-extras/$_label/$_lib
    _tmp=$_target.part
    [ ! -e "$_target" ] && [ ! -L "$_target" ] &&
        [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || return 2
    # Never publish a partial file. Recheck after copying in case the loader
    # changed this library while the USB was being written.
    if ex_dir_chain "$_dir" && [ ! -L "$_src" ] && [ -f "$_src" ] &&
       dd if="$_src" of="$_tmp" bs=65536 count=2048 2>/dev/null &&
       ex_dir_chain "${_tmp%/*}" && [ ! -L "$_tmp" ] && [ -f "$_tmp" ] &&
       [ "$(ex_file_size "$_tmp")" = "$_size" ] && ex_nav_elf "$_tmp" &&
       ex_dir_chain "$_dir" && [ ! -L "$_src" ] && [ -f "$_src" ] &&
       cmp "$_src" "$_tmp" >/dev/null 2>&1 &&
       [ ! -e "$_target" ] && [ ! -L "$_target" ] &&
       mv "$_tmp" "$_target" 2>/dev/null; then
        return 0
    fi
    ex_dir_chain "${_tmp%/*}" && rm -f "$_tmp" 2>/dev/null
    return 2
}

ex_nav_location() {
    local _label=$1 _dir=$2 _name _state
    local _source_dir
    for _name in $EX_NAV_LIBS; do
        _source_dir=$_dir
        if [ "$_label" = system-lib ]; then
            ex_source "lib/$_name"
            _source_dir=${EX_SOURCE%/*}
        fi
        ex_nav_copy "$_source_dir" "$_label" "$_name"
        case "$?" in
            0) _state=ok; NAV_OK=$((NAV_OK + 1)) ;;
            1) _state=absent; NAV_ABSENT=$((NAV_ABSENT + 1)) ;;
            *) _state=FAIL; NAV_FAIL=$((NAV_FAIL + 1)) ;;
        esac
        print -r -- "$_state stock-extras/$_label/$_name" >> "$COLLECTED_LOG" 2>/dev/null ||
            return 1
    done
    return 0
}

ex_navigation() {
    ex_nav_location app-bin /data/data/com.mnsoft.navi/BIN &&
    ex_nav_location system-lib "$SYS_ROOT/lib" &&
    ex_nav_location navi-G40 /storage/navi/navi/BIN/G40 &&
    ex_nav_location navi-G45 /storage/navi/navi/BIN/G45 &&
    ex_nav_location navi2-G40 /storage/navi2/navi/BIN/G40 &&
    ex_nav_location navi2-G45 /storage/navi2/navi/BIN/G45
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

ex_navigation || NAV_FAIL=$((NAV_FAIL + 1))
print -r -- "navigation ok=$NAV_OK absent=$NAV_ABSENT fail=$NAV_FAIL" >> "$COLLECTED_LOG" 2>/dev/null || NAV_FAIL=$((NAV_FAIL + 1))
{
    ex_livepatch || { EX_UNKNOWN=1; print -r -- "livepatch unknown"; }
    ex_origins
} >> "$COLLECTED_LOG" 2>/dev/null || EX_UNKNOWN=1
print -r -- "summary ok=$OK_COUNT absent=$ABSENT_COUNT fail=$FAIL_COUNT" >> "$COLLECTED_LOG" 2>/dev/null || true

# 6. Write RESULT_KO.txt BEFORE sync, then flush USB and notify user.
if [ "$NAV_FAIL" != 0 ]; then
    ex_write_result "일부 실패" "일부 내비 라이브러리를 복사하지 못했습니다. 수집된 파일을 그대로 보내 주세요."
    sync
    ex_toast "일부만 수집했습니다. USB를 빼고 DANPUNG-STOCK 폴더를 그대로 전달하세요."
    exit 1
fi
if [ "$FAIL_COUNT" = 0 ]; then
    if [ "$ABSENT_COUNT" = 0 ]; then
        ex_write_result "완료" "파일 수집을 마쳤습니다. 이제 USB를 분리해도 됩니다."
    else
        ex_write_result "완료(일부 없음)" "수집을 마쳤습니다. 없는 파일은 개발자가 확인합니다. 이제 USB를 분리해도 됩니다."
    fi
    if [ "$?" != 0 ]; then
        sync
        ex_toast "단풍 순정 추출 결과를 기록할 수 없습니다. USB 용량을 확인하세요."
        exit 1
    fi
    sync
    if [ "$EX_PATCHED" -gt 0 ]; then
        ex_toast "수집 완료. 패치 적용 경로의 파일이 포함됐습니다. USB를 빼고 결과를 확인하세요."
    else
        ex_toast "수집 완료. USB를 빼고 DANPUNG-STOCK 폴더를 개발자에게 전달하세요."
    fi
    exit 0
fi

ex_write_result "일부 실패" "일부 파일을 복사하지 못했습니다. 수집된 파일을 그대로 보내 주세요."
sync
ex_toast "일부만 수집했습니다. USB를 빼고 DANPUNG-STOCK 폴더를 그대로 전달하세요."
exit 1
