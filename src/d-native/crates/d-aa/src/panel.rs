// SPDX-License-Identifier: GPL-3.0-or-later
//! AA video advertisement, the selected video and the registered digitizer
//! are separate. The Android bridge owns the View and one numeric record per
//! GPM session. Only the first video tuple can choose the primary profile.
use d_kitkat_rt::{digits::unsigned, record, words::Record};

mod geometry;

const BEGIN: i32 = 30;
const PAUSE: i32 = 31;
const SELECT: i32 = 32;
const WIDTH: i32 = 33;
const HEIGHT: i32 = 34;
const DENSITY: i32 = 35;
const REAL: i32 = 36;
const BACKUP_COMPACT: i32 = 37;
const BACKUP_SPLIT: i32 = 38;
const TOUCH_WIDTH: i32 = 39;
const TOUCH_HEIGHT: i32 = 40;
const VIDEO: i32 = 41;
const VALID_DPI: i32 = 42;
const SCALE: i32 = 43;
const HERO: i32 = 44;
const MAP: i32 = 45;
const ARM: i32 = 46;
const TAKE: i32 = 47;
const ROW: i32 = 48;
const PARAMS: i32 = 49;
const SURFACE: i32 = 51;
const CLOSE: i32 = 52;
const MAP_VIEW: i32 = 53;
const RETIRED: i32 = 1024;
const COMPACT_VIDEO: i32 = 512;

const FULL: i32 = 1920;
const SPLIT: i32 = 1240;
const VIDEO_WIDTH: i32 = 1280;
const SUPER_W: i32 = 1920;
const SUPER_H: i32 = 1080;
const DEFAULT: i32 = 216;
const HEIGHT_PX: i32 = 720;
const STOCK_DPI: i32 = 240;
const TTL: i64 = 180;

fn allowed(value: i32) -> i32 {
    match value {
        160 | 180 | 200 | 216 | 240 => value,
        _ => DEFAULT,
    }
}
fn scaled(dpi: i32) -> i32 {
    (dpi as f32 * 160.0 / 240.0 + 0.5) as i32
}
fn hero(dpi: i32) -> i32 {
    (dpi as f32 * SUPER_H as f32 / 768.0 + 0.5) as i32
}
fn bit(set: bool, value: i32) -> i32 {
    if set {
        value
    } else {
        0
    }
}
record!(Panel {
    retired: bool,
    literal_240: bool,
    armed: bool,
    legacy: bool,
    climate: bool,
    guard: bool,
    paused: bool,
    dpi: i32,
    opted: bool,
    layout: bool,
    split_dpi: i32,
    split_hero: bool,
    split_backup: i32,
    wide: i32,
    real: i32,
    tall: bool,
    primary_compact: bool,
    supersample: bool,
    full_compact_video: bool,
    compact_dpi: i32,
    compact_real: i32,
    stock_real: i32,
    compact_backup: i32,
    usable_w: i32,
    usable_h: i32,
    reg_w: i32,
    reg_h: i32
});

struct Tuple {
    w: i32,
    h: i32,
    d: i32,
    real: i32,
    fps: i32,
    depth: i32,
}
impl Tuple {
    fn wide(&self) -> bool {
        self.h == HEIGHT_PX
            && self.d == STOCK_DPI
            && self.fps == 60
            && self.depth == 3
            && (self.w == FULL && self.real > 0
                || self.w == SPLIT && matches!(self.real, 167 | 200))
    }
    fn compact(&self) -> bool {
        self.w == 800
            && matches!(self.h, 465 | 480)
            && self.d == 160
            && self.real > 0
            && self.depth == 3
    }
}

