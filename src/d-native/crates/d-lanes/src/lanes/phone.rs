// SPDX-License-Identifier: GPL-3.0-or-later
//! AA·CarPlay의 차선 한 묶음을 모두 검증한 뒤에만 JNI로 내보낸다.
use super::{aa_step_hint, encode, family, only_arrow, phone_symbol, Directions};

const MAX_LANES: usize = 16;
const MAX_DIRECTIONS: usize = 16;
const MAX_CP_LANES: usize = 8;
const STATE_START: usize = 3;
const ARROWS_START: usize = STATE_START + MAX_LANES;
pub(crate) const AA_INPUT_BYTES: usize = MAX_LANES * (1 + MAX_DIRECTIONS);
pub(crate) const CP_FRAME_BYTES: usize = ARROWS_START + 3 * MAX_CP_LANES;
const FRAME_BYTES: usize = ARROWS_START + 3 * MAX_LANES;
const DIM: i32 = 1;
const HIGHLIGHT: i32 = 2;

/// One pass over the actual phone output. Preserve the recommendation
/// mask on OEM extensions but keep unrecognized shapes out of diagnostics.
pub(crate) fn summary(bytes: &[u8]) -> Option<i32> {
    let [0xf1, n @ 0..=16, _, rest @ ..] = bytes else {
        return None;
    };
    let (states, codes) = rest.split_at_checked(16)?;
    let rows = codes.as_chunks::<3>().0.get(..usize::from(*n))?;
    let mut facts = 0i32;
    for (&state, row) in states.iter().zip(rows) {
        for (index, &code) in row.iter().enumerate() {
            if code == 0 {
                continue;
            }
            if !phone_symbol(code) {
                facts |= 1 << 24;
            }
            facts = facts.wrapping_add(1 << 8);
            if (state >> (index << 1)) & 3 == 2 {
                facts = facts.wrapping_add(1 << 16);
                let f = family(code);
                if f != 0 {
                    facts |= 1 << f;
                }
            }
        }
    }
    Some(facts)
}

/// Consume the low status byte and explicit highlights separately from
/// the OEM encoder. A rejected callback invalidates the complete strip.
pub(crate) fn compose(frame: &mut [u8], status: &[i32], rows: [&[i32]; 3]) -> i32 {
    let [0xf1, n @ 1..=8, ..] = frame else {
        return -1;
    };
    let mut metadata = 0u64;
    for k in 0..usize::from(*n) {
        let item = status.get(k).copied().unwrap_or(0);
        if item & 0x30000 == 0x30000 {
            return match (item >> 18) & 7 {
                reason @ 1..=4 => reason,
                _ => 8,
            };
        }
        let raw = (item >> 8) & 255;
        let mut info = if item & 0x10000 != 0 && raw <= 3 {
            raw << 3
        } else {
            0
        };
        for (slot, row) in rows.iter().enumerate() {
            if row.get(k).is_some_and(|v| v & 0x100 != 0) {
                info |= 1 << slot;
            }
        }
        metadata |= (info as u64) << (k << 3);
    }
    let hint = status.first().map_or(0, |v| (v >> 24) & 15);
    if cp_frame(frame, metadata, hint).is_some() {
        0
    } else {
        9
    }
}

pub(crate) use d_common::lane_signal::aa_arrow;

fn aa_row(row: &[u8]) -> Option<Directions> {
    let mut dirs = Directions::default();
    for &value in row {
        // AA 원래 모양과 추천 필드의 미전송/명시적 거부/명시적 추천을 구분한다.
        let arrow = aa_arrow(i32::from(value & 15));
        let colour = match value >> 4 {
            0 => 1,
            1 => 3,
            2 => 2,
            _ => return None,
        };
        dirs.add(arrow, colour)?;
    }
    // 두 U턴을 합치고 중복을 제거한 뒤 세 방향까지 표현할 수 있다.
    (dirs.all().count_ones() <= 3).then_some(dirs)
}

