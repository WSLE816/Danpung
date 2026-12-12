#!/system/bin/sh
# Self-contained for Android 4.4 mksh + toolbox (no wc tail sed tr head awk cut sort find xargs expr basename printf busybox).
# Zero /system writes. Supports both:
#   - Sourced: defines ls_* functions (ls_prop, ls_default, ls_value, ls_parse, ls_dev_check, ls_apply, ...).
#   - Executed directly: /system/bin/sh /data/nemesis/apps/danpung/dp-manager/settings.sh apply

LS_KEYS="ar_dist_m ar_speed ar_low_kmh ar_low_m ar_high_kmh ar_high_m dist_round log aa_version detail_log switch_autoplay aa_climate aa_seat_c aa_dpi aa_buffer cp_climate cp_appearance cp_keepbt media_auto_popup cp_theme"
LS_ALIAS_KEYS="lane_log"
LS_RETIRED_KEYS="lane_source lane_highlight lane_mode lane_distance lane_gauge lane_dim lane_gate_m turn_split owner_r4bridge tbt_standard cp_rear_defrost cp_lanes delete_aa bt_relisten switch_keep switch_autoenter cp_nav_audio"
LS_APP=/data/nemesis/apps/danpung
LS_CONF_DIR=/data/nemesis/danpung-control
LS_CONF=$LS_CONF_DIR/settings.conf
LS_DEV_INI=DANPUNG-DEV.ini
LS_DEV_MODE=$LS_CONF_DIR/dev.mode
LS_D_MODULES="D DCore DCorectl DHealth DLogd DClimate DCarPlay DLanes DAA"
LS_D_LANES_APPS="com.google.android.projection.sink com.daudio.app.dipo com.tcc.iap2server com.mnsoft.navi"
LS_CC_LAYOUT=$LS_CONF_DIR/cc.layout
LS_DPI216_FLAG=$LS_CONF_DIR/dpi216.migrated
LS_KEEPBT0_FLAG=$LS_CONF_DIR/keepbt0.migrated
LS_DATA_ROOT=${DANPUNG_DATA_ROOT:-/data/data}
LS_THEME_FILES=/data/data/com.daudio.app.dipo/files
LS_CC_FILES=/data/data/com.google.android.projection.sink/files
LS_CC_GUARD=danpung-cc-guard
LS_PROP_DIR=/data/property

# Layout bits are defined by the CarPlay CAF catalog. Only canonical unsigned decimal is accepted.
ls_cpcc_valid() {
    local _n=${1#v1:}
    [ "v1:$_n" = "$1" ] || return 1
    case "$_n" in ''|*[!0-9]*|0?*) return 1 ;; esac
    [ "${#_n}" -le 7 ] && [ "$_n" -le 4194303 ]
}
# Slot names are selected internally. Callers hold settings.lock for every write.
ls_layout_valid() {
    case "$1" in
        cc.layout|cc.preset.[1-3]) ls_cc_layout_valid "$2" ;;
        cpcc.layout|cpcc.preset.[1-3]) ls_cpcc_valid "$2" ;;
        *) return 1 ;;
    esac
}
ls_layout_read() {
    local _dir=$1 _name=$2 _f=$1/$2 _v _extra
    [ ! -L "$_dir" ] && [ -f "$_f" ] && [ ! -L "$_f" ] && {
        IFS= read -r _v && ! IFS= read -r _extra && [ -z "$_extra" ] && ls_layout_valid "$_name" "$_v"
    } 2>/dev/null < "$_f" || return 1
    print -r -- "$_v"
}
ls_layout_write() {
    local _dir=$1 _name=$2 _value=$3 _f=$1/$2 _tmp=$1/$2.tmp.$$
    case "$_name" in cc.layout|cpcc.layout|cc.preset.[1-3]|cpcc.preset.[1-3]) ;; *) return 1 ;; esac
    [ ! -L "$_dir" ] && [ ! -L "$_f" ] && { [ ! -e "$_f" ] || [ -f "$_f" ]; } || return 1
    if [ "$_value" = absent ]; then
        [ ! -d "$_dir" ] || chmod 755 "$_dir" 2>/dev/null || return 1
        rm -f "$_f" 2>/dev/null && [ ! -e "$_f" ]
        return
    fi
    ls_layout_valid "$_name" "$_value" || return 1
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null || return 1
    [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] &&
        (set -C; print -r -- "$_value" > "$_tmp") 2>/dev/null || return 1
    if chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$_f" 2>/dev/null; then return 0; fi
    rm -f "$_tmp" 2>/dev/null
    return 1
}
ls_cpcc_read() { ls_layout_read "$1" cpcc.layout || print -r -- v1:131071; }
ls_cpcc_write() { ls_layout_write "$1" cpcc.layout "$2"; }
ls_preset_read() {
    case "$2:$3" in cc:[1-3]|cpcc:[1-3]) ls_layout_read "$1" "$2.preset.$3" ;; *) return 1 ;; esac
}
ls_preset_write() {
    case "$2:$3" in cc:[1-3]|cpcc:[1-3]) ls_layout_write "$1" "$2.preset.$3" "$4" ;; *) return 1 ;; esac
}

ls_prop() {
    case "$1" in
        ar_dist_m) print -r -- persist.danpung.ar.dist ;;
        ar_speed) print -r -- persist.danpung.ar.speed ;;
        ar_low_kmh) print -r -- persist.danpung.ar.low.kmh ;;
        ar_low_m) print -r -- persist.danpung.ar.low.m ;;
        ar_high_kmh) print -r -- persist.danpung.ar.high.kmh ;;
        ar_high_m) print -r -- persist.danpung.ar.high.m ;;
        dist_round) print -r -- persist.danpung.dist.round ;;
        lane_source) print -r -- persist.danpung.lane.src ;;
        lane_highlight) print -r -- persist.danpung.lane.hl ;;
        lane_mode) print -r -- persist.danpung.lane.mode ;;
        lane_distance) print -r -- persist.danpung.lane.dist ;;
        lane_gauge) print -r -- persist.danpung.lane.gauge ;;
        lane_dim) print -r -- persist.danpung.lane.dim ;;
        lane_gate_m) print -r -- persist.danpung.lane.gate ;;
        turn_split) print -r -- persist.danpung.turn.split ;;
        log) print -r -- persist.danpung.log ;;
        lane_log) print -r -- persist.danpung.lane.log ;;
        cp_lanes) print -r -- persist.danpung.cp.lanes ;;
        media_auto_popup) print -r -- persist.danpung.media.autopopup ;;
        cp_keepbt) print -r -- persist.danpung.cp.keepbt ;;
        cp_nav_audio) print -r -- persist.danpung.cp.navaudio ;;
        aa_version) print -r -- persist.danpung.aa.version ;;
        detail_log) print -r -- persist.danpung.detail.log ;;
        bt_relisten) print -r -- persist.danpung.bt.relisten ;;
        switch_keep) print -r -- persist.danpung.switch.keep ;;
        switch_autoenter) print -r -- persist.danpung.switch.autoenter ;;
        switch_autoplay) print -r -- persist.danpung.switch.autoplay ;;
        aa_climate) print -r -- persist.danpung.aa.climate ;;
        aa_seat_c) print -r -- persist.danpung.aa.seat_c ;;
        aa_dpi) print -r -- persist.danpung.aa.dpi ;;
        aa_buffer) print -r -- persist.danpung.aa.buffer ;;
        cp_climate) print -r -- persist.danpung.cp.climate ;;
        cp_appearance) print -r -- persist.danpung.cp.appearance ;;
        cp_rear_defrost) print -r -- persist.danpung.cp.reardefrost ;;
        cp_theme) print -r -- persist.danpung.cp.theme ;;
        owner_r4bridge) print -r -- persist.danpung.owner.r4bridge ;;
        delete_aa) print -r -- persist.danpung.delete.aa ;;
        tbt_standard) print -r -- persist.danpung.tbt.standard ;;
        *) return 1 ;;
    esac
}

# Shipped default (conf spelling).
ls_default() {
    case "$1" in
        ar_speed|dist_round|cp_keepbt|media_auto_popup|cp_theme) print -r -- off ;;
        ar_dist_m) print -r -- 350 ;;
        ar_low_kmh) print -r -- 30 ;;
        ar_low_m) print -r -- 300 ;;
        ar_high_kmh) print -r -- 80 ;;
        ar_high_m) print -r -- 1000 ;;
        aa_version) print -r -- 6.1 ;;
        log|lane_log|detail_log) print -r -- off ;;
        aa_climate|cp_climate|switch_autoplay) print -r -- on ;;
        aa_seat_c) print -r -- 18 ;;
        aa_dpi) print -r -- 216 ;;
        aa_buffer) print -r -- normal ;;
        cp_appearance) print -r -- auto ;;
        *) return 1 ;;
    esac
}

ls_lower() {
    local _in=$1 _out= _c
    while [ -n "$_in" ]; do
        _c=${_in%"${_in#?}"}; _in=${_in#?}
        case "$_c" in
            A) _c=a ;; B) _c=b ;; C) _c=c ;; D) _c=d ;; E) _c=e ;; F) _c=f ;; G) _c=g ;; H) _c=h ;; I) _c=i ;;
            J) _c=j ;; K) _c=k ;; L) _c=l ;; M) _c=m ;; N) _c=n ;; O) _c=o ;; P) _c=p ;; Q) _c=q ;; R) _c=r ;;
            S) _c=s ;; T) _c=t ;; U) _c=u ;; V) _c=v ;; W) _c=w ;; X) _c=x ;; Y) _c=y ;; Z) _c=z ;;
        esac
        _out=$_out$_c
    done
    print -r -- "$_out"
}