impl Panel {
    fn begin(&mut self, a: &[i32; 8]) {
        let [legacy, climate, guard, dpi, split, mode, setting, read] = *a;
        let valid = read != 0;
        let legacy = valid && legacy != 0;
        let climate = valid && climate == 1 && !legacy;
        let guard = valid && guard == 1;
        *self = Self {
            armed: true,
            // Successful property read, developer session and explicit
            // compact density request. Never applied to a wide split row.
            literal_240: read == 7,
            legacy,
            climate,
            guard,
            dpi: if valid { allowed(dpi) } else { STOCK_DPI },
            split_dpi: match mode {
                1 => 0,
                2 => allowed(setting),
                _ => -1,
            },
            opted: climate && !guard && split == 1,
            compact_dpi: 160,
            ..Self::default()
        };
    }
    fn choose(&mut self, t: &Tuple, guard: i32) -> (i32, i32) {
        if !self.armed {
            return (0, 0);
        }
        self.armed = false;
        self.guard |= guard == 1;
        let active = self.climate && !self.guard;
        if t.wide() {
            self.wide = t.w;
            self.real = t.real;
            if t.w == SPLIT {
                self.split_hero = self.opted && self.layout && active;
                if self.split_hero {
                    self.dpi = hero(if self.split_dpi > 0 {
                        self.split_dpi
                    } else {
                        DEFAULT
                    });
                    self.real = t.real.wrapping_mul(3) / 2;
                } else if self.legacy || self.split_dpi == 0 || self.guard || self.paused {
                    self.dpi = t.d;
                } else if self.split_dpi > 0 {
                    self.dpi = self.split_dpi;
                } else if self.dpi == DEFAULT {
                    self.dpi = t.d;
                }
            }
            self.tall = t.w == FULL && active;
            let why = if self.tall || self.split_hero {
                4
            } else if self.dpi != t.d {
                3
            } else {
                1
            };
            (why, self.dpi)
        } else if t.compact() {
            self.primary_compact = true;
            self.stock_real = t.real;
            self.supersample = active;
            if active {
                self.compact_dpi = if self.literal_240 { STOCK_DPI } else { hero(self.dpi) };
                self.compact_real = 276;
                self.compact_backup = t.real;
                self.usable_w = SUPER_W;
                self.usable_h = SUPER_H;
                (4, self.compact_dpi)
            } else {
                self.usable_w = t.w;
                self.usable_h = t.h;
                self.compact_dpi = if self.legacy {
                    t.d
                } else {
                    scaled(self.dpi).max(120)
                };
                self.compact_real = t.real;
                (
                    if self.compact_dpi != t.d { 3 } else { 1 },
                    self.compact_dpi,
                )
            }
        } else {
            (2, t.d)
        }
    }
    fn requested(&self) -> (i32, i32) {
        if self.split_hero {
            (SUPER_W, SUPER_H)
        } else if self.wide == SPLIT {
            (VIDEO_WIDTH, HEIGHT_PX)
        } else {
            (self.wide, if self.tall { 722 } else { HEIGHT_PX })
        }
    }
    fn advertise(&mut self, op: i32, a: &mut [i32; 8]) -> (i32, i32) {
        let [w, h, d, real, fps, depth, guard, _] = *a;
        let t = Tuple {
            w,
            h,
            d,
            real,
            fps,
            depth,
        };
        let note = self.choose(&t, guard);
        if w == self.wide && t.wide() {
            (a[0], a[1]) = self.requested();
            a[2] = self.dpi;
            if self.split_hero {
                a[3] = self.real;
            }
        } else if self.split_hero
            && self.split_backup >= 0
            && t.compact()
            && h == 465
            && fps == 60
            && matches!((real, self.real), (108, 250) | (129, 300))
        {
            if op == WIDTH {
                self.split_backup = real;
            }
            a[0] = VIDEO_WIDTH;
            a[1] = HEIGHT_PX;
            a[2] = STOCK_DPI;
            a[3] = if real == 108 { 167 } else { 200 };
        } else if self.primary_compact && t.compact() {
            if self.supersample {
                a[0] = SUPER_W;
                a[1] = SUPER_H;
                a[3] = 276;
            }
            // Consuming the advertised backup restores the stock density
            // only for later entries. Keep the primary's selected DPI.
            if self.supersample || !self.climate || self.guard {
                a[2] = self.compact_dpi;
            }
        }
        note
    }
    fn video(&mut self, a: &mut [i32; 8]) -> bool {
        let [w, h, mw, mh, wide, ..] = *a;
        // A backup entry can be selected independently of what we advertised.
        self.full_compact_video = self.primary_compact
            && self.climate
            && !self.guard
            && (w, h, mw, mh, wide) == (SUPER_W, SUPER_H, 0, 0, 0);
        if wide != 0 {
            let selected = self.wide == SPLIT
                && mw == 0
                && mh == 0
                && (w == VIDEO_WIDTH && h == HEIGHT_PX
                    || self.split_hero && w == SUPER_W && h == SUPER_H);
            a[6] = if self.wide == FULL && w == FULL || self.split_hero && w == SUPER_W {
                self.dpi
            } else if selected {
                if self.split_hero {
                    STOCK_DPI
                } else {
                    self.dpi
                }
            } else if w == 800 {
                160
            } else {
                0
            };
            return selected;
        }
        let fallback = w == 800 && self.climate && !self.guard && self.stock_real > 0;
        a[6] = if fallback { 160 } else { self.compact_dpi };
        a[7] = if fallback {
            self.stock_real
        } else {
            self.compact_real
        };
        a[2] = mw.max(0);
        a[3] = mh.max(0);
        a[4] = w.saturating_sub(a[2]);
        a[5] = h.saturating_sub(a[3]);
        if a[4] > 0 && a[5] > 0 {
            self.usable_w = a[4];
            self.usable_h = a[5];
        }
        false
    }
    fn apply(&mut self, op: i32, io: &mut [i32; 20]) -> Option<()> {
        let mut selected = false;
        let a = io.first_chunk_mut::<8>()?;
        let mut note = (0, 0);
        match op {
            BEGIN => self.begin(a),
            CLOSE => *self = Self { retired: true, ..Self::default() },
            _ if self.retired => return None,
            PAUSE => {
                self.full_compact_video = false;
                if self.climate && !self.guard {
                    self.paused = true;
                    self.climate = false;
                    self.opted = false;
                }
            }
            SELECT => {
                if self.armed {
                    self.layout = a[0] != 0 && self.opted;
                }
            }
            WIDTH | HEIGHT | DENSITY | REAL => note = self.advertise(op, a),
            BACKUP_COMPACT => {
                a[0] = self.compact_backup;
                if a[0] > 0 {
                    self.compact_backup = 0;
                    self.supersample = false;
                }
            }
            BACKUP_SPLIT => {
                a[0] = self.split_backup.max(0);
                self.split_backup = -1;
            }
            TOUCH_WIDTH | TOUCH_HEIGHT => {
                let x = op == TOUCH_WIDTH;
                if a[1] != 0 {
                    if self.split_hero {
                        a[0] = if x { SUPER_W } else { SUPER_H };
                    }
                } else {
                    let usable = if x { self.usable_w } else { self.usable_h };
                    if usable > 0 {
                        a[0] = usable;
                    }
                    if x {
                        self.reg_w = a[0]
                    } else {
                        self.reg_h = a[0]
                    }
                }
            }
            VIDEO => selected = self.video(a),
            _ => return None,
        }
        io[8] = bit(self.climate, 1)
            | bit(self.climate && !self.guard, 2)
            | bit(self.opted, 4)
            | bit(self.layout, 8)
            | bit(self.split_hero, 16)
            | bit(self.armed && !self.guard, 32)
            | bit(self.primary_compact, 64)
            | bit(self.paused, 128)
            | bit(selected, 256)
            | bit(self.full_compact_video, COMPACT_VIDEO)
            | bit(self.retired, RETIRED);
        (io[9], io[10]) = self.requested();
        io[11] = self.dpi;
        io[12] = self.real;
        io[13] = self.reg_w;
        io[14] = self.reg_h;
        (io[15], io[16]) = if self.reg_w > 0 && self.reg_h > 0 {
            (self.reg_w, self.reg_h)
        } else {
            (self.usable_w, self.usable_h)
        };
        (io[17], io[18]) = note;
        Some(())
    }
}

