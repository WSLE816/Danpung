// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 역참조(`0xA0..=0xC4`) 폭탄 방어를 갖춘 무할당 `#![no_std]` OPACK 검증·판독·인코더.

/// 최대 중첩 깊이(KitKat 128 KiB Dalvik 스택 보호를 위해 루트 `value()` = 깊이 1, 최대 32).
pub const MAX_DEPTH: usize = 32;
/// 단일 OPACK 문서 검증 시 허용하는 최대 항목 방문 횟수.
pub const MAX_VISITS: usize = 32_768;
/// 역참조 실체화를 포함한 누적 출력 바이트 예산(2 MiB).
pub const MAX_OUTPUT_BYTES: usize = 2 * 1024 * 1024;
/// 역참조 테이블에 기록하는 최대 리프 항목 슬롯 수.
pub const MAX_REMEMBERED: usize = 4_096;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OpackError {
    UnexpectedEof,
    TrailingBytes,
    InvalidTag(u8),
    InvalidBackRef,
    BackRefLimit,
    Depth,
    Budget,
    Utf8,
    Length,
    NotADict,
    Capacity,
}

/// 검증된 OPACK 문서의 스칼라·컨테이너 값 뷰.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum OpackValue<'a> {
    Null,
    Bool(bool),
    Int(i64),
    Float32(f32),
    Float64(f64),
    Uuid(&'a [u8; 16]),
    Str(&'a str),
    Data(&'a [u8]),
    Array { raw: &'a [u8] },
    Dict { raw: &'a [u8] },
}

impl<'a> OpackValue<'a> {
    #[must_use]
    pub const fn as_i64(self) -> Option<i64> {
        match self {
            Self::Int(n) => Some(n),
            _ => None,
        }
    }

    #[must_use]
    pub const fn as_str(self) -> Option<&'a str> {
        match self {
            Self::Str(s) => Some(s),
            _ => None,
        }
    }

    #[must_use]
    pub const fn as_data(self) -> Option<&'a [u8]> {
        match self {
            Self::Data(d) => Some(d),
            _ => None,
        }
    }
}

/// 루트 사전의 원문 키-값 쌍 엔트리.
#[derive(Clone, Copy, Debug)]
pub struct OpackEntry<'a> {
    pub key: OpackValue<'a>,
    pub key_raw: &'a [u8],
    pub value: OpackValue<'a>,
    pub value_raw: &'a [u8],
}

/// 검증을 마친 무할당 OPACK 문서 뷰(외부 스크래치 테이블 참조, 스택 복사 없음).
#[derive(Clone, Copy, Debug)]
pub struct OpackDocRef<'a, 's> {
    buf: &'a [u8],
    seen: &'s [u32],
    seen_len: usize,
    total_remembered: usize,
}

/// 검증을 마친 무할당 OPACK 문서 뷰(소유형, 호스트·단위 테스트 호환용).
#[derive(Debug)]
pub struct OpackDoc<'a> {
    buf: &'a [u8],
    seen: [u32; MAX_REMEMBERED],
    seen_len: usize,
    total_remembered: usize,
}

fn read_le_unsigned(buf: &[u8], at: &mut usize, width: usize) -> Result<u64, OpackError> {
    if !(1..=8).contains(&width) {
        return Err(OpackError::Length);
    }
    let end = at.checked_add(width).ok_or(OpackError::UnexpectedEof)?;
    let slice = buf.get(*at..end).ok_or(OpackError::UnexpectedEof)?;
    *at = end;
    let mut acc = 0u64;
    for (i, &b) in slice.iter().enumerate() {
        let shift = u32::try_from(i.saturating_mul(8)).map_err(|_| OpackError::Length)?;
        acc |= u64::from(b).checked_shl(shift).unwrap_or(0);
    }
    Ok(acc)
}

fn read_var_len(buf: &[u8], at: &mut usize, tag: u8, base: u8) -> Result<usize, OpackError> {
    let delta = tag.checked_sub(base).ok_or(OpackError::InvalidTag(tag))?;
    if delta <= 0x20 {
        return Ok(usize::from(delta));
    }
    let width = usize::from(delta.wrapping_sub(0x20));
    let raw = read_le_unsigned(buf, at, width)?;
    let len = usize::try_from(raw).map_err(|_| OpackError::Length)?;
    if len > buf.len().saturating_sub(*at) {
        return Err(OpackError::Length);
    }
    Ok(len)
}

struct WalkState<'a, 's> {
    buf: &'a [u8],
    at: usize,
    depth: usize,
    visits: usize,
    output_bytes: usize,
    seen: &'s mut [u32; MAX_REMEMBERED],
    seen_len: usize,
    total_remembered: usize,
}

impl<'a, 's> WalkState<'a, 's> {
    fn take_byte(&mut self) -> Result<u8, OpackError> {
        let b = *self.buf.get(self.at).ok_or(OpackError::UnexpectedEof)?;
        self.at = self.at.checked_add(1).ok_or(OpackError::UnexpectedEof)?;
        Ok(b)
    }