ls_trim() {
    local _s=$1
    while :; do case "$_s" in ' '*|'	'*) _s=${_s#?} ;; *) break ;; esac; done
    while :; do case "$_s" in *' '|*'	') _s=${_s%?} ;; *) break ;; esac; done
    print -r -- "$_s"
}

# Normalized value (on/off spelled out, distances and speeds as digits) or return 1. $3 = kit allows 'unset'.
ls_value() {
    local _key=$1 _v=$2
    [ "$_v" != default ] || _v=$(ls_default "$_key") || return 1
    if [ "$_v" = unset ]; then [ "$3" = kit ] && { print -r -- unset; return 0; }; return 1; fi
    case "$_key" in
        ar_dist_m|ar_low_m|ar_high_m)
            case "$_v" in [5-9]0|[1-9][0-9]0|1000) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
        ar_low_kmh|ar_high_kmh)
            case "$_v" in 0|5|[1-9][05]|1[0-9][05]|200) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
        log|lane_log|detail_log|ar_speed|dist_round|switch_autoplay|aa_climate|cp_climate|cp_theme|cp_keepbt|media_auto_popup)
            case "$_v" in on|1) print -r -- on ;; off|0) print -r -- off ;; *) return 1 ;; esac; return 0 ;;
        aa_version)
            case "$_v" in 1.6|6.1) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
        aa_seat_c)
            case "$_v" in [0-9]|[12][0-9]|3[0-5]) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
        aa_dpi)
            case "$_v" in 240|216|200|180|160) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
        aa_buffer)
            case "$_v" in normal|0) print -r -- normal ;; large|1) print -r -- large ;; *) return 1 ;; esac; return 0 ;;
        cp_appearance)
            case "$_v" in auto|light|dark) print -r -- "$_v"; return 0 ;; esac; return 1 ;;
    esac
    return 1
}

# ls_store <value> <key>: on/off -> 1/0; normal/large -> 0/1; unset -> empty; digits and auto/light/dark are kept as is.
ls_store() {
    case "$1" in on|large) print -r -- 1 ;; off|normal) print -r -- 0 ;; unset) print -r -- "" ;; *) print -r -- "$1" ;; esac
}