// QX23 advertises the same compact tuple as AX1. Avoid a decoder-side resize
// of the selected full frame on this panel. Only the backing buffer is fixed;
// the physical view remains the denominator for every touch. No change to the
// native 800x465, letterboxed, split, wide or unmeasured configurations.
fn venue_buffer(v: &mut [i32]) -> Option<i32> {
    let (a, model) = v.split_first_chunk_mut::<9>()?;
    let [flags, w, h, surface_w, surface_h, display_w, display_h, x, y] = *a;
    if flags & COMPACT_VIDEO == 0
        || (w, h) != (SUPER_W, SUPER_H)
        || (surface_w, surface_h, x, y) != (VIDEO_WIDTH, HEIGHT_PX, 0, 0)
        || (display_w, display_h) != (VIDEO_WIDTH, HEIGHT_PX)
    {
        return Some(0);
    }
    // Match the same trailing slashes as the DCore model reader. A
    // contradictory active model always overrides the product string.
    let mut names = model.split(|&c| c == 0);
    let (Some(left), Some(right), Some(product), None) =
        (names.next(), names.next(), names.next(), names.next())
    else {
        return Some(0);
    };
    let equivalent =
        |part: &[i32], s: &[u8]| part.iter().copied().eq(s.iter().copied().map(i32::from));
    let venue = |mut part: &[i32]| {
        while let [head @ .., 47] = part {
            part = head;
        }
        equivalent(part, b"qx23_kr") || equivalent(part, b"/system/onebin/qx23_kr")
    };
    // Both properties can be empty when the system detects the only
    // installed onebin directory. In that case accept only the observed
    // Venue build and the full measured geometry above. This is a buffer
    // policy only. It does not authorize a package or register a profile.
    if left.is_empty() && right.is_empty() {
        if !equivalent(product, b"QX23.KOR.0000.V040.001.261103") {
            return Some(0);
        }
    } else if (!left.is_empty() && !venue(left)) || (!right.is_empty() && !venue(right)) {
        return Some(0);
    }
    a[0] = w;
    a[1] = h;
    Some(1)
}