    fn advance(&mut self, n: usize) -> Result<&'a [u8], OpackError> {
        let end = self.at.checked_add(n).ok_or(OpackError::UnexpectedEof)?;
        let slice = self.buf.get(self.at..end).ok_or(OpackError::UnexpectedEof)?;
        self.at = end;
        Ok(slice)
    }

    fn charge(&mut self, bytes: usize) -> Result<(), OpackError> {
        self.visits = self.visits.checked_add(1).ok_or(OpackError::Budget)?;
        if self.visits > MAX_VISITS {
            return Err(OpackError::Budget);
        }
        self.output_bytes = self
            .output_bytes
            .checked_add(bytes)
            .ok_or(OpackError::Budget)?;
        if self.output_bytes > MAX_OUTPUT_BYTES {
            return Err(OpackError::Budget);
        }
        Ok(())
    }

    fn remember(&mut self, start_offset: usize) -> Result<(), OpackError> {
        if self.seen_len < MAX_REMEMBERED {
            let off_u32 = u32::try_from(start_offset).map_err(|_| OpackError::Budget)?;
            if let Some(slot) = self.seen.get_mut(self.seen_len) {
                *slot = off_u32;
            }
            self.seen_len = self.seen_len.saturating_add(1);
        }
        self.total_remembered = self
            .total_remembered
            .checked_add(1)
            .ok_or(OpackError::Budget)?;
        Ok(())
    }

    fn remembered_span_len(&self, index: usize) -> Result<usize, OpackError> {
        if index >= self.total_remembered {
            return Err(OpackError::InvalidBackRef);
        }
        if index >= self.seen_len {
            return Err(OpackError::BackRefLimit);
        }
        let start = usize::try_from(*self.seen.get(index).ok_or(OpackError::InvalidBackRef)?)
            .map_err(|_| OpackError::InvalidBackRef)?;
        let (_, end) = decode_leaf_at(self.buf, start)?;
        end.checked_sub(start).ok_or(OpackError::InvalidBackRef)
    }

    fn walk_value(&mut self) -> Result<(), OpackError> {
        self.depth = self.depth.checked_add(1).ok_or(OpackError::Depth)?;
        if self.depth > MAX_DEPTH {
            return Err(OpackError::Depth);
        }
        let res = self.walk_item();
        self.depth = self.depth.saturating_sub(1);
        res
    }

    fn walk_item(&mut self) -> Result<(), OpackError> {
        let start = self.at;
        let tag = self.take_byte()?;
        match tag {
            0x01 | 0x02 | 0x04 | 0x08..=0x2f => {
                self.charge(1)?;
                Ok(())
            }
            0x05 => {
                self.advance(16)?;
                self.charge(17)?;
                self.remember(start)
            }
            0x06 | 0x36 => {
                self.advance(8)?;
                self.charge(9)?;
                self.remember(start)
            }
            0x35 => {
                self.advance(4)?;
                self.charge(5)?;
                self.remember(start)
            }
            0x30..=0x33 => {
                let width = 1usize << (tag.wrapping_sub(0x30));
                self.advance(width)?;
                self.charge(width.saturating_add(1))?;
                self.remember(start)
            }
            0x40..=0x64 => {
                let n = read_var_len(self.buf, &mut self.at, tag, 0x40)?;
                let bytes = self.advance(n)?;
                core::str::from_utf8(bytes).map_err(|_| OpackError::Utf8)?;
                self.charge(self.at.saturating_sub(start))?;
                self.remember(start)
            }
            0x70..=0x94 => {
                let n = read_var_len(self.buf, &mut self.at, tag, 0x70)?;
                self.advance(n)?;
                self.charge(self.at.saturating_sub(start))?;
                self.remember(start)
            }
            0xa0..=0xc0 => {
                let idx = usize::from(tag.wrapping_sub(0xa0));
                let span_len = self.remembered_span_len(idx)?;
                self.charge(span_len)
            }
            0xc1..=0xc4 => {
                let width = usize::from(tag.wrapping_sub(0xc0));
                let raw = read_le_unsigned(self.buf, &mut self.at, width)?;
                let idx = usize::try_from(raw).map_err(|_| OpackError::InvalidBackRef)?;
                let span_len = self.remembered_span_len(idx)?;
                self.charge(span_len)
            }
            0xd0..=0xdf => {
                self.charge(1)?;
                if tag == 0xdf {
                    loop {
                        if self.buf.get(self.at) == Some(&0x03) {
                            self.at = self.at.saturating_add(1);
                            break;
                        }
                        self.walk_value()?;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xd0));
                    for _ in 0..count {
                        self.walk_value()?;
                    }
                }
                Ok(())
            }
            0xe0..=0xef => {
                self.charge(1)?;
                if tag == 0xef {
                    loop {
                        if self.buf.get(self.at) == Some(&0x03) {
                            self.at = self.at.saturating_add(1);
                            break;
                        }
                        self.walk_value()?;
                        self.walk_value()?;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xe0));
                    for _ in 0..count {
                        self.walk_value()?;
                        self.walk_value()?;
                    }
                }
                Ok(())
            }
            _ => Err(OpackError::InvalidTag(tag)),
        }
    }
}

