// SPDX-License-Identifier: GPL-3.0-or-later
//! Publication state shared by AA and CarPlay. The wheel integrator is in
//! tunnel.rs. A successful phone write seeds this state, never a timer tick.
//! The adapter holds its own lock and retains all owner and receiver handles.
use d_kitkat_rt::{numeric_fields, numeric_line::Line};

const RUN: usize = 3;
const PREPARE: usize = 4;
const APPROACH: usize = 5;
const SPENT: usize = 6;
const MODE: usize = 7;
const REV: usize = 8;
const END: usize = 9;
const MEASURED: usize = 10;
const PAINT: usize = 12;
const WAITED: usize = 14;
const LAST_RUN: usize = 16;
const TRACE: usize = 18;
const HUD: usize = 20;
const TICK: i32 = 250;
const RAW: usize = 0;
const SENT: usize = 1;
const UNKNOWN: usize = 2;
type State = [i32; 29];
#[inline(always)]
fn clock(s: &State, k: usize) -> Option<i64> {
    let [lo, hi] = s.get(k..)?.first_chunk::<2>()?;
    Some((i64::from(*hi) << 32) | i64::from(*lo as u32))
}
#[inline(always)]
fn store(s: &mut State, k: usize, n: i64) -> Option<()> {
    *s.get_mut(k..)?.first_chunk_mut::<2>()? = [n as i32, (n >> 32) as i32];
    Some(())
}
fn within(now: i64, at: i64, limit: i64) -> bool {
    now >= at && now.saturating_sub(at) <= limit
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, at: i64) -> Option<i32> {
    if op == 211 {
        let &[meters, _, _] = &*data else { return None };
        let mut raw = [(meters as f32).to_bits() as i32,0,0,-1];
        super::standard::distance(&mut raw)?;
        let t = raw[3];
        if t < 0 { data.copy_from_slice(&[0,0,meters]); }
        else { data.copy_from_slice(&[1,t%10,t/10]); }
        return Some(1);
    }
    if matches!(op, 144 | 145) {
        return render(op, data, now, at);
    }
    let s: &mut State = data.try_into().ok()?;
    let (a, b, c) = (s[22], s[23], s[24]);
    let observed = clock(s, MEASURED)?;
    let position = (1..=1_000_000).contains(&a) && at > 0 && now >= at;
    let fresh = s[RUN] == 1 && s[PREPARE] == 0 && within(now, clock(s, LAST_RUN)?, 1000);
    Some(match op {
        // 0 reject, 1 fresh receipt, 2 refine existing wheel estimate,
        // 3 possible replay of an identical short-turn position.
        130 => {
            if !position || b & 3 == 0 {
                0
            } else if s[APPROACH] == 1 && b & 4 != 0 && a == s[RAW] && at == observed && fresh {
                3
            } else if s[APPROACH] != 0 || s[PREPARE] != 0 || b & 4 == 0 {
                1
            } else {
                2
            }
        }
        131 => {
            s[PREPARE] = 1;
            s[REV] = s[REV].wrapping_add(1);
            if a == 3 {
                s[SENT]
            } else {
                0
            }
        }
        132 => {
            if !position || s[PREPARE] != 1 || c != 1 {
                return Some(0);
            }
            s[PREPARE] = 0;
            if s[RAW] != a && at >= observed {
                store(s, MEASURED, at)?;
                s[RAW] = a;
                s[SPENT] = 0;
                store(s, WAITED, 0)?;
            }
            s[UNKNOWN] = -1;
            s[SENT] = if b > 0 { b } else { a };
            if s[APPROACH] != 1 || b < 0 {
                store(s, PAINT, now)?;
            }
            if s[RUN] == 1 {
                2
            } else {
                1
            }
        }
        133 => i32::from(s[SPENT] == 0 && observed > 0 && within(now, observed, 3000)),
        134 if matches!(a, 0 | 1) => {
            if s[RUN] == 0 {
                s[MODE] = -1;
            }
            s[RUN] = 1;
            s[APPROACH] = a;
            1
        }
        135 => {
            s[SPENT] = i32::from(s[APPROACH] == 0);
            s[APPROACH] = 0;
            s[RUN] = 0;
            1
        }
        136 => match a {
            0 => i32::from(fresh),
            1 => i32::from(s[SPENT] == 1 && b != 0 && now.saturating_sub(observed) > 30_000),
            _ => return None,
        },
        137 if s[RUN] == 1 => {
            store(s, LAST_RUN, now)?;
            TICK
        }
        // Replacement pending: refusing a timer is never a grant to clear.
        138 => {
            if s[PREPARE] != 0 || b != 0 {
                store(s, WAITED, now)?;
            } else if now.saturating_sub(clock(s, WAITED)?) >= 500 {
                store(s, WAITED, 0)?;
            }
            if clock(s, WAITED)? != 0 {
                s[END] = a;
                TICK
            } else {
                i32::from(a == 6)
            }
        }
        // Keep the exact, unconfirmed wire value until a different value
        // arrives. A partial exception is not a request to send the same one.
        139 => {
            if b < -1 {
                0
            } else if b == -1 {
                if s[UNKNOWN] < 0 {
                    s[MODE] = -1;
                }
                s[UNKNOWN] = a;
                1
            } else {
                s[UNKNOWN] = -1;
                if b > 0 {
                    3
                } else {
                    2
                }
            }
        }
        140 => {
            if a & 2 != 0 && s[UNKNOWN] < 0 {
                s[SENT] = b;
            }
            if a & 1 != 0 {
                store(s, PAINT, now)?;
            }
            1
        }
        141 => {
            if s[MODE] == a && within(now, clock(s, TRACE)?, 4999) {
                0
            } else {
                s[MODE] = a;
                store(s, TRACE, now)?;
                1
            }
        }
        142 => {
            if a >= 0 && within(now, clock(s, HUD)?, 999) {
                0
            } else {
                store(s, HUD, now)?;
                1
            }
        }
        143 => i32::from(a >= 0 && (a != 0 || at >= 0) && b == 1),
        208 => {
            // Never retry a lost ACK for an identical *displayed* distance,
            // even if a wheel tick has changed the unrounded value.
            if !matches!(b,1..=2|4..) || !(0..=1_000_000).contains(&a) {
                return Some(0);
            }
            let mut display = [(a as f32).to_bits() as i32, 0, c, -1];
            let ok = super::standard::distance(&mut display)? == 1;
            let [_, unit, amount, hud] = display;
            let (value, encoded) = if ok && unit == 1 {
                (amount as f32 / 10.0, amount.checked_mul(100)?)
            } else {
                let meters = if ok && amount != 0 { amount } else { a };
                (meters as f32, meters)
            };
            s[22] = if ok { unit } else { 0 };
            s[23] = value.to_bits() as i32;
            s[24] = encoded;
            // Compute both outputs from the same float. At 950..999 m the
            // main channel may show 1 km while the HUD still shows metres.
            let [u, tenths, whole, meters] = if hud < 0 { [0, 0, a, a] }
                else { [1, hud % 10, hud / 10, hud.wrapping_mul(100)] };
            s[25] = u;
            s[26] = tenths;
            s[27] = whole;
            s[28] = meters;
            if s[UNKNOWN] == encoded { 1 } else { 2 }
        }
        // Timer dispatch: wait for replacement, abandon, advance or
        // complete. The VM rechecks object identity around each Binder call.
        209 => match a {
            0 if s[RUN] == 0 => i32::from(clock(s, WAITED)? != 0 && b == 3),
            0 if s[PREPARE] != 0 || b & 1 == 0 || s[APPROACH] == 0 && b & 2 == 0 => 2,
            0 => 3,
            1 => i32::from(s[RUN] == 0 && clock(s,WAITED)? == 0 && b == 7),
            2 => i32::from(if s[APPROACH] != 0 { b >= 5 } else { c == 1 }),
            3 => i32::from(s[APPROACH] == 0 && b == 1 && fresh),
            4 if fresh && s[SENT] > 0 => s[SENT],
            4 => -1,
            _ => return None,
        },
        210 => {
            let next = s[REV].wrapping_add(1);
            s.fill(0);
            s[REV] = next;
            1
        }
        _ => return None,
    })
}