// Math.round(float) is floor(x + 0.5) with ties toward positive infinity.
// Use the fractional part so the addition does not round twice near a half.
fn rounded(x: f32) -> i32 {
    let i = x as i32;
    let r = x - i as f32;
    if r >= 0.5 {
        i.saturating_add(1)
    } else if r < -0.5 {
        i.saturating_sub(1)
    } else {
        i
    }
}
fn axis(value: &mut i32, maximum: i32, denominator: i32) -> (i32, i32, bool) {
    let raw = f32::from_bits(*value as u32);
    let max = maximum as f32;
    let scaled = raw * (max / denominator as f32);
    let next = if scaled.is_nan() || scaled < 0.0 {
        0.0
    } else if scaled > max {
        max
    } else {
        scaled
    };
    *value = next.to_bits() as i32;
    (
        rounded(raw).clamp(-9999, 9999),
        rounded(next).clamp(0, 9999),
        scaled != next,
    )
}
// Pixel space is a pair. Do not combine live width with cached height, or
// substitute the display metrics for a View. Split video has no cached
// denominator. The caller only attaches a cache for the same live object.
fn map_view(v: &mut [i32]) -> Option<i32> {
    // Pointer extraction can straddle a surface re-layout. Both reads
    // refer to the same Java object but not necessarily the same viewport.
    let [_,_,_,_,w,h,_,_,_,after_w,after_h,..] = &*v else {return None};
    if w!=after_w || h!=after_h {return None;}
    let row = v.first_chunk_mut::<9>()?;
    let [video_w, video_h, reg_w, reg_h, live_w, live_h, old_w, old_h, role] = *row;
    (row[0], row[1]) = match role {
        1 => (reg_w, reg_h),
        2 => (video_w, video_h),
        _ => return None,
    };
    (row[2], row[3]) = if live_w > 0 && live_h > 0 {
        (live_w, live_h)
    } else if role == 1 {
        (old_w, old_h)
    } else {
        return None;
    };
    map(v)
}

fn map(v: &mut [i32]) -> Option<i32> {
    let (io, xy) = v.split_first_chunk_mut::<16>()?;
    let [w, h, dw, dh, ..] = *io;
    if w <= 0 || h <= 0 || dw <= 0 || dh <= 0 || xy.is_empty() || !xy.len().is_multiple_of(2) {
        return None;
    }
    let mut flags = 0;
    for (i, [x, y]) in xy.as_chunks_mut::<2>().0.iter_mut().enumerate() {
        let (rx, ox, clx) = axis(x, w, dw);
        let (ry, oy, cly) = axis(y, h, dh);
        flags |= bit(clx || cly, 1) | bit(ox >= w.saturating_mul(7) / 8, 2);
        let values = [rx, ry, ox, oy];
        if i == 0 {
            io[4] = rx;
            io[5] = ry;
            io[6] = ox;
            io[7] = oy;
        }
        for (bounds, value) in io
            .get_mut(8..)?
            .as_chunks_mut::<2>()
            .0
            .iter_mut()
            .zip(values)
        {
            if i == 0 {
                *bounds = [value, value];
            } else {
                bounds[0] = bounds[0].min(value);
                bounds[1] = bounds[1].max(value);
            }
        }
    }
    Some(flags)
}