/// 기억 가능한 리프(`0x05, 0x06, 0x30..=0x33, 0x35, 0x36, 0x40..=0x64, 0x70..=0x94`)를 `start`에서 즉시 판독한다.
fn decode_leaf_at(buf: &[u8], start: usize) -> Result<(OpackValue<'_>, usize), OpackError> {
    let mut at = start;
    let tag = *buf.get(at).ok_or(OpackError::UnexpectedEof)?;
    at = at.checked_add(1).ok_or(OpackError::UnexpectedEof)?;
    match tag {
        0x05 => {
            let end = at.checked_add(16).ok_or(OpackError::UnexpectedEof)?;
            let uuid = buf
                .get(at..end)
                .and_then(<[u8]>::first_chunk::<16>)
                .ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Uuid(uuid), end))
        }
        0x06 | 0x36 => {
            let bits = read_le_unsigned(buf, &mut at, 8)?;
            Ok((OpackValue::Float64(f64::from_bits(bits)), at))
        }
        0x35 => {
            let bits = u32::try_from(read_le_unsigned(buf, &mut at, 4)?)
                .map_err(|_| OpackError::Length)?;
            Ok((OpackValue::Float32(f32::from_bits(bits)), at))
        }
        0x30 => {
            let b = *buf.get(at).ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Int(i64::from(b as i8)), at.saturating_add(1)))
        }
        0x31 => {
            let end = at.checked_add(2).ok_or(OpackError::UnexpectedEof)?;
            let bytes = buf
                .get(at..end)
                .and_then(<[u8]>::first_chunk::<2>)
                .ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Int(i64::from(i16::from_le_bytes(*bytes))), end))
        }
        0x32 => {
            let end = at.checked_add(4).ok_or(OpackError::UnexpectedEof)?;
            let bytes = buf
                .get(at..end)
                .and_then(<[u8]>::first_chunk::<4>)
                .ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Int(i64::from(i32::from_le_bytes(*bytes))), end))
        }
        0x33 => {
            let end = at.checked_add(8).ok_or(OpackError::UnexpectedEof)?;
            let bytes = buf
                .get(at..end)
                .and_then(<[u8]>::first_chunk::<8>)
                .ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Int(i64::from_le_bytes(*bytes)), end))
        }
        0x40..=0x64 => {
            let n = read_var_len(buf, &mut at, tag, 0x40)?;
            let end = at.checked_add(n).ok_or(OpackError::UnexpectedEof)?;
            let slice = buf.get(at..end).ok_or(OpackError::UnexpectedEof)?;
            let s = core::str::from_utf8(slice).map_err(|_| OpackError::Utf8)?;
            Ok((OpackValue::Str(s), end))
        }
        0x70..=0x94 => {
            let n = read_var_len(buf, &mut at, tag, 0x70)?;
            let end = at.checked_add(n).ok_or(OpackError::UnexpectedEof)?;
            let slice = buf.get(at..end).ok_or(OpackError::UnexpectedEof)?;
            Ok((OpackValue::Data(slice), end))
        }
        _ => Err(OpackError::InvalidTag(tag)),
    }
}

/// 외부 스크래치 역참조 슬롯(`&mut [u32; 4096]`)을 사용해 대용량 스택 할당 없이
/// 단일 루트 OPACK 값의 문법·후행 바이트·중첩 깊이(`<= 32`)·방문 수(`<= 32,768`)·실체화 크기(`<= 2 MiB`)를 검증한다.
pub fn validate_with_scratch<'a, 's>(
    buf: &'a [u8],
    seen_scratch: &'s mut [u32; MAX_REMEMBERED],
) -> Result<OpackDocRef<'a, 's>, OpackError> {
    if buf.is_empty() {
        return Err(OpackError::UnexpectedEof);
    }
    if buf.len() > MAX_OUTPUT_BYTES {
        return Err(OpackError::Budget);
    }
    let mut state = WalkState {
        buf,
        at: 0,
        depth: 0,
        visits: 0,
        output_bytes: 0,
        seen: seen_scratch,
        seen_len: 0,
        total_remembered: 0,
    };
    state.walk_value()?;
    if state.at != buf.len() {
        return Err(OpackError::TrailingBytes);
    }
    let seen_len = state.seen_len;
    let total_remembered = state.total_remembered;
    Ok(OpackDocRef {
        buf,
        seen: &seen_scratch[..],
        seen_len,
        total_remembered,
    })
}

/// 단일 루트 OPACK 값의 문법·후행 바이트·중첩 깊이(`<= 32`)·방문 수(`<= 32,768`)·실체화 크기(`<= 2 MiB`)를 검증한다.
/// JNI 경로에서는 스택 보호를 위해 반드시 [`validate_with_scratch`]를 사용한다.
pub fn validate(buf: &[u8]) -> Result<OpackDoc<'_>, OpackError> {
    let mut seen = [0u32; MAX_REMEMBERED];
    let (seen_len, total_remembered) = {
        let doc = validate_with_scratch(buf, &mut seen)?;
        (doc.seen_len, doc.total_remembered)
    };
    Ok(OpackDoc {
        buf,
        seen,
        seen_len,
        total_remembered,
    })
}

impl<'a> OpackDoc<'a> {
    #[must_use]
    pub fn as_ref(&self) -> OpackDocRef<'a, '_> {
        OpackDocRef {
            buf: self.buf,
            seen: &self.seen,
            seen_len: self.seen_len,
            total_remembered: self.total_remembered,
        }
    }

    #[must_use]
    pub const fn as_bytes(&self) -> &'a [u8] {
        self.buf
    }

    #[must_use]
    pub fn is_root_dict(&self) -> bool {
        self.as_ref().is_root_dict()
    }

    #[must_use]
    pub fn root_value(&self) -> Option<OpackValue<'a>> {
        self.as_ref().root_value()
    }

    pub fn root_dict_entries(&self) -> Result<OpackDictIter<'_, 'a>, OpackError> {
        self.as_ref().root_dict_entries()
    }

    #[must_use]
    pub fn root_dict_get(&self, key: &str) -> Option<OpackValue<'a>> {
        self.as_ref().root_dict_get(key)
    }

    #[must_use]
    pub fn root_dict_get_str(&self, key: &str) -> Option<&'a str> {
        self.as_ref().root_dict_get_str(key)
    }

    #[must_use]
    pub fn root_dict_get_data(&self, key: &str) -> Option<&'a [u8]> {
        self.as_ref().root_dict_get_data(key)
    }

    pub fn copy_root_dict_without_key(
        &self,
        omit_key: &str,
        out: &mut [u8],
    ) -> Result<(usize, usize), OpackError> {
        self.as_ref().copy_root_dict_without_key(omit_key, out)
    }
}

