// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 순정 /info의 표시 사전에 병합할 bplist를 만든다.
//! displays, displayPanels, hidDevices와 기존 initialVideoStreams는 원래 순서대로 각 사전을
//! 병합한다. 빈 사전은 해당 항목 보존, 배열 끝에 더해진 사전은 새 항목이다.
//! extendedFeatures는 기존 배열에 중복 없이 추가한다. 그 밖의 필드는 명시된 키만 설정한다.

use crate::policy::{DiagProfile, Dock, Mode, Policy, UI_SYNC, VIEW_AREAS};
use d_kitkat_rt::FallibleVec;
use dcp_bplist::{decode, encode, CodecErr, Decoded, Value};
use dcp_geometry::{Millimeters, Pixels};

const CENTER: &str = "Center_Display";
const CLUSTER: &str = "Cluster_Display";
type Fields<'a> = FallibleVec<(&'a str, Value<'a>)>;

/// Returns the main display UUID last published to the phone in `/info`.
/// Once an S2 `/info` publishes `"Center_Display"`, subsequent S2 -> S0 appearance release
/// commands in that session must keep targeting `"Center_Display"` even when stock UUID differs.
pub fn effective_main_uuid(published_mode: Mode, stock_uuid: &str) -> &str {
    if published_mode == Mode::S2 {
        CENTER
    } else {
        stock_uuid
    }
}

fn array<'a, 'b>(v: Option<&'b Decoded<'a>>) -> Result<&'b [Decoded<'a>], CodecErr> {
    match v {
        Some(Decoded::Array(items)) => Ok(items),
        None => Ok(&[]),
        _ => Err(CodecErr::Unsupported),
    }
}

fn integer(v: Option<&Decoded<'_>>) -> Result<u64, CodecErr> {
    match v {
        Some(Decoded::Unsigned(n)) => Ok(*n),
        None => Ok(0),
        _ => Err(CodecErr::Unsupported),
    }
}

fn dimension(d: &Decoded<'_>, name: &str) -> Result<i32, CodecErr> {
    i32::try_from(integer(d.get(name))?).map_err(|_| CodecErr::Range)
}

/// A stock view can be smaller than the video buffer. Safe-area coordinates
/// are local to that view. Never change the encoder size or HID coordinate space here.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Rect {
    x: i32,
    y: i32,
    w: i32,
    h: i32,
}

impl Rect {
    #[inline(never)]
    fn within(self, field: Option<&Decoded<'_>>) -> Option<Self> {
        let d = field?;
        let x = dimension(d, "originXPixels").ok()?;
        let y = dimension(d, "originYPixels").ok()?;
        let w = dimension(d, "widthPixels").ok()?;
        let h = dimension(d, "heightPixels").ok()?;
        (w > 0 && h > 0 && x.checked_add(w)? <= self.w && y.checked_add(h)? <= self.h)
            .then_some(Self { x, y, w, h })
    }

    fn local(self) -> Self {
        Self { x: 0, y: 0, ..self }
    }

    #[inline(never)]
    fn safe_fields(self, outside: bool) -> [(&'static str, Value<'static>); 5] {
        [
            ("widthPixels", Value::Unsigned(self.w as u64)),
            ("heightPixels", Value::Unsigned(self.h as u64)),
            ("originXPixels", Value::Unsigned(self.x as u64)),
            ("originYPixels", Value::Unsigned(self.y as u64)),
            ("drawUIOutsideSafeArea", Value::Bool(outside)),
        ]
    }

    #[inline(never)]
    fn view_fields<'a>(self, edge: Option<u64>, safe: &'a [(&'a str, Value<'a>)]) -> [(&'a str, Value<'a>); 8] {
        [
            ("widthPixels", Value::Unsigned(self.w as u64)),
            ("heightPixels", Value::Unsigned(self.h as u64)),
            ("originXPixels", Value::Unsigned(self.x as u64)),
            ("originYPixels", Value::Unsigned(self.y as u64)),
            ("viewAreaStatusBarEdge", Value::Unsigned(edge.unwrap_or(1))),
            ("viewAreaTransitionControl", Value::Bool(false)),
            ("viewAreaSupportsFocusTransfer", Value::Bool(false)),
            ("safeArea", Value::Dict(safe)),
        ]
    }
}

struct View {
    rect: Rect,
    safe: Rect,
    allow_outside: bool,
    keep_list: bool,
}

impl View {
    #[inline(never)]
    fn stock(main: &Decoded<'_>, pixels: Pixels, maximum: Pixels) -> Self {
        let canvas = Rect { x: 0, y: 0, w: pixels.width, h: pixels.height };
        let wide = maximum.width == 1920 && maximum.height == 720;
        let current = main.get("viewArea").filter(|_| wide && pixels.height == 720);
        let active = canvas.within(current);
        let rect = active.unwrap_or(canvas);
        let local = rect.local();
        let insets = current.filter(|_| active.is_some()).and_then(|d| d.get("safeArea"));
        let safe = local.within(insets).unwrap_or(local);
        let allow_outside = !matches!(insets.and_then(|d| d.get("drawUIOutsideSafeArea")), Some(Decoded::Bool(false)));
        // Preserve stock indexes, safe insets and the ability to change view.
        // A forced dock must never replace an OEM split list with a single full view.
        let keep_list = wide && array(main.get("viewAreas")).is_ok_and(|entries| {
            match entries {
                [] => false,
                [only] => canvas.within(Some(only)).is_some_and(|item| item != canvas),
                _ => entries.iter().all(|entry| canvas.within(Some(entry)).is_some()),
            }
        });
        Self { rect, safe, allow_outside, keep_list }
    }
}

fn scalar_text_is(v: Option<&Decoded<'_>>, expected: &str) -> bool {
    match v {
        Some(Decoded::Ascii(s)) => *s == expected,
        Some(Decoded::Utf16(bytes)) => {
            expected.len().checked_mul(2) == Some(bytes.len())
                && bytes
                    .as_chunks::<2>()
                    .0
                    .iter()
                    .zip(expected.bytes())
                    .all(|(pair, b)| *pair == [0, b])
        }
        _ => false,
    }
}

fn uuid_bytes(v: Option<&Decoded<'_>>) -> Result<FallibleVec<u8>, CodecErr> {
    let mut result = FallibleVec::try_new()?;
    match v {
        Some(Decoded::Utf16(bytes)) => {
            for pair in bytes.as_chunks::<2>().0 {
                match pair {
                    [0, b] if b.is_ascii() => result.try_push(*b)?,
                    _ => return Err(CodecErr::NonAscii),
                }
            }
        }
        _ => return Err(CodecErr::Unsupported),
    }
    if result.is_empty() || result.contains(&0) {
        return Err(CodecErr::Encoding);
    }
    Ok(result)
}

fn as_str(bytes: &[u8]) -> Result<&str, CodecErr> {
    core::str::from_utf8(bytes).map_err(|_| CodecErr::Encoding)
}

fn put_dimension(fields: &mut Fields<'_>, name: &'static str, n: i32) -> Result<(), CodecErr> {
    if n > 0 {
        fields.try_push((name, Value::Unsigned(n as u64)))?;
    }
    Ok(())
}

#[inline(never)]
fn stock_dimensions(main: &Decoded<'_>) -> Result<(Pixels, Millimeters), CodecErr> {
    let pixels = Pixels {
        width: dimension(main, "widthPixels")?,
        height: dimension(main, "heightPixels")?,
    };
    if pixels.width <= 0 || pixels.height <= 0 {
        return Err(CodecErr::Range);
    }
    let stock_mm = Millimeters {
        width: dimension(main, "widthPhysical")?,
        height: dimension(main, "heightPhysical")?,
    };
    Ok((pixels, stock_mm))
}

#[inline(never)]
fn append_geometry<'a>(
    main_fields: &mut Fields<'a>,
    main: &Decoded<'_>,
    virtual_mm: Option<Millimeters>,
    areas: Option<&'a [Value<'a>]>,
    light: bool,
    fps: u8,
) -> Result<(), CodecErr> {
    if let Some(size) = virtual_mm {
        put_dimension(main_fields, "widthPhysical", size.width)?;
        put_dimension(main_fields, "heightPhysical", size.height)?;
    }
    if let Some(views) = areas {
        main_fields.try_push(("viewAreas", Value::Array(views)))?;
        main_fields.try_push((
            "features",
            Value::Unsigned(integer(main.get("features"))? | 2),
        ))?;
        if main.get("initialViewArea").is_none() {
            main_fields.try_push(("initialViewArea", Value::Unsigned(0)))?;
        }
        if main.get("adjacentViewAreas").is_none() {
            main_fields.try_push(("adjacentViewAreas", Value::Array(&[])))?;
        }
    }
    if areas.is_some() || (virtual_mm.is_some() && (light || main.get("cornerMasks").is_none())) {
        main_fields.try_push(("cornerMasks", Value::Bool(false)))?;
    }
    if fps == 30 {
        main_fields.try_push(("maxFPS", Value::Unsigned(30)))?;
    }
    Ok(())
}

fn appearance(
    fields: &mut Fields<'_>,
    stock: Option<&Decoded<'_>>,
    night: Option<u8>,
    ui_setting: u8,
    map_setting: u8,
) -> Result<(), CodecErr> {
    // 사용자 정책과 독립인 최종 폰 설정(LIVI User 기본값)을 UI·지도에 각각 적용한다. 같은 유효 밝기를 쓴다.
    for (name, setting, wire) in [
        ("uiAppearanceMode", "uiAppearanceSetting", ui_setting),
        ("mapAppearanceMode", "mapAppearanceSetting", map_setting),
    ] {
        if let Some(n) = night {
            fields.try_push((name, Value::Unsigned(u64::from(n))))?;
        } else if stock.and_then(|s| s.get(name)).is_none() {
            fields.try_push((name, Value::Unsigned(1)))?;
        }
        fields.try_push((setting, Value::Unsigned(u64::from(wire))))?;
    }
    Ok(())
}