// KitKat ARMv7 has no 64-bit hardware divide. Long division in 16-bit
// chunks bounds the dividend to 65,535,999 and preserves the full clock.
fn seconds(ms: i64) -> i64 {
    let mut rest = 0u32;
    let mut sec = 0i64;
    for pair in ms.to_be_bytes().as_chunks::<2>().0 {
        let value = (rest << 16) | u32::from(u16::from_be_bytes(*pair));
        rest = value % 1000;
        sec = (sec << 16) | i64::from(value / 1000);
    }
    sec
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        212 => geometry::measure(v),
        213 => geometry::layout(v),
        SURFACE => venue_buffer(v),
        VALID_DPI => Some(allowed(aux as i32)),
        SCALE => Some(scaled(aux as i32).max(120)),
        HERO => Some(hero(aux as i32)),
        MAP => map(v),
        MAP_VIEW => map_view(v),
        ARM if now >= 0 => {
            seconds(now).checked_add(TTL)?.put(&mut v.iter_mut())?;
            Some(1)
        }
        TAKE => {
            let sec = seconds(now);
            Some(i32::from(
                now >= 0
                    && !matches!(v, [48, _, ..])
                    && unsigned(v).is_some_and(|at| at > sec && at <= sec.saturating_add(TTL)),
            ))
        }
        ROW => {
            let &[w, left, a, b, right, c, d] = &*v else {
                return None;
            };
            let widget = |size, x, y| size == 640 && (x == 40 || y == 40);
            Some(if w == SPLIT && widget(left, a, b) && widget(right, c, d) {
                VIDEO_WIDTH
            } else {
                0
            })
        }
        PARAMS => {
            let [w, h, right] = v else { return None };
            if *w != SPLIT || *h != HEIGHT_PX {
                return Some(0);
            }
            if *right == 680 {
                *right = 640;
            }
            *w = VIDEO_WIDTH;
            Some(1)
        }
        _ => {
            let (io, record) = v.split_first_chunk_mut::<20>()?;
            let mut panel = Panel::get(&mut record.iter())?;
            panel.apply(op, io)?;
            panel.put(&mut record.iter_mut())?;
            Some(1)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn retired_panel_and_replacement_cannot_reuse_coordinate_space() {
        let mut p = panel();
        assert_eq!(dispatch(CLOSE, &mut p, 0, 0), Some(1));
        assert_eq!(p[8], RETIRED);
        p[..5].copy_from_slice(&[1920, 1080, 0, 0, 0]);
        assert_eq!(dispatch(VIDEO, &mut p, 0, 0), None);
        assert_eq!(p[8], RETIRED);
        assert_eq!(dispatch(BEGIN, &mut p, 0, 0), Some(1));
        assert_eq!(p[8] & RETIRED, 0);
        for role in [-1, 0, 1, 2, 3] {
            for live in [[0, 720], [1280, 0], [1200, 720]] {
                let mut frame = [0; 18];
                frame[..9].copy_from_slice(&[1280, 720, 1920, 1080, live[0], live[1], 1280, 720, role]);
                frame[9..11].copy_from_slice(&live);
                let mut changed = frame;
                changed[9]+=1;
                assert_eq!(dispatch(MAP_VIEW, &mut changed, 0, 0),None);
                frame[16] = 600f32.to_bits() as i32;
                let ok = dispatch(MAP_VIEW, &mut frame, 0, 0).is_some();
                assert_eq!(ok, role == 1 || role == 2 && live[0] == 1200);
                if ok {
                    assert_eq!(frame[0], if role == 1 { 1920 } else { 1280 });
                    assert_eq!(frame[2], if live[0] == 1200 { 1200 } else { 1280 });
                    assert_eq!(frame[3], 720);
                }
            }
        }
    }

    #[test]
    fn venue_requires_live_compact_selection_and_measured_full_panel() {
        let mut p = panel();
        p[..7].copy_from_slice(&[800, 465, 160, 129, 30, 3, 0]);
        assert_eq!(dispatch(WIDTH, &mut p, 0, 0), Some(1));
        assert_eq!(p[8] & COMPACT_VIDEO, 0);
        assert_eq!(dispatch(BACKUP_COMPACT, &mut p, 0, 0), Some(1));
        let input = [1920, 1080, 0, 0, 0];
        p[..5].copy_from_slice(&input);
        assert_eq!(dispatch(VIDEO, &mut p, 0, 0), Some(1));
        let mut v = [0; 18];
        v[..9].copy_from_slice(&[p[8], 1920, 1080, 1280, 720, 1280, 720, 0, 0]);
        for (word, byte) in v[10..].iter_mut().zip(b"qx23_kr") {
            *word = i32::from(*byte);
        }
        let mut valid = v;
        assert_eq!(dispatch(SURFACE, &mut valid, 0, 0), Some(1));
        assert_eq!(&valid[..2], &[1920, 1080]);
        for i in 0..v.len() {
            let mut wrong = v;
            wrong[i] ^= if i == 0 { COMPACT_VIDEO } else { 1 };
            assert_eq!(dispatch(SURFACE, &mut wrong, 0, 0), Some(0), "field {i}");
        }
        for selected in [
            [800, 480, 0, 15, 0],
            [1920, 1080, 0, 0, 1],
            [1920, 1080, 1, 0, 0],
        ] {
            p[..5].copy_from_slice(&selected);
            assert_eq!(dispatch(VIDEO, &mut p, 0, 0), Some(1));
            assert_eq!(p[8] & COMPACT_VIDEO, 0);
        }
    }
    fn panel() -> [i32; 48] {
        let mut p = [0; 48];
        p[..8].copy_from_slice(&[0, 1, 0, 180, 1, 2, 200, 1]);
        assert_eq!(dispatch(BEGIN, &mut p, 0, 0), Some(1));
        p[0] = 1;
        assert_eq!(dispatch(SELECT, &mut p, 0, 0), Some(1));
        p
    }
    #[test]
    fn literal_density_is_opt_in_for_active_compact_climate_only() {
        for flags in [0, 1, 3, 5, 7, 8, -1] {
            for [legacy, climate, guard] in [[0,1,0], [1,1,0], [0,1,1], [0,0,0]] {
                let mut p = [0; 48];
                p[..8].copy_from_slice(&[legacy, climate, guard, 240, 1, 2, 200, flags]);
                assert_eq!(dispatch(BEGIN, &mut p, 0, 0), Some(1));
                let mut wide = p;
                p[..7].copy_from_slice(&[800, 465, 160, 129, 30, 3, 0]);
                assert_eq!(dispatch(DENSITY, &mut p, 0, 0), Some(1));
                if climate == 1 && legacy == 0 && guard == 0 && flags != 0 {
                    assert_eq!(&p[..4], &[1920, 1080, if flags == 7 {240} else {338}, 276]);
                } else {
                    assert_eq!(&p[..4], &[800,465,160,129]);
                }
                wide[0] = 1;
                assert_eq!(dispatch(SELECT, &mut wide, 0, 0), Some(1));
                wide[..7].copy_from_slice(&[1240,720,240,167,60,3,0]);
                assert_eq!(dispatch(DENSITY, &mut wide, 0, 0), Some(1));
                if wide[0] == 1920 { assert_eq!(wide[2], 281); }
            }
        }
    }

    #[test]
    fn separate_primary_backup_and_registered_touch_dimensions() {
        let mut p = panel();
        p[..7].copy_from_slice(&[1240, 720, 240, 167, 60, 3, 0]);
        assert_eq!(dispatch(WIDTH, &mut p, 0, 0), Some(1));
        assert_eq!(&p[..4], &[1920, 1080, 281, 250]);
        p[..6].copy_from_slice(&[800, 465, 160, 108, 60, 3]);
        assert_eq!(dispatch(WIDTH, &mut p, 0, 0), Some(1));
        assert_eq!(&p[..4], &[1280, 720, 240, 167]);
        assert_eq!(dispatch(BACKUP_SPLIT, &mut p, 0, 0), Some(1));
        assert_eq!(p[0], 108);
        assert_eq!(dispatch(BACKUP_SPLIT, &mut p, 0, 0), Some(1));
        assert_eq!(p[0], 0);
        let mut p = panel();
        p[..7].copy_from_slice(&[800, 465, 160, 129, 30, 3, 0]);
        assert_eq!(dispatch(DENSITY, &mut p, 0, 0), Some(1));
        assert_eq!(&p[..4], &[1920, 1080, 253, 276]);
        assert_eq!(dispatch(BACKUP_COMPACT, &mut p, 0, 0), Some(1));
        assert_eq!(p[0], 129);
        p[..7].copy_from_slice(&[800, 465, 160, 129, 30, 3, 0]);
        assert_eq!(dispatch(DENSITY, &mut p, 0, 0), Some(1));
        assert_eq!(p[2], 160);
        p[..5].copy_from_slice(&[1920, 1080, 0, 0, 0]);
        assert_eq!(dispatch(VIDEO, &mut p, 0, 0), Some(1));
        assert_eq!(&p[6..8], &[253, 276]);
        p[1] = 0;
        assert_eq!(dispatch(TOUCH_WIDTH, &mut p, 0, 0), Some(1));
        assert_eq!(dispatch(TOUCH_HEIGHT, &mut p, 0, 0), Some(1));
        p[..5].copy_from_slice(&[800, 480, 0, 15, 0]);
        assert_eq!(dispatch(VIDEO, &mut p, 0, 0), Some(1));
        assert_eq!(&p[4..8], &[800, 465, 160, 129]);
        assert_eq!(&p[15..17], &[1920, 1080]);
    }
    #[test]
    fn no_hero_on_guard_or_an_unknown_first_tuple() {
        for (rate, guard) in [(60, 1), (59, 0)] {
            let mut p = panel();
            p[..7].copy_from_slice(&[1240, 720, 240, 167, rate, 3, guard]);
            assert_eq!(dispatch(WIDTH, &mut p, 0, 0), Some(1));
            assert_eq!(p[8] & 16, 0);
            p[..7].copy_from_slice(&[1920, 720, 240, 167, 60, 3, 0]);
            assert_eq!(dispatch(HEIGHT, &mut p, 0, 0), Some(1));
            assert_eq!(p[1], 720);
        }
    }
    #[test]
    fn motion_clamps_every_pointer_and_uses_the_measured_denominator() {
        let mut v = [0; 20];
        v[..4].copy_from_slice(&[1920, 1080, 1280, 720]);
        v[16..].copy_from_slice(&[640.0f32, 360.0, -0.5, 900.5].map(|n| n.to_bits() as i32));
        assert_eq!(map(&mut v), Some(1));
        assert_eq!(
            &v[4..16],
            &[640, 360, 960, 540, 0, 640, 360, 901, 0, 960, 540, 1080]
        );
        v[16] = f32::INFINITY.to_bits() as i32;
        v[17] = f32::NAN.to_bits() as i32;
        assert_eq!(map(&mut v), Some(3));
        assert_eq!(&v[6..8], &[1920, 0]);
        v[2] = 0;
        assert_eq!(map(&mut v), None);
    }
    #[test]
    fn one_shot_pause_window_and_exact_row() {
        for ms in [0, 999, 1000, 65_536, 4_294_967_295, 4_294_967_296, i64::MAX] {
            assert_eq!(seconds(ms), ms / 1000);
        }
        let mut when = [0; 2];
        assert_eq!(dispatch(ARM, &mut when, 1000, 0), Some(1));
        assert_eq!(when, [181, 0]);
        assert_eq!(dispatch(TAKE, &mut [49, 56, 49], 1000, 0), Some(1));
        assert_eq!(dispatch(TAKE, &mut [49, 56, 49], 181000, 0), Some(0));
        assert_eq!(dispatch(TAKE, &mut [48, 49, 56, 49], 1000, 0), Some(0));
        for (margin, result) in [(39, 0), (40, 1280), (41, 0)] {
            let mut row = [1240, 640, 40, 0, 640, 0, margin];
            assert_eq!(dispatch(ROW, &mut row, 0, 0), Some(result));
        }
    }
}