impl<'a, 's> OpackDocRef<'a, 's> {
    #[must_use]
    pub const fn as_bytes(&self) -> &'a [u8] {
        self.buf
    }

    #[must_use]
    pub fn is_root_dict(&self) -> bool {
        matches!(self.buf.first(), Some(0xe0..=0xef))
    }

    /// `start`에서 시작하는 임의 OPACK 항목 1개를 건너뛰며 `(값 뷰, 끝 오프셋)`을 반환한다.
    fn parse_item_at(&self, start: usize, depth: usize) -> Result<(OpackValue<'a>, usize), OpackError> {
        if depth > MAX_DEPTH {
            return Err(OpackError::Depth);
        }
        let tag = *self.buf.get(start).ok_or(OpackError::UnexpectedEof)?;
        let next = start.checked_add(1).ok_or(OpackError::UnexpectedEof)?;
        match tag {
            0x01 => Ok((OpackValue::Bool(true), next)),
            0x02 => Ok((OpackValue::Bool(false), next)),
            0x04 => Ok((OpackValue::Null, next)),
            0x08..=0x2f => Ok((OpackValue::Int(i64::from(tag.wrapping_sub(0x08))), next)),
            0x05 | 0x06 | 0x30..=0x33 | 0x35 | 0x36 | 0x40..=0x64 | 0x70..=0x94 => {
                decode_leaf_at(self.buf, start)
            }
            0xa0..=0xc0 => {
                let idx = usize::from(tag.wrapping_sub(0xa0));
                let target = self.resolve_seen_offset(idx)?;
                let (val, _) = decode_leaf_at(self.buf, target)?;
                Ok((val, next))
            }
            0xc1..=0xc4 => {
                let mut at = next;
                let width = usize::from(tag.wrapping_sub(0xc0));
                let idx = usize::try_from(read_le_unsigned(self.buf, &mut at, width)?)
                    .map_err(|_| OpackError::InvalidBackRef)?;
                let target = self.resolve_seen_offset(idx)?;
                let (val, _) = decode_leaf_at(self.buf, target)?;
                Ok((val, at))
            }
            0xd0..=0xdf => {
                let mut at = next;
                let next_depth = depth.checked_add(1).ok_or(OpackError::Depth)?;
                if tag == 0xdf {
                    loop {
                        if self.buf.get(at) == Some(&0x03) {
                            at = at.saturating_add(1);
                            break;
                        }
                        let (_, end) = self.parse_item_at(at, next_depth)?;
                        at = end;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xd0));
                    for _ in 0..count {
                        let (_, end) = self.parse_item_at(at, next_depth)?;
                        at = end;
                    }
                }
                let raw = self.buf.get(start..at).ok_or(OpackError::UnexpectedEof)?;
                Ok((OpackValue::Array { raw }, at))
            }
            0xe0..=0xef => {
                let mut at = next;
                let next_depth = depth.checked_add(1).ok_or(OpackError::Depth)?;
                if tag == 0xef {
                    loop {
                        if self.buf.get(at) == Some(&0x03) {
                            at = at.saturating_add(1);
                            break;
                        }
                        let (_, k_end) = self.parse_item_at(at, next_depth)?;
                        let (_, v_end) = self.parse_item_at(k_end, next_depth)?;
                        at = v_end;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xe0));
                    for _ in 0..count {
                        let (_, k_end) = self.parse_item_at(at, next_depth)?;
                        let (_, v_end) = self.parse_item_at(k_end, next_depth)?;
                        at = v_end;
                    }
                }
                let raw = self.buf.get(start..at).ok_or(OpackError::UnexpectedEof)?;
                Ok((OpackValue::Dict { raw }, at))
            }
            _ => Err(OpackError::InvalidTag(tag)),
        }
    }

    fn resolve_seen_offset(&self, index: usize) -> Result<usize, OpackError> {
        if index >= self.total_remembered {
            return Err(OpackError::InvalidBackRef);
        }
        if index >= self.seen_len {
            return Err(OpackError::BackRefLimit);
        }
        usize::try_from(*self.seen.get(index).ok_or(OpackError::InvalidBackRef)?)
            .map_err(|_| OpackError::InvalidBackRef)
    }

    /// 루트 값 뷰를 반환한다.
    #[must_use]
    pub fn root_value(&self) -> Option<OpackValue<'a>> {
        self.parse_item_at(0, 1).ok().map(|(v, _)| v)
    }

    /// 루트 사전의 키-값 엔트리 반복자를 반환한다.
    pub fn root_dict_entries(&self) -> Result<OpackDictIter<'s, 'a>, OpackError> {
        let tag = *self.buf.first().ok_or(OpackError::UnexpectedEof)?;
        if !(0xe0..=0xef).contains(&tag) {
            return Err(OpackError::NotADict);
        }
        let (open, remaining) = if tag == 0xef {
            (true, 0usize)
        } else {
            (false, usize::from(tag.wrapping_sub(0xe0)))
        };
        Ok(OpackDictIter {
            doc: *self,
            at: 1,
            open,
            remaining,
            done: false,
        })
    }

    /// 루트 사전에서 문자열 `key`에 해당하는 값을 조회한다(중복 키는 마지막 항목 우선).
    #[must_use]
    pub fn root_dict_get(&self, key: &str) -> Option<OpackValue<'a>> {
        let iter = self.root_dict_entries().ok()?;
        let mut found = None;
        for entry in iter {
            let entry = entry.ok()?;
            if entry.key == OpackValue::Str(key) {
                found = Some(entry.value);
            }
        }
        found
    }

    #[must_use]
    pub fn root_dict_get_str(&self, key: &str) -> Option<&'a str> {
        self.root_dict_get(key)?.as_str()
    }

    #[must_use]
    pub fn root_dict_get_data(&self, key: &str) -> Option<&'a [u8]> {
        self.root_dict_get(key)?.as_data()
    }

    /// `start`에 위치한 항목을 모든 역참조(`0xA0..=0xC4`)를 원문 리프 바이트로 풀어 `writer`에 기록한다.
    fn write_expanded_at(
        &self,
        start: usize,
        writer: &mut OpackWriter<'_>,
        depth: usize,
    ) -> Result<usize, OpackError> {
        if depth > MAX_DEPTH {
            return Err(OpackError::Depth);
        }
        let tag = *self.buf.get(start).ok_or(OpackError::UnexpectedEof)?;
        let next = start.checked_add(1).ok_or(OpackError::UnexpectedEof)?;
        match tag {
            0x01 | 0x02 | 0x04 | 0x08..=0x2f => {
                writer.write_byte(tag)?;
                Ok(next)
            }
            0x05 | 0x06 | 0x30..=0x33 | 0x35 | 0x36 | 0x40..=0x64 | 0x70..=0x94 => {
                let (_, end) = decode_leaf_at(self.buf, start)?;
                let raw = self.buf.get(start..end).ok_or(OpackError::UnexpectedEof)?;
                writer.write_raw(raw)?;
                Ok(end)
            }
            0xa0..=0xc0 => {
                let idx = usize::from(tag.wrapping_sub(0xa0));
                let target = self.resolve_seen_offset(idx)?;
                let (_, t_end) = decode_leaf_at(self.buf, target)?;
                let raw = self
                    .buf
                    .get(target..t_end)
                    .ok_or(OpackError::InvalidBackRef)?;
                writer.write_raw(raw)?;
                Ok(next)
            }
            0xc1..=0xc4 => {
                let mut at = next;
                let width = usize::from(tag.wrapping_sub(0xc0));
                let idx = usize::try_from(read_le_unsigned(self.buf, &mut at, width)?)
                    .map_err(|_| OpackError::InvalidBackRef)?;
                let target = self.resolve_seen_offset(idx)?;
                let (_, t_end) = decode_leaf_at(self.buf, target)?;
                let raw = self
                    .buf
                    .get(target..t_end)
                    .ok_or(OpackError::InvalidBackRef)?;
                writer.write_raw(raw)?;
                Ok(at)
            }
            0xd0..=0xdf => {
                writer.write_byte(tag)?;
                let mut at = next;
                let next_depth = depth.checked_add(1).ok_or(OpackError::Depth)?;
                if tag == 0xdf {
                    loop {
                        if self.buf.get(at) == Some(&0x03) {
                            writer.write_byte(0x03)?;
                            at = at.saturating_add(1);
                            break;
                        }
                        at = self.write_expanded_at(at, writer, next_depth)?;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xd0));
                    for _ in 0..count {
                        at = self.write_expanded_at(at, writer, next_depth)?;
                    }
                }
                Ok(at)
            }
            0xe0..=0xef => {
                writer.write_byte(tag)?;
                let mut at = next;
                let next_depth = depth.checked_add(1).ok_or(OpackError::Depth)?;
                if tag == 0xef {
                    loop {
                        if self.buf.get(at) == Some(&0x03) {
                            writer.write_byte(0x03)?;
                            at = at.saturating_add(1);
                            break;
                        }
                        at = self.write_expanded_at(at, writer, next_depth)?;
                        at = self.write_expanded_at(at, writer, next_depth)?;
                    }
                } else {
                    let count = usize::from(tag.wrapping_sub(0xe0));
                    for _ in 0..count {
                        at = self.write_expanded_at(at, writer, next_depth)?;
                        at = self.write_expanded_at(at, writer, next_depth)?;
                    }
                }
                Ok(at)
            }
            _ => Err(OpackError::InvalidTag(tag)),
        }
    }

    /// 루트 사전에서 `omit_key`를 제외한 모든 키-값 엔트리를 역참조 없이 `out`에 복사하고
    /// `(기록된 바이트 수, 복사된 엔트리 개수)`를 반환한다(`LinkedHashMap` 중복 키 순서·덮어쓰기 보존).
    pub fn copy_root_dict_without_key(
        &self,
        omit_key: &str,
        out: &mut [u8],
    ) -> Result<(usize, usize), OpackError> {
        const MAX_PANEL_KEYS: usize = 64;
        let mut key_starts = [0u32; MAX_PANEL_KEYS];
        let mut val_starts = [0u32; MAX_PANEL_KEYS];
        let mut count = 0usize;

        let tag = *self.buf.first().ok_or(OpackError::UnexpectedEof)?;
        if !(0xe0..=0xef).contains(&tag) {
            return Err(OpackError::NotADict);
        }
        let open = tag == 0xef;
        let fixed = usize::from(tag.wrapping_sub(0xe0));
        let mut at = 1usize;
        let mut seen_pairs = 0usize;

        while open || seen_pairs < fixed {
            if open && self.buf.get(at) == Some(&0x03) {
                break;
            }
            let k_start = at;
            let (k_val, k_end) = self.parse_item_at(k_start, 2)?;
            let v_start = k_end;
            let (_, v_end) = self.parse_item_at(v_start, 2)?;
            at = v_end;
            seen_pairs = seen_pairs.saturating_add(1);

            if k_val == OpackValue::Str(omit_key) {
                continue;
            }

            let k_start_u32 = u32::try_from(k_start).map_err(|_| OpackError::Budget)?;
            let v_start_u32 = u32::try_from(v_start).map_err(|_| OpackError::Budget)?;

            // 동일 스칼라 키가 이미 있으면(LinkedHashMap.put) 기존 위치의 값 오프셋만 최신으로 교체한다.
            let mut updated_existing = false;
            for i in 0..count {
                if let Some(&prev_k_start) = key_starts.get(i) {
                    if let Ok(prev_usize) = usize::try_from(prev_k_start) {
                        if let Ok((prev_k_val, _)) = self.parse_item_at(prev_usize, 2) {
                            if scalar_keys_equal(prev_k_val, k_val) {
                                if let Some(v_slot) = val_starts.get_mut(i) {
                                    *v_slot = v_start_u32;
                                }
                                updated_existing = true;
                                break;
                            }
                        }
                    }
                }
            }
            if !updated_existing {
                if count >= MAX_PANEL_KEYS {
                    return Err(OpackError::Capacity);
                }
                if let Some(k_slot) = key_starts.get_mut(count) {
                    *k_slot = k_start_u32;
                }
                if let Some(v_slot) = val_starts.get_mut(count) {
                    *v_slot = v_start_u32;
                }
                count = count.saturating_add(1);
            }
        }

        let mut writer = OpackWriter::new(out);
        for i in 0..count {
            let k_at = usize::try_from(*key_starts.get(i).ok_or(OpackError::Capacity)?)
                .map_err(|_| OpackError::Capacity)?;
            let v_at = usize::try_from(*val_starts.get(i).ok_or(OpackError::Capacity)?)
                .map_err(|_| OpackError::Capacity)?;
            self.write_expanded_at(k_at, &mut writer, 2)?;
            self.write_expanded_at(v_at, &mut writer, 2)?;
        }
        Ok((writer.position(), count))
    }
}