/// S0이면 입력 판독 없이 None. VSPI는 별도 Catalog::write_filtered 결과를 사용한다.
/// 순정 uuid가 비ASCII이거나 표시 사전 형식이 맞지 않으면 오류로 승인 보류한다.
pub fn overlay(
    mode: Mode,
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    approved: u8,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    overlay_with_appearance(mode, policy, stock_info, maximum, approved, None)
}

pub fn overlay_with_appearance(
    mode: Mode,
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    approved: u8,
    published: Option<(i8, u8)>,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    overlay_with_profile(mode, policy, stock_info, maximum, approved, published, policy.diag_profile())
}

/// 세션 입구에서 고정한 프로필로 센터 플러그인(D·DA)과 지도 설정(M0·M2)을 함께 정한다.
/// 센터 지도 티켓(target 1)에도 같은 프로필을 사용한다. 최신 정책은 밝기만 갱신할 수 있다.
pub fn overlay_with_profile(
    mode: Mode,
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    approved: u8,
    published: Option<(i8, u8)>,
    profile: DiagProfile,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    if mode == Mode::S0 {
        return Ok(None);
    }
    let doc = decode(stock_info)?;
    let displays = array(doc.get("displays"))?;
    let main = displays.first().ok_or(CodecErr::Unsupported)?;
    // Borrow the common ASCII UUID. Only UTF-16 input needs scratch space.
    let converted;
    let old_id = match main.get("uuid") {
        Some(Decoded::Ascii(s)) if !s.is_empty() && !s.as_bytes().contains(&0) => *s,
        Some(Decoded::Ascii(_)) => return Err(CodecErr::Encoding),
        other => {
            converted = uuid_bytes(other)?;
            as_str(&converted)?
        }
    };
    let themed = mode == Mode::S2;
    let main_id = if themed { CENTER } else { old_id };
    let (pixels, stock_mm) = stock_dimensions(main)?;
    let virtual_mm = policy
        .display_physical(mode, false, pixels, maximum, stock_mm)
        .map_err(|_| CodecErr::Range)?;
    let mm = virtual_mm.unwrap_or(stock_mm);
    let default_night = match (policy.appearance_policy(), policy.car_night) {
        (1, _) | (0, 0) => Some(0),
        (2, _) | (0, 1) => Some(1),
        _ => None,
    };
    let default_wire_setting = policy.default_wire_setting();
    let (night, wire_setting) = published.map_or(
        (default_night, default_wire_setting),
        |(night, setting)| (u8::try_from(night).ok().filter(|n| *n <= 1).or(default_night), setting),
    );
    let center = profile == DiagProfile::CenterAppearance;
    let request = if center { policy.center_request() } else { None };
    let (night, wire_setting) = request.map_or((night, wire_setting), |(n, s)| (Some(n), s));
    let center_map = if themed { profile.center_map_setting().unwrap_or(wire_setting) } else { wire_setting };
    let view = View::stock(main, pixels, maximum);
    // 화면 영역 기능을 협상한 세션에서만 독을 지정한다. 순정 분할 목록은 유지한다.
    let inject_edge = policy
        .themed_view_area_edge(mode)
        .filter(|_| approved & VIEW_AREAS != 0 && !view.keep_list)
        // 순정 단수 viewArea는 현재 영역이다. 다중 영역 협상에 필요한 viewAreas를 대체하지 않는다.
        .filter(|_| policy.session_dock(mode) != Dock::Auto || main.get("viewAreas").is_none() || view.rect.w < pixels.width);
    let safe = view.safe.safe_fields(view.allow_outside);
    let full = view.rect.view_fields(inject_edge, &safe);
    let areas = [Value::Dict(&full)];
    let mut main_fields = Fields::try_with_capacity(16)?;
    let standard_appearance = !matches!(profile, DiagProfile::SignalOnly | DiagProfile::CenterAppearance);
    if themed && center {
        // Declare automatic appearance once in /info. Keep an existing OEM UI
        // pair intact. The requested polarity travels in root nightMode only.
        if main.get("uiAppearanceMode").is_none() && main.get("uiAppearanceSetting").is_none() {
            main_fields.try_push(("uiAppearanceMode", Value::Unsigned(0)))?;
            main_fields.try_push(("uiAppearanceSetting", Value::Unsigned(0)))?;
        }
        main_fields.try_push(("mapAppearanceMode", Value::Unsigned(0)))?;
        main_fields.try_push(("mapAppearanceSetting", Value::Unsigned(0)))?;
    } else if standard_appearance || request.is_some() {
        appearance(&mut main_fields, Some(main), night, wire_setting, center_map)?;
    }
    main_fields.try_push(("type", Value::Unsigned(110)))?;
    if themed {
        main_fields.try_push(("uuid", Value::Ascii(CENTER)))?;
    }
    append_geometry(&mut main_fields, main, virtual_mm, inject_edge.map(|_| areas.as_slice()), false, policy.max_fps())?;

    let mut cluster_index = None;
    if themed {
        for (index, item) in displays.iter().enumerate().skip(1) {
            if integer(item.get("type"))? == 111 {
                if cluster_index.is_some()
                    || !scalar_text_is(item.get("uuid"), CLUSTER)
                    || old_id != CENTER
                {
                    return Err(CodecErr::Unsupported);
                }
                cluster_index = Some(index);
            }
        }
    }
    // A wide head unit can reconnect with a real 1280x720 encoder. Advertising a
    // second, wider canvas then gives the phone two different horizontal extents.
    // Do not mistake a sub-rectangle of a 1920 stream or an AX1 for this case.
    // Keep the virtual panel independent of the user's center UI scale.
    let narrow = cluster_index.is_none()
        && (maximum.width, maximum.height) == (1920, 720)
        && (pixels.width, pixels.height) == (1280, 720)
        && !policy.is_ax1(maximum);
    let (cluster_px, cluster_mm) = if narrow { (1280, 195) } else { (1920, 292) };
    let mut cluster_fields = Fields::try_with_capacity(if themed { 16 } else { 0 })?;
    if themed {
        if cluster_index.is_none() {
            for (key, value) in [
                ("uuid", Value::Ascii(CLUSTER)),
                ("type", Value::Unsigned(111)),
                ("maxFPS", Value::Unsigned(30)),
                ("widthPixels", Value::Unsigned(cluster_px)),
                ("heightPixels", Value::Unsigned(720)),
                ("widthPhysical", Value::Unsigned(cluster_mm)),
                ("heightPhysical", Value::Unsigned(110)),
                ("features", Value::Unsigned(10)),
                ("primaryInputDevice", Value::Unsigned(3)),
                ("cornerMasks", Value::Bool(false)),
                ("adjacentViewAreas", Value::Array(&[])),
            ] {
                cluster_fields.try_push((key, value))?;
            }
        }
        if center && cluster_index.is_none() {
            // Match the original S2 cluster declaration. This is an initial
            // display capability, independent of center appearance commands.
            // Never replace fields on a cluster supplied by the receiver.
            appearance(&mut cluster_fields, None, night, 0, 0)?;
        } else if standard_appearance {
            appearance(
                &mut cluster_fields,
                cluster_index.and_then(|i| displays.get(i)),
                night,
                wire_setting,
                wire_setting,
            )?;
        }
    }
    let mut display_patches = FallibleVec::try_with_capacity(
        displays.len().saturating_add(usize::from(themed && cluster_index.is_none())),
    )?;
    display_patches.try_push(Value::Dict(&main_fields))?;
    for index in 1..displays.len() {
        display_patches.try_push(Value::Dict(if Some(index) == cluster_index {
            &cluster_fields
        } else {
            &[]
        }))?;
    }
    if themed && cluster_index.is_none() {
        display_patches.try_push(Value::Dict(&cluster_fields))?;
    }

    let existing_panels = array(doc.get("displayPanels"))?;
    let main_panel = existing_panels.first();
    let streams = array(main_panel.and_then(|p| p.get("initialVideoStreams")))?;
    let new_stream = [
        ("uuid", Value::Ascii(main_id)),
        ("originXPixels", Value::Unsigned(0)),
        ("originYPixels", Value::Unsigned(0)),
        ("zIndex", Value::Unsigned(0)),
    ];
    let rename_stream = [("uuid", Value::Ascii(main_id))];
    let mut stream_patches = FallibleVec::try_new()?;
    if streams.is_empty() {
        stream_patches.try_push(Value::Dict(&new_stream))?;
    } else if themed && old_id != main_id {
        for stream in streams {
            stream_patches.try_push(Value::Dict(
                if scalar_text_is(stream.get("uuid"), old_id) {
                    &rename_stream
                } else {
                    &[]
                },
            ))?;
        }
    }
    // 센터는 순정 displayPlugins를 그대로 둔다. 테마용 플러그인은 클러스터에만 선언한다.
    let mut panel_uid;
    let mut panel_fields = Fields::try_with_capacity(7)?;
    if themed {
        panel_fields.try_push(("uid", Value::Ascii(main_id)))?;
    } else if main_panel.and_then(|p| p.get("uid")).is_none() {
        panel_uid = FallibleVec::try_with_capacity(main_id.len().checked_add(6).ok_or(CodecErr::Size)?)?;
        panel_uid.try_extend_from_slice(main_id.as_bytes())?;
        panel_uid.try_extend_from_slice(b"-panel")?;
        panel_fields.try_push(("uid", Value::Ascii(as_str(&panel_uid)?)))?;
    }
    put_dimension(&mut panel_fields, "widthPixels", pixels.width)?;
    put_dimension(&mut panel_fields, "heightPixels", pixels.height)?;
    put_dimension(&mut panel_fields, "widthPhysical", mm.width)?;
    put_dimension(&mut panel_fields, "heightPhysical", mm.height)?;
    if main_panel.and_then(|p| p.get("properties")).is_none() {
        panel_fields.try_push(("properties", Value::Array(&[])))?;
    }
    if !stream_patches.is_empty() {
        panel_fields.try_push(("initialVideoStreams", Value::Array(&stream_patches)))?;
    }
    let cluster_stream = [
        ("uuid", Value::Ascii(CLUSTER)),
        ("originXPixels", Value::Unsigned(0)),
        ("originYPixels", Value::Unsigned(0)),
        ("zIndex", Value::Unsigned(0)),
    ];
    let cluster_streams = [Value::Dict(&cluster_stream)];
    let instruments = [Value::Ascii("showsInstruments")];
    let video = [Value::Ascii(CLUSTER)];
    let plugin = [
        ("uid", Value::Ascii(CLUSTER)),
        ("videoStreams", Value::Array(&video)),
    ];
    let plugins = [Value::Dict(&plugin)];
    let cluster_panel = [
        ("uid", Value::Ascii(CLUSTER)),
        ("widthPixels", Value::Unsigned(cluster_px)),
        ("heightPixels", Value::Unsigned(720)),
        ("widthPhysical", Value::Unsigned(cluster_mm)),
        ("heightPhysical", Value::Unsigned(110)),
        ("initialVideoStreams", Value::Array(&cluster_streams)),
        ("properties", Value::Array(&instruments)),
        ("displayPlugins", Value::Array(&plugins)),
    ];
    let mut panels = FallibleVec::try_with_capacity(
        existing_panels.len().max(1).saturating_add(usize::from(themed)),
    )?;
    panels.try_push(Value::Dict(&panel_fields))?;
    let mut cluster_panel_present = false;
    for panel in existing_panels.iter().skip(1) {
        cluster_panel_present |= scalar_text_is(panel.get("uid"), CLUSTER);
        panels.try_push(Value::Dict(&[]))?;
    }
    // S1(무자산 VSP)은 순정 displayPanels만 둔다. 가상 클러스터 패널은 테마 애셋을 가진 S2 전용이다.
    if themed && !cluster_panel_present {
        panels.try_push(Value::Dict(&cluster_panel))?;
    }

    let hid_rename = [("displayUUID", Value::Ascii(CENTER))];
    let mut hid = FallibleVec::try_new()?;
    let mut hid_changed = false;
    if themed && old_id != CENTER {
        for device in array(doc.get("hidDevices"))? {
            let change = scalar_text_is(device.get("displayUUID"), old_id);
            hid_changed |= change;
            hid.try_push(Value::Dict(if change { &hid_rename } else { &[] }))?;
        }
    }
    let ext = [Value::Ascii("enhancedRequestCarUI")];
    let mut root = Fields::try_with_capacity(8)?;
    root.try_push(("displays", Value::Array(&display_patches)))?;
    root.try_push(("displayPanels", Value::Array(&panels)))?;
    if let Some(n) = night {
        root.try_push(("nightMode", Value::Bool(n != 0)))?;
    }
    root.try_push(("sourceVersion", Value::Ascii("950.7.1")))?;
    root.try_push((
        "features",
        Value::Unsigned(integer(doc.get("features"))? | (0x615653aee2 & !0x4104040280)),
    ))?;
    if !array(doc.get("extendedFeatures"))?
        .iter()
        .any(|v| scalar_text_is(Some(v), "enhancedRequestCarUI"))
    {
        root.try_push(("extendedFeatures", Value::Array(&ext)))?;
    }
    if themed {
        if approved & UI_SYNC != 0 && doc.get("uiSyncInfo").is_none() {
            root.try_push(("uiSyncInfo", Value::Dict(&[])))?;
        }
        if hid_changed {
            root.try_push(("hidDevices", Value::Array(&hid)))?;
        }
    }
    encode(&Value::Dict(&root)).map(Some)
}