# The file the AA library reads, next to settings.conf. 755 folder + 644 file so the sink app can read it.
ls_aa_file() {
    local _dir=${LS_CONF%/*} _file _tmp
    _file=$_dir/aa_version _tmp=$_dir/aa_version.tmp.$$
    [ ! -L "$_dir" ] && [ ! -d "$_file" ] || return 1
    if [ "$1" = 1.6 ]; then
        rm -f "$_file" 2>/dev/null
        [ ! -e "$_file" ] && [ ! -L "$_file" ]
        return
    fi
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null
    print -r -- "$1" 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null
    mv "$_tmp" "$_file" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
}

ls_cpc_all_off_clear() {
    local _dir=$1 _private=$LS_THEME_FILES _name _file
    if [ ! -f "$_dir/cpclimate.on" ] && [ ! -f "$_dir/cptheme.on" ] && [ -d "$_private" ] && [ ! -L "$_private" ]; then
        for _name in danpung-cpc.ready danpung-cpc.ready.tmp danpung-cpc.caps danpung-cpc.caps.tmp cpc-vs-0.key cpc-vs-0.key.tmp cpc-vs-1.key cpc-vs-1.key.tmp cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp; do
            _file=$_private/$_name
            [ ! -f "$_file" ] && [ ! -L "$_file" ] || rm -f "$_file" 2>/dev/null || return 1
        done
    fi
    return 0
}

ls_cpc_flag() {
    local _dir=${LS_CONF%/*} _file _tmp
    _file=$_dir/cpclimate.on _tmp=$_dir/cpclimate.on.tmp.$$
    [ ! -L "$_dir" ] && [ ! -d "$_file" ] || return 1
    if [ "$1" != on ]; then
        rm -f "$_file" 2>/dev/null || return 1
        ls_cpc_all_off_clear "$_dir" || return 1
        [ ! -e "$_file" ] && [ ! -L "$_file" ]
        return
    fi
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null
    print -r -- on 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null
    mv "$_tmp" "$_file" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
}

ls_theme_flag() {
    local _dir=${LS_CONF%/*} _file _tmp _name _private=$LS_THEME_FILES _had_theme=0
    _file=$_dir/cptheme.on _tmp=$_dir/cptheme.on.tmp.$$
    [ ! -L "$_dir" ] && [ ! -d "$_file" ] || return 1
    if [ "$1" != on ]; then
        if [ -e "$_file" ] || [ -L "$_file" ]; then _had_theme=1; fi
        rm -f "$_file" 2>/dev/null || return 1
        if [ -d "$_private" ] && [ ! -L "$_private" ]; then
            for _name in danpung-theme.ready danpung-theme.ready.tmp danpung-theme.reply danpung-theme.reply.tmp cpc-airplay cpc-airplay.tmp cpc-airplay.keep cpc-vs-3.key cpc-vs-3.key.tmp danpung-theme.gate danpung-theme.gate.tmp; do
                [ ! -f "$_private/$_name" ] && [ ! -L "$_private/$_name" ] || rm -f "$_private/$_name" 2>/dev/null || return 1
            done
            if [ "$_had_theme" = 1 ] || [ ! -f "$_dir/cpclimate.on" ]; then
                for _name in cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp; do
                    [ ! -f "$_private/$_name" ] && [ ! -L "$_private/$_name" ] || rm -f "$_private/$_name" 2>/dev/null || return 1
                done
            fi
        fi
        ls_cpc_all_off_clear "$_dir" || return 1
        [ ! -e "$_file" ] && [ ! -L "$_file" ]
        return
    fi
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    print -r -- on 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$_file" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
}

# ls_parse <file> <plan-out-or-empty> <log-out-or-empty> <install|kit>: sets LS_V_<key> and optionally writes plan/log.
# Returns 1 when the file is unreadable (missing, > 16 KB or > 300 lines).
ls_parse() {
    local _file=$1 _plan=$2 _log=$3 _mode=$4 _n=0 _bytes=0 _line _raw _key _val _v _k _bom _cr _prev _open_ok=0
    LS_PRE_R6= LS_THEME_ROW=0
    if [ -n "$_plan" ]; then print -n 2>/dev/null > "$_plan" || return 1; fi
    if [ -n "$_log" ]; then print -n 2>/dev/null > "$_log" || return 1; fi
    for _k in $LS_KEYS $LS_ALIAS_KEYS; do eval "LS_V_$_k=; LS_L_$_k="; done
    if [ ! -f "$_file" ] || [ -L "$_file" ] || [ ! -r "$_file" ]; then
        [ -z "$_log" ] || print -r -- "unreadable missing" 2>/dev/null >> "$_log"
        return 1
    fi
    _bom=$(print -n '\0357\0273\0277')
    _cr=$(print -n '\r')
    {
        _open_ok=1
        while IFS= read -r _raw || [ -n "$_raw" ]; do
            _n=$((_n + 1)); _bytes=$((_bytes + ${#_raw} + 1))
            if [ "$_n" -gt 300 ] || [ "$_bytes" -gt 16384 ]; then
                [ -z "$_log" ] || print -r -- "unreadable too-large" 2>/dev/null >> "$_log"
                [ -z "$_plan" ] || print -n 2>/dev/null > "$_plan"
                for _k in $LS_KEYS $LS_ALIAS_KEYS; do eval "LS_V_$_k=; LS_L_$_k="; done
                return 1
            fi
            _line=$_raw
            [ "$_n" != 1 ] || _line=${_line#"$_bom"}
            _line=${_line%"$_cr"}
            _line=$(ls_trim "$_line")
            case "$_line" in ''|'#'*|';'*|'[danpung]'|'[DANPUNG]'|'[leafia]'|'[LEAFIA]') continue ;; esac
            case "$_line" in *' #'*) _line=$(ls_trim "${_line%%' #'*}") ;; esac
            _v=${_line%"${_line#????????????????????????????????????????}"}
            [ -n "$_v" ] || _v=$_line
            if [ ${#_raw} -gt 200 ]; then [ -z "$_log" ] || print -r -- "invalid $_n too-long" 2>/dev/null >> "$_log"; continue; fi
            case "$_line" in *=*) ;; *) [ -z "$_log" ] || print -r -- "invalid $_n no-equals" 2>/dev/null >> "$_log"; continue ;; esac
            _key=$(ls_lower "$(ls_trim "${_line%%=*}")")
            _val=$(ls_lower "$(ls_trim "${_line#*=}")")
            [ "$_key" != cp_theme ] || LS_THEME_ROW=1
            _k=${_key%"${_key#????????????????????????????????????????}"}
            [ -n "$_k" ] || _k=$_key
            case " $LS_RETIRED_KEYS " in
                *" $_key "*)
                    [ -z "$_log" ] || print -r -- "IGNORED_RETIRED line=$_n key=$_key (integrated behavior; value ignored)" 2>/dev/null >> "$_log"
                    [ "$_key" != cp_rear_defrost ] || LS_PRE_R6=$_n
                    continue ;;
            esac
            case "$_line" in *[!'	'' '-'~']*) [ -z "$_log" ] || print -r -- "invalid $_n non-ascii" 2>/dev/null >> "$_log"; continue ;; esac
            ls_prop "$_key" >/dev/null 2>&1 || { [ -z "$_log" ] || print -r -- "invalid $_n unknown-key $_k" 2>/dev/null >> "$_log"; continue; }
            if [ "$_key" = aa_version ] && [ "$_mode" = install ]; then
                case "$_val" in
                    1.7|2.0|3.0|4.3|4.5|5.0|5.1|6.0)
                        [ -z "$_log" ] || print -r -- "MIGRATED_VERSION line=$_n aa_version=$_val -> 6.1" 2>/dev/null >> "$_log"
                        _val=6.1 ;;
                esac
            fi
            _val=$(ls_value "$_key" "$_val" "$_mode") || { [ -z "$_log" ] || print -r -- "invalid $_n bad-value $_v" 2>/dev/null >> "$_log"; continue; }
            eval "_prev=\$LS_L_$_key"
            [ -z "$_prev" ] || [ -z "$_log" ] || print -r -- "overridden $_prev $_key (line $_n wins)" 2>/dev/null >> "$_log"
            eval "LS_V_$_key=\$_val; LS_L_$_key=\$_n"
            [ "$_key" != lane_log ] || [ -z "$_log" ] || print -r -- "MIGRATED_ALIAS line=$_n lane_log -> log" 2>/dev/null >> "$_log"
        done
    } 2>/dev/null < "$_file"
    if [ "$_open_ok" -ne 1 ]; then
        [ -z "$_log" ] || print -r -- "unreadable open-failed" 2>/dev/null >> "$_log"
        [ -z "$_plan" ] || print -n 2>/dev/null > "$_plan"
        for _k in $LS_KEYS $LS_ALIAS_KEYS; do eval "LS_V_$_k=; LS_L_$_k="; done
        return 1
    fi
    if [ -n "$LS_V_log" ] && [ -n "$LS_V_lane_log" ]; then
        [ -z "$_log" ] || print -r -- "overridden $LS_L_lane_log lane_log (by log)" 2>/dev/null >> "$_log"
    elif [ -n "$LS_V_lane_log" ]; then
        LS_V_log=$LS_V_lane_log; LS_L_log=$LS_L_lane_log
    fi
    if [ "$LS_V_aa_version" = 1.6 ] && [ "$LS_V_aa_climate" = on ]; then
        [ -z "$_log" ] || print -r -- "overridden ${LS_L_aa_climate:-0} aa_climate (forced off for aa_version=1.6)" 2>/dev/null >> "$_log"
        LS_V_aa_climate=off
    fi
    for _k in $LS_KEYS; do
        eval "_v=\$LS_V_$_k; _prev=\$LS_L_$_k"
        [ -n "$_v" ] || continue
        [ -z "$_plan" ] || print -r -- "$_k=$_v" 2>/dev/null >> "$_plan"
        [ -z "$_log" ] || print -r -- "applied $_prev $_k=$_v" 2>/dev/null >> "$_log"
    done
    return 0
}

# ls_get <key>: prints the parsed normalized value from the last ls_parse, or returns 1 if unset.
ls_get() {
    local _v=
    case " $LS_KEYS $LS_ALIAS_KEYS " in *" $1 "*) ;; *) return 1 ;; esac
    eval "_v=\$LS_V_$1"
    [ -n "$_v" ] || return 1
    print -r -- "$_v"
}

# Validate DANPUNG-DEV.ini:
# v1/v2 share the display build label. Only v2 admits module and scheduler settings.
# Returns: 0 absent, 1 valid, 2 link/not-file, 3 too-large, 4 id/package mismatch, 5 syntax/key error, 6 build mismatch.
ls_dev_check() {
    local _f=$1 _label=$2 _line _n=0 _bytes=0 _id= _pkg= _head=0 _k _v _bom _cr
    local _pairs=
    LS_DEV_PAIRS=
    [ -e "$_f" ] || [ -L "$_f" ] || return 0
    [ -f "$_f" ] && [ ! -L "$_f" ] || return 2
    _bom=$(print -n '\0357\0273\0277'); _cr=$(print -n '\r')
    while IFS= read -r _line || [ -n "$_line" ]; do
        _n=$((_n + 1)); _bytes=$((_bytes + ${#_line} + 1))
        [ "$_bytes" -le 512 ] && [ "$_n" -le 20 ] || return 3
        [ "$_n" != 1 ] || _line=${_line#"$_bom"}
        _line=${_line%"$_cr"}
        case "$_line" in *[!' '-'~']*) return 5 ;; esac
        _line=$(ls_trim "$_line")
        case "$_line" in ''|'#'*|';'*) continue ;; '[danpung-dev]') [ "$_head" = 0 ] || return 5; _head=1; continue ;; esac
        [ "$_head" = 1 ] || return 5
        case "$_line" in *=*) ;; *) return 5 ;; esac
        _k=$(ls_trim "${_line%%=*}"); _v=$(ls_trim "${_line#*=}")
        case "$_k" in
            danpung_dev) [ -z "$_id" ] || return 5; _id=$_v ;;
            package) [ -z "$_pkg" ] || return 5; _pkg=$_v ;;
            build) [ "$_v" = "$_label" ] || return 6 ;;
            *)
                case "$_k" in
                    cg.nice) case "$_v" in [0-9]|1[0-9]) ;; *) return 5 ;; esac ;;
                    *)
                        [ "$_k" = cg.mode ] || ls_d_module "$_k" || return 5
                        case "$_v" in on|off) ;; *) return 5 ;; esac ;;
                esac
                case " $_pairs " in *" $_k="*) return 5 ;; esac
                _pairs="$_pairs $_k=$_v" ;;
        esac
    done 2>/dev/null < "$_f"
    [ "$_pkg" = danpung ] || return 4
    case "$_id" in
        danpung-dev-v1) [ -z "$_pairs" ] || return 5 ;;
        danpung-dev-v2) LS_DEV_PAIRS=$_pairs ;;
        *) return 4 ;;
    esac
    return 1
}

# 호출자가 settings.lock을 소유한다. 파일 모드는 rename 전에 확정한다.
ls_d_module() {
    case "$1" in ''|*[!A-Za-z]*) return 1 ;; esac
    case " $LS_D_MODULES " in *" $1 "*) return 0 ;; *) return 1 ;; esac
}

ls_d_dir() {
    ls_guard_dir_ok "$LS_CONF_DIR" && [ -d "$LS_CONF_DIR" ] && chmod 755 "$LS_CONF_DIR"
}

ls_d_write() {
    local _file=$LS_CONF_DIR/$1 _tmp=$LS_CONF_DIR/$1.tmp.$$
    [ ! -L "$_file" ] && { [ ! -e "$_file" ] || [ -f "$_file" ]; } || return 1
    [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || return 1
    [ "$4" != check ] || return 0
    (set -C; if [ -n "$2" ]; then print -r -- "$2"; else print -n; fi > "$_tmp") 2>/dev/null || return 1
    chmod "$3" "$_tmp" && mv "$_tmp" "$_file" && return 0
    rm -f "$_tmp"
    return 1
}

ls_d_safe_file() {
    local _file=$1
    [ ! -L "$_file" ] || return 1
    [ -f "$_file" ] && return 0
    [ ! -e "$_file" ] && [ ! -L "$_file" ]
}

ls_d_unlink() {
    local _phase=$1 _file
    shift
    for _file in "$@"; do
        ls_d_safe_file "$_file" || return 1
    done
    [ "$_phase" != check ] || return 0
    for _file in "$@"; do
        if [ -L "$_file" ]; then
            return 1
        elif [ -f "$_file" ]; then
            if ! rm -f "$_file" 2>/dev/null; then
                [ ! -e "$_file" ] && [ ! -L "$_file" ] || return 1
            fi
        elif [ -e "$_file" ] || [ -L "$_file" ]; then
            return 1
        fi
    done
    return 0
}

# 앱 UID가 소유하는 기록은 해당 모듈을 실제로 적재하는 패키지에서만 읽고 지운다.
ls_d_app_owner() {
    case "$1" in
        DLanes) LS_D_PREFIX=d_lanes; LS_D_APPS=$LS_D_LANES_APPS ;;
        DCarPlay) LS_D_PREFIX=d_carplay; LS_D_APPS="com.daudio.app.dipo com.tcc.iap2server" ;;
        DAA) LS_D_PREFIX=d_aa; LS_D_APPS=com.google.android.projection.sink ;;
        *) return 1 ;;
    esac
}

ls_d_app_files() {
    [ "$#" -eq 2 ] || return 1
    ls_d_app_cleanup "$1" "$2"
}

ls_d_app_cleanup() {
    local _phase=$1 _module _pkg _dir _record _has_dir=0 _has_lock=0 _dcore _rc
    shift
    case "$_phase" in check|apply) ;; *) return 1 ;; esac
    case "$LS_DATA_ROOT" in /|/system|/system/*) return 1 ;; esac
    for _module in "$@"; do
        ls_d_app_owner "$_module" || return 1
        for _pkg in $LS_D_APPS; do
            _dir=$LS_DATA_ROOT/$_pkg/files
            ls_guard_dir_ok "$_dir" || return 1
            if [ -d "$_dir" ]; then
                _has_dir=1
                [ ! -e "$_dir/$LS_D_PREFIX.lock" ] || _has_lock=1
            fi
        done
    done
    [ "$_has_dir" -eq 1 ] || return 0
    for _module in "$@"; do
        ls_d_app_owner "$_module" || return 1
        for _pkg in $LS_D_APPS; do
            _dir=$LS_DATA_ROOT/$_pkg/files
            [ -d "$_dir" ] || continue
            (
                cd -P "$_dir" && ls_guard_dir_ok "$_dir" && [ . -ef "$_dir" ] || exit 1
                ls_d_safe_file "$LS_D_PREFIX.lock" || exit 1
                set --
                for _record in "$LS_D_PREFIX.loading" "$LS_D_PREFIX.starts" "$LS_D_PREFIX.sess_guard"; do
                    set -- "$@" "$_record" "$_record.tmp" "$_record.new"
                done
                ls_d_unlink check "$@"
            ) || return 1
        done
    done
    _dcore=${DANPUNG_DCORE_BIN:-${LS_CONF_DIR%/danpung-control}/apps/danpung/bin/DCore}
    if [ ! -L "${_dcore%/*}" ] && [ ! -L "$_dcore" ] && [ -f "$_dcore" ] && [ -s "$_dcore" ]; then
        [ -x "$_dcore" ] || chmod 0755 "$_dcore" 2>/dev/null
        if [ -x "$_dcore" ]; then
            DANPUNG_DATA_ROOT=$LS_DATA_ROOT "$_dcore" app-guard-clean "$_phase" "$@" >/dev/null 2>&1
            _rc=$?
            case "$_rc" in
                0) return 0 ;;
                75|126|127) ;;
                *) return 1 ;;
            esac
        fi
    fi
    # mksh는 기존 POSIX 잠금을 획득할 수 없다. 어느 앱에든 잠금 파일이 있으면 전체를 보존한다.
    [ "$_has_lock" -eq 0 ] || return 1
    # 잠금 파일이 없는 이전 앱 기록에서는 완성본 3종만 정리하고 .tmp/.new는 보존한다.
    [ "$_phase" != check ] || return 0
    for _module in "$@"; do
        ls_d_app_owner "$_module" || return 1
        for _pkg in $LS_D_APPS; do
            _dir=$LS_DATA_ROOT/$_pkg/files
            [ -d "$_dir" ] || continue
            (
                cd -P "$_dir" && ls_guard_dir_ok "$_dir" && [ . -ef "$_dir" ] || exit 1
                [ ! -e "$LS_D_PREFIX.lock" ] && [ ! -L "$LS_D_PREFIX.lock" ] || exit 1
                ls_d_unlink apply "$LS_D_PREFIX.loading" "$LS_D_PREFIX.starts" "$LS_D_PREFIX.sess_guard"
            ) || return 1
        done
    done
    return 0
}

ls_d_app_record() {
    local _line _rest _a _b _count
    # 입력은 최대 129바이트. NUL, 여러 줄, 필드 누락은 손상된 기록이다.
    IFS= read -r -d '' _line && return 1
    [ "${#_line}" -le 128 ] || return 1
    _line=${_line%$'\n'}
    if [ "$1" = loading ]; then [ "$_line" = "v=1 boot=$2" ]; return; fi
    _rest=${_line#"$2 "}
    _a=${_rest%% *} _b=${_rest#* }
    [ "$_line" = "$2 $_a $_b" ] && [ -n "$_a" ] && [ -n "$_b" ] || return 1
    case "$_a$_b" in *[!0-9]*) return 1 ;; esac
    case "$1" in
        starts) _count=$_b ;;
        sess_guard) [ "$_b" = 0 ] || return 1; _count=$_a ;;
        *) return 1 ;;
    esac
    _count=${_count##+(0)}
    case "$_count" in ''|1) return 1 ;; 2) [ "$1" = sess_guard ]; return ;; *) return 0 ;; esac
}

ls_d_app_fused() {
    local _pkg _dir _record _file
    ls_d_app_owner "$2" || return 1
    [ -n "$1" ] || return 1
    case "$LS_DATA_ROOT" in /|/system|/system/*) return 1 ;; esac
    for _pkg in $LS_D_APPS; do
        _dir=$LS_DATA_ROOT/$_pkg/files
        [ -d "$_dir" ] && ls_guard_dir_ok "$_dir" || continue
        for _record in loading starts sess_guard; do
            _file=$_dir/$LS_D_PREFIX.$_record
            [ -f "$_file" ] && [ ! -L "$_file" ] || continue
            {
                ls_guard_dir_ok "$_dir" && [ ! -L "$_file" ] && [ -f /proc/self/fd/8 ] &&
                    [ "$_file" -ef /proc/self/fd/8 ] &&
                    dd bs=129 count=1 <&8 2>/dev/null | ls_d_app_record "$_record" "$1"
            } 2>/dev/null 8< "$_file" && return 0
        done
    done
    return 1
}

ls_d_change() {
    local _key=$1 _phase=$3 _applets _name
    case "$_key" in
        cg.mode|cg.nice) ls_d_write "$_key" "$2" 644 "$_phase"; return ;;
    esac
    case "$2" in
        off) ls_d_write "$_key.off" "" 644 "$_phase"; return ;;
        on) ;;
        *) return 1 ;;
    esac
    case "$_key" in
        D) ls_d_unlink "$_phase" "$LS_CONF_DIR"/dcrash.* "$LS_CONF_DIR/D.off"; return ;;
        DCore) _applets="ctl prop health logd climate" ;;
        DCorectl) _applets=ctl ;; DHealth) _applets=health ;;
        DLogd) _applets=logd ;; DClimate) _applets=climate ;;
        DCarPlay) _applets=carplay ;; DLanes) _applets=lanes ;; DAA) _applets=aa ;;
        *) return 1 ;;
    esac
    set -- "$LS_CONF_DIR/dcrash.$_key"
    for _name in $_applets; do set -- "$@" "$LS_CONF_DIR/dcrash.$_name"; done
    ls_d_unlink "$_phase" "$@" "$LS_CONF_DIR/$_key.off"
}

ls_safemode_active() {
    local _nem=${LL_NEMESIS:-/system/xbin/nemesis} _out _first _tok _glob=0 _cr _nl='
'
    [ ! -L "$_nem" ] && [ -f "$_nem" ] && [ -x "$_nem" ] || return 1
    _out=$("$_nem" livepatch status 2>/dev/null) || return 1
    _first=${_out%%"$_nl"*}
    _cr=$(print -n '\r')
    _first=${_first%"$_cr"}
    case "$-" in *f*) ;; *) set -f; _glob=1 ;; esac
    set -- $_first
    [ "$_glob" -eq 0 ] || set +f
    for _tok in "$@"; do
        [ "$_tok" != safe=1 ] || return 0
    done
    return 1
}

ls_d_service_state() {
    local _en=1 _fu=0 _n
    for _n in D.off D.off.safemode DCore.off "$1.off"; do
        if [ -e "$LS_CONF_DIR/$_n" ] || [ -L "$LS_CONF_DIR/$_n" ]; then _en=0; break; fi
    done
    if [ -e "$LS_CONF_DIR/dcrash.$2" ] || [ -L "$LS_CONF_DIR/dcrash.$2" ]; then _fu=1; fi
    LS_D_STATE="$_en:$_fu"
}

ls_d_post_mutate() {
    local _nem=${LL_NEMESIS:-/system/xbin/nemesis}
    if [ -n "$(getprop sys.danpung.doff_cleared 2>/dev/null)" ]; then
        setprop sys.danpung.doff_cleared "" >/dev/null 2>&1 || true
    fi
    [ ! -L "$_nem" ] && [ -f "$_nem" ] && [ -x "$_nem" ] || return 0
    ls_d_service_state DHealth health
    if [ "$1" != "$LS_D_STATE" ]; then
        "$_nem" service restart danpung/dp-native-health >/dev/null 2>&1 || true
    fi
    ls_d_service_state DClimate climate
    if [ "$2" != "$LS_D_STATE" ]; then
        "$_nem" service restart danpung/dp-climate >/dev/null 2>&1 || true
    fi
    return 0
}

ls_d_set() {
    local _health _climate
    LS_D_ERR=
    ls_d_module "$1" && ls_d_dir || return 1
    if [ "$1:$2" = D:on ] && ls_safemode_active; then
        LS_D_ERR=safemode
        return 1
    fi
    ls_d_service_state DHealth health; _health=$LS_D_STATE
    ls_d_service_state DClimate climate; _climate=$LS_D_STATE
    if [ "$1:$2" = D:on ]; then
        set -- "$LS_CONF_DIR"/dcrash.* "$LS_CONF_DIR/D.off" "$LS_CONF_DIR/D.off.safemode"
        ls_d_unlink check "$@" && ls_d_app_cleanup check DLanes DCarPlay DAA &&
            ls_d_app_cleanup apply DLanes DCarPlay DAA && ls_d_unlink apply "$@" || return 1
    else
        case "$1:$2" in
            DLanes:on|DCarPlay:on|DAA:on)
                ls_d_change "$1" "$2" check && ls_d_app_files check "$1" &&
                    ls_d_app_files apply "$1" || return 1 ;;
        esac
        ls_d_change "$1" "$2" apply || return 1
    fi
    ls_d_post_mutate "$_health" "$_climate"
}

ls_d_reset() {
    local _module _health _climate
    LS_D_ERR=
    ls_d_dir || return 1
    if ls_safemode_active; then
        LS_D_ERR=safemode
        return 1
    fi
    ls_d_service_state DHealth health; _health=$LS_D_STATE
    ls_d_service_state DClimate climate; _climate=$LS_D_STATE
    set -- "$LS_CONF_DIR"/dcrash.*
    for _module in $LS_D_MODULES; do
        [ "$_module" = D ] || set -- "$@" "$LS_CONF_DIR/$_module.off"
    done
    set -- "$@" "$LS_CONF_DIR/D.off" "$LS_CONF_DIR/D.off.safemode"
    ls_d_unlink check "$@" && ls_d_app_cleanup check DLanes DCarPlay DAA &&
        ls_d_app_cleanup apply DLanes DCarPlay DAA &&
        ls_d_unlink apply "$@" || return 1
    ls_d_post_mutate "$_health" "$_climate"
}

ls_dev_commit() {
    local _pair _apps=""
    ls_d_dir || return 1
    ls_d_write dev.mode "v=1 build=$1" 600 check || return 1
    for _pair in $LS_DEV_PAIRS; do
        case "$_pair" in
            D=on) _apps="DLanes DCarPlay DAA" ;;
            DLanes=on|DCarPlay=on|DAA=on)
                case " $_apps " in *" ${_pair%%=*} "*) ;; *) _apps="$_apps ${_pair%%=*}" ;; esac ;;
        esac
        ls_d_change "${_pair%%=*}" "${_pair#*=}" check || return 1
    done
    ls_d_app_cleanup check $_apps && ls_d_app_cleanup apply $_apps || return 1
    for _pair in $LS_DEV_PAIRS; do
        ls_d_change "${_pair%%=*}" "${_pair#*=}" apply || return 1
    done
    ls_d_write dev.mode "v=1 build=$1" 600
}

ls_setprop_checked() {
    local _prop=$1 _want=$2 _try=0 _got= _rok=0
    [ "${#_prop}" -le 31 ] || return 1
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

# Bionic cannot address this name. Old journals may still record a value or a file.
ls_remove_prop_file() {
    local _dir=$1 _file=$1/$2
    [ ! -L "$_dir" ] && [ ! -L "$_file" ] || return 1
    [ -e "$_file" ] || return 0
    [ -f "$_file" ] && rm -f "$_file" 2>/dev/null && [ ! -e "$_file" ] && [ ! -L "$_file" ]
}

# r1 journals can name properties that Bionic could never restore. Validate the
# record before recovery, and remove only regular legacy files on either side of commit.
ls_txn_op() {
    local _line _op= _record _fields _usb=0
    while IFS= read -r _line || [ -n "$_line" ]; do
        case "$_line" in
            op=set|op=defaults) [ -z "$_op" ] || return 1; _op=${_line#op=} ;;
            op=*) return 1 ;;
            prop=*)
                _record=${_line#prop=}
                _fields=${_record#*:}
                case "$_fields" in [01]:*) ;; *) return 1 ;; esac
                case "${_record%%:*}" in
                    ''|*[!A-Za-z0-9._-]*) return 1 ;;
                    persist.danpung.cp.skip_usb_reset) _usb=1 ;;
                esac ;;
        esac
    done 2>/dev/null < "$1" || return 1
    [ -n "$_op" ] || return 1
    ls_remove_prop_file "$2" persist.danpung.switch.autoenter || return 1
    if [ "$_usb" = 1 ]; then ls_remove_prop_file "$2" persist.danpung.cp.skip_usb_reset || return 1; fi
    print -r -- "$_op"
}

ls_apply_retired() {
    local _key=$1 _dir=$2 _prop _cur
    [ ! -L "$_dir" ] || return 1
    _prop=$(ls_prop "$_key") || return 1
    case "$_key" in
        switch_autoenter) ls_remove_prop_file "$_dir" "$_prop"; return $? ;;
        cp_lanes|switch_keep) ls_setprop_checked "$_prop" 1; return $? ;;
    esac
    if _cur=$(getprop "$_prop" 2>/dev/null) && [ -z "$_cur" ] && [ ! -e "$_dir/$_prop" ] && [ ! -L "$_dir/$_prop" ]; then
        return 0
    fi
    ls_setprop_checked "$_prop" "" && rm -f "$_dir/$_prop" 2>/dev/null &&
        _cur=$(getprop "$_prop" 2>/dev/null) && [ -z "$_cur" ] &&
        [ ! -e "$_dir/$_prop" ] && [ ! -L "$_dir/$_prop" ]
}

ls_rewrite_dpi216() {
    local _dir=${LS_CONF%/*} _tmp _raw _line _k _cr _bom _n=0 _replaced=0
    _tmp=$LS_CONF.tmp.$$
    [ ! -L "$_dir" ] && [ -f "$LS_CONF" ] && [ ! -L "$LS_CONF" ] || return 1
    [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || return 1
    _bom=$(print -n '\0357\0273\0277')
    _cr=$(print -n '\r')
    if while IFS= read -r _raw || [ -n "$_raw" ]; do
        _n=$((_n + 1))
        _line=$_raw
        [ "$_n" != 1 ] || _line=${_line#"$_bom"}
        _line=${_line%"$_cr"}
        _line=$(ls_trim "$_line")
        case "$_line" in
            *=*)
                _k=$(ls_lower "$(ls_trim "${_line%%=*}")")
                if [ "$_k" = aa_dpi ]; then
                    if [ "$_replaced" -eq 0 ]; then
                        print -r -- "aa_dpi=216"
                        _replaced=1
                    fi
                    continue
                fi ;;
        esac
        print -r -- "${_raw%"$_cr"}"
    done 2>/dev/null > "$_tmp" < "$LS_CONF"; then
        if [ "$_replaced" -eq 0 ]; then
            print -r -- "aa_dpi=216" 2>/dev/null >> "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
        fi
        chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LS_CONF" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
        return 0
    fi
    rm -f "$_tmp" 2>/dev/null
    return 1
}

ls_dpi216_flag() {
    local _dir=${LS_DPI216_FLAG%/*} _tmp=$LS_DPI216_FLAG.tmp.$$
    [ ! -L "$_dir" ] && [ ! -d "$LS_DPI216_FLAG" ] && [ ! -L "$LS_DPI216_FLAG" ] || return 1
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    print -r -- "v=1" 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LS_DPI216_FLAG" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
}

ls_rewrite_keepbt0() {
    local _dir=${LS_CONF%/*} _tmp _raw _line _k _cr _bom _n=0 _replaced=0
    _tmp=$LS_CONF.keepbt0.tmp.$$
    [ ! -L "$_dir" ] && [ -f "$LS_CONF" ] && [ ! -L "$LS_CONF" ] || return 1
    [ ! -e "$_tmp" ] && [ ! -L "$_tmp" ] || return 1
    _bom=$(print -n '\0357\0273\0277')
    _cr=$(print -n '\r')
    if while IFS= read -r _raw || [ -n "$_raw" ]; do
        _n=$((_n + 1))
        _line=$_raw
        [ "$_n" != 1 ] || _line=${_line#"$_bom"}
        _line=${_line%"$_cr"}
        _line=$(ls_trim "$_line")
        case "$_line" in
            *=*)
                _k=$(ls_lower "$(ls_trim "${_line%%=*}")")
                if [ "$_k" = cp_keepbt ]; then
                    if [ "$_replaced" -eq 0 ]; then
                        print -r -- "cp_keepbt=off"
                        _replaced=1
                    fi
                    continue
                fi ;;
        esac
        print -r -- "${_raw%"$_cr"}"
    done 2>/dev/null > "$_tmp" < "$LS_CONF"; then
        if [ "$_replaced" -eq 0 ]; then
            print -r -- "cp_keepbt=off" 2>/dev/null >> "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
        fi
        chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LS_CONF" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
        return 0
    fi
    rm -f "$_tmp" 2>/dev/null
    return 1
}

ls_keepbt0_flag() {
    local _dir=${LS_KEEPBT0_FLAG%/*} _tmp=$LS_KEEPBT0_FLAG.tmp.$$
    [ ! -L "$_dir" ] && [ ! -d "$LS_KEEPBT0_FLAG" ] && [ ! -L "$LS_KEEPBT0_FLAG" ] || return 1
    if [ ! -d "$_dir" ]; then mkdir "$_dir" 2>/dev/null || return 1; fi
    chmod 755 "$_dir" 2>/dev/null
    [ ! -L "$_tmp" ] && [ ! -e "$_tmp" ] || return 1
    print -r -- "v=1" 2>/dev/null > "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    chmod 644 "$_tmp" 2>/dev/null && mv "$_tmp" "$LS_KEEPBT0_FLAG" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
}

ls_cc_layout_valid() {
    local _s=$1 _rest _mode _left _right _side _tok _seen=' ' _count=0
    case "$_s" in
        1|2|3|4|5|6|7) return 0 ;;
        v2:*) ;;
        *) return 1 ;;
    esac
    [ "${#_s}" -le 200 ] || return 1
    case "$_s" in *[!A-Za-z0-9_,:-]*) return 1 ;; esac
    _rest=${_s#v2:}
    case "$_rest" in *:*:*) ;; *) return 1 ;; esac
    _mode=${_rest%%:*}; _rest=${_rest#*:}
    _left=${_rest%%:*}; _right=${_rest#*:}
    case "$_right" in *:*) return 1 ;; esac
    case "$_mode" in stepper|compact) ;; *) return 1 ;; esac
    for _side in "$_left" "$_right"; do
        [ "$_side" != - ] || continue
        [ -n "$_side" ] || return 1
        _rest=$_side
        while :; do
            case "$_rest" in
                *,*) _tok=${_rest%%,*}; _rest=${_rest#*,} ;;
                *) _tok=$_rest; _rest= ;;
            esac
            case "$_tok" in
                TEMP_DRV|TEMP_PASS|FAN_SPEED|FAN_DIR|AC|AUTO|RECIRC|DUAL|FRONT_DEF|REAR_DEF|SMART_SEAT_DRV|SMART_SEAT_PASS|HEAT_DRV|HEAT_PASS|VENT_DRV|VENT_PASS|HEAT_RL|HEAT_RR|STEER_HEAT|POWER) ;;
                *) return 1 ;;
            esac
            case "$_seen" in *" $_tok "*) return 1 ;; esac
            _seen="$_seen$_tok "
            _count=$((_count + 1))
            [ -n "$_rest" ] || break
        done
        case "$_side" in *,) return 1 ;; esac
    done
    [ "$_count" -ge 1 ] || return 1
    case "$_seen" in *" SMART_SEAT_DRV "*)
        case "$_seen" in *" HEAT_DRV "*|*" VENT_DRV "*) return 1 ;; esac ;; esac
    case "$_seen" in *" SMART_SEAT_PASS "*)
        case "$_seen" in *" HEAT_PASS "*|*" VENT_PASS "*) return 1 ;; esac ;; esac
    return 0
}

ls_cc_layout_restore() {
    case "$1" in ''|absent|1) ls_layout_write "$LS_CONF_DIR" cc.layout absent ;;
        *) ls_layout_write "$LS_CONF_DIR" cc.layout "$1" ;;
    esac
}

ls_pid_token() {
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

ls_read_boot() {
    IFS= read -r LS_BOOT 2>/dev/null < /proc/sys/kernel/random/boot_id || return 1
    case "$LS_BOOT" in ''|*[!a-fA-F0-9-]*) return 1 ;; esac
    [ "${#LS_BOOT}" -eq 36 ]
}

ls_write_self() {
    local _stat _pid _token
    IFS= read -r _stat 2>/dev/null < /proc/self/stat || return 1
    _pid=${_stat%% *}
    _token=$(ls_pid_token "$_pid") && ls_read_boot || return 1
    print -r -- "$_pid $_token $LS_BOOT" 2>/dev/null > "$1"
}

ls_record_live() {
    local _current
    set -f; set -- $1; set +f
    [ "$#" -eq 3 ] || return 1
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    case "$2" in ''|*[!0-9]*) return 1 ;; esac
    ls_read_boot || return 1
    [ "$3" = "$LS_BOOT" ] || return 1
    _current=$(ls_pid_token "$1") || return 1
    [ "$_current" = "$2" ]
}

# Dedicated atomic mkdir settings lock matching common.sh ll_settings_lock ($LS_CONF_DIR/settings.lock).
LS_SLOCK_HELD=0
LS_SLOCK_MINE=
LS_SLOCK_LINE=
ls_slock_owner_read() {
    LS_SLOCK_LINE=
    [ -f "$1/owner" ] && [ ! -L "$1/owner" ] || return 1
    IFS= read -r LS_SLOCK_LINE 2>/dev/null < "$1/owner"
    [ -n "$LS_SLOCK_LINE" ]
}

ls_slock_write_owner() {
    local _tmp=$1/owner.tmp.$$
    ls_write_self "$_tmp" || { rm -f "$_tmp" 2>/dev/null; return 1; }
    mv "$_tmp" "$1/owner" 2>/dev/null || { rm -f "$_tmp" 2>/dev/null; return 1; }
    ls_slock_owner_read "$1"
}

ls_slock_evict() {
    local _lock=$1 _ev=$2 _dead=$3 _allow_blank=$4 _rc=1 _eline
    if mkdir "$_ev" 2>/dev/null; then
        chmod 700 "$_ev" 2>/dev/null
        ls_slock_write_owner "$_ev" >/dev/null 2>&1 || true
        if [ -n "$_dead" ]; then
            if ls_slock_owner_read "$_lock" && [ "$LS_SLOCK_LINE" = "$_dead" ] && ! ls_record_live "$LS_SLOCK_LINE"; then
                mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null && _rc=0
            fi
        elif [ "$_allow_blank" -eq 1 ] && [ -d "$_lock" ] && [ ! -L "$_lock" ] && ! ls_slock_owner_read "$_lock"; then
            mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null && _rc=0
        fi
        mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
    elif [ -d "$_ev" ] && [ ! -L "$_ev" ]; then
        if ls_slock_owner_read "$_ev"; then
            _eline=$LS_SLOCK_LINE
            if ! ls_record_live "$_eline" && ls_slock_owner_read "$_ev" && [ "$LS_SLOCK_LINE" = "$_eline" ]; then
                mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
            fi
        elif [ "$_allow_blank" -eq 1 ]; then
            mv "$_ev" "$_ev.gone.$$" 2>/dev/null && rm -rf "$_ev.gone.$$" 2>/dev/null
        fi
    fi
    return $_rc
}

ls_settings_lock() {
    local _max=${1:-10} _lock=$LS_CONF_DIR/settings.lock _ev=$LS_CONF_DIR/settings.lock.evict _tries=0 _blank=0 _evicts=0 _miss=0 _line
    [ "$LS_SLOCK_HELD" -eq 0 ] || return 0
    if [ -L "$LS_CONF_DIR" ] || { [ -e "$LS_CONF_DIR" ] && [ ! -d "$LS_CONF_DIR" ]; }; then
        return 2
    fi
    if [ ! -d "$LS_CONF_DIR" ]; then
        mkdir "$LS_CONF_DIR" 2>/dev/null || [ -d "$LS_CONF_DIR" ] || return 2
    fi
    [ -d "$LS_CONF_DIR" ] && [ ! -L "$LS_CONF_DIR" ] && chmod 755 "$LS_CONF_DIR" 2>/dev/null || return 2
    if [ -L "$_lock" ] || { [ -e "$_lock" ] && [ ! -d "$_lock" ]; }; then
        return 2
    fi
    while :; do
        if mkdir "$_lock" 2>/dev/null; then
            chmod 700 "$_lock" 2>/dev/null
            if ls_slock_write_owner "$_lock"; then
                LS_SLOCK_HELD=1
                LS_SLOCK_MINE=$LS_SLOCK_LINE
                return 0
            fi
            rm -rf "$_lock" 2>/dev/null
            return 2
        fi
        if [ -L "$_lock" ] || { [ -e "$_lock" ] && [ ! -d "$_lock" ]; }; then
            return 2
        fi
        if [ ! -e "$_lock" ]; then
            if [ "$_miss" -lt 2 ]; then
                _miss=$((_miss + 1))
                continue
            fi
            return 2
        fi
        _miss=0
        if ls_slock_owner_read "$_lock"; then
            _blank=0
            _line=$LS_SLOCK_LINE
            if ! ls_record_live "$_line"; then
                if [ "$_evicts" -lt 3 ] && ls_slock_evict "$_lock" "$_ev" "$_line" 0; then
                    _evicts=$((_evicts + 1))
                    continue
                fi
            fi
        else
            _blank=$((_blank + 1))
            if [ "$_blank" -ge 3 ] && [ "$_evicts" -lt 3 ] && ls_slock_evict "$_lock" "$_ev" "" 1; then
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

ls_settings_unlock() {
    local _lock=$LS_CONF_DIR/settings.lock
    [ "$LS_SLOCK_HELD" -eq 1 ] || return 0
    if ls_slock_owner_read "$_lock" && [ "$LS_SLOCK_LINE" = "$LS_SLOCK_MINE" ]; then
        mv "$_lock" "$_lock.gone.$$" 2>/dev/null && rm -rf "$_lock.gone.$$" 2>/dev/null
    fi
    LS_SLOCK_HELD=0
    LS_SLOCK_MINE=
}

ls_guard_dir_ok() {
    local _dir=$1 _p
    while :; do case "$_dir" in ?*/) _dir=${_dir%/} ;; *) break ;; esac; done
    case "$_dir" in
        ''|/|/system|/system/*|*..*) return 1 ;;
        /*) ;;
        *) return 1 ;;
    esac
    case "$_dir" in
        "$LS_DATA_ROOT"/@(com.google.android.projection.sink|com.daudio.app.dipo|com.tcc.iap2server|com.mnsoft.navi)/files) ;;
        /data/data/com.google.android.projection.sink/files|/data/data/com.daudio.app.dipo/files) ;;
        "$LS_DATA_ROOT"/*|/data/data/*) return 1 ;;
    esac
    _p=$_dir
    while [ -n "$_p" ] && [ "$_p" != / ]; do
        [ ! -L "$_p" ] && { [ ! -e "$_p" ] || [ -d "$_p" ]; } || return 1
        _p=${_p%/*}
    done
    return 0
}

ls_cc_guard_clear() {
    local _name _f _rc=0 _cur= _rok=0
    if _cur=$(getprop sys.danpung.cc.guard 2>/dev/null); then _rok=1; fi
    if [ "$_rok" != 1 ]; then
        _rc=1
    elif [ -n "$_cur" ]; then
        ls_setprop_checked sys.danpung.cc.guard "" || _rc=1
    fi
    _rok=0 _cur=
    if _cur=$(getprop sys.danpung.aaclimate 2>/dev/null); then _rok=1; fi
    if [ "$_rok" != 1 ]; then
        _rc=1
    else
        case "$_cur" in
            'v1;3;'*|'v2;4;'*) ls_setprop_checked sys.danpung.aaclimate "" || _rc=1 ;;
        esac
    fi
    if ! ls_guard_dir_ok "$LS_CC_FILES"; then
        _rc=1
    elif [ -d "$LS_CC_FILES" ]; then
        for _name in "$LS_CC_GUARD" "$LS_CC_GUARD.new"; do
            _f=$LS_CC_FILES/$_name
            if [ -f "$_f" ] || [ -L "$_f" ]; then
                rm -f "$_f" 2>/dev/null || _rc=1
            fi
            if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
        done
    fi
    if ! ls_guard_dir_ok "$LS_THEME_FILES"; then
        _rc=1
    elif [ -d "$LS_THEME_FILES" ]; then
        _f=$LS_THEME_FILES/danpung-aa-climate.guard
        if [ -f "$_f" ] || [ -L "$_f" ]; then
            rm -f "$_f" 2>/dev/null || _rc=1
        fi
        if [ -e "$_f" ] || [ -L "$_f" ]; then _rc=1; fi
    fi
    return $_rc
}

# Apply settings.conf (or shipped defaults when absent/unreadable) to Android properties and /data/nemesis/danpung-control/ flags.
# Serialized via atomic mkdir settings.lock. Closes settings.txn* ONLY after all 38 props, retired /data/property absence,
# runtime flags, pending defaults guard clear, and any needed one-time dpi216/keepbt0 migrations all succeed. Zero /system writes.
# Read the old climate gate before applying either new switch. A surviving marker
# and a missing key can also be the result of an r2 -> r1 -> r2 round trip.
ls_theme_value() {
    if [ "$LS_THEME_ROW" = 1 ]; then
        print -r -- "${LS_V_cp_theme:-off}"
    elif [ -f "$1/settings.conf" ] && { ! { [ -f "$1/cptheme1.migrated" ] && [ ! -L "$1/cptheme1.migrated" ]; } ||
         { [ -f "$1/cpclimate.on" ] && [ ! -L "$1/cpclimate.on" ]; }; }; then
        print -r -- "$2"
    else
        print -r -- off
    fi
}

ls_theme_mark() {
    local _dir=$1 _mark=$1/cptheme1.migrated
    [ ! -L "$_dir" ] && [ ! -L "$_mark" ] || return 1
    [ ! -f "$_mark" ] || return 0
    ls_d_write cptheme1.migrated v=1 644
}

# Complete guard cleanup only on the committed side of settings.txn. Retrying
# after a failed file/prop write leaves the journal available to both engines.
ls_theme_finish() {
    local _dir=$1 _op=$2 _journal=$3 _line _old=0 _touch=0 _prop= _new=0 _val _cpstd=0
    if [ "$_op" != defaults ]; then
        while IFS= read -r _line || [ -n "$_line" ]; do
            case "$_line" in
                old_theme=*) _old=${_line#old_theme=} ;;
                touch_cp=1) _cpstd=1 ;;
                prop=persist.danpung.cp.theme:*) _touch=1; _prop=${_line#*:*:} ;;
            esac
        done 2>/dev/null < "$_journal" || return 1
        [ ! -f "$_dir/cptheme.on" ] || _new=1
    fi
    if [ "$_op" = defaults ] || { [ "$_touch" = 1 ] && {
        [ "$_old" != "$_new" ] || [ "$_prop:$_new" = 0:1 ] || [ "$_prop:$_new" = 1:0 ];
    }; }; then
        _val=$(getprop sys.danpung.cptheme.guard 2>/dev/null) || return 1
        [ -z "$_val" ] || ls_setprop_checked sys.danpung.cptheme.guard "" || return 1
        ls_d_unlink apply "$_dir/cptheme.guard" || return 1
    fi
    if [ "$_op" = defaults ] || [ "$_cpstd" = 1 ]; then
        ls_guard_dir_ok "$LS_THEME_FILES" && ls_d_unlink apply "$LS_THEME_FILES/cpstd.guard" || return 1
        _val=$(getprop sys.danpung.cpstd.guard 2>/dev/null) || return 1
        [ -z "$_val" ] || ls_setprop_checked sys.danpung.cpstd.guard "" || return 1
    fi
    ls_theme_mark "$_dir"
}

ls_apply() {
    local _k _v _prop _props _want _stored _ok=0 _need=0 _files_ok=1 _build= _dev_line= _conf_ok=0 _dpi_migrate=0 _dpi_prop_ok=0 _keepbt_migrate=0 _keepbt_prop_ok=0 _rewrite_ok=1
    local _has_txn=0 _txn_precommit=0 _txn_op= _txn_old_conf= _txn_tcc=0 _txn_old_cc=absent _txn_cpcc= _txn_open=0 _txn_ok=1 _tline= _locked_here=0 _all_ok=0
    local _txn_tcp=0 _txn_old_cpc=0 _txn_old_theme=0
    local _theme_tmp=$LS_CONF.theme.tmp.$$
    LS_PRE_R6= LS_THEME_ROW=0
    if [ "$LS_SLOCK_HELD" -eq 0 ]; then
        ls_settings_lock 10 || return 1
        _locked_here=1
    fi
    if [ -L "$LS_CONF_DIR" ] || { [ -e "$LS_CONF_DIR" ] && [ ! -d "$LS_CONF_DIR" ]; }; then
        [ "$_locked_here" -eq 0 ] || ls_settings_unlock
        return 1
    fi
    if [ -L "$LS_CONF_DIR/settings.txn" ] || { [ -e "$LS_CONF_DIR/settings.txn" ] && [ ! -f "$LS_CONF_DIR/settings.txn" ]; }; then
        [ "$_locked_here" -eq 0 ] || ls_settings_unlock
        return 1
    elif [ -f "$LS_CONF_DIR/settings.txn" ]; then
        _has_txn=1
        if [ -L "$LS_CONF_DIR/settings.txn.new" ] || { [ -e "$LS_CONF_DIR/settings.txn.new" ] && [ ! -f "$LS_CONF_DIR/settings.txn.new" ]; } ||
           ! _txn_op=$(ls_txn_op "$LS_CONF_DIR/settings.txn" "$LS_PROP_DIR"); then
            [ "$_locked_here" -eq 0 ] || ls_settings_unlock
            return 1
        fi
        {
            _txn_open=1
            while IFS= read -r _tline || [ -n "$_tline" ]; do
                case "$_tline" in
                    old_conf=*) _txn_old_conf=${_tline#old_conf=} ;;
                    touch_cp=*) _txn_tcp=${_tline#touch_cp=} ;;
                    old_cpc=*) _txn_old_cpc=${_tline#old_cpc=} ;;
                    old_theme=*) _txn_old_theme=${_tline#old_theme=} ;;
                    touch_cc=*) _txn_tcc=${_tline#touch_cc=} ;;
                    old_cc=*) _txn_old_cc=${_tline#old_cc=} ;;
                    old_cpcc=*) _txn_cpcc=${_tline#old_cpcc=} ;;
                esac
            done
        } 2>/dev/null < "$LS_CONF_DIR/settings.txn"
        if [ "$_txn_open" != 1 ]; then
            _txn_ok=0
            _files_ok=0
        elif [ -f "$LS_CONF_DIR/settings.txn.new" ]; then
            # Pre-commit rollback: mv settings.txn.new -> settings.conf never happened; restore settings.txn.old and touched cc.layout.
            _txn_precommit=1
            if [ "$_txn_old_conf" = present ]; then
                if [ -f "$LS_CONF_DIR/settings.txn.old" ] && [ ! -L "$LS_CONF_DIR/settings.txn.old" ]; then
                    if ! cmp "$LS_CONF_DIR/settings.txn.old" "$LS_CONF" >/dev/null 2>&1; then
                        if cp "$LS_CONF_DIR/settings.txn.old" "$LS_CONF.rb.$$" 2>/dev/null &&
                           chmod 644 "$LS_CONF.rb.$$" 2>/dev/null &&
                           mv "$LS_CONF.rb.$$" "$LS_CONF" 2>/dev/null; then
                            :
                        else
                            rm -f "$LS_CONF.rb.$$" 2>/dev/null
                            _txn_ok=0
                            _files_ok=0
                        fi
                    fi
                else
                    _txn_ok=0
                    _files_ok=0
                fi
            elif [ "$_txn_old_conf" = absent ]; then
                rm -f "$LS_CONF" 2>/dev/null
                if [ -e "$LS_CONF" ] || [ -L "$LS_CONF" ]; then
                    _txn_ok=0
                    _files_ok=0
                fi
            fi
            if [ "$_txn_tcp" = 1 ]; then
                if [ "$_txn_old_cpc" = 1 ]; then ls_cpc_flag on; else ls_cpc_flag off; fi || _txn_ok=0
                if [ "$_txn_old_theme" = 1 ]; then ls_theme_flag on; else ls_theme_flag off; fi || _txn_ok=0
            fi
            if [ "$_txn_tcc" = 1 ]; then
                ls_cc_layout_restore "$_txn_old_cc" || { _txn_ok=0; _files_ok=0; }
                if [ -n "$_txn_cpcc" ]; then ls_cpcc_write "$LS_CONF_DIR" "$_txn_cpcc" || { _txn_ok=0; _files_ok=0; }; fi
            fi
            if [ "$_txn_ok" -ne 1 ]; then
                sync
                [ "$_locked_here" -eq 0 ] || ls_settings_unlock
                return 1
            fi
        else
            # Post-commit forward apply: settings.conf is already committed; finish pending defaults layout + guard cleanup.
            if [ "$_txn_op" = defaults ]; then
                ls_cc_layout_restore 1 || { _txn_ok=0; _files_ok=0; }
                ls_cpcc_write "$LS_CONF_DIR" absent || { _txn_ok=0; _files_ok=0; }
                ls_cc_guard_clear || { _txn_ok=0; _files_ok=0; }
            fi
        fi
    else
        rm -f "$LS_CONF_DIR/settings.txn.old" "$LS_CONF_DIR/settings.txn.new" 2>/dev/null
    fi
    for _k in $LS_KEYS $LS_ALIAS_KEYS; do eval "LS_V_$_k="; done
    if [ -L "$LS_CONF_DIR" ] || [ -L "$LS_CONF" ] || [ -d "$LS_CONF" ]; then
        _files_ok=0
    elif [ -f "$LS_CONF" ]; then
        if ls_parse "$LS_CONF" "" "" install; then
            _conf_ok=1
        else
            LS_PRE_R6=
            if [ "$_has_txn" -eq 1 ] && [ "$_txn_precommit" -eq 0 ]; then
                _files_ok=0
            fi
        fi
    elif [ "$_has_txn" -eq 1 ] && [ "$_txn_precommit" -eq 0 ]; then
        _files_ok=0
    fi
    if [ -L "$LS_DPI216_FLAG" ] || [ -d "$LS_DPI216_FLAG" ]; then
        _files_ok=0
    elif [ ! -f "$LS_DPI216_FLAG" ]; then
        _dpi_migrate=1
        LS_V_aa_dpi=216
    fi
    if [ -L "$LS_KEEPBT0_FLAG" ] || [ -d "$LS_KEEPBT0_FLAG" ]; then
        _files_ok=0
    elif [ ! -f "$LS_KEEPBT0_FLAG" ]; then
        _keepbt_migrate=1
        LS_V_cp_keepbt=off
    fi
    if [ "$LS_V_aa_version" = 1.6 ]; then
        LS_V_aa_climate=off
    fi
    [ -z "$LS_PRE_R6" ] || LS_V_cp_climate=on
    LS_V_cp_theme=$(ls_theme_value "$LS_CONF_DIR" "${LS_V_cp_climate:-on}") || _files_ok=0
    # Persist the choice before changing cpclimate.on, which is an input to migration.
    if { [ "$LS_THEME_ROW" != 1 ] || ! { [ -f "$LS_CONF_DIR/cptheme1.migrated" ] && [ ! -L "$LS_CONF_DIR/cptheme1.migrated" ]; }; } &&
       [ "$_files_ok" = 1 ] &&
       { [ "$_conf_ok" = 1 ] || { [ ! -e "$LS_CONF" ] && [ ! -L "$LS_CONF" ]; }; }; then
        if [ ! -e "$_theme_tmp" ] && [ ! -L "$_theme_tmp" ] && (
            set -C
            for _k in $LS_KEYS; do
                _v=$(ls_get "$_k") || _v=$(ls_default "$_k") || exit 1
                print -r -- "$_k=$_v" || exit 1
            done > "$_theme_tmp"
        ) && chmod 644 "$_theme_tmp" && mv "$_theme_tmp" "$LS_CONF"; then
            _conf_ok=1
        else
            [ "$_locked_here" -eq 0 ] || ls_settings_unlock
            return 1
        fi
    fi
    for _k in $LS_KEYS; do
        eval "_v=\$LS_V_$_k"
        if [ -z "$_v" ]; then
            _v=$(ls_default "$_k") || continue
        fi
        _props=$(ls_prop "$_k") || continue
        [ "$_k" != log ] || _props="$_props $(ls_prop lane_log)"
        _stored=$(ls_store "$_v" "$_k")
        for _prop in $_props; do
            _need=$((_need + 1))
            _want=$_stored
            if [ "$_has_txn" = 1 ] && [ "$_prop" = persist.danpung.log ] && [ -f /data/nemesis/danpung-log/session ]; then
                _want=1
            fi
            if ls_setprop_checked "$_prop" "$_want"; then
                _ok=$((_ok + 1))
                [ "$_k" != aa_dpi ] || _dpi_prop_ok=1
                [ "$_k" != cp_keepbt ] || _keepbt_prop_ok=1
            fi
        done
        case "$_k" in
            aa_version) ls_aa_file "$_v" || _files_ok=0 ;;
            cp_climate) ls_cpc_flag "$_v" || _files_ok=0 ;;
            cp_theme) ls_theme_flag "$_v" || _files_ok=0 ;;
        esac
    done
    if [ "$_dpi_migrate" -eq 1 ]; then
        if [ "$_dpi_prop_ok" -ne 1 ]; then
            _files_ok=0
        else
            _rewrite_ok=1
            if [ "$_conf_ok" -eq 1 ]; then
                ls_rewrite_dpi216 || { _rewrite_ok=0; _files_ok=0; }
            fi
            if [ "$_rewrite_ok" -eq 1 ]; then
                if ! ls_dpi216_flag || [ ! -f "$LS_DPI216_FLAG" ] || [ -L "$LS_DPI216_FLAG" ]; then
                    _files_ok=0
                fi
            fi
        fi
    fi
    if [ "$_keepbt_migrate" -eq 1 ]; then
        if [ "$_keepbt_prop_ok" -ne 1 ]; then
            _files_ok=0
        else
            _rewrite_ok=1
            if [ "$_conf_ok" -eq 1 ]; then
                ls_rewrite_keepbt0 || { _rewrite_ok=0; _files_ok=0; }
            fi
            if [ "$_rewrite_ok" -eq 1 ]; then
                if ! ls_keepbt0_flag || [ ! -f "$LS_KEEPBT0_FLAG" ] || [ -L "$LS_KEEPBT0_FLAG" ]; then
                    _files_ok=0
                fi
            fi
        fi
    fi
    # Older r5 test builds could leave a mode file. Unlink the entry without following it.
    if [ -L "$LS_CONF_DIR" ]; then
        _files_ok=0
    elif [ -e "$LS_CONF_DIR/cp_nav_audio" ] || [ -L "$LS_CONF_DIR/cp_nav_audio" ]; then
        rm -f "$LS_CONF_DIR/cp_nav_audio" 2>/dev/null || _files_ok=0
    fi
    for _k in $LS_RETIRED_KEYS; do
        _need=$((_need + 1))
        if ls_apply_retired "$_k" "$LS_PROP_DIR"; then _ok=$((_ok + 1)); fi
    done
    if [ -L "$LS_CC_LAYOUT" ]; then
        rm -f "$LS_CC_LAYOUT" 2>/dev/null
    fi
    if [ -L "$LS_CC_LAYOUT" ] || [ -d "$LS_CC_LAYOUT" ]; then
        _files_ok=0
    fi
    if [ -f "$LS_DEV_MODE" ] && [ ! -L "$LS_DEV_MODE" ]; then
        if [ ! -L "$LS_APP" ] && [ ! -L "$LS_APP/BUILD" ] && IFS= read -r _build 2>/dev/null < "$LS_APP/BUILD"; then
            _build=${_build%% *}
        fi
        IFS= read -r _dev_line 2>/dev/null < "$LS_DEV_MODE"
        if [ -z "$_build" ] || [ "$_dev_line" != "v=1 build=$_build" ]; then
            rm -f "$LS_DEV_MODE" 2>/dev/null
        fi
    fi
    sync
    if [ "$_need" -eq 38 ] && [ "$_ok" -eq 38 ] && [ "$_files_ok" -eq 1 ] && [ "$_txn_ok" -eq 1 ]; then
        if [ "$_has_txn" = 1 ] && [ "$_txn_precommit" = 0 ]; then
            ls_theme_finish "$LS_CONF_DIR" "$_txn_op" "$LS_CONF_DIR/settings.txn" && _all_ok=1
        elif [ "$_conf_ok" = 1 ]; then
            ls_theme_mark "$LS_CONF_DIR" && _all_ok=1
        else
            _all_ok=1
        fi
    fi
    if [ "$_has_txn" -eq 1 ] && [ "$_all_ok" -eq 1 ]; then
        rm -f "$LS_CONF_DIR/settings.txn" "$LS_CONF_DIR/settings.txn.old" "$LS_CONF_DIR/settings.txn.new" 2>/dev/null
        if [ -e "$LS_CONF_DIR/settings.txn" ] || [ -L "$LS_CONF_DIR/settings.txn" ] ||
           [ -e "$LS_CONF_DIR/settings.txn.old" ] || [ -L "$LS_CONF_DIR/settings.txn.old" ] ||
           [ -e "$LS_CONF_DIR/settings.txn.new" ] || [ -L "$LS_CONF_DIR/settings.txn.new" ]; then
            _all_ok=0
        else
            sync
        fi
    fi
    [ "$_locked_here" -eq 0 ] || ls_settings_unlock
    [ "$_all_ok" -eq 1 ]
}

case "${0##*/}" in
    settings.sh)
        export PATH=/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin
        export LC_ALL=C
        umask 077
        trap 'ls_settings_unlock; exit 143' TERM
        trap 'ls_settings_unlock; exit 130' INT
        trap 'ls_settings_unlock' EXIT
        case "$#:$1" in
            1:apply) ls_apply; exit $? ;;
            *) exit 64 ;;
        esac ;;
esac