/// 차선마다 방향 수 한 바이트, 이어서 각 방향 한 바이트. 빈 차선은 허용하지 않는다.
/// 전체 차선에서 추천이 하나라도 있어야 명시적 비추천을 회색으로 구분한다.
pub(crate) fn aa_frame(mut input: &[u8], kind: i32, options: i32) -> Option<[u8; FRAME_BYTES]> {
    if input.is_empty() || input.len() > AA_INPUT_BYTES || options & !(DIM | HIGHLIGHT) != 0 {
        return None;
    }
    let mut rows = [Directions::default(); MAX_LANES];
    let mut count = 0u8;
    let mut recommendations = 0u8;
    while let Some((&size, remaining)) = input.split_first() {
        if !(1..=MAX_DIRECTIONS).contains(&usize::from(size)) {
            return None;
        }
        let (row, rest) = remaining.split_at_checked(usize::from(size))?;
        let dirs = aa_row(row)?;
        *rows.get_mut(usize::from(count))? = dirs;
        recommendations |= dirs.cyan;
        count = count.wrapping_add(1);
        input = rest;
    }
    let mut hint = aa_step_hint(kind, 0, 0) as u8;
    if hint == 0 && recommendations.is_power_of_two() {
        hint = only_arrow(recommendations);
    }
    let mut result = [0u8; FRAME_BYTES];
    let [tag, lanes, _, data @ ..] = &mut result;
    *tag = 0xf1;
    *lanes = count;
    let (states, codes) = data.split_at_mut_checked(MAX_LANES)?;
    let slots = states.iter_mut().zip(codes.as_chunks_mut::<3>().0);
    for (index, (mut dirs, (state, code))) in
        rows.into_iter().zip(slots).take(count.into()).enumerate()
    {
        if options & DIM == 0 || recommendations == 0 {
            dirs.white |= dirs.grey;
            dirs.grey = 0;
        }
        if options & HIGHLIGHT == 0 {
            dirs.white |= dirs.cyan;
            dirs.cyan = 0;
        }
        (*state, *code) = encode(&dirs, index as i32, count.into(), hint, false)?;
    }
    Some(result)
}

/// 하위 바이트부터 차선별로 원래 순서의 강조 세 비트와 item 1 상태+1 두 비트를 받는다.
/// 입력의 빈 슬롯에 붙은 강조는 건너뛴다. 유효한 강조가 전혀 없으면 다른 방향을 낮추지 않는다.
fn cp_row(codes: &[u8; 3], info: u8) -> Option<Directions> {
    if info & !31 != 0 {
        return None;
    }
    let mut marked = 0;
    for (&arrow, flag) in codes.iter().zip([1, 2, 4]) {
        if arrow != 0 {
            marked |= info & flag;
        }
    }
    let mut dirs = Directions::default();
    for (&arrow, flag) in codes.iter().zip([1, 2, 4]) {
        if arrow == 0 {
            continue;
        }
        let colour = match info >> 3 {
            1 => 3,
            2 | 3 if marked != 0 && marked & flag == 0 => 3,
            3 if marked & flag != 0 => 2,
            _ => 1,
        };
        dirs.add(arrow, colour)?;
    }
    (dirs.all() != 0).then_some(dirs)
}

/// frame은 JNI에서 읽어 온 비공개 사본이다. 호출자는 성공할 때만 결과를 반영한다.
pub(crate) fn cp_frame(frame: &mut [u8], metadata: u64, hint: i32) -> Option<()> {
    let [0xf1, count @ 1..=8, pocket, data @ ..] = frame else {
        return None;
    };
    if !(0..=8).contains(&hint) || data.len() < CP_FRAME_BYTES - STATE_START {
        return None;
    }
    let count = *count;
    *pocket = 0;
    let (states, codes) = data.split_at_mut_checked(MAX_LANES)?;
    let slots = states.iter_mut().zip(codes.as_chunks_mut::<3>().0);
    for (index, ((state, code), info)) in slots
        .zip(metadata.to_le_bytes())
        .take(count.into())
        .enumerate()
    {
        let dirs = cp_row(code, info)?;
        (*state, *code) = encode(&dirs, index as i32, count.into(), hint as u8, false)?;
    }
    Some(())
}
