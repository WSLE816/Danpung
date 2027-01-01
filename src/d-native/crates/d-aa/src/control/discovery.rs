// SPDX-License-Identifier: GPL-3.0-or-later
//! Service discovery, PRIMARY group updates and companion properties. Field
//! order is part of the comparison with the receiver's existing SDP entries.

use super::{
    catalog::{
        available, Layout, Limits,
        Pair::{self, *},
        GLOBAL, SEAT,
    },
    encode::Writer,
};

pub(super) const MAX_ENTRY: usize = 4096;

/// Check the TX tap's envelope independently of the declaration writer.
/// The caller checks the mark and every digit, including those outside this prefix.
pub(super) fn valid_header(hex: &[u8], digits: usize) -> bool {
    if !(8..=60_000).contains(&digits) || digits & 1 != 0 || !hex.starts_with(b"0a") {
        return false;
    }
    let mut length = 0usize;
    let mut rest = hex.get(2..).unwrap_or_default();
    for shift in [0, 7, 14] {
        let [a, b, tail @ ..] = rest else {
            return false;
        };
        let nibble = |c: u8| {
            if c <= b'9' {
                c.wrapping_sub(b'0')
            } else {
                c.wrapping_sub(b'a' - 10)
            }
        };
        let byte = (nibble(*a) << 4) | nibble(*b);
        length |= usize::from(byte & 127) << shift;
        if byte < 128 {
            let header = hex.len().saturating_sub(tail.len());
            return tail.starts_with(b"080d")
                && header.saturating_add(length.saturating_mul(2)) == digits;
        }
        rest = tail;
    }
    false
}

#[derive(Clone, Copy)]
pub(super) struct Session {
    pub(super) enabled: i32,
    pub(super) limits: Limits,
}

fn area(w: &mut Writer<'_>, pair: Pair) -> Option<()> {
    match pair.area() {
        GLOBAL => w.number(1, 0),
        area => {
            // A packed list of individual powers of two, not an aggregate mask.
            let bits = pair.bits();
            let parts = if bits == 5 { [1, 4] } else { [bits as u8, 0] };
            w.bytes(
                if area == SEAT { 2 } else { 3 },
                parts.get(..bits.count_ones() as usize)?,
            )
        }
    }
}

pub(super) fn property(w: &mut Writer<'_>, pair: Pair) -> Option<()> {
    w.message(2, |w| area(w, pair))?;
    w.number(1, pair.id())
}

fn group(w: &mut Writer<'_>, layout: &Layout, enabled: i32) -> Option<()> {
    for &pair in layout.controls()?.iter().rev() {
        w.message(2, |w| {
            // Side affinity 1 is unaligned: the phone balances these controls
            // between rails. Use explicit affinities independently of seat bits.
            w.number(6, if layout.driver(pair) { 2 } else { 3 })?;
            if layout.smart(pair) {
                w.number(5, 1)?;
            }
            w.number(4, i32::from(enabled & pair.mask() != 0))?;
            w.message(1, |w| {
                let associated = match pair {
                    DriverTemp | PassengerTemp => Some(Units),
                    Fan if layout.has(Auto) => Some(Auto),
                    Direction => Some(Directions),
                    _ => None,
                };
                if let Some(other) = associated {
                    w.message(3, |w| property(w, other))?;
                }
                w.message(1, |w| property(w, pair))
            })
        })?;
    }
    w.number(1, 1)
}

fn related(pair: Pair, mask: i32) -> impl DoubleEndedIterator<Item = Pair> {
    // Read-only companions are not actuator positions, but still describe one area.
    available()
        .filter(move |p| p.mask() & mask != 0)
        .chain((mask == 0).then_some(pair))
}

fn config(w: &mut Writer<'_>, layout: &Layout, pair: Pair, session: Session) -> Option<()> {
    let mask = pair.group_mask() & layout.declared;
    let kind = pair.value_kind();
    for zone in related(pair, mask).rev() {
        w.message(7, |w| {
            if let Some((min, max)) = session.limits.range(zone) {
                w.message(3, |w| w.value(kind, min))?;
                w.message(2, |w| w.value(kind, max))?;
            }
            w.message(1, |w| area(w, zone))
        })?;
    }
    if matches!(pair, DriverTemp | PassengerTemp) {
        w.message(6, |w| {
            for value in session.limits.temperature_config().into_iter().rev() {
                w.var(value)?;
            }
            Some(())
        })?;
    } else if pair == Units {
        w.bytes(6, &[48])?;
    }
    w.number(5, pair.area())?;
    for zone in related(pair, mask).rev() {
        w.message(4, |w| area(w, zone))?;
    }
    let read_only = mask == 0 || (pair == Power && !layout.has(Fan));
    w.number(3, if read_only { 1 } else { 3 })?;
    let wire_type = match kind {
        1 => 1, // int
        2 => 3, // float
        3 => 2, // bool
        6 => 7, // packed ints
        _ => return None,
    };
    w.number(2, wire_type)?;
    w.number(1, pair.id())
}

fn listed(layout: &Layout, pair: Pair) -> bool {
    layout.has(pair) && (layout.declared & pair.group_mask()).trailing_zeros() == pair as u32
}

/// Shared by service discovery and the diagnostic counters. Ventilation and
/// heating on the same seat share one property even on opposite rails.
pub(super) fn config_count(layout: &Layout) -> i32 {
    let base = if layout.has(Direction) { 3i32 } else { 2i32 };
    base.saturating_add(available().filter(|&pair| listed(layout, pair)).count() as i32)
}

fn descriptor(w: &mut Writer<'_>, layout: &Layout, session: Session) -> Option<()> {
    w.message(2, |w| {
        w.number(4, 1)?;
        w.message(3, |w| group(w, layout, session.enabled))
    })?;
    for p in [Ignition, Units, Directions] {
        if p != Directions || layout.has(Direction) {
            w.message(1, |w| config(w, layout, p, session))?;
        }
    }
    // Emit a property once at its lowest declared slot. Areas are still listed separately.
    for p in available().rev() {
        if listed(layout, p) {
            w.message(1, |w| config(w, layout, p, session))?;
        }
    }
    Some(())
}

pub(super) fn write(
    w: &mut Writer<'_>,
    operation: i32,
    layout: &Layout,
    session: Session,
) -> Option<()> {
    match operation {
        1 => group(w, layout, session.enabled),
        2 => descriptor(w, layout, session),
        13 => w.message(1, |w| {
            w.message(15, |w| descriptor(w, layout, session))?;
            w.number(1, 13)
        }),
        0x8007 => {
            w.message(1, |w| group(w, layout, session.enabled))?;
            w.prepend(&[0x80, 7])
        }
        _ => None,
    }
}
