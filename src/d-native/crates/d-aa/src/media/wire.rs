// SPDX-License-Identifier: GPL-3.0-or-later
//! AA MediaOptions is also field 4 of START. Time values are Duration
//! messages, not integers in milliseconds. Reject a bad update as a unit.
use crate::protobuf::{Reader, Wire};

pub(super) const START: u16 = 0x8001;
pub(super) const OPTIONS: u16 = 0x8014;
pub(super) const FOCUS: u16 = 0x8015;

#[derive(Debug, Default, Copy, Clone, PartialEq, Eq)]
pub(super) struct Options {
    pub(super) limit: i32,
    pub(super) sync: bool,
    pub(super) tolerance: i32,
    pub(super) period: i32,
    pub(super) audio_max: i32,
    pub(super) video_max: i32,
    pub(super) weight: u32,
    pub(super) offset: i32,
    pub(super) stats: bool,
    pub(super) stats_period: i32,
    pub(super) timing: Option<bool>,
    pub(super) min: i32,
    pub(super) max: i32,
}

fn number(field: Wire<'_>) -> Option<u32> {
    match field {
        Wire::Var(x) => u32::try_from(x).ok(),
        _ => None,
    }
}

fn boolean(field: Wire<'_>) -> Option<bool> {
    match number(field)? {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn duration(mut r: Reader<'_, '_>, signed: bool) -> Option<i32> {
    let (mut s, mut ns) = (0, 0);
    while !r.buf.is_empty() {
        let (key, w) = r.next(6)?;
        if !matches!(key, 1 | 2) {
            continue;
        }
        let Wire::Var(raw) = w else { return None };
        let n = i32::try_from(raw as i64).ok()?;
        if key == 1 {
            s = n;
        } else {
            ns = n;
        }
    }
    if !(-60..=60).contains(&s)
        || ns.unsigned_abs() >= 1_000_000_000
        || !signed && (s < 0 || ns < 0)
        || s != 0 && ns != 0 && s.is_negative() != ns.is_negative()
    {
        return None;
    }
    Some(s.wrapping_mul(1000).wrapping_add(ns / 1_000_000))
}

fn options(mut r: Reader<'_, '_>) -> Option<Options> {
    let mut opt = Options::default();
    while !r.buf.is_empty() {
        let (key, field) = r.next(0x3ffe)?;
        match key {
            1 => opt.limit = duration(r.message(field)?, false)?,
            2 => opt.sync = boolean(field)?,
            3 => opt.tolerance = duration(r.message(field)?, false)?,
            4 => opt.period = duration(r.message(field)?, false)?,
            5 => opt.audio_max = duration(r.message(field)?, false)?,
            6 => opt.video_max = duration(r.message(field)?, false)?,
            7 => opt.weight = number(field)?,
            8 => opt.offset = duration(r.message(field)?, true)?,
            9 => opt.stats = boolean(field)?,
            10 => opt.stats_period = duration(r.message(field)?, false)?,
            11 => opt.timing = Some(boolean(field)?),
            12 => opt.min = duration(r.message(field)?, false)?,
            13 => opt.max = duration(r.message(field)?, false)?,
            _ => {}
        }
    }
    (opt.min <= opt.max
        && opt.limit <= 5000
        && opt.offset.unsigned_abs() <= 500
        && opt.weight <= 1000)
        .then_some(opt)
}

pub(super) fn focus(buf: &[u8]) -> Option<u8> {
    let mut budget = 8;
    let mut r = Reader::new(buf, &mut budget);
    let mut focus = None;
    while !r.buf.is_empty() {
        let (id, field) = r.next(2)?;
        if id == 1 {
            focus = Some(match number(field)? {
                n @ 0..=2 => n as u8,
                _ => return None,
            });
        }
    }
    focus
}

pub(super) fn parse(kind: u16, buf: &[u8]) -> Option<(Option<u32>, Options)> {
    if buf.is_empty() || buf.len() > 768 {
        return None;
    }
    let mut budget = 80;
    let mut r = Reader::new(buf, &mut budget);
    if kind == OPTIONS {
        return Some((None, options(r)?));
    }
    if kind != START {
        return None;
    }
    let (mut id, mut config, mut opt) = (None, None, Options::default());
    while !r.buf.is_empty() {
        let (key, field) = r.next(30)?;
        match key {
            1 => id = Some(number(field)?),
            2 => config = Some(number(field)?),
            3 => {
                number(field)?;
            }
            4 => opt = options(r.message(field)?)?,
            _ => {}
        }
    }
    config?;
    Some((Some(id?), opt))
}
