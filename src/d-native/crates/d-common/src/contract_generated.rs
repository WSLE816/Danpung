// SPDX-License-Identifier: GPL-3.0-or-later
// danpung_contract.toml 자동 생성

pub mod settings {
    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    pub struct Setting {
        pub key: &'static str,
        pub property: &'static str,
        pub default: &'static str,
    }

    pub const MAX_WRITABLE_PROPERTY_BYTES: usize = 31;
    pub const CLEANUP_ALIAS: &str = "persist.danpung.lane.log";
    pub const FILE_CLEANUP_ONLY: [&str; 1] = ["persist.danpung.switch.autoenter"];
    pub const CP_DEMO: Setting = Setting {
        key: "cp_demo",
        property: "persist.danpung.cp.demo",
        default: "off",
    };
    const _: () = assert!(CP_DEMO.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_DIST_M: Setting = Setting {
        key: "ar_dist_m",
        property: "persist.danpung.ar.dist",
        default: "350",
    };
    const _: () = assert!(AR_DIST_M.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_SPEED: Setting = Setting {
        key: "ar_speed",
        property: "persist.danpung.ar.speed",
        default: "off",
    };
    const _: () = assert!(AR_SPEED.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_LOW_KMH: Setting = Setting {
        key: "ar_low_kmh",
        property: "persist.danpung.ar.low.kmh",
        default: "30",
    };
    const _: () = assert!(AR_LOW_KMH.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_LOW_M: Setting = Setting {
        key: "ar_low_m",
        property: "persist.danpung.ar.low.m",
        default: "300",
    };
    const _: () = assert!(AR_LOW_M.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_HIGH_KMH: Setting = Setting {
        key: "ar_high_kmh",
        property: "persist.danpung.ar.high.kmh",
        default: "80",
    };
    const _: () = assert!(AR_HIGH_KMH.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AR_HIGH_M: Setting = Setting {
        key: "ar_high_m",
        property: "persist.danpung.ar.high.m",
        default: "1000",
    };
    const _: () = assert!(AR_HIGH_M.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const DIST_ROUND: Setting = Setting {
        key: "dist_round",
        property: "persist.danpung.dist.round",
        default: "off",
    };
    const _: () = assert!(DIST_ROUND.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const LOG: Setting = Setting {
        key: "log",
        property: "persist.danpung.log",
        default: "off",
    };
    const _: () = assert!(LOG.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const SWITCH_AUTOPLAY: Setting = Setting {
        key: "switch_autoplay",
        property: "persist.danpung.switch.autoplay",
        default: "on",
    };
    const _: () = assert!(SWITCH_AUTOPLAY.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_SEAT_C: Setting = Setting {
        key: "aa_seat_c",
        property: "persist.danpung.aa.seat_c",
        default: "18",
    };
    const _: () = assert!(AA_SEAT_C.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_DPI: Setting = Setting {
        key: "aa_dpi",
        property: "persist.danpung.aa.dpi",
        default: "216",
    };
    const _: () = assert!(AA_DPI.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_BUFFER: Setting = Setting {
        key: "aa_buffer",
        property: "persist.danpung.aa.buffer",
        default: "normal",
    };
    const _: () = assert!(AA_BUFFER.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_STOCK_LANES: Setting = Setting {
        key: "aa_stock_lanes",
        property: "persist.danpung.aa.lanes",
        default: "off",
    };
    const _: () = assert!(AA_STOCK_LANES.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_ROUNDABOUT: Setting = Setting {
        key: "aa_roundabout",
        property: "persist.danpung.aa.circle",
        default: "auto",
    };
    const _: () = assert!(AA_ROUNDABOUT.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const WARN_GUARD: Setting = Setting {
        key: "warn_guard",
        property: "persist.danpung.warn.guard",
        default: "on",
    };
    const _: () = assert!(WARN_GUARD.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const ARRIVAL_HOLD: Setting = Setting {
        key: "arrival_hold",
        property: "persist.danpung.arrival",
        default: "off",
    };
    const _: () = assert!(ARRIVAL_HOLD.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const TUNNEL_GUIDE: Setting = Setting {
        key: "tunnel_guide",
        property: "persist.danpung.tunnel",
        default: "off",
    };
    const _: () = assert!(TUNNEL_GUIDE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const BOOT_CONFIRM: Setting = Setting {
        key: "boot_confirm",
        property: "persist.danpung.boot.confirm",
        default: "off",
    };
    const _: () = assert!(BOOT_CONFIRM.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_APPEARANCE: Setting = Setting {
        key: "cp_appearance",
        property: "persist.danpung.cp.appearance",
        default: "auto",
    };
    const _: () = assert!(CP_APPEARANCE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const MEDIA_AUTO_POPUP: Setting = Setting {
        key: "media_auto_popup",
        property: "persist.danpung.media.autopopup",
        default: "off",
    };
    const _: () = assert!(MEDIA_AUTO_POPUP.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const KNOB_FOCUS: Setting = Setting {
        key: "knob_focus",
        property: "persist.danpung.knob.focus",
        default: "off",
    };
    const _: () = assert!(KNOB_FOCUS.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_SCALE: Setting = Setting {
        key: "cp_scale",
        property: "persist.danpung.cp.scale",
        default: "100",
    };
    const _: () = assert!(CP_SCALE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_DOCK: Setting = Setting {
        key: "cp_dock",
        property: "persist.danpung.cp.dock",
        default: "auto",
    };
    const _: () = assert!(CP_DOCK.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_FPS: Setting = Setting {
        key: "cp_fps",
        property: "persist.danpung.cp.fps",
        default: "60",
    };
    const _: () = assert!(CP_FPS.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_NAV_DB: Setting = Setting {
        key: "cp_nav_db",
        property: "persist.danpung.cp.nav.db",
        default: "0",
    };
    const _: () = assert!(CP_NAV_DB.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const MUSIC_RESUME: Setting = Setting {
        key: "music_resume",
        property: "persist.danpung.music.resume",
        default: "off",
    };
    const _: () = assert!(MUSIC_RESUME.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const NAV_FOCUS: Setting = Setting {
        key: "nav_focus",
        property: "persist.danpung.nav.focus",
        default: "off",
    };
    const _: () = assert!(NAV_FOCUS.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_SPLIT_CC: Setting = Setting {
        key: "aa_split_cc",
        property: "persist.danpung.aa.split",
        default: "off",
    };
    const _: () = assert!(AA_SPLIT_CC.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_SPLIT_DPI: Setting = Setting {
        key: "aa_split_dpi",
        property: "persist.danpung.split.dpi",
        default: "auto",
    };
    const _: () = assert!(AA_SPLIT_DPI.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const PROJECTION_CLIMATE: Setting = Setting {
        key: "projection_climate",
        property: "persist.danpung.proj.climate",
        default: "on",
    };
    const _: () = assert!(PROJECTION_CLIMATE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_VERSION: Setting = Setting {
        key: "aa_version",
        property: "persist.danpung.aa.version",
        default: "6.1",
    };
    const _: () = assert!(AA_VERSION.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const AA_CLIMATE: Setting = Setting {
        key: "aa_climate",
        property: "persist.danpung.aa.climate",
        default: "on",
    };
    const _: () = assert!(AA_CLIMATE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_CLIMATE: Setting = Setting {
        key: "cp_climate",
        property: "persist.danpung.cp.climate",
        default: "on",
    };
    const _: () = assert!(CP_CLIMATE.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_THEME: Setting = Setting {
        key: "cp_theme",
        property: "persist.danpung.cp.theme",
        default: "on",
    };
    const _: () = assert!(CP_THEME.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_KEEPBT: Setting = Setting {
        key: "cp_keepbt",
        property: "persist.danpung.cp.keepbt",
        default: "off",
    };
    const _: () = assert!(CP_KEEPBT.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const CP_STABILITY: Setting = Setting {
        key: "cp_stability",
        property: "persist.danpung.cp.stab",
        default: "on",
    };
    const _: () = assert!(CP_STABILITY.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);
    pub const PUBLIC: [Setting; 31] = [
        CP_DEMO,
        AR_DIST_M,
        AR_SPEED,
        AR_LOW_KMH,
        AR_LOW_M,
        AR_HIGH_KMH,
        AR_HIGH_M,
        DIST_ROUND,
        LOG,
        SWITCH_AUTOPLAY,
        AA_SEAT_C,
        AA_DPI,
        AA_BUFFER,
        AA_STOCK_LANES,
        AA_ROUNDABOUT,
        WARN_GUARD,
        ARRIVAL_HOLD,
        TUNNEL_GUIDE,
        BOOT_CONFIRM,
        CP_APPEARANCE,
        MEDIA_AUTO_POPUP,
        KNOB_FOCUS,
        CP_SCALE,
        CP_DOCK,
        CP_FPS,
        CP_NAV_DB,
        MUSIC_RESUME,
        NAV_FOCUS,
        AA_SPLIT_CC,
        AA_SPLIT_DPI,
        PROJECTION_CLIMATE,
    ];
    pub const INTERNAL: [Setting; 6] = [
        AA_VERSION,
        AA_CLIMATE,
        CP_CLIMATE,
        CP_THEME,
        CP_KEEPBT,
        CP_STABILITY,
    ];

    pub mod retired {
        pub const BY_KEY: [(&str, &str); 24] = [
            ("cc_season", CC_SEASON),
            ("cc_smart", CC_SMART),
            ("detail_log", DETAIL_LOG),
            ("lane_source", LANE_SOURCE),
            ("lane_highlight", LANE_HIGHLIGHT),
            ("lane_mode", LANE_MODE),
            ("lane_distance", LANE_DISTANCE),
            ("lane_gauge", LANE_GAUGE),
            ("lane_dim", LANE_DIM),
            ("lane_gate_m", LANE_GATE_M),
            ("turn_split", TURN_SPLIT),
            ("owner_r4bridge", OWNER_R4BRIDGE),
            ("tbt_standard", TBT_STANDARD),
            ("cp_rear_defrost", CP_REAR_DEFROST),
            ("cp_lanes", CP_LANES),
            ("delete_aa", DELETE_AA),
            ("bt_relisten", BT_RELISTEN),
            ("switch_keep", SWITCH_KEEP),
            ("switch_autoenter", SWITCH_AUTOENTER),
            ("cp_nav_audio", CP_NAV_AUDIO),
            ("cp_vehicle", CP_VEHICLE),
            ("always_lanes", ALWAYS_LANES),
            ("tunnel_max_s", TUNNEL_MAX_S),
            ("tunnel_exit_s", TUNNEL_EXIT_S),
        ];
        pub const CC_SEASON: &str = "persist.danpung.cc.season";
        pub const CC_SMART: &str = "persist.danpung.cc.smart";
        pub const DETAIL_LOG: &str = "persist.danpung.detail.log";
        pub const LANE_SOURCE: &str = "persist.danpung.lane.src";
        pub const LANE_HIGHLIGHT: &str = "persist.danpung.lane.hl";
        pub const LANE_MODE: &str = "persist.danpung.lane.mode";
        pub const LANE_DISTANCE: &str = "persist.danpung.lane.dist";
        pub const LANE_GAUGE: &str = "persist.danpung.lane.gauge";
        pub const LANE_DIM: &str = "persist.danpung.lane.dim";
        pub const LANE_GATE_M: &str = "persist.danpung.lane.gate";
        pub const TURN_SPLIT: &str = "persist.danpung.turn.split";
        pub const OWNER_R4BRIDGE: &str = "persist.danpung.owner.r4bridge";
        pub const TBT_STANDARD: &str = "persist.danpung.tbt.standard";
        pub const CP_REAR_DEFROST: &str = "persist.danpung.cp.reardefrost";
        pub const CP_LANES: &str = "persist.danpung.cp.lanes";
        pub const DELETE_AA: &str = "persist.danpung.delete.aa";
        pub const BT_RELISTEN: &str = "persist.danpung.bt.relisten";
        pub const SWITCH_KEEP: &str = "persist.danpung.switch.keep";
        pub const SWITCH_AUTOENTER: &str = "persist.danpung.switch.autoenter";
        pub const CP_NAV_AUDIO: &str = "persist.danpung.cp.navaudio";
        pub const CP_VEHICLE: &str = "persist.danpung.cp.vehicle";
        pub const ALWAYS_LANES: &str = "persist.danpung.lanes.always";
        pub const TUNNEL_MAX_S: &str = "persist.danpung.tunnel.max";
        pub const TUNNEL_EXIT_S: &str = "persist.danpung.tunnel.exit";
        pub const ALL: [&str; 24] = [
            CC_SEASON,
            CC_SMART,
            DETAIL_LOG,
            LANE_SOURCE,
            LANE_HIGHLIGHT,
            LANE_MODE,
            LANE_DISTANCE,
            LANE_GAUGE,
            LANE_DIM,
            LANE_GATE_M,
            TURN_SPLIT,
            OWNER_R4BRIDGE,
            TBT_STANDARD,
            CP_REAR_DEFROST,
            CP_LANES,
            DELETE_AA,
            BT_RELISTEN,
            SWITCH_KEEP,
            SWITCH_AUTOENTER,
            CP_NAV_AUDIO,
            CP_VEHICLE,
            ALWAYS_LANES,
            TUNNEL_MAX_S,
            TUNNEL_EXIT_S,
        ];
    }
}

pub mod settings_txn {
    pub const ENCODING: &str = "UTF-8";
    pub const RECORD_SEPARATOR: u8 = b'\n';
    pub const FIELD_SEPARATOR: u8 = b'=';
    pub const OPERATIONS: [&str; 2] = ["set", "defaults"];
    pub const REQUIRED: [&str; 9] = ["op", "old_conf", "touch_aa", "touch_cp", "touch_cc", "old_aa", "old_cpc", "old_theme", "old_cc"];
    pub const CONDITIONAL_OLD_CPCC: &str = "touch_cc=1";
    pub const REPEATED_PROPERTY: &str = "prop=<property>:<had_file:0|1>:<value>";
    pub const JOURNAL: &str = "settings.txn";
    pub const BACKUP: &str = "settings.txn.old";
    pub const STAGED: &str = "settings.txn.new";
    pub const COMMIT: &str = "rename(settings.txn.new,settings.conf)";
    pub const RECOVER_IF_STAGED: &str = "rollback";
    pub const RECOVER_IF_COMMITTED: &str = "rollforward";
}

pub mod dcc4 {
    pub const MAGIC: [u8; 4] = *b"DCC4";
    pub const REPLY_WORDS: usize = 26;
    pub const OP_COUNT: usize = 33;

    pub mod ops {
        pub const READ: u8 = 0;
        pub const TEMP_DOWN: u8 = 1;
        pub const TEMP_UP: u8 = 2;
        pub const FAN_DOWN: u8 = 3;
        pub const FAN_UP: u8 = 4;
        pub const DRIVER_HEAT_NEXT: u8 = 5;
        pub const PASSENGER_HEAT_NEXT: u8 = 6;
        pub const REAR_LEFT_HEAT_NEXT: u8 = 7;
        pub const REAR_RIGHT_HEAT_NEXT: u8 = 8;
        pub const PASS_TEMP_DOWN: u8 = 9;
        pub const PASS_TEMP_UP: u8 = 10;
        pub const AC_TOGGLE: u8 = 11;
        pub const AUTO_TOGGLE: u8 = 12;
        pub const FRONT_DEFROST_TOGGLE: u8 = 13;
        pub const RECIRCULATION_TOGGLE: u8 = 14;
        pub const VENT_NEXT: u8 = 15;
        pub const SYNC_TOGGLE: u8 = 16;
        pub const DRIVER_ONLY_TOGGLE: u8 = 17;
        pub const REAR_DEFROST_TOGGLE: u8 = 18;
        pub const POWER_TOGGLE: u8 = 19;
        pub const SET_DRIVER_TEMP: u8 = 20;
        pub const SET_PASS_TEMP: u8 = 21;
        pub const SET_FAN: u8 = 22;
        pub const SET_DRIVER_HEAT: u8 = 23;
        pub const SET_PASS_HEAT: u8 = 24;
        pub const SET_REAR_LEFT_HEAT: u8 = 25;
        pub const SET_REAR_RIGHT_HEAT: u8 = 26;
        pub const SET_VENT_MODE: u8 = 27;
        pub const SET_DRIVER_VENT: u8 = 28;
        pub const SET_PASS_VENT: u8 = 29;
        pub const SET_REAR_LEFT_VENT: u8 = 30;
        pub const SET_REAR_RIGHT_VENT: u8 = 31;
        pub const SET_STEER_HEAT: u8 = 32;
    }
}

pub mod climate_wire {
    pub const BUILD_HASH: u64 = 0x4d2bb3b452011e03;
    pub const VERSION: u32 = 2;
    pub const BYTE_ORDER: &str = "little";
    pub const HEADER_BYTES: usize = 8;
    pub const MAX_PAYLOAD_BYTES: usize = 2048;

    pub mod dcl1 {
        pub const HELLO: u8 = 0x01;
        pub const HELLO_OK: u8 = 0x02;
        pub const REQ: u8 = 0x10;
        pub const REP: u8 = 0x11;
        pub const SUB: u8 = 0x20;
        pub const EVT: u8 = 0x21;
        pub const PING: u8 = 0x30;
        pub const PONG: u8 = 0x31;
        pub const BYE: u8 = 0x3f;
    }

    pub mod dcb1 {
        pub const HELLO: u8 = 0x01;
        pub const CALL: u8 = 0x40;
        pub const RET: u8 = 0x41;
        pub const LSN: u8 = 0x42;
    }
}

pub mod carplay {
    #[repr(u32)]
    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    pub enum Mode {
        S0 = 0,
        S1 = 1,
        S2 = 2,
    }

    pub const WIRED: Mode = Mode::S0;
    pub const WIRELESS_CLIMATE_OFF: Mode = Mode::S0;
    pub const WIRELESS_CLIMATE_ON_THEME_OFF: Mode = Mode::S1;
    pub const WIRELESS_CLIMATE_ON_THEME_ON: Mode = Mode::S2;

    /// 유선은 항상 WIRED, 무선은 공조·테마의 실제 가용 상태로 고른다.
    pub const fn mode(wireless: bool, cp_climate: bool, cp_theme: bool) -> Mode {
        match (wireless, cp_climate, cp_theme) {
            (false, _, _) => WIRED,
            (true, false, _) => WIRELESS_CLIMATE_OFF,
            (true, true, false) => WIRELESS_CLIMATE_ON_THEME_OFF,
            (true, true, true) => WIRELESS_CLIMATE_ON_THEME_ON,
        }
    }

    pub mod models {
        use super::Mode;
        pub const NEEV_KR: [Mode; 3] = [Mode::S0, Mode::S1, Mode::S2];
        pub const AX1_KR: [Mode; 3] = [Mode::S0, Mode::S1, Mode::S2];
        pub const NX4_KR: [Mode; 3] = [Mode::S0, Mode::S1, Mode::S2];
        pub const CEEV_KR: [Mode; 3] = [Mode::S0, Mode::S1, Mode::S2];
        pub const CVEV_KR: [Mode; 3] = [Mode::S0, Mode::S1, Mode::S2];
    }

    pub mod display {
        pub mod ax1_kr {
            use super::super::super::settings::{self, Setting};
            pub const PIXELS: &str = "stock_displays0";
            pub const PHYSICAL: &str = "virtual_mm_grid";
            pub const PHYSICAL_MM_STEP: u32 = 5;
            pub const PHYSICAL_MM_SETTING_MIN: u32 = 100;
            pub const PHYSICAL_MM_SETTING_MAX: u32 = 400;
            pub const PHYSICAL_MM_REPORTED_MIN: u32 = 1;
            pub const PHYSICAL_MM_REPORTED_MAX: u32 = 2000;
            pub const SPLIT_SCREEN_BASIS: &str = "Height";
            pub const TOUCH_STOCK_FILE: &str = "lib/libCarPlayUtils.so";
            pub const TOUCH_STOCK_SHA256: &str = "8bbb98a853748654e802a473bce5e79fd9bd9d04f26270262c2c8edca6545787";
            pub const TOUCH_HID_DESCRIPTOR_OFFSET: u32 = 0x586ec;
            pub const TOUCH_LOGICAL_MIN: u32 = 0;
            pub const TOUCH_LOGICAL_MAX: u32 = 32767;
            pub const TOUCH_REPORT_BITS: u32 = 16;
            pub const TOUCH_INVERSE_TRANSFORM: bool = false;
            pub const MODE_CLIMATE_SETTING: Setting = settings::CP_CLIMATE;
            pub const MODE_THEME_SETTING: Setting = settings::CP_THEME;
            pub const PANEL_PIXELS: [u32; 2] = [1280, 720];
            pub const PANEL_DPI: u32 = 240;
            pub const GPM_SURFACE_PIXELS: [u32; 2] = [1200, 720];
        }
    }
}

pub mod d_modules {
    pub const D: &str = "D";
    pub const D_CORE: &str = "DCore";
    pub const D_CORECTL: &str = "DCorectl";
    pub const D_HEALTH: &str = "DHealth";
    pub const D_LOGD: &str = "DLogd";
    pub const D_CLIMATE: &str = "DClimate";
    pub const D_CARPLAY: &str = "DCarPlay";
    pub const D_LANES: &str = "DLanes";
    pub const D_AA: &str = "DAA";
    pub const COUNT: usize = 9;
    pub const TOGGLEABLE: [&str; 9] = [
        D,
        D_CORE,
        D_CORECTL,
        D_HEALTH,
        D_LOGD,
        D_CLIMATE,
        D_CARPLAY,
        D_LANES,
        D_AA,
    ];
    const _: () = assert!(TOGGLEABLE.len() == COUNT);
}