fn scalar_keys_equal(a: OpackValue<'_>, b: OpackValue<'_>) -> bool {
    match (a, b) {
        (OpackValue::Null, OpackValue::Null) => true,
        (OpackValue::Bool(x), OpackValue::Bool(y)) => x == y,
        (OpackValue::Int(x), OpackValue::Int(y)) => x == y,
        (OpackValue::Uuid(x), OpackValue::Uuid(y)) => x == y,
        (OpackValue::Str(x), OpackValue::Str(y)) => x == y,
        (OpackValue::Data(x), OpackValue::Data(y)) => x == y,
        _ => false,
    }
}

/// 루트 OPACK 사전 엔트리 반복자.
pub struct OpackDictIter<'s, 'a> {
    doc: OpackDocRef<'a, 's>,
    at: usize,
    open: bool,
    remaining: usize,
    done: bool,
}

impl<'s, 'a> Iterator for OpackDictIter<'s, 'a> {
    type Item = Result<OpackEntry<'a>, OpackError>;

    fn next(&mut self) -> Option<Self::Item> {
        if self.done {
            return None;
        }
        if self.open {
            if self.doc.buf.get(self.at) == Some(&0x03) {
                self.done = true;
                return None;
            }
        } else if self.remaining == 0 {
            self.done = true;
            return None;
        } else {
            self.remaining = self.remaining.saturating_sub(1);
        }

        let k_start = self.at;
        let (key, k_end) = match self.doc.parse_item_at(k_start, 2) {
            Ok(pair) => pair,
            Err(e) => {
                self.done = true;
                return Some(Err(e));
            }
        };
        let (value, v_end) = match self.doc.parse_item_at(k_end, 2) {
            Ok(pair) => pair,
            Err(e) => {
                self.done = true;
                return Some(Err(e));
            }
        };
        self.at = v_end;
        let (Some(key_raw), Some(value_raw)) = (
            self.doc.buf.get(k_start..k_end),
            self.doc.buf.get(k_end..v_end),
        ) else {
            self.done = true;
            return Some(Err(OpackError::UnexpectedEof));
        };
        Some(Ok(OpackEntry {
            key,
            key_raw,
            value,
            value_raw,
        }))
    }
}