fn render(op: i32, data: &mut [i32], now: i64, since: i64) -> Option<i32> {
    let (&[role, event, near, d, raw, lo, hi, list, distance, main], _) =
        data.split_first_chunk::<10>()?;
    if !matches!(role, 1 | 2) {
        return None;
    }
    let mut buf = [0u8; 160];
    let mut line = Line(&mut buf, 0);
    if op == 144 {
        let heard = (i64::from(hi) << 32) | i64::from(lo as u32);
        let age = |stamp| now.saturating_sub(stamp).clamp(0, 600_000) as i32;
        numeric_fields!(line, "tunnelhud v=1 role=" => role, " ev=" => event, " near=" => near,
            " d=" => d.clamp(0, 1_000_000), " raw=" => raw.clamp(0, 1_000_000),
            " age=" => age(since), " heard=" => age(heard), " list=" => list,
            " dist=" => distance, " main=" => main);
    } else {
        line.field(
            if near == 1 {
                b"nearturn v=1 role="
            } else {
                b"tunnelmotion v=1 role="
            },
            role,
        )?;
        numeric_fields!(line, " mode=" => event, " kmh=" => d, " raw=" => raw,
            " left=" => lo.max(0), " travel=" => hi,
            " inside=" => i32::from(near == 0 && list == 1), " unconfirmed=" => distance);
    }
    line.pack(data.get_mut(30..)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn event(s: &mut State, op: i32, a: i32, b: i32, x: i64, y: i64) -> i32 {
        s[22] = a;
        s[23] = b;
        s[24] = 1;
        dispatch(op, s, x, y).unwrap()
    }
    #[test]
    fn tunnel_cluster_rounding_and_ack_are_one_transaction() {
        let mut s = [0;29];
        for m in [1, 48, 499, 995, 999, 1000, 1049, 1050, 40000, 1_000_000] {
            for rounded in [0,1] {
                s[UNKNOWN] = -1;
                s[22..25].copy_from_slice(&[m,4,rounded]);
                assert_eq!(dispatch(208,&mut s,0,0),Some(2));
                let [unit, bits, wire]: [i32;3] = s[22..25].try_into().unwrap();
                let mut shown = [(m as f32).to_bits() as i32,0,rounded,-1];
                let ok = super::super::standard::distance(&mut shown).unwrap()==1;
                let expected = if ok && shown[1]==1 { shown[2]*100 }
                    else if ok && shown[2]!=0 { shown[2] } else { m };
                assert_eq!(wire, expected);
                let mut hud = [m, 0, 0];
                assert_eq!(dispatch(211, &mut hud, 0, 0), Some(1));
                assert_eq!(s[25..28], hud);
                assert_eq!(super::super::tunnel_relay::dispatch(149, &mut hud, 0, 0), Some(s[28]));
                assert_eq!(f32::from_bits(bits as u32), if unit==1 { shown[2] as f32/10.0 } else { expected as f32 });
                s[UNKNOWN]=wire;
                s[22..25].copy_from_slice(&[m,4,rounded]);
                assert_eq!(dispatch(208,&mut s,0,0),Some(1));
            }
        }
        for shape in [0,3,-1] {
            s[22..25].copy_from_slice(&[50,shape,1]);
            assert_eq!(dispatch(208,&mut s,0,0),Some(0));
        }
        s[REV]=i32::MAX;
        assert_eq!(dispatch(210,&mut s,0,0),Some(1));
        assert_eq!(s[REV],i32::MIN);
    }

    #[test]
    fn honour_phone_timestamps_and_never_seed_from_a_paint() {
        let mut s = [0; 29];
        let t = 1i64 << 33;
        assert_eq!(event(&mut s, 132, 45, -1, t, t), 0);
        assert_eq!(event(&mut s, 130, 45, 1, t, t + 1), 0);
        assert_eq!(event(&mut s, 130, 45, 1, t, t), 1);
        event(&mut s, 131, 1, 0, t, t);
        assert_eq!(event(&mut s, 132, 45, -1, t, t), 1);
        assert_eq!(event(&mut s, 133, 0, 0, t + 3000, 0), 1);
        assert_eq!(event(&mut s, 133, 0, 0, t + 3001, 0), 0);
        event(&mut s, 134, 0, 0, t, t);
        event(&mut s, 137, 0, 0, t, t);
        assert_eq!(event(&mut s, 136, 0, 0, t + 1000, 0), 1);
        assert_eq!(event(&mut s, 136, 0, 0, t + 1001, 0), 0);
        event(&mut s, 139, 30, -1, t, t);
        event(&mut s, 140, 3, 30, t + 500, t);
        assert_eq!(s[SENT], 45);
        event(&mut s, 139, 20, 0, t, t);
        event(&mut s, 140, 3, 20, t + 1000, t);
        assert_eq!(s[SENT], 20);
        assert_eq!(clock(&s, MEASURED), Some(t));
        event(&mut s, 135, 0, 0, t, t);
        assert_eq!(event(&mut s, 136, 1, 8, t + 30000, 0), 0);
        assert_eq!(event(&mut s, 136, 1, 8, t + 30001, 0), 1);
        assert_eq!(event(&mut s, 136, 1, 0, t + 30001, 0), 0);
    }
    #[test]
    fn handoff_delay_never_conflates_wait_and_clear() {
        let mut s = [0; 29];
        assert_eq!(event(&mut s, 138, 6, 1, 500, 0), 250);
        assert_eq!(event(&mut s, 138, 6, 0, 999, 0), 250);
        assert_eq!(event(&mut s, 138, 6, 0, 1000, 0), 1);
        assert_eq!(event(&mut s, 138, 5, 0, 1000, 0), 0);
        assert_eq!(event(&mut s, 143, 0, 1, 0, -1), 0);
        assert_eq!(event(&mut s, 143, 1, 0, 0, -1), 0);
        assert_eq!(event(&mut s, 143, 0, 1, 0, 500), 1);
        assert_eq!(dispatch(145, &mut [1; 9], 10, 10), None);
    }
}