/// 무선 S0(공조·테마 미승인) 세션에서 사용자 표시 설정(배율·독·30fps·주야간 외관)만 순정 `/info`에 경량 반영한다.
/// VSPI, Center/Cluster 식별, sourceVersion, extendedFeatures, uiSyncInfo, hidDevices는 건드리지 않는다.
pub fn overlay_lightweight_s0(
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    published_setting: Option<u8>,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    overlay_lightweight_s0_with_appearance(
        policy,
        stock_info,
        maximum,
        published_setting.map(|setting| (-1, setting)),
    )
}

pub fn overlay_lightweight_s0_with_appearance(
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    published: Option<(i8, u8)>,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    overlay_s0_features(policy, stock_info, maximum, published, VIEW_AREAS)
}

pub(crate) fn overlay_s0_features(
    policy: &Policy,
    stock_info: &[u8],
    maximum: Pixels,
    published: Option<(i8, u8)>,
    features: u8,
) -> Result<Option<FallibleVec<u8>>, CodecErr> {
    let effective_night = match policy.appearance_policy() {
        1 => Some(0u8),
        2 => Some(1u8),
        _ => published
            .and_then(|(n, _)| u8::try_from(n).ok().filter(|v| *v <= 1))
            .or_else(|| u8::try_from(policy.car_night).ok().filter(|v| *v <= 1)),
    };
    let request = (policy.mode == Mode::S0).then(|| policy.center_request()).flatten();
    let preserve_cluster = matches!(policy.diag_profile(), DiagProfile::SignalOnly | DiagProfile::CenterAppearance);
    let signal_only = preserve_cluster && request.is_none();
    if signal_only && !policy.has_custom_geometry() {
        // 화면 설정이 기본값이면 displays 배열에 손대지 않는다. 미확인 신호는 순정 값을 보존한다.
        return effective_night
            .map(|n| encode(&Value::Dict(&[("nightMode", Value::Bool(n != 0))])))
            .transpose();
    }
    if !policy.has_custom_display() {
        return Ok(None);
    }
    let doc = decode(stock_info)?;
    let displays = array(doc.get("displays"))?;
    let main = displays.first().ok_or(CodecErr::Unsupported)?;
    let (pixels, stock_mm) = stock_dimensions(main)?;
    let virtual_mm = if policy.scale_percent() != 100 {
        policy
            .display_physical(Mode::S0, true, pixels, maximum, stock_mm)
            .map_err(|_| CodecErr::Range)?
    } else {
        None
    };

    let view = View::stock(main, pixels, maximum);
    let has_oem_views = array(main.get("viewAreas")).is_ok_and(|v| !v.is_empty());
    let dock_edge = policy.lightweight_edge()
        .filter(|_| features & VIEW_AREAS != 0 && !view.keep_list)
        .filter(|_| policy.dock() != Dock::Auto || !has_oem_views);
    let wire_setting = if let Some((_, setting)) = request { setting } else {
        published.map_or_else(|| policy.default_wire_setting(), |(_, s)| s)
    };
    let safe = view.safe.safe_fields(view.allow_outside);
    let full = view.rect.view_fields(dock_edge, &safe);
    let areas = [Value::Dict(&full)];

    let mut main_fields = Fields::try_new()?;
    if let Some(night) = effective_night.filter(|_| !signal_only) {
        appearance(&mut main_fields, Some(main), Some(night), wire_setting, wire_setting)?;
    }
    append_geometry(&mut main_fields, main, virtual_mm, dock_edge.map(|_| areas.as_slice()), true, policy.max_fps())?;
    if main_fields.is_empty() {
        return Ok(None);
    }

    let mut extra_appear = Fields::try_new()?;
    if let Some(night) = effective_night.filter(|_| !preserve_cluster) {
        appearance(&mut extra_appear, None, Some(night), wire_setting, wire_setting)?;
    }
    let mut display_patches = FallibleVec::try_new()?;
    display_patches.try_push(Value::Dict(&main_fields))?;
    for item in displays.iter().skip(1) {
        let is_cluster = scalar_text_is(item.get("uuid"), CLUSTER)
            || integer(item.get("type")).ok() == Some(111);
        display_patches.try_push(Value::Dict(if is_cluster && !extra_appear.is_empty() {
            &extra_appear
        } else {
            &[]
        }))?;
    }

    let existing_panels = array(doc.get("displayPanels"))?;
    let mut panel_fields = Fields::try_new()?;
    let mut panels = FallibleVec::try_new()?;
    if let Some(size) = virtual_mm {
        if !existing_panels.is_empty() {
            put_dimension(&mut panel_fields, "widthPhysical", size.width)?;
            put_dimension(&mut panel_fields, "heightPhysical", size.height)?;
            panels.try_push(Value::Dict(&panel_fields))?;
            for _ in existing_panels.iter().skip(1) {
                panels.try_push(Value::Dict(&[]))?;
            }
        }
    }

    let mut root = Fields::try_new()?;
    root.try_push(("displays", Value::Array(&display_patches)))?;
    if !panels.is_empty() {
        root.try_push(("displayPanels", Value::Array(&panels)))?;
    }
    if let Some(night) = effective_night {
        root.try_push(("nightMode", Value::Bool(night != 0)))?;
    }
    encode(&Value::Dict(&root)).map(Some)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn config() -> Policy {
        Policy {
            mode: Mode::S2,
            appearance_setting: 1,
            car_night: -1,
            caps_mask: 0,
            screen_width_px: 1280,
            flags: 7,
            ax1_physical_mm_w: 219,
            ax1_physical_mm_h: 121,
            ui_sync_event: 0,
            phone_ui_pref: -1,
        }
    }

    fn stock(existing_area: bool, width: u64) -> Result<FallibleVec<u8>, CodecErr> {
        let area = [
            ("widthPixels", Value::Unsigned(1200)),
            ("originXPixels", Value::Unsigned(27)),
        ];
        let areas = [Value::Dict(&area)];
        let main_fields = [
            ("uuid", Value::Ascii("Stock-Main")),
            ("widthPixels", Value::Unsigned(width)),
            ("heightPixels", Value::Unsigned(720)),
            ("widthPhysical", Value::Unsigned(213)),
            ("heightPhysical", Value::Unsigned(119)),
            ("features", Value::Unsigned(8)),
            ("vendorMain", Value::Unsigned(999)),
            ("uiAppearanceMode", Value::Unsigned(7)),
            ("viewArea", Value::Dict(&area)),
            ("viewAreas", Value::Array(&areas)),
        ];
        let main = if existing_area {
            main_fields.as_slice()
        } else {
            main_fields.get(..9).ok_or(CodecErr::Size)?
        };
        let other = [
            ("uuid", Value::Ascii("Stock-Other")),
            ("vendorOther", Value::Unsigned(73)),
        ];
        let displays = [Value::Dict(main), Value::Dict(&other)];
        let hid_main = [
            ("displayUUID", Value::Ascii("Stock-Main")),
            ("vendorHid", Value::Bool(true)),
        ];
        let hid_other = [("displayUUID", Value::Ascii("Other"))];
        let hid = [Value::Dict(&hid_main), Value::Dict(&hid_other)];
        let extras = [Value::Ascii("existingFeature")];
        encode(&Value::Dict(&[
            ("displays", Value::Array(&displays)),
            ("hidDevices", Value::Array(&hid)),
            ("features", Value::Unsigned(1)),
            ("extendedFeatures", Value::Array(&extras)),
            ("appearanceDefault", Value::Bool(false)),
            ("vendorRoot", Value::Bool(true)),
        ]))
    }

    #[test]
    fn center_plugin_is_never_injected_and_s2_keeps_its_cluster() -> Result<(), CodecErr> {
        let source = stock(false, 1920)?;
        let px = Pixels { width: 1920, height: 720 };
        for code in 0..=6 {
            let mut p = config();
            p.appearance_setting = 1 | (code << crate::policy::DIAG_PROFILE_SHIFT);
            for (mode, mask) in [(Mode::S1, 5), (Mode::S2, 7), (Mode::S2, 15)] {
                let encoded = overlay(mode, &p, &source, px, mask)?.ok_or(CodecErr::Size)?;
                let patch = decode(&encoded)?;
                let panels = array(patch.get("displayPanels"))?;
                let main = panels.first().ok_or(CodecErr::Size)?;
                assert!(main.get("displayPlugins").is_none(), "profile={code} mask={mask}");
                if mode == Mode::S2 {
                    assert!(scalar_text_is(main.get("uid"), CENTER));
                    let stream = array(main.get("initialVideoStreams"))?.first().ok_or(CodecErr::Size)?;
                    let hid = array(patch.get("hidDevices"))?.first().ok_or(CodecErr::Size)?;
                    assert!(scalar_text_is(stream.get("uuid"), CENTER));
                    assert!(scalar_text_is(hid.get("displayUUID"), CENTER));
                    let panel = panels.get(1).ok_or(CodecErr::Size)?;
                    assert!(scalar_text_is(panel.get("uid"), CLUSTER));
                    let [plugin] = array(panel.get("displayPlugins"))? else { return Err(CodecErr::Size) };
                    let [stream] = array(plugin.get("videoStreams"))? else { return Err(CodecErr::Size) };
                    assert!(scalar_text_is(plugin.get("uid"), CLUSTER));
                    assert!(scalar_text_is(Some(stream), CLUSTER));
                }
            }
        }
        Ok(())
    }

    #[test]
    fn center_plugin_never_modifies_stock_declarations() -> Result<(), CodecErr> {
        let px = Pixels { width: 1920, height: 720 };
        let main = [
            ("uuid", Value::Ascii("OEM")),
            ("widthPixels", Value::Unsigned(1920)),
            ("heightPixels", Value::Unsigned(720)),
        ];
        let present = [Value::Dict(&[("uid", Value::Ascii(CENTER))])];
        let foreign = [Value::Dict(&[("uid", Value::Ascii("OEM-plugin"))])];
        for (plugins, stream_id) in [
            (Value::Array(&[]), "OEM"),
            (Value::Array(&present), "OEM"),
            (Value::Array(&foreign), "OEM"),
            (Value::Bool(false), "OEM"),
            (Value::Array(&[]), "unrelated"),
        ] {
            let stream = [("uuid", Value::Ascii(stream_id))];
            let streams = [Value::Dict(&stream)];
            let panel = [("displayPlugins", plugins), ("initialVideoStreams", Value::Array(&streams))];
            let source = encode(&Value::Dict(&[
                ("displays", Value::Array(&[Value::Dict(&main)])),
                ("displayPanels", Value::Array(&[Value::Dict(&panel)])),
            ]))?;
            let encoded = overlay(Mode::S2, &config(), &source, px, 15)?.ok_or(CodecErr::Size)?;
            let patch = decode(&encoded)?;
            let panel = array(patch.get("displayPanels"))?.first().ok_or(CodecErr::Size)?;
            assert!(panel.get("displayPlugins").is_none());
            if stream_id == "OEM" {
                let renamed = array(panel.get("initialVideoStreams"))?.first().ok_or(CodecErr::Size)?;
                assert!(scalar_text_is(renamed.get("uuid"), CENTER));
            }
        }
        Ok(())
    }

    #[test]
    fn automatic_s2_distinguishes_center_defaults_and_cluster_polarity() -> Result<(), CodecErr> {
        let px = Pixels { width: 1920, height: 720 };
        let stock_main = [
            ("uuid", Value::Ascii("Stock-Main")),
            ("widthPixels", Value::Unsigned(1920)),
            ("heightPixels", Value::Unsigned(720)),
        ];
        let displays = [Value::Dict(&stock_main)];
        let source = encode(&Value::Dict(&[("displays", Value::Array(&displays))]))?;
        for mode in [Mode::S0, Mode::S1, Mode::S2] {
            for (setting, car, expected) in [(0x50, 0, false), (0x50, 1, true), (0x51, 1, false), (0x52, 0, true),
                                            (0x60, 0, false), (0x60, 1, true)] {
                let mut p = config();
                p.mode = mode;
                p.flags = 0;
                p.appearance_setting = setting;
                p.car_night = car;
                let encoded = if mode == Mode::S0 {
                    assert!(p.lightweight_s0_active(true));
                    assert!(!p.lightweight_s0_active(false));
                    overlay_lightweight_s0(&p, &source, px, None)?
                } else {
                    overlay(mode, &p, &source, px, 15)?
                }.ok_or(CodecErr::Size)?;
                let patch = decode(&encoded)?;
                assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(b)) if *b == expected));
                if mode == Mode::S0 {
                    assert!(patch.get("displays").is_none());
                }
                if mode == Mode::S2 {
                    assert_eq!(array(patch.get("displays"))?.len(), 2);
                }
                for (i, display) in array(patch.get("displays"))?.iter().enumerate() {
                    for key in ["uiAppearanceMode", "uiAppearanceSetting", "mapAppearanceMode", "mapAppearanceSetting"] {
                        if mode == Mode::S2 && setting == 0x60 && i == 0 {
                            assert!(matches!(display.get(key), Some(Decoded::Unsigned(0))), "{key}");
                        } else if mode == Mode::S2 && setting == 0x60 && i == 1 {
                            assert!(scalar_text_is(display.get("uuid"), CLUSTER));
                            let wire = u64::from(key.ends_with("Mode") && expected);
                            assert!(matches!(display.get(key), Some(Decoded::Unsigned(n)) if *n == wire), "{key}");
                        } else {
                            assert!(display.get(key).is_none(), "mode={mode:?} key={key}");
                        }
                    }
                }
            }
        }
        Ok(())
    }

    #[test]
    fn center_request_uses_root_night_with_s2_defaults_and_keeps_s0_s1_initial_fields() -> Result<(), CodecErr> {
        let px = Pixels { width: 1920, height: 720 };
        let source = stock(true, 1920)?;
        for mode in [Mode::S0, Mode::S1, Mode::S2] {
            for (setting, expected) in [(0x61, 0u64), (0x62, 1u64)] {
                let mut p = config();
                p.mode = mode;
                p.flags = crate::policy::FLAG_SYNC_MAIN_MAP;
                p.appearance_setting = setting;
                p.car_night = 1 - expected as i8;
                let stale = Some((p.car_night, 2)); // old r4 center request
                let encoded = if mode == Mode::S0 {
                    overlay_lightweight_s0_with_appearance(&p, &source, px, stale)?
                } else {
                    overlay_with_appearance(mode, &p, &source, px, 15, stale)?
                }.ok_or(CodecErr::Size)?;
                let patch = decode(&encoded)?;
                assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(b)) if *b == (expected == 1)));
                let displays = array(patch.get("displays"))?;
                let main = displays.first().ok_or(CodecErr::Size)?;
                if mode == Mode::S2 {
                    assert!(scalar_text_is(main.get("uuid"), CENTER));
                } else {
                    assert!(main.get("uuid").is_none());
                }
                assert!(main.get("displayPlugins").is_none());
                for key in ["uiAppearanceMode", "mapAppearanceMode", "uiAppearanceSetting", "mapAppearanceSetting"] {
                    if mode == Mode::S2 && key.starts_with("ui") {
                        // stock() carries uiAppearanceMode alone. Preserve the OEM pair as supplied.
                        assert!(main.get(key).is_none(), "{key}");
                    } else {
                        let value = if mode == Mode::S2 { 0 } else if key.ends_with("Mode") { expected } else { 1 };
                        assert!(matches!(main.get(key), Some(Decoded::Unsigned(n)) if *n == value), "{key}");
                    }
                    if mode == Mode::S2 {
                        // stock() includes a second OEM display. Only the new
                        // cluster appended after that display gets defaults.
                        assert_eq!(displays.len(), 3);
                        assert!(displays.get(1).ok_or(CodecErr::Size)?.get(key).is_none());
                        let cluster = displays.last().ok_or(CodecErr::Size)?;
                        assert!(scalar_text_is(cluster.get("uuid"), CLUSTER));
                        let wire = if key.ends_with("Mode") { expected } else { 0 };
                        assert!(matches!(cluster.get(key), Some(Decoded::Unsigned(n)) if *n == wire), "{key}");
                    } else {
                        assert!(displays.iter().skip(1).all(|d| d.get(key).is_none()));
                    }
                }
            }
        }
        Ok(())
    }

    #[test]
    fn automatic_cluster_defaults_only_on_new_displays() -> Result<(), CodecErr> {
        let px = Pixels { width: 1920, height: 720 };
        let main = [
            ("uuid", Value::Ascii(CENTER)),
            ("widthPixels", Value::Unsigned(1920)),
            ("heightPixels", Value::Unsigned(720)),
        ];
        let existing = [
            ("uuid", Value::Ascii(CLUSTER)),
            ("type", Value::Unsigned(111)),
            ("uiAppearanceMode", Value::Unsigned(0)),
            ("uiAppearanceSetting", Value::Unsigned(2)),
        ];
        let mut p = config();
        p.appearance_setting = 0x60;
        p.car_night = -1;
        let displays = [Value::Dict(&main), Value::Dict(&existing)];
        for count in [1, 2] {
            let inputs = displays.get(..count).ok_or(CodecErr::Size)?;
            let source = encode(&Value::Dict(&[("displays", Value::Array(inputs))]))?;
            let bytes = overlay(Mode::S2, &p, &source, px, 15)?.ok_or(CodecErr::Size)?;
            let patch = decode(&bytes)?;
            let screens = array(patch.get("displays"))?;
            assert_eq!(screens.len(), 2);
            let cluster = screens.get(1).ok_or(CodecErr::Size)?;
            for key in ["uiAppearanceMode", "uiAppearanceSetting", "mapAppearanceMode", "mapAppearanceSetting"] {
                if count == 1 {
                    let value = u64::from(key.ends_with("Mode"));
                    assert!(matches!(cluster.get(key), Some(Decoded::Unsigned(n)) if *n == value), "{key}");
                } else {
                    assert!(cluster.get(key).is_none(), "leave the existing cluster untouched: {key}");
                }
            }
            assert_eq!(p.appearance_active_mask(Mode::S2), 0);
        }
        Ok(())
    }

    #[test]
    fn wide_split_does_not_advertise_a_full_width_virtual_cluster() -> Result<(), CodecErr> {
        for (panel, active, expected, physical) in [
            (1920, 1280, 1280, 195),
            (1920, 1920, 1920, 292),
            (1280, 1280, 1920, 292),
            (1280, 1200, 1920, 292),
        ] {
            let max = Pixels { width: panel, height: 720 };
            let source = stock(false, active)?;
            for mode in [Mode::S0, Mode::S1, Mode::S2] {
                for scale in 0..5 {
                    let mut p = config();
                    p.mode = mode;
                    p.screen_width_px = panel as u16;
                    p.flags = 6 | u16::from(panel == 1280) | (scale << 6);
                    let overlay = overlay(mode, &p, &source, max, 15)?;
                    if mode == Mode::S0 {
                        assert!(overlay.is_none());
                        continue;
                    }
                    let encoded = overlay.ok_or(CodecErr::Size)?;
                    let doc = decode(&encoded)?;
                    let screens = array(doc.get("displays"))?;
                    let panels = array(doc.get("displayPanels"))?;
                    let main = panels.first().ok_or(CodecErr::Size)?;
                    assert_eq!(integer(main.get("widthPixels"))?, active);
                    if mode == Mode::S1 {
                        assert_eq!((screens.len(), panels.len()), (2, 1));
                        continue;
                    }
                    assert_eq!((screens.len(), panels.len()), (3, 2));
                    let screen = screens.get(2).ok_or(CodecErr::Size)?;
                    let panel = panels.get(1).ok_or(CodecErr::Size)?;
                    assert!(scalar_text_is(screen.get("uuid"), CLUSTER));
                    assert!(scalar_text_is(panel.get("uid"), CLUSTER));
                    for cluster in [screen, panel] {
                        assert_eq!(integer(cluster.get("widthPixels"))?, expected);
                        assert_eq!(integer(cluster.get("heightPixels"))?, 720);
                        assert_eq!(integer(cluster.get("widthPhysical"))?, physical);
                        assert_eq!(integer(cluster.get("heightPhysical"))?, 110);
                    }
                    let hid = array(doc.get("hidDevices"))?;
                    let [center, other] = hid else { return Err(CodecErr::Size); };
                    assert!(scalar_text_is(center.get("displayUUID"), CENTER));
                    assert!(other.get("displayUUID").is_none());
                }
            }
        }
        Ok(())
    }

    #[test]
    fn s2_center_map_setting_is_independent_and_cluster_keeps_the_baseline() -> Result<(), CodecErr> {
        let p = config();
        let px = Pixels {
            width: 1280,
            height: 720,
        };
        let source = stock(false, 1280)?;
        for (profile, expected) in [
            (DiagProfile::Ddp, 1), (DiagProfile::Reference, 1), (DiagProfile::MapAutomatic, 0),
            (DiagProfile::MapAlways, 2), (DiagProfile::DdpLoose, 1),
        ] {
            let encoded = overlay_with_profile(Mode::S2, &p, &source, px, 15, Some((0, 1)), profile)?
                .ok_or(CodecErr::Size)?;
            let patch = decode(&encoded)?;
            let displays = array(patch.get("displays"))?;
            let main = displays.first().ok_or(CodecErr::Size)?;
            assert!(scalar_text_is(main.get("uuid"), CENTER));
            assert_eq!(integer(main.get("uiAppearanceSetting"))?, 1);
            assert_eq!(integer(main.get("mapAppearanceSetting"))?, expected);
            // The light/dark value itself is the same effective brightness on every key and the root.
            assert_eq!(integer(main.get("uiAppearanceMode"))?, 0);
            assert_eq!(integer(main.get("mapAppearanceMode"))?, 0);
            assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(false))));
            let cluster = displays
                .iter()
                .find(|d| scalar_text_is(d.get("uuid"), CLUSTER))
                .ok_or(CodecErr::Size)?;
            assert_eq!(integer(cluster.get("uiAppearanceSetting"))?, 1);
            assert_eq!(integer(cluster.get("mapAppearanceSetting"))?, 1);
            assert_eq!(integer(cluster.get("mapAppearanceMode"))?, 0);
        }
        // overlay_with_appearance stays the no-override form.
        let same = overlay_with_appearance(Mode::S2, &p, &source, px, 15, Some((0, 1)))?;
        let base = overlay_with_profile(Mode::S2, &p, &source, px, 15, Some((0, 1)), DiagProfile::Ddp)?;
        assert_eq!(same.as_deref(), base.as_deref());
        // S1 never applies the center-map comparison value.
        let mut s1 = p;
        s1.mode = Mode::S1;
        let encoded = overlay_with_profile(Mode::S1, &s1, &source, px, 5, Some((0, 1)), DiagProfile::MapAlways)?
            .ok_or(CodecErr::Size)?;
        let patch = decode(&encoded)?;
        let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(main.get("mapAppearanceSetting"))?, 1);
        Ok(())
    }

    #[test]
    fn s1_preserves_stock_uuid_pixels_existing_view_areas_and_unrelated_fields(
    ) -> Result<(), CodecErr> {
        let p = config();
        let px = Pixels {
            width: 1280,
            height: 720,
        };
        assert!(overlay(Mode::S0, &p, b"invalid", px, 0)?.is_none());
        let source = stock(true, 1280)?;
        let encoded = overlay(Mode::S1, &p, &source, px, 5)?.ok_or(CodecErr::Size)?;
        let patch = decode(&encoded)?;
        let displays = array(patch.get("displays"))?;
        assert_eq!(displays.len(), 2);
        let main = displays.first().ok_or(CodecErr::Size)?;
        for k in [
            "uuid",
            "widthPixels",
            "heightPixels",
            "viewAreas",
            "vendorMain",
        ] {
            assert!(main.get(k).is_none(), "{k}");
        }
        assert_eq!(integer(main.get("type"))?, 110);
        // 0.9.7-r6: pinned light publishes mode=0 under unified SETTING_USER (1).
        assert_eq!(integer(main.get("uiAppearanceMode"))?, 0);
        assert!(matches!(main.get("uiAppearanceSetting"), Some(Decoded::Unsigned(1))));
        assert_eq!(integer(main.get("mapAppearanceMode"))?, 0);
        assert!(matches!(main.get("mapAppearanceSetting"), Some(Decoded::Unsigned(1))));
        for k in [
            "vendorRoot",
            "appearanceDefault",
            "hidDevices",
            "uiSyncInfo",
        ] {
            assert!(patch.get(k).is_none(), "{k}");
        }
        assert!(scalar_text_is(patch.get("sourceVersion"), "950.7.1"));
        assert_eq!(
            integer(patch.get("features"))?,
            1 | (0x615653aee2 & !0x4104040280)
        );
        let ext = array(patch.get("extendedFeatures"))?;
        assert_eq!(ext.len(), 1);
        assert!(scalar_text_is(ext.first(), "enhancedRequestCarUI"));
        let panels = array(patch.get("displayPanels"))?;
        // 0.9.7-r4: S1은 가상 클러스터 패널(Cluster_Display-panel)을 더하지 않는다.
        assert_eq!(panels.len(), 1);
        let panel = panels.first().ok_or(CodecErr::Size)?;
        for (k, mm) in [("widthPhysical", 220), ("heightPhysical", 120)] {
            assert_eq!(integer(main.get(k))?, mm);
            assert_eq!(integer(panel.get(k))?, mm);
        }
        let stream = array(panel.get("initialVideoStreams"))?
            .first()
            .ok_or(CodecErr::Size)?;
        assert!(scalar_text_is(stream.get("uuid"), "Stock-Main"));
        assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(false))));

        // Single-display wide 1920x720 stock in S1 keeps displays.len()==1 and only the stock panel.
        let mut wide_p = config();
        wide_p.mode = Mode::S1;
        wide_p.screen_width_px = 1920;
        wide_p.flags = 2; // CLIMATE only
        wide_p.appearance_setting = 0; // auto -> default_wire_setting=1
        let wide_stock = encode(&Value::Dict(&[
            (
                "displays",
                Value::Array(&[Value::Dict(&[
                    ("uuid", Value::Ascii("Wide-Stock-UUID")),
                    ("widthPixels", Value::Unsigned(1920)),
                    ("heightPixels", Value::Unsigned(720)),
                    ("widthPhysical", Value::Unsigned(292)),
                    ("heightPhysical", Value::Unsigned(110)),
                    ("features", Value::Unsigned(8)),
                ])]),
            ),
            (
                "extendedFeatures",
                Value::Array(&[Value::Ascii("enhancedRequestCarUI")]),
            ),
        ]))?;
        let wide_enc =
            overlay(Mode::S1, &wide_p, &wide_stock, Pixels { width: 1920, height: 720 }, 5)?
                .ok_or(CodecErr::Size)?;
        let wide_patch = decode(&wide_enc)?;
        let wide_displays = array(wide_patch.get("displays"))?;
        assert_eq!(wide_displays.len(), 1);
        let wide_main = wide_displays.first().ok_or(CodecErr::Size)?;
        assert!(wide_main.get("uuid").is_none());
        assert_eq!(integer(wide_main.get("type"))?, 110);
        assert_eq!(integer(wide_main.get("uiAppearanceSetting"))?, 1);
        assert_eq!(integer(wide_main.get("mapAppearanceSetting"))?, 1);
        // Duplicate enhancedRequestCarUI is not re-emitted when stock already includes it.
        assert!(wide_patch.get("extendedFeatures").is_none());
        assert!(scalar_text_is(wide_patch.get("sourceVersion"), "950.7.1"));
        let wide_panels = array(wide_patch.get("displayPanels"))?;
        assert_eq!(wide_panels.len(), 1);
        assert!(!wide_panels
            .iter()
            .any(|p| scalar_text_is(p.get("uid"), "Cluster_Display-panel")));
        // 와이드 자동 독 S1은 0.9.7-r1 계약대로 하단 상태바(edge=1) viewAreas를 싣는다.
        let wide_area = array(wide_main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(wide_area.get("viewAreaStatusBarEdge"))?, 1);
        Ok(())
    }

    /// 실차 s000055 `-6753` 회귀: 모든 차종·모드·독·입구 순서에서 `/info`의 `viewAreas`와
    /// 기능 SETUP 응답의 `VIEW_AREAS`(bit 2)가 함께 있거나 함께 없다.
    #[test]
    fn setup_view_areas_bit_matches_info_view_areas_everywhere() -> Result<(), CodecErr> {
        use crate::policy::SessionLatch;
        for width in [1280u16, 1920] {
            let size = Pixels { width: i32::from(width), height: 720 };
            let source = stock(false, u64::from(width))?;
            for flags in [2u16, 6, 6 | 16] {
                for dock in 0..=2u16 {
                    for setup_first in [true, false] {
                        for offer in [15u8, 11, 5, 4, 0] {
                            let mut p = config();
                            p.mode = Mode::S2;
                            p.screen_width_px = width;
                            p.flags = flags | u16::from(width == 1280) | (dock << 9);
                            let mut latch = SessionLatch::new();
                            let (mode, approved) = if setup_first {
                                let approved = latch.on_setup(Some(&p), true, Some(offer));
                                (latch.on_info(&p, true, true), approved)
                            } else {
                                let mode = latch.on_info(&p, true, true);
                                (mode, latch.on_setup(Some(&p), true, Some(offer)))
                            };
                            let mode = latch.mode().min(mode);
                            let setup_bit = approved.is_some_and(|a| a & VIEW_AREAS != 0);
                            let info_areas = match mode {
                                Mode::S0 => match overlay_lightweight_s0(&p, &source, size, None)? {
                                    Some(bytes) => {
                                        let patch = decode(&bytes)?;
                                        let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                                        main.get("viewAreas").is_some()
                                    }
                                    None => false,
                                },
                                _ => {
                                    let bytes = overlay(mode, &p, &source, size, latch.features())?
                                        .ok_or(CodecErr::Size)?;
                                    let patch = decode(&bytes)?;
                                    let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                                    if let Some(area) = array(main.get("viewAreas")).ok().and_then(|a| a.first()) {
                                        let edge = integer(area.get("viewAreaStatusBarEdge"))?;
                                        let expected = if mode == Mode::S2 { 2 } else { dock.max(1) };
                                        assert_eq!(edge, u64::from(expected));
                                    }
                                    main.get("viewAreas").is_some()
                                }
                            };
                            // 치명 방향(SETUP에 VIEW_AREAS, /info에 viewAreas 없음 → -6753)은 어디서도 없다.
                            assert!(
                                !(setup_bit && !info_areas),
                                "width={width} flags={flags} dock={dock} setup_first={setup_first} offer={offer} mode={mode:?}"
                            );
                            // 전화기가 VIEW_AREAS를 제시하면 두 쪽이 정확히 일치한다. 제시하지 않을 때만
                            // /info 쪽에 남는 무해 방향이 허용된다(전화기가 기능을 켜지 않는다).
                            if offer & VIEW_AREAS != 0 {
                                assert_eq!(
                                    info_areas, setup_bit,
                                    "width={width} flags={flags} dock={dock} setup_first={setup_first} offer={offer} mode={mode:?}"
                                );
                            }
                            // 컴팩트 자동 독은 어느 쪽에도 VIEW_AREAS를 싣지 않는다.
                            if width == 1280 && dock == 0 {
                                assert!(!info_areas && !setup_bit);
                            }
                            // 와이드 자동 독 S1/S2(전화기가 제시)는 둘 다 싣는다(0.9.7-r1 계약).
                            if width == 1920 && dock == 0 && mode != Mode::S0 && offer & VIEW_AREAS != 0 {
                                assert!(info_areas && setup_bit);
                            }
                        }
                    }
                }
            }
        }
        Ok(())
    }


    #[test]
    fn wide_split_uses_current_area_without_replacing_stock_pixel_canvas() -> Result<(), CodecErr> {
        let area = [
            ("widthPixels", Value::Unsigned(1280)), ("heightPixels", Value::Unsigned(720)),
            ("originXPixels", Value::Unsigned(640)), ("originYPixels", Value::Unsigned(0)),
        ];
        let main = [
            ("uuid", Value::Ascii("OEM")), ("widthPixels", Value::Unsigned(1920)),
            ("heightPixels", Value::Unsigned(720)), ("viewArea", Value::Dict(&area)),
            ("widthPhysical", Value::Unsigned(292)), ("heightPhysical", Value::Unsigned(109)),
        ];
        let displays = [Value::Dict(&main)];
        let info = encode(&Value::Dict(&[("displays", Value::Array(&displays))]))?;
        let size = Pixels { width: 1920, height: 720 };
        for mode in [Mode::S1, Mode::S2, Mode::S0] {
            for dock in 0..=2 {
                if mode == Mode::S0 && dock == 0 { continue; }
                let mut p = config();
                p.screen_width_px = 1920;
                p.flags = 6 | (dock << 9);
                p.mode = mode;
                let bytes = if mode == Mode::S0 {
                    overlay_lightweight_s0(&p, &info, size, None)?
                } else {
                    overlay(mode, &p, &info, size, p.themed_feature_mask(mode))?
                }.ok_or(CodecErr::Size)?;
                let patch = decode(&bytes)?;
                let first = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                assert!(first.get("widthPixels").is_none() && first.get("viewArea").is_none());
                let active = array(first.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
                assert_eq!(dimension(active, "widthPixels")?, 1280, "{mode:?}/{dock}");
                assert_eq!(dimension(active, "originXPixels")?, 640);
                let safe = active.get("safeArea").ok_or(CodecErr::Size)?;
                assert_eq!(dimension(safe, "widthPixels")?, 1280);
                assert_eq!(dimension(safe, "originXPixels")?, 0);
            }
        }
        Ok(())
    }
    #[test]
    fn preserve_split_list_and_insets_reject_overflow() -> Result<(), CodecErr> {
        let size = Pixels { width: 1920, height: 720 };
        for (x, w, valid) in [(0, 1280, true), (640, 1280, true), (641, 1280, false),
                             (0, 0, false), (u64::MAX, 1280, false), (1, u64::MAX, false)] {
            let safe = [
                ("originXPixels", Value::Unsigned(12)), ("widthPixels", Value::Unsigned(1250)),
                ("heightPixels", Value::Unsigned(710)), ("drawUIOutsideSafeArea", Value::Bool(false)),
            ];
            let area = [
                ("originXPixels", Value::Unsigned(x)), ("widthPixels", Value::Unsigned(w)),
                ("heightPixels", Value::Unsigned(720)), ("safeArea", Value::Dict(&safe)),
            ];
            let areas = [Value::Dict(&area)];
            let row = [("viewArea", Value::Dict(&area)), ("viewAreas", Value::Array(&areas))];
            let bytes = encode(&Value::Dict(&row))?;
            let decoded = decode(&bytes)?;
            let v = View::stock(&decoded, size, size);
            assert_eq!(v.keep_list, valid);
            assert_eq!(v.rect.w, if valid { 1280 } else { 1920 });
            if valid {
                assert!(!v.allow_outside);
                assert_eq!((v.safe.x, v.safe.w), (12, 1250));
            }
        }
        Ok(())
    }

    #[test]
    fn wide_ultra_uses_the_driver_dock_without_changing_saved_preferences() -> Result<(), CodecErr> {
        use crate::policy::{display_flags, SessionLatch};
        use d_common::contract_generated::settings::CP_DOCK;
        let size = Pixels { width: 1920, height: 720 };
        let stock = encode(&Value::Dict(&[("displays", Value::Array(&[Value::Dict(&[
            ("uuid", Value::Ascii("OEM")),
            ("widthPixels", Value::Unsigned(1920)), ("heightPixels", Value::Unsigned(720)),
            ("widthPhysical", Value::Unsigned(292)), ("heightPhysical", Value::Unsigned(110)),
        ])]))]))?;
        let reply = |dock: &str| -> Result<_, CodecErr> {
            let mut p = config();
            p.screen_width_px = 1920;
            p.flags = 6 | display_flags(b"neev_kr", b"", b"100", dock.as_bytes(), b"60", b"0");
            let mut latch = SessionLatch::new();
            assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(15));
            assert_eq!(latch.on_info(&p, true, true), Mode::S2);
            let selected = latch.display_policy(p);
            let overlay = overlay(latch.mode(), &selected, &stock, size, latch.features())?
                .ok_or(CodecErr::Size)?;
            assert_eq!(selected.dock(), p.dock());
            Ok(overlay)
        };
        let driver = reply("left")?;
        assert_eq!(CP_DOCK.default, "auto");
        for dock in [CP_DOCK.default, "", "bottom"] {
            assert!(reply(dock)?.as_slice() == driver.as_slice(), "dock={dock}");
        }
        let patch = decode(&driver)?;
        let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        let area = array(main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(area.get("viewAreaStatusBarEdge"))?, 2);
        let safe = area.get("safeArea").ok_or(CodecErr::Size)?;
        assert_eq!((dimension(safe, "widthPixels")?, dimension(safe, "heightPixels")?), (1920, 720));
        Ok(())
    }

    #[test]
    fn dock_selection_and_wide_auto_edge_in_all_modes() -> Result<(), CodecErr> {
        for width in [1280u16, 1920] {
            let size = Pixels { width: i32::from(width), height: 720 };
            for existing in [true, false] {
                let source = stock(existing, u64::from(width))?;
                for mode in [Mode::S0, Mode::S1, Mode::S2] {
                    for dock in 0..=2 {
                        let mut p = config();
                        p.mode = mode;
                        p.screen_width_px = width;
                        p.flags = 6 | u16::from(width == 1280) | (dock << 9);
                        let bytes = match mode {
                            Mode::S0 => overlay_lightweight_s0(&p, &source, size, None)?,
                            Mode::S1 => overlay(mode, &p, &source, size, p.themed_feature_mask(mode))?,
                            Mode::S2 => overlay(mode, &p, &source, size, p.themed_feature_mask(mode))?,
                        }.ok_or(CodecErr::Size)?;
                        let patch = decode(&bytes)?;
                        let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                        let wide_ultra = width == 1920 && mode == Mode::S2;
                        let wide_standard = width == 1920 && mode == Mode::S1 && !existing;
                        if dock == 0 && !wide_ultra && !wide_standard {
                            assert!(main.get("viewAreas").is_none() && main.get("viewArea").is_none());
                            assert!(main.get("features").is_none());
                        } else {
                            let area = array(main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
                            let expected = if wide_ultra { 2 } else { dock.max(1) };
                            assert_eq!(integer(area.get("viewAreaStatusBarEdge"))?, u64::from(expected));
                            assert_eq!(integer(area.get("safeArea").and_then(|d| d.get("widthPixels")))?, u64::from(width));
                            assert_eq!(integer(main.get("features"))?, 8 | 2);
                        }
                    }
                }
            }
        }
        Ok(())
    }

    #[test]
    fn ax1_full_and_split_keep_physical_dimensions_without_view_areas() -> Result<(), CodecErr> {
        let p = config();
        let maximum = Pixels { width: 1200, height: 720 };
        for width in [1200, 800] {
            let source = stock(false, width)?;
            let encoded = overlay(Mode::S2, &p, &source, maximum, 15)?.ok_or(CodecErr::Size)?;
            let patch = decode(&encoded)?;
            let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
            let panel = array(patch.get("displayPanels"))?.first().ok_or(CodecErr::Size)?;
            assert!(main.get("viewAreas").is_none() && main.get("features").is_none());
            for key in ["widthPhysical", "heightPhysical"] {
                let mm = integer(main.get(key))?;
                assert!(mm > 0);
                assert_eq!(integer(panel.get(key))?, mm);
            }
        }
        Ok(())
    }

    #[test]
    fn s2_adds_cluster_preserves_other_display_and_remaps_only_matching_hid() -> Result<(), CodecErr>
    {
        let mut p = config();
        p.appearance_setting = 2;
        let px = Pixels {
            width: 1280,
            height: 720,
        };
        let source = stock(false, 1280)?;
        let encoded = overlay(Mode::S2, &p, &source, px, 15)?.ok_or(CodecErr::Size)?;
        let patch = decode(&encoded)?;
        let displays = array(patch.get("displays"))?;
        let [main, other, cluster] = displays else {
            return Err(CodecErr::Size);
        };
        assert!(matches!(other, Decoded::Dict(d) if d.is_empty()));
        assert!(main.get("widthPixels").is_none() && main.get("heightPixels").is_none());
        assert!(scalar_text_is(main.get("uuid"), CENTER));
        assert!(scalar_text_is(cluster.get("uuid"), CLUSTER));
        assert_eq!(integer(cluster.get("type"))?, 111);
        assert!(main.get("viewAreas").is_none() && main.get("viewArea").is_none());
        assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(true))));
        assert!(scalar_text_is(patch.get("sourceVersion"), "950.7.1"));
        assert!(patch.get("uiSyncInfo").is_some());
        let [mapped, stale] = array(patch.get("hidDevices"))? else {
            return Err(CodecErr::Size);
        };
        assert!(scalar_text_is(mapped.get("displayUUID"), CENTER));
        assert!(matches!(stale, Decoded::Dict(d) if d.is_empty()));
        assert_eq!(array(patch.get("displayPanels"))?.len(), 2);
        p.appearance_setting = 0;
        let encoded = overlay(Mode::S1, &p, &source, px, 5)?.ok_or(CodecErr::Size)?;
        let patch = decode(&encoded)?;
        assert!(patch.get("nightMode").is_none());
        let main = array(patch.get("displays"))?
            .first()
            .ok_or(CodecErr::Size)?;
        assert!(main.get("uiAppearanceMode").is_none());
        Ok(())
    }

    #[test]
    fn wide_scaling_preserves_view_areas_and_custom_dock_fps_apply() -> Result<(), CodecErr> {
        let mut p = config();
        // Wide 1920x720, CLIMATE | THEME | scale=108% (3 << 6) | fps=30 (1 << 11), Dock::Auto
        p.screen_width_px = 1920;
        p.flags = 6 | (3 << 6) | (1 << 11);
        let max_wide = Pixels { width: 1920, height: 720 };
        let wide_stock = encode(&Value::Dict(&[(
            "displays",
            Value::Array(&[Value::Dict(&[
                ("uuid", Value::Ascii("Wide-Main")),
                ("widthPixels", Value::Unsigned(1920)),
                ("heightPixels", Value::Unsigned(720)),
                ("widthPhysical", Value::Unsigned(292)),
                ("heightPhysical", Value::Unsigned(110)),
                ("features", Value::Unsigned(8)),
            ])]),
        )]))?;
        let encoded = overlay(Mode::S2, &p, &wide_stock, max_wide, 15)?.ok_or(CodecErr::Size)?;
        let patch = decode(&encoded)?;
        let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        let panel = array(patch.get("displayPanels"))?.first().ok_or(CodecErr::Size)?;
        assert!(main.get("widthPixels").is_none() && main.get("heightPixels").is_none());
        assert_eq!(integer(main.get("widthPhysical"))?, 272);
        assert_eq!(integer(main.get("heightPhysical"))?, 102);
        assert_eq!(integer(panel.get("widthPhysical"))?, 272);
        assert_eq!(integer(panel.get("heightPhysical"))?, 102);
        assert_eq!(integer(main.get("maxFPS"))?, 30);
        assert!(matches!(main.get("cornerMasks"), Some(Decoded::Bool(false))));
        // 배율과 프레임 설정을 바꿔도 와이드 S2 독은 운전석 쪽을 요청한다.
        let wide_area = array(main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(wide_area.get("viewAreaStatusBarEdge"))?, 2);
        assert_eq!(integer(main.get("features"))?, 8 | 2);

        // Explicit Dock::Left (2 << 9 -> edge 2) on AX1 with existing stock viewAreas overrides edge to 2.
        let mut ax1_left = config();
        ax1_left.screen_width_px = 1200;
        ax1_left.flags = 7 | (2 << 9);
        let max_ax1 = Pixels { width: 1200, height: 720 };
        let ax1_src = stock(true, 1200)?;
        let ax1_enc = overlay(Mode::S1, &ax1_left, &ax1_src, max_ax1, 5)?.ok_or(CodecErr::Size)?;
        let ax1_patch = decode(&ax1_enc)?;
        let ax1_main = array(ax1_patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        let ax1_area = array(ax1_main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(ax1_area.get("viewAreaStatusBarEdge"))?, 2);
        assert!(matches!(ax1_main.get("cornerMasks"), Some(Decoded::Bool(false))));
        Ok(())
    }

    #[test]
    fn signal_only_s0_preserves_unknown_night_and_keeps_display_settings() -> Result<(), CodecErr> {
        let mut p = config();
        p.mode = Mode::S0;
        p.flags = 0;
        p.appearance_setting = 0x50;
        let px = Pixels { width: 1920, height: 720 };
        let src = stock(false, 1920)?;
        assert!(overlay_lightweight_s0(&p, &src, px, None)?.is_none());
        p.flags = 1 << 11;
        let bytes = overlay_lightweight_s0_with_appearance(&p, &src, px, Some((1, 1)))?.ok_or(CodecErr::Size)?;
        let patch = decode(&bytes)?;
        assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(true))));
        let displays = array(patch.get("displays"))?;
        assert_eq!(integer(displays.first().and_then(|d| d.get("maxFPS")))?, 30);
        for display in displays {
            for key in ["uiAppearanceMode", "uiAppearanceSetting", "mapAppearanceMode", "mapAppearanceSetting"] {
                assert!(display.get(key).is_none());
            }
        }
        Ok(())
    }

    #[test]
    fn custom_scale_in_s0_pairs_the_screen_with_a_view() -> Result<(), CodecErr> {
        use crate::policy::SessionLatch;
        for width in [1280u16, 1920] {
            let size = Pixels { width: i32::from(width), height: 720 };
            for scale in 1..=4 {
                let mut p = config();
                p.mode = Mode::S0;
                p.appearance_setting = 0;
                p.screen_width_px = width;
                p.flags = u16::from(width == 1280) | (scale << 6);
                for setup_first in [true, false] {
                    let mut latch = SessionLatch::new();
                    if !setup_first { assert_eq!(latch.on_info(&p, true, true), Mode::S0); }
                    assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(VIEW_AREAS));
                    assert_eq!(latch.on_info(&p, true, true), Mode::S0);
                    assert_eq!(latch.features(), VIEW_AREAS);
                    for port in [7130, 7131, 7132, 7135] { assert!(!latch.accepts_port(port)); }
                }
                let src = stock(false, u64::from(width))?;
                let bytes = overlay_lightweight_s0(&p, &src, size, None)?.ok_or(CodecErr::Size)?;
                let patch = decode(&bytes)?;
                let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                assert!(integer(main.get("widthPhysical"))? > 0);
                let areas = array(main.get("viewAreas"))?;
                assert_eq!(areas.len(), 1);
                let view = areas.first().ok_or(CodecErr::Size)?;
                assert_eq!(integer(view.get("viewAreaStatusBarEdge"))?, 2);
                assert_eq!(integer(view.get("widthPixels"))?, u64::from(width));
                assert_eq!(integer(view.get("heightPixels"))?, 720);
                let denied = overlay_s0_features(&p, &src, size, None, 0)?.ok_or(CodecErr::Size)?;
                let patch = decode(&denied)?;
                let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                assert!(main.get("viewAreas").is_none() && main.get("features").is_none());
                // A pre-existing OEM view belongs to the receiver.
                let src = stock(true, u64::from(width))?;
                let bytes = overlay_lightweight_s0(&p, &src, size, None)?.ok_or(CodecErr::Size)?;
                let patch = decode(&bytes)?;
                let main = array(patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
                assert!(main.get("viewAreas").is_none());
            }
        }
        Ok(())
    }

    #[test]
    fn lightweight_s0_patches_only_geometry_dock_and_fps() -> Result<(), CodecErr> {
        let mut p = config();
        p.mode = Mode::S0;
        p.appearance_setting = 0;
        p.flags = 0;
        let max_wide = Pixels { width: 1920, height: 720 };
        let src = stock(false, 1920)?;
        assert!(overlay_lightweight_s0(&p, &src, max_wide, None)?.is_none());
        // Pure stock S0 (cp_scale=100, cp_dock=auto, cp_fps=60, cp_appearance=auto) returns Ok(None) without touching /info bytes.
        assert!(overlay_lightweight_s0(&p, b"untouched-stock-info", max_wide, None)?.is_none());

        // 0.9.7-r6: S0 pins the vehicle mode under unified SETTING_USER (1).
        for (setting, expect_night) in [(1u8, false), (2u8, true)] {
            p.appearance_setting = setting;
            p.flags = 0;
            let app_bytes = overlay_lightweight_s0(&p, &src, max_wide, None)?.ok_or(CodecErr::Size)?;
            let app_only = decode(&app_bytes)?;
            assert!(app_only.get("displayPanels").is_none());
            assert!(matches!(app_only.get("nightMode"), Some(Decoded::Bool(b)) if *b == expect_night));
            let app_main = array(app_only.get("displays"))?.first().ok_or(CodecErr::Size)?;
            assert_eq!(integer(app_main.get("uiAppearanceMode"))?, u64::from(expect_night));
            assert!(matches!(app_main.get("uiAppearanceSetting"), Some(Decoded::Unsigned(1))));
            assert_eq!(integer(app_main.get("mapAppearanceMode"))?, u64::from(expect_night));
            assert!(matches!(app_main.get("mapAppearanceSetting"), Some(Decoded::Unsigned(1))));
            assert!(app_main.get("cornerMasks").is_none());
            assert!(app_main.get("viewAreas").is_none() && app_main.get("maxFPS").is_none());
        }
        // Lightweight S0 with auto + custom FPS + confirmed effectiveNight syncs root nightMode & display appearance.
        p.appearance_setting = 0;
        p.flags = 1 << 11;
        let auto_bytes =
            overlay_lightweight_s0_with_appearance(&p, &src, max_wide, Some((1, 1)))?.ok_or(CodecErr::Size)?;
        let auto_patch = decode(&auto_bytes)?;
        assert!(matches!(auto_patch.get("nightMode"), Some(Decoded::Bool(true))));
        let auto_main = array(auto_patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(auto_main.get("uiAppearanceMode"))?, 1);
        assert_eq!(integer(auto_main.get("uiAppearanceSetting"))?, 1);
        assert_eq!(integer(auto_main.get("mapAppearanceMode"))?, 1);
        assert_eq!(integer(auto_main.get("mapAppearanceSetting"))?, 1);
        p.flags = 0;

        // FPS-only customization in S0: applies maxFPS=30 without injecting cornerMasks=false, physical mm, viewAreas, or displayPanels.
        p.flags = 1 << 11;
        let fps_bytes = overlay_lightweight_s0(&p, &src, max_wide, None)?.ok_or(CodecErr::Size)?;
        let fps_only = decode(&fps_bytes)?;
        assert!(fps_only.get("displayPanels").is_none());
        let fps_main = array(fps_only.get("displays"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(fps_main.get("maxFPS"))?, 30);
        assert!(fps_main.get("cornerMasks").is_none());
        assert!(fps_main.get("widthPhysical").is_none() && fps_main.get("viewAreas").is_none());

        // Dock-only customization in S0 injects cornerMasks=false along with viewAreas.
        p.flags = 1 << 9; // Dock::Bottom
        let dock_bytes = overlay_lightweight_s0(&p, &src, max_wide, None)?.ok_or(CodecErr::Size)?;
        let dock_only = decode(&dock_bytes)?;
        let dock_main = array(dock_only.get("displays"))?.first().ok_or(CodecErr::Size)?;
        assert!(matches!(dock_main.get("cornerMasks"), Some(Decoded::Bool(false))));
        assert!(dock_main.get("maxFPS").is_none() && dock_main.get("widthPhysical").is_none());

        // Scale=108% + Dock::Left + FPS=30 with existing displayPanels syncs panel physical mm only.
        p.screen_width_px = 1920;
        p.flags = (3 << 6) | (2 << 9) | (1 << 11);
        let with_panels = encode(&Value::Dict(&[
            (
                "displays",
                Value::Array(&[Value::Dict(&[
                    ("uuid", Value::Ascii("Stock-S0")),
                    ("widthPixels", Value::Unsigned(1920)),
                    ("heightPixels", Value::Unsigned(720)),
                    ("widthPhysical", Value::Unsigned(292)),
                    ("heightPhysical", Value::Unsigned(110)),
                    ("features", Value::Unsigned(4)),
                ])]),
            ),
            (
                "displayPanels",
                Value::Array(&[Value::Dict(&[
                    ("uid", Value::Ascii("Stock-Panel")),
                    ("widthPixels", Value::Unsigned(1920)),
                    ("heightPixels", Value::Unsigned(720)),
                    ("widthPhysical", Value::Unsigned(292)),
                    ("heightPhysical", Value::Unsigned(110)),
                ])]),
            ),
        ]))?;
        let s0_bytes = overlay_lightweight_s0(&p, &with_panels, max_wide, None)?.ok_or(CodecErr::Size)?;
        let s0_patch = decode(&s0_bytes)?;
        for forbidden in [
            "vehicleStateProtocolInfo",
            "nightMode",
            "sourceVersion",
            "features",
            "extendedFeatures",
            "uiSyncInfo",
            "hidDevices",
        ] {
            assert!(s0_patch.get(forbidden).is_none(), "{forbidden}");
        }
        let s0_displays = array(s0_patch.get("displays"))?;
        assert_eq!(s0_displays.len(), 1);
        let s0_main = s0_displays.first().ok_or(CodecErr::Size)?;
        for forbidden in [
            "uuid",
            "type",
            "widthPixels",
            "heightPixels",
            "uiAppearanceMode",
            "uiAppearanceSetting",
            "mapAppearanceMode",
            "mapAppearanceSetting",
        ] {
            assert!(s0_main.get(forbidden).is_none(), "{forbidden}");
        }
        assert_eq!(integer(s0_main.get("widthPhysical"))?, 272);
        assert_eq!(integer(s0_main.get("heightPhysical"))?, 102);
        assert_eq!(integer(s0_main.get("maxFPS"))?, 30);
        assert!(matches!(s0_main.get("cornerMasks"), Some(Decoded::Bool(false))));
        let s0_area = array(s0_main.get("viewAreas"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(s0_area.get("viewAreaStatusBarEdge"))?, 2);
        let s0_panel = array(s0_patch.get("displayPanels"))?.first().ok_or(CodecErr::Size)?;
        assert_eq!(integer(s0_panel.get("widthPhysical"))?, 272);
        assert_eq!(integer(s0_panel.get("heightPhysical"))?, 102);
        assert!(s0_panel.get("uid").is_none());
        Ok(())
    }

    #[test]
    fn s2_to_s0_release_keeps_last_published_center_display_uuid() -> Result<(), CodecErr> {
        let p = config();
        let px = Pixels { width: 1280, height: 720 };
        let source = stock(false, 1280)?;
        // Stock UUID ("Stock-Main") differs from "Center_Display"; S2 publishes "Center_Display".
        let s2_bytes = overlay(Mode::S2, &p, &source, px, 15)?.ok_or(CodecErr::Size)?;
        let s2_patch = decode(&s2_bytes)?;
        let s2_main = array(s2_patch.get("displays"))?.first().ok_or(CodecErr::Size)?;
        assert!(scalar_text_is(s2_main.get("uuid"), CENTER));
        assert_eq!(effective_main_uuid(Mode::S2, "Stock-Main"), CENTER);
        assert_eq!(effective_main_uuid(Mode::S1, "Stock-Main"), "Stock-Main");
        assert_eq!(effective_main_uuid(Mode::S0, "Stock-Main"), "Stock-Main");
        Ok(())
    }
}