// ------------------------------------------------------------------ 고정 버퍼 인코더

/// 고정 슬라이스 `&mut [u8]`에 OPACK 값을 역참조 없이 기록하는 라이터(`OpackCodec.java::encode`와 1:1 대응).
pub struct OpackWriter<'a> {
    out: &'a mut [u8],
    pos: usize,
}

impl<'a> OpackWriter<'a> {
    #[must_use]
    pub fn new(out: &'a mut [u8]) -> Self {
        Self { out, pos: 0 }
    }

    #[must_use]
    pub const fn position(&self) -> usize {
        self.pos
    }

    pub fn write_byte(&mut self, b: u8) -> Result<(), OpackError> {
        *self.out.get_mut(self.pos).ok_or(OpackError::Capacity)? = b;
        self.pos = self.pos.checked_add(1).ok_or(OpackError::Capacity)?;
        Ok(())
    }

    pub fn write_raw(&mut self, bytes: &[u8]) -> Result<(), OpackError> {
        let end = self
            .pos
            .checked_add(bytes.len())
            .ok_or(OpackError::Capacity)?;
        self.out
            .get_mut(self.pos..end)
            .ok_or(OpackError::Capacity)?
            .copy_from_slice(bytes);
        self.pos = end;
        Ok(())
    }

    fn write_len(&mut self, base: u8, len: usize) -> Result<(), OpackError> {
        if len <= 0x20 {
            let low = u8::try_from(len).map_err(|_| OpackError::Capacity)?;
            return self.write_byte(base.wrapping_add(low));
        }
        let len_u32 = u32::try_from(len).map_err(|_| OpackError::Capacity)?;
        let le = len_u32.to_le_bytes();
        let width = if len <= 0xff {
            1usize
        } else if len <= 0xffff {
            2usize
        } else if len <= 0xff_ffff {
            3usize
        } else {
            4usize
        };
        let w_u8 = u8::try_from(width).map_err(|_| OpackError::Capacity)?;
        self.write_byte(base.wrapping_add(0x20).wrapping_add(w_u8))?;
        let slice = le.get(..width).ok_or(OpackError::Capacity)?;
        self.write_raw(slice)
    }

    /// 컨테이너 헤더를 기록하고 종료 마커(`0x03`)가 필요한지(`count > 14`) 반환한다.
    pub fn begin_container(&mut self, base: u8, count: usize) -> Result<bool, OpackError> {
        if count <= 14 {
            let c_u8 = u8::try_from(count).map_err(|_| OpackError::Capacity)?;
            self.write_byte(base.wrapping_add(c_u8))?;
            Ok(false)
        } else {
            self.write_byte(base.wrapping_add(0x0f))?;
            Ok(true)
        }
    }

    pub fn end_container(&mut self, open: bool) -> Result<(), OpackError> {
        if open {
            self.write_byte(0x03)?;
        }
        Ok(())
    }

    pub fn write_null(&mut self) -> Result<(), OpackError> {
        self.write_byte(0x04)
    }

    pub fn write_bool(&mut self, v: bool) -> Result<(), OpackError> {
        self.write_byte(if v { 0x01 } else { 0x02 })
    }

    pub fn write_int(&mut self, n: i64) -> Result<(), OpackError> {
        if (0..=39).contains(&n) {
            let low = u8::try_from(n).map_err(|_| OpackError::Capacity)?;
            return self.write_byte(0x08_u8.wrapping_add(low));
        }
        if let Ok(v) = i8::try_from(n) {
            self.write_byte(0x30)?;
            self.write_byte(v as u8)
        } else if let Ok(v) = i16::try_from(n) {
            self.write_byte(0x31)?;
            self.write_raw(&v.to_le_bytes())
        } else if let Ok(v) = i32::try_from(n) {
            self.write_byte(0x32)?;
            self.write_raw(&v.to_le_bytes())
        } else {
            self.write_byte(0x33)?;
            self.write_raw(&n.to_le_bytes())
        }
    }

    pub fn write_f64(&mut self, v: f64) -> Result<(), OpackError> {
        self.write_byte(0x36)?;
        self.write_raw(&v.to_bits().to_le_bytes())
    }

    pub fn write_uuid(&mut self, uuid: &[u8; 16]) -> Result<(), OpackError> {
        self.write_byte(0x05)?;
        self.write_raw(uuid)
    }

    pub fn write_str(&mut self, s: &str) -> Result<(), OpackError> {
        self.write_len(0x40, s.len())?;
        self.write_raw(s.as_bytes())
    }

    pub fn write_data(&mut self, data: &[u8]) -> Result<(), OpackError> {
        self.write_len(0x70, data.len())?;
        self.write_raw(data)
    }
}

/// 이미 검증·역참조 해제된 `prefix_entries`개의 원문 키-값 바이트열 뒤에 `(last_key, last_data)` 한 쌍을 덧붙여
/// 하나의 OPACK 사전으로 직렬화한다(`uiSync` 패널 키 보존 응답 생성용).
pub fn encode_dict_with_data_tail(
    prefix_entries: usize,
    prefix_raw: &[u8],
    last_key: &str,
    last_data: &[u8],
    out: &mut [u8],
) -> Result<usize, OpackError> {
    let total = prefix_entries.checked_add(1).ok_or(OpackError::Capacity)?;
    let mut writer = OpackWriter::new(out);
    let open = writer.begin_container(0xe0, total)?;
    writer.write_raw(prefix_raw)?;
    writer.write_str(last_key)?;
    writer.write_data(last_data)?;
    writer.end_container(open)?;
    Ok(writer.position())
}

#[cfg(test)]
#[allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
mod tests {
    extern crate std;

    use super::*;
    use std::vec::Vec;

    #[test]
    fn round_trips_scalars_containers_backrefs_and_rejects_trailing_bytes() {
        let mut buf = [0u8; 1024];
        let mut w = OpackWriter::new(&mut buf);
        let open = w.begin_container(0xe0, 5).unwrap();
        assert!(!open);
        w.write_str("displayUUID").unwrap();
        w.write_str("Cluster_Display").unwrap();
        w.write_str("small").unwrap();
        w.write_int(39).unwrap();
        w.write_str("neg").unwrap();
        w.write_int(-500).unwrap();
        w.write_str("flag").unwrap();
        w.write_bool(true).unwrap();
        w.write_str("data").unwrap();
        w.write_data(&[1, 2, 3, 4]).unwrap();
        w.end_container(open).unwrap();
        let n = w.position();

        let doc = validate(&buf[..n]).unwrap();
        assert!(doc.is_root_dict());
        assert_eq!(doc.root_dict_get_str("displayUUID"), Some("Cluster_Display"));
        assert_eq!(doc.root_dict_get("small"), Some(OpackValue::Int(39)));
        assert_eq!(doc.root_dict_get("neg"), Some(OpackValue::Int(-500)));
        assert_eq!(doc.root_dict_get("flag"), Some(OpackValue::Bool(true)));
        assert_eq!(doc.root_dict_get_data("data"), Some(&[1, 2, 3, 4][..]));

        // Trailing byte must fail with TrailingBytes.
        let mut trailing = buf[..n].to_vec();
        trailing.push(0x04);
        assert_eq!(validate(&trailing).unwrap_err(), OpackError::TrailingBytes);

        // Back-reference resolution + panel copy stripping "data" and expanding back-refs!
        // Dict(3): "displayUUID"(0): "Cluster_Display"(1), "data"(2): b"xyz"(3), "echo"(4): backref(1)
        let mut with_ref = Vec::new();
        with_ref.push(0xe3);
        with_ref.push(0x4b);
        with_ref.extend_from_slice(b"displayUUID");
        with_ref.push(0x4f);
        with_ref.extend_from_slice(b"Cluster_Display");
        with_ref.push(0x44);
        with_ref.extend_from_slice(b"data");
        with_ref.push(0x73);
        with_ref.extend_from_slice(b"xyz");
        with_ref.push(0x44);
        with_ref.extend_from_slice(b"echo");
        with_ref.push(0xa1); // -> seen[1] == "Cluster_Display"
        // Wait: also add a key referencing seen[4] ("echo") AFTER "data" so raw copy without expansion would break!
        with_ref[0] = 0xe4;
        with_ref.push(0x45);
        with_ref.extend_from_slice(b"after");
        with_ref.push(0xa4); // -> seen[4] == "echo"

        let ref_doc = validate(&with_ref).unwrap();
        assert_eq!(ref_doc.root_dict_get_str("echo"), Some("Cluster_Display"));
        assert_eq!(ref_doc.root_dict_get_str("after"), Some("echo"));

        let mut panel_buf = [0u8; 256];
        let (plen, pcount) = ref_doc
            .copy_root_dict_without_key("data", &mut panel_buf)
            .unwrap();
        assert_eq!(pcount, 3);

        let mut out_frame = [0u8; 256];
        let flen = encode_dict_with_data_tail(
            pcount,
            &panel_buf[..plen],
            "data",
            b"new-bplist",
            &mut out_frame,
        )
        .unwrap();
        let rebuilt = validate(&out_frame[..flen]).unwrap();
        assert_eq!(rebuilt.root_dict_get_str("displayUUID"), Some("Cluster_Display"));
        assert_eq!(rebuilt.root_dict_get_str("echo"), Some("Cluster_Display"));
        assert_eq!(rebuilt.root_dict_get_str("after"), Some("echo"));
        assert_eq!(rebuilt.root_dict_get_data("data"), Some(&b"new-bplist"[..]));
    }

    #[test]
    fn blocks_backref_amplification_bomb_visit_bomb_and_excess_depth() {
        // 1. Back-reference byte amplification bomb: one 1024-byte byte-array referenced 2,500 times
        // (~2.5 KB wire packet trying to materialize > 2.5 MiB > 2 MiB MAX_OUTPUT_BYTES).
        let mut bomb = Vec::new();
        bomb.push(0xdf); // open array
        bomb.push(0x92); // 2-byte LE data length = 1024
        bomb.extend_from_slice(&1024u16.to_le_bytes());
        bomb.extend_from_slice(&[0x5a; 1024]);
        for _ in 0..2_500 {
            bomb.push(0xa0); // backref to item 0 (1027 B each)
        }
        bomb.push(0x03);
        assert_eq!(validate(&bomb).unwrap_err(), OpackError::Budget);

        // 2. Visit count bomb: > 32,768 booleans in an open array.
        let mut visit_bomb = Vec::with_capacity(MAX_VISITS + 4);
        visit_bomb.push(0xdf);
        visit_bomb.extend(core::iter::repeat(0x01).take(MAX_VISITS));
        visit_bomb.push(0x03);
        assert_eq!(validate(&visit_bomb).unwrap_err(), OpackError::Budget);

        // 3. Invalid out-of-bounds back-reference fails with InvalidBackRef.
        assert_eq!(
            validate(&[0xd1, 0xa0]).unwrap_err(),
            OpackError::InvalidBackRef
        );

        // 4. Depth 32 succeeds (31 nested 1-elem arrays + 1 scalar = depth 32); 32 nested + 1 = depth 33 fails!
        assert_eq!(MAX_DEPTH, 32);
        let mut seen = [0u32; MAX_REMEMBERED];
        let mut ok_depth = std::vec![0xd1; 31];
        ok_depth.push(0x01);
        assert!(validate(&ok_depth).is_ok());
        assert!(validate_with_scratch(&ok_depth, &mut seen).is_ok());

        let mut too_deep = std::vec![0xd1; 32];
        too_deep.push(0x01);
        assert_eq!(validate(&too_deep).unwrap_err(), OpackError::Depth);
        assert_eq!(
            validate_with_scratch(&too_deep, &mut seen).unwrap_err(),
            OpackError::Depth
        );

        // Dict nesting depth 32 succeeds (root dict + 30 nested dicts + scalar value = depth 32); depth 33 fails!
        let mut dict_32 = Vec::new();
        for _ in 0..31 {
            dict_32.push(0xe1);
            dict_32.push(0x41);
            dict_32.push(b'k');
        }
        dict_32.push(0x01);
        let d32 = validate_with_scratch(&dict_32, &mut seen).unwrap();
        let mut panel_32 = [0u8; 512];
        assert!(d32.copy_root_dict_without_key("data", &mut panel_32).is_ok());

        let mut dict_33 = Vec::new();
        for _ in 0..32 {
            dict_33.push(0xe1);
            dict_33.push(0x41);
            dict_33.push(b'k');
        }
        dict_33.push(0x01);
        assert_eq!(
            validate_with_scratch(&dict_33, &mut seen).unwrap_err(),
            OpackError::Depth
        );
    }
}
