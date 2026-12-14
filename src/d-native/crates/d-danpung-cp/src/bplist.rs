// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 포트 7135 `uiSync` 및 외관 명령을 위한 무할당 `#![no_std]` `bplist00` 판독·기록기.

/// 최대 중첩 깊이(루트 = 깊이 0, 리프까지 최대 64단계 허용).
pub const MAX_DEPTH: usize = 64;
/// 문서당 최대 객체 수 및 방문 한도.
pub const MAX_OBJECTS: usize = 100_000;
/// `uiSync` 봉투 검증용 기본 바이트 예산(256 KiB).
pub const DEFAULT_BUDGET_BYTES: usize = 262_144;
/// 호출자가 지정할 수 있는 최대 바이트 예산(8 MiB, `Bplist.java` 상한과 동일).
pub const MAX_DECODED_BYTES: usize = 8 * 1024 * 1024;

const MAX_WRITE_OBJECTS: usize = 256;
const PATH_SLOTS: usize = MAX_DEPTH + 1;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BplistError {
    Header,
    Trailer,
    RefOutOfRange,
    OffsetOutOfRange,
    Depth,
    Cycle,
    VisitLimit,
    Budget,
    IntOutOfRange,
    NonStringKey,
    Malformed,
    Capacity,
}

/// 검증된 `BplistDoc` 내부 객체 참조(오프셋 테이블 인덱스).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct ObjRef(usize);

impl ObjRef {
    #[must_use]
    pub const fn index(self) -> usize {
        self.0
    }
}

/// 무할당 문자열 뷰(ASCII/UTF-8 슬라이스 또는 UTF-16BE 원문 바이트열).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BplistStr<'a> {
    Utf8(&'a str),
    Utf16Be(&'a [u8]),
}

impl<'a> BplistStr<'a> {
    /// ASCII 또는 UTF-8 인코딩 문자열이면 `&'a str`을 반환한다.
    #[must_use]
    pub const fn as_str(self) -> Option<&'a str> {
        match self {
            Self::Utf8(s) => Some(s),
            Self::Utf16Be(_) => None,
        }
    }

    /// 힙 할당 없이 UTF-8 `&str`과 코드포인트 단위로 비교한다.
    #[must_use]
    pub fn eq_str(self, target: &str) -> bool {
        match self {
            Self::Utf8(s) => s == target,
            Self::Utf16Be(raw) => {
                let (pairs, rem) = raw.as_chunks::<2>();
                if !rem.is_empty() {
                    return false;
                }
                let units = pairs.iter().map(|pair| u16::from_be_bytes(*pair));
                let mut decoded = core::char::decode_utf16(units);
                let mut expected = target.chars();
                loop {
                    match (decoded.next(), expected.next()) {
                        (None, None) => return true,
                        (Some(Ok(a)), Some(b)) if a == b => {}
                        _ => return false,
                    }
                }
            }
        }
    }
}

/// 검증된 `bplist00` 객체 값 뷰.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum BplistValue<'a> {
    Null,
    Bool(bool),
    Int(i64),
    Real(f64),
    Data(&'a [u8]),
    Str(BplistStr<'a>),
    Array { len: usize, start: usize },
    Dict { len: usize, start: usize },
}

/// 전체 트리 검증(깊이·순환·방문 수·방문당 바이트 예산·사전 문자열 키)을 통과한 무할당 `bplist00` 문서.
#[derive(Clone, Copy, Debug)]
pub struct BplistDoc<'a> {
    bytes: &'a [u8],
    offset_size: usize,
    ref_size: usize,
    count: usize,
    top: ObjRef,
    table_at: usize,
}

fn read_be(bytes: &[u8], at: usize, width: usize) -> Result<u64, BplistError> {
    if !(1..=8).contains(&width) {
        return Err(BplistError::Malformed);
    }
    let end = at.checked_add(width).ok_or(BplistError::Malformed)?;
    let slice = bytes.get(at..end).ok_or(BplistError::Malformed)?;
    let mut acc = 0u64;
    for &b in slice {
        acc = (acc << 8) | u64::from(b);
    }
    Ok(acc)
}

struct Validator<'a> {
    doc: &'a BplistDoc<'a>,
    visits: usize,
    bytes_left: usize,
    path: [usize; PATH_SLOTS],
}

impl<'a> Validator<'a> {
    fn charge(&mut self, amount: usize) -> Result<(), BplistError> {
        self.bytes_left = self.bytes_left.checked_sub(amount).ok_or(BplistError::Budget)?;
        Ok(())
    }

    fn walk(&mut self, obj: ObjRef, depth: usize) -> Result<BplistValue<'a>, BplistError> {
        let idx = obj.0;
        if idx >= self.doc.count {
            return Err(BplistError::RefOutOfRange);
        }
        let check_ancestors = depth.min(PATH_SLOTS);
        if self
            .path
            .get(..check_ancestors)
            .is_some_and(|anc| anc.contains(&idx))
        {
            return Err(BplistError::Cycle);
        }
        if depth > MAX_DEPTH {
            return Err(BplistError::Depth);
        }
        self.visits = self.visits.checked_add(1).ok_or(BplistError::VisitLimit)?;
        if self.visits > MAX_OBJECTS {
            return Err(BplistError::VisitLimit);
        }
        self.charge(64)?;

        let val = self.doc.parse_object_at(obj)?;
        match val {
            BplistValue::Data(slice) => {
                self.charge(slice.len())?;
            }
            BplistValue::Str(BplistStr::Utf8(s)) => {
                // ASCII(0x5_)·UTF-8(0x7_) 모두 원문 단위 길이 × 4 바이트를 청구한다.
                self.charge(s.len().checked_mul(4).ok_or(BplistError::Budget)?)?;
            }
            BplistValue::Str(BplistStr::Utf16Be(raw)) => {
                // raw.len() == 2 * n 코드 유닛이므로 4 * n == 2 * raw.len()
                self.charge(raw.len().checked_mul(2).ok_or(BplistError::Budget)?)?;
            }
            BplistValue::Array { len, start } => {
                self.charge(len.checked_mul(8).ok_or(BplistError::Budget)?)?;
                if let Some(slot) = self.path.get_mut(depth) {
                    *slot = idx;
                }
                let next_depth = depth.checked_add(1).ok_or(BplistError::Depth)?;
                for i in 0..len {
                    let child = self.doc.read_ref_at(start, i)?;
                    self.walk(child, next_depth)?;
                }
            }
            BplistValue::Dict { len, start } => {
                self.charge(len.checked_mul(64).ok_or(BplistError::Budget)?)?;
                if let Some(slot) = self.path.get_mut(depth) {
                    *slot = idx;
                }
                let next_depth = depth.checked_add(1).ok_or(BplistError::Depth)?;
                for i in 0..len {
                    let key_ref = self.doc.read_ref_at(start, i)?;
                    let key_val = self.walk(key_ref, next_depth)?;
                    if !matches!(key_val, BplistValue::Str(_)) {
                        return Err(BplistError::NonStringKey);
                    }
                    let val_idx = len.checked_add(i).ok_or(BplistError::Malformed)?;
                    let val_ref = self.doc.read_ref_at(start, val_idx)?;
                    self.walk(val_ref, next_depth)?;
                }
            }
            BplistValue::Null
            | BplistValue::Bool(_)
            | BplistValue::Int(_)
            | BplistValue::Real(_) => {}
        }
        Ok(val)
    }
}

/// `bplist00` 바이트열의 헤더·트레일러 및 루트로부터 도달 가능한 모든 객체를 검증한다.
pub fn decode_validate(bytes: &[u8], byte_budget: usize) -> Result<BplistDoc<'_>, BplistError> {
    if byte_budget > MAX_DECODED_BYTES {
        return Err(BplistError::Budget);
    }
    if bytes.len() < 40 || !bytes.starts_with(b"bplist00") {
        return Err(BplistError::Header);
    }
    let trailer_at = bytes.len().checked_sub(32).ok_or(BplistError::Trailer)?;
    let trailer = bytes.get(trailer_at..).ok_or(BplistError::Trailer)?;
    let offset_size = usize::from(*trailer.get(6).ok_or(BplistError::Trailer)?);
    let ref_size = usize::from(*trailer.get(7).ok_or(BplistError::Trailer)?);
    if !(1..=8).contains(&offset_size) || !(1..=8).contains(&ref_size) {
        return Err(BplistError::Trailer);
    }
    let count_u64 = read_be(trailer, 8, 8).map_err(|_| BplistError::Trailer)?;
    let top_u64 = read_be(trailer, 16, 8).map_err(|_| BplistError::Trailer)?;
    let table_u64 = read_be(trailer, 24, 8).map_err(|_| BplistError::Trailer)?;

    let count = usize::try_from(count_u64).map_err(|_| BplistError::Trailer)?;
    let top = usize::try_from(top_u64).map_err(|_| BplistError::Trailer)?;
    let table_at = usize::try_from(table_u64).map_err(|_| BplistError::Trailer)?;

    if count == 0 || count > MAX_OBJECTS || top >= count || table_at < 8 {
        return Err(BplistError::Trailer);
    }
    let table_bytes = count
        .checked_mul(offset_size)
        .ok_or(BplistError::Trailer)?;
    let table_end = table_at
        .checked_add(table_bytes)
        .ok_or(BplistError::Trailer)?;
    if table_end > trailer_at {
        return Err(BplistError::Trailer);
    }

    let doc = BplistDoc {
        bytes,
        offset_size,
        ref_size,
        count,
        top: ObjRef(top),
        table_at,
    };
    let mut validator = Validator {
        doc: &doc,
        visits: 0,
        bytes_left: byte_budget,
        path: [0usize; PATH_SLOTS],
    };
    validator.walk(doc.top, 0)?;
    Ok(doc)
}

impl<'a> BplistDoc<'a> {
    #[must_use]
    pub const fn root(&self) -> ObjRef {
        self.top
    }

    fn object_offset(&self, obj: ObjRef) -> Result<usize, BplistError> {
        if obj.0 >= self.count {
            return Err(BplistError::RefOutOfRange);
        }
        let entry_at = self
            .table_at
            .checked_add(
                obj.0
                    .checked_mul(self.offset_size)
                    .ok_or(BplistError::OffsetOutOfRange)?,
            )
            .ok_or(BplistError::OffsetOutOfRange)?;
        let off_u64 = read_be(self.bytes, entry_at, self.offset_size)?;
        let off = usize::try_from(off_u64).map_err(|_| BplistError::OffsetOutOfRange)?;
        if !(8..self.table_at).contains(&off) {
            return Err(BplistError::OffsetOutOfRange);
        }
        Ok(off)
    }

    fn read_ref_at(&self, base: usize, index: usize) -> Result<ObjRef, BplistError> {
        let pos = base
            .checked_add(
                index
                    .checked_mul(self.ref_size)
                    .ok_or(BplistError::Malformed)?,
            )
            .ok_or(BplistError::Malformed)?;
        let raw = read_be(self.bytes, pos, self.ref_size)?;
        let idx = usize::try_from(raw).map_err(|_| BplistError::RefOutOfRange)?;
        if idx >= self.count {
            return Err(BplistError::RefOutOfRange);
        }
        Ok(ObjRef(idx))
    }

    fn read_length(&self, at: usize, low: u8) -> Result<(usize, usize), BplistError> {
        if low != 15 {
            return Ok((usize::from(low), at.checked_add(1).ok_or(BplistError::Malformed)?));
        }
        let len_tag_at = at.checked_add(1).ok_or(BplistError::Malformed)?;
        let m = *self.bytes.get(len_tag_at).ok_or(BplistError::Malformed)?;
        if (m >> 4) != 1 {
            return Err(BplistError::Malformed);
        }
        let shift = m & 0x0f;
        if shift > 3 {
            return Err(BplistError::Malformed);
        }
        let width = 1usize << shift;
        let val_at = at.checked_add(2).ok_or(BplistError::Malformed)?;
        let raw = read_be(self.bytes, val_at, width)?;
        if shift == 3 && (raw as i64) < 0 {
            return Err(BplistError::Malformed);
        }
        let n = usize::try_from(raw).map_err(|_| BplistError::Malformed)?;
        if n > self.bytes.len() {
            return Err(BplistError::Malformed);
        }
        let start = val_at.checked_add(width).ok_or(BplistError::Malformed)?;
        Ok((n, start))
    }

    fn parse_wide_i64(&self, at: usize) -> Result<i64, BplistError> {
        let end = at.checked_add(16).ok_or(BplistError::Malformed)?;
        if end > self.table_at {
            return Err(BplistError::Malformed);
        }
        let mid = at.checked_add(8).ok_or(BplistError::Malformed)?;
        let high = read_be(self.bytes, at, 8)?;
        let low = read_be(self.bytes, mid, 8)?;
        let signed_low = low as i64;
        let expected_high = if signed_low < 0 { u64::MAX } else { 0 };
        if high != expected_high {
            return Err(BplistError::IntOutOfRange);
        }
        Ok(signed_low)
    }

    fn parse_object_at(&self, obj: ObjRef) -> Result<BplistValue<'a>, BplistError> {
        let at = self.object_offset(obj)?;
        let marker = *self.bytes.get(at).ok_or(BplistError::Malformed)?;
        let kind = marker >> 4;
        let low = marker & 0x0f;
        let payload_at = at.checked_add(1).ok_or(BplistError::Malformed)?;

        match kind {
            0x0 => match low {
                0x0 => Ok(BplistValue::Null),
                0x8 => Ok(BplistValue::Bool(false)),
                0x9 => Ok(BplistValue::Bool(true)),
                _ => Err(BplistError::Malformed),
            },
            0x1 => {
                if low == 4 {
                    return Ok(BplistValue::Int(self.parse_wide_i64(payload_at)?));
                }
                if low > 3 {
                    return Err(BplistError::Malformed);
                }
                let width = 1usize << low;
                let end = payload_at
                    .checked_add(width)
                    .ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let raw = read_be(self.bytes, payload_at, width)?;
                Ok(BplistValue::Int(raw as i64))
            }
            0x2 => {
                if low == 2 {
                    let end = payload_at.checked_add(4).ok_or(BplistError::Malformed)?;
                    if end > self.table_at {
                        return Err(BplistError::Malformed);
                    }
                    let bits = u32::try_from(read_be(self.bytes, payload_at, 4)?)
                        .map_err(|_| BplistError::Malformed)?;
                    Ok(BplistValue::Real(f64::from(f32::from_bits(bits))))
                } else if low == 3 {
                    let end = payload_at.checked_add(8).ok_or(BplistError::Malformed)?;
                    if end > self.table_at {
                        return Err(BplistError::Malformed);
                    }
                    let bits = read_be(self.bytes, payload_at, 8)?;
                    Ok(BplistValue::Real(f64::from_bits(bits)))
                } else {
                    Err(BplistError::Malformed)
                }
            }
            0x3 => {
                if low != 3 {
                    return Err(BplistError::Malformed);
                }
                let end = payload_at.checked_add(8).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let bits = read_be(self.bytes, payload_at, 8)?;
                Ok(BplistValue::Real(f64::from_bits(bits)))
            }
            0x8 => {
                let width = usize::from(low).checked_add(1).ok_or(BplistError::Malformed)?;
                if width > 8 {
                    return Err(BplistError::Malformed);
                }
                let end = payload_at
                    .checked_add(width)
                    .ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let raw = read_be(self.bytes, payload_at, width)?;
                Ok(BplistValue::Int(raw as i64))
            }
            0x4 => {
                let (n, start) = self.read_length(at, low)?;
                let end = start.checked_add(n).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let slice = self.bytes.get(start..end).ok_or(BplistError::Malformed)?;
                Ok(BplistValue::Data(slice))
            }
            0x5 => {
                let (n, start) = self.read_length(at, low)?;
                let end = start.checked_add(n).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let slice = self.bytes.get(start..end).ok_or(BplistError::Malformed)?;
                if !slice.is_ascii() {
                    return Err(BplistError::Malformed);
                }
                let s = core::str::from_utf8(slice).map_err(|_| BplistError::Malformed)?;
                Ok(BplistValue::Str(BplistStr::Utf8(s)))
            }
            0x6 => {
                let (n, start) = self.read_length(at, low)?;
                let byte_len = n.checked_mul(2).ok_or(BplistError::Malformed)?;
                let end = start.checked_add(byte_len).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let slice = self.bytes.get(start..end).ok_or(BplistError::Malformed)?;
                Ok(BplistValue::Str(BplistStr::Utf16Be(slice)))
            }
            0x7 => {
                let (n, start) = self.read_length(at, low)?;
                let end = start.checked_add(n).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                let slice = self.bytes.get(start..end).ok_or(BplistError::Malformed)?;
                let s = core::str::from_utf8(slice).map_err(|_| BplistError::Malformed)?;
                Ok(BplistValue::Str(BplistStr::Utf8(s)))
            }
            0xa => {
                let (n, start) = self.read_length(at, low)?;
                if n > MAX_OBJECTS {
                    return Err(BplistError::Malformed);
                }
                let refs_bytes = n
                    .checked_mul(self.ref_size)
                    .ok_or(BplistError::Malformed)?;
                let end = start.checked_add(refs_bytes).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                Ok(BplistValue::Array { len: n, start })
            }
            0xd => {
                let (n, start) = self.read_length(at, low)?;
                if n > MAX_OBJECTS {
                    return Err(BplistError::Malformed);
                }
                let refs_bytes = n
                    .checked_mul(2)
                    .and_then(|pairs| pairs.checked_mul(self.ref_size))
                    .ok_or(BplistError::Malformed)?;
                let end = start.checked_add(refs_bytes).ok_or(BplistError::Malformed)?;
                if end > self.table_at {
                    return Err(BplistError::Malformed);
                }
                Ok(BplistValue::Dict { len: n, start })
            }
            _ => Err(BplistError::Malformed),
        }
    }

    #[must_use]
    pub fn value(&self, obj: ObjRef) -> Option<BplistValue<'a>> {
        self.parse_object_at(obj).ok()
    }

    #[must_use]
    pub fn is_dict(&self, obj: ObjRef) -> bool {
        matches!(self.value(obj), Some(BplistValue::Dict { .. }))
    }

    #[must_use]
    pub fn array_len(&self, obj: ObjRef) -> Option<usize> {
        match self.value(obj)? {
            BplistValue::Array { len, .. } => Some(len),
            _ => None,
        }
    }

    #[must_use]
    pub fn array_get(&self, obj: ObjRef, index: usize) -> Option<ObjRef> {
        match self.value(obj)? {
            BplistValue::Array { len, start } if index < len => self.read_ref_at(start, index).ok(),
            _ => None,
        }
    }

    /// 사전 `dict`에서 `key`에 해당하는 값의 `ObjRef`를 조회한다(중복 키가 있으면 `LinkedHashMap`처럼 마지막 항목 우선).
    #[must_use]
    pub fn dict_get(&self, dict: ObjRef, key: &str) -> Option<ObjRef> {
        let BplistValue::Dict { len, start } = self.value(dict)? else {
            return None;
        };
        for i in (0..len).rev() {
            let k_ref = self.read_ref_at(start, i).ok()?;
            if let Some(BplistValue::Str(k_str)) = self.value(k_ref) {
                if k_str.eq_str(key) {
                    let val_idx = len.checked_add(i)?;
                    return self.read_ref_at(start, val_idx).ok();
                }
            }
        }
        None
    }

    /// 사전 `dict`의 원소 수. 사전이 아니면 `None`.
    #[must_use]
    pub fn dict_len(&self, dict: ObjRef) -> Option<usize> {
        match self.value(dict)? {
            BplistValue::Dict { len, .. } => Some(len),
            _ => None,
        }
    }

    /// 사전 `dict`의 `index`번째 (키, 값) 참조 쌍(기록 순서). 범위 밖·사전 아님은 `None`.
    #[must_use]
    pub fn dict_entry(&self, dict: ObjRef, index: usize) -> Option<(ObjRef, ObjRef)> {
        let BplistValue::Dict { len, start } = self.value(dict)? else {
            return None;
        };
        if index >= len {
            return None;
        }
        let key = self.read_ref_at(start, index).ok()?;
        let value = self.read_ref_at(start, len.checked_add(index)?).ok()?;
        Some((key, value))
    }

    #[must_use]
    pub fn dict_contains_key(&self, dict: ObjRef, key: &str) -> bool {
        self.dict_get(dict, key).is_some()
    }

    #[must_use]
    pub fn dict_get_value(&self, dict: ObjRef, key: &str) -> Option<BplistValue<'a>> {
        self.value(self.dict_get(dict, key)?)
    }

    #[must_use]
    pub fn dict_get_i64(&self, dict: ObjRef, key: &str) -> Option<i64> {
        match self.dict_get_value(dict, key)? {
            BplistValue::Int(v) => Some(v),
            _ => None,
        }
    }

    #[must_use]
    pub fn dict_get_bool(&self, dict: ObjRef, key: &str) -> Option<bool> {
        match self.dict_get_value(dict, key)? {
            BplistValue::Bool(v) => Some(v),
            _ => None,
        }
    }

    #[must_use]
    pub fn dict_get_data(&self, dict: ObjRef, key: &str) -> Option<&'a [u8]> {
        match self.dict_get_value(dict, key)? {
            BplistValue::Data(d) => Some(d),
            _ => None,
        }
    }

    #[must_use]
    pub fn dict_get_str(&self, dict: ObjRef, key: &str) -> Option<BplistStr<'a>> {
        match self.dict_get_value(dict, key)? {
            BplistValue::Str(s) => Some(s),
            _ => None,
        }
    }
}

// ------------------------------------------------------------------ 고정 버퍼 기록기

/// 스택 위에서 무할당으로 `bplist00` 트리를 기술하는 인코딩 노드(`Bplist.java::encode`와 동일한 직렬화 규칙).
#[derive(Clone, Copy, Debug)]
pub enum BplistEncode<'a> {
    Null,
    Bool(bool),
    Int(i64),
    Real(f64),
    Data(&'a [u8]),
    Str(&'a str),
    Utf16Be(&'a [u8]),
    Array(&'a [BplistEncode<'a>]),
    Dict(&'a [(&'a str, BplistEncode<'a>)]),
}

impl<'a> BplistEncode<'a> {
    fn subtree_count(&self) -> Result<usize, BplistError> {
        let mut total = 1usize;
        match self {
            Self::Dict(entries) => {
                total = total
                    .checked_add(entries.len())
                    .ok_or(BplistError::Capacity)?;
                for (_, v) in *entries {
                    total = total
                        .checked_add(v.subtree_count()?)
                        .ok_or(BplistError::Capacity)?;
                }
            }
            Self::Array(items) => {
                for item in *items {
                    total = total
                        .checked_add(item.subtree_count()?)
                        .ok_or(BplistError::Capacity)?;
                }
            }
            _ => {}
        }
        Ok(total)
    }
}

/// 고정 버퍼 `&mut [u8]` 위에 `bplist00` 바이트열을 기록하는 무할당 라이터.
pub struct BplistWriter<'a> {
    out: &'a mut [u8],
    pos: usize,
    offsets: [usize; MAX_WRITE_OBJECTS],
    written_objs: usize,
    ref_size: usize,
}

impl<'a> BplistWriter<'a> {
    pub fn new(out: &'a mut [u8], total_objects: usize) -> Result<Self, BplistError> {
        if total_objects == 0 || total_objects > MAX_WRITE_OBJECTS {
            return Err(BplistError::Capacity);
        }
        let ref_size = if total_objects < 256 { 1 } else { 2 };
        let mut writer = Self {
            out,
            pos: 0,
            offsets: [0usize; MAX_WRITE_OBJECTS],
            written_objs: 0,
            ref_size,
        };
        writer.put_slice(b"bplist00")?;
        Ok(writer)
    }

    fn put_byte(&mut self, b: u8) -> Result<(), BplistError> {
        *self.out.get_mut(self.pos).ok_or(BplistError::Capacity)? = b;
        self.pos = self.pos.checked_add(1).ok_or(BplistError::Capacity)?;
        Ok(())
    }

    fn put_slice(&mut self, slice: &[u8]) -> Result<(), BplistError> {
        let end = self
            .pos
            .checked_add(slice.len())
            .ok_or(BplistError::Capacity)?;
        self.out
            .get_mut(self.pos..end)
            .ok_or(BplistError::Capacity)?
            .copy_from_slice(slice);
        self.pos = end;
        Ok(())
    }

    fn put_be(&mut self, val: u64, width: usize) -> Result<(), BplistError> {
        let bytes = val.to_be_bytes();
        let start = 8usize.checked_sub(width).ok_or(BplistError::Malformed)?;
        let slice = bytes.get(start..).ok_or(BplistError::Malformed)?;
        self.put_slice(slice)
    }

    fn put_header(&mut self, base: u8, count: usize) -> Result<(), BplistError> {
        if count < 15 {
            let low = u8::try_from(count).map_err(|_| BplistError::Capacity)?;
            return self.put_byte(base | low);
        }
        self.put_byte(base | 0x0f)?;
        let (tag, width) = if count < 256 {
            (0x10_u8, 1usize)
        } else if count < 65_536 {
            (0x11_u8, 2usize)
        } else {
            (0x12_u8, 4usize)
        };
        self.put_byte(tag)?;
        self.put_be(count as u64, width)
    }

    fn record_object_start(&mut self) -> Result<usize, BplistError> {
        let id = self.written_objs;
        *self.offsets.get_mut(id).ok_or(BplistError::Capacity)? = self.pos;
        self.written_objs = self
            .written_objs
            .checked_add(1)
            .ok_or(BplistError::Capacity)?;
        Ok(id)
    }

    fn write_str_object(&mut self, s: &str) -> Result<(), BplistError> {
        self.record_object_start()?;
        if s.is_ascii() {
            self.put_header(0x50, s.len())?;
            self.put_slice(s.as_bytes())
        } else {
            let units = s.encode_utf16().count();
            self.put_header(0x60, units)?;
            for code_unit in s.encode_utf16() {
                self.put_slice(&code_unit.to_be_bytes())?;
            }
            Ok(())
        }
    }

    fn write_node(&mut self, node: &BplistEncode<'_>) -> Result<(), BplistError> {
        match *node {
            BplistEncode::Null => {
                self.record_object_start()?;
                self.put_byte(0x00)
            }
            BplistEncode::Bool(v) => {
                self.record_object_start()?;
                self.put_byte(if v { 0x09 } else { 0x08 })
            }
            BplistEncode::Int(x) => {
                self.record_object_start()?;
                let (tag, width) = if x < 0 {
                    (0x13_u8, 8usize)
                } else if x < 256 {
                    (0x10_u8, 1usize)
                } else if x < 65_536 {
                    (0x11_u8, 2usize)
                } else if x < (1_i64 << 32) {
                    (0x12_u8, 4usize)
                } else {
                    (0x13_u8, 8usize)
                };
                self.put_byte(tag)?;
                self.put_be(x as u64, width)
            }
            BplistEncode::Real(r) => {
                self.record_object_start()?;
                self.put_byte(0x23)?;
                self.put_be(r.to_bits(), 8)
            }
            BplistEncode::Data(d) => {
                self.record_object_start()?;
                self.put_header(0x40, d.len())?;
                self.put_slice(d)
            }
            BplistEncode::Str(s) => self.write_str_object(s),
            BplistEncode::Utf16Be(raw) => {
                if raw.len() & 1 != 0 {
                    return Err(BplistError::Malformed);
                }
                self.record_object_start()?;
                self.put_header(0x60, raw.len() >> 1)?;
                self.put_slice(raw)
            }
            BplistEncode::Array(items) => {
                let self_id = self.record_object_start()?;
                self.put_header(0xa0, items.len())?;
                let mut child_at = self_id.checked_add(1).ok_or(BplistError::Capacity)?;
                for item in items {
                    self.put_be(child_at as u64, self.ref_size)?;
                    child_at = child_at
                        .checked_add(item.subtree_count()?)
                        .ok_or(BplistError::Capacity)?;
                }
                for item in items {
                    self.write_node(item)?;
                }
                Ok(())
            }
            BplistEncode::Dict(entries) => {
                let self_id = self.record_object_start()?;
                self.put_header(0xd0, entries.len())?;
                let mut at = self_id.checked_add(1).ok_or(BplistError::Capacity)?;
                for _ in entries {
                    self.put_be(at as u64, self.ref_size)?;
                    at = at.checked_add(1).ok_or(BplistError::Capacity)?;
                }
                for (_, val) in entries {
                    self.put_be(at as u64, self.ref_size)?;
                    at = at
                        .checked_add(val.subtree_count()?)
                        .ok_or(BplistError::Capacity)?;
                }
                for (key, _) in entries {
                    self.write_str_object(key)?;
                }
                for (_, val) in entries {
                    self.write_node(val)?;
                }
                Ok(())
            }
        }
    }

    fn finish(mut self) -> Result<usize, BplistError> {
        let table = self.pos;
        let off_size = if table < 256 {
            1usize
        } else if table < 65_536 {
            2usize
        } else if (table as u64) < (1_u64 << 32) {
            4usize
        } else {
            8usize
        };
        let count = self.written_objs;
        for i in 0..count {
            let off = *self.offsets.get(i).ok_or(BplistError::Capacity)?;
            self.put_be(off as u64, off_size)?;
        }
        self.put_slice(&[0u8; 6])?;
        self.put_byte(u8::try_from(off_size).map_err(|_| BplistError::Capacity)?)?;
        self.put_byte(u8::try_from(self.ref_size).map_err(|_| BplistError::Capacity)?)?;
        self.put_be(count as u64, 8)?;
        self.put_be(0, 8)?;
        self.put_be(table as u64, 8)?;
        Ok(self.pos)
    }
}

fn header_len(count: usize) -> usize {
    if count < 15 {
        1
    } else if count < 256 {
        3
    } else if count < 65_536 {
        4
    } else {
        6
    }
}

fn str_object_len(s: &str) -> Result<usize, BplistError> {
    if s.is_ascii() {
        header_len(s.len())
            .checked_add(s.len())
            .ok_or(BplistError::Capacity)
    } else {
        let units = s.encode_utf16().count();
        units
            .checked_mul(2)
            .and_then(|b| b.checked_add(header_len(units)))
            .ok_or(BplistError::Capacity)
    }
}

fn node_len(node: &BplistEncode<'_>, ref_size: usize) -> Result<usize, BplistError> {
    let own = match *node {
        BplistEncode::Null | BplistEncode::Bool(_) => 1usize,
        BplistEncode::Int(x) => {
            if x < 0 {
                9
            } else if x < 256 {
                2
            } else if x < 65_536 {
                3
            } else if x < (1_i64 << 32) {
                5
            } else {
                9
            }
        }
        BplistEncode::Real(_) => 9,
        BplistEncode::Data(d) => header_len(d.len())
            .checked_add(d.len())
            .ok_or(BplistError::Capacity)?,
        BplistEncode::Str(s) => str_object_len(s)?,
        BplistEncode::Utf16Be(raw) => {
            if raw.len() & 1 != 0 {
                return Err(BplistError::Malformed);
            }
            header_len(raw.len() >> 1)
                .checked_add(raw.len())
                .ok_or(BplistError::Capacity)?
        }
        BplistEncode::Array(items) => {
            let mut total = items
                .len()
                .checked_mul(ref_size)
                .and_then(|r| r.checked_add(header_len(items.len())))
                .ok_or(BplistError::Capacity)?;
            for item in items {
                total = total
                    .checked_add(node_len(item, ref_size)?)
                    .ok_or(BplistError::Capacity)?;
            }
            total
        }
        BplistEncode::Dict(entries) => {
            let mut total = entries
                .len()
                .checked_mul(2)
                .and_then(|n| n.checked_mul(ref_size))
                .and_then(|r| r.checked_add(header_len(entries.len())))
                .ok_or(BplistError::Capacity)?;
            for (key, val) in entries {
                total = total
                    .checked_add(str_object_len(key)?)
                    .and_then(|t| node_len(val, ref_size).ok().and_then(|v| t.checked_add(v)))
                    .ok_or(BplistError::Capacity)?;
            }
            total
        }
    };
    Ok(own)
}

/// [`encode`]가 기록할 정확한 바이트 수를 출력 버퍼 없이 사전 계산한다(용량 초과 송신 전 fail-closed 판정용).
pub fn encoded_len(root: &BplistEncode<'_>) -> Result<usize, BplistError> {
    let total = root.subtree_count()?;
    if total == 0 || total > MAX_WRITE_OBJECTS {
        return Err(BplistError::Capacity);
    }
    let ref_size = if total < 256 { 1 } else { 2 };
    let table = node_len(root, ref_size)?
        .checked_add(8)
        .ok_or(BplistError::Capacity)?;
    let off_size = if table < 256 {
        1usize
    } else if table < 65_536 {
        2
    } else if (table as u64) < (1_u64 << 32) {
        4
    } else {
        8
    };
    total
        .checked_mul(off_size)
        .and_then(|t| t.checked_add(table))
        .and_then(|t| t.checked_add(32))
        .ok_or(BplistError::Capacity)
}

/// `BplistEncode` 루트 객체를 `bplist00` 형식으로 `out`에 직렬화하고 기록된 바이트 길이를 반환한다.
pub fn encode(root: &BplistEncode<'_>, out: &mut [u8]) -> Result<usize, BplistError> {
    let total = root.subtree_count()?;
    let mut writer = BplistWriter::new(out, total)?;
    writer.write_node(root)?;
    writer.finish()
}

/// CarPlay 외관 갱신 명령(`uiAppearanceUpdate` 또는 `mapAppearanceUpdate`) 사전을 `bplist00`으로 직렬화한다.
pub fn encode_appearance_update(
    map_update: bool,
    uuid: &str,
    mode: u8,
    setting: u8,
    out: &mut [u8],
) -> Result<usize, BplistError> {
    let kind = if map_update {
        "mapAppearanceUpdate"
    } else {
        "uiAppearanceUpdate"
    };
    let params = [
        ("uuid", BplistEncode::Str(uuid)),
        ("appearanceMode", BplistEncode::Int(i64::from(mode))),
        ("appearanceSetting", BplistEncode::Int(i64::from(setting))),
    ];
    let top = [
        ("type", BplistEncode::Str(kind)),
        ("params", BplistEncode::Dict(&params)),
    ];
    encode(&BplistEncode::Dict(&top), out)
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

    fn raw_plist(objects: &[Vec<u8>], top: usize) -> Vec<u8> {
        let mut out = b"bplist00".to_vec();
        let mut offsets = Vec::with_capacity(objects.len());
        for o in objects {
            offsets.push(out.len());
            out.extend_from_slice(o);
        }
        let table = out.len();
        let width = if table < 256 { 1u8 } else { 2u8 };
        for o in offsets {
            if width == 2 {
                out.push((o >> 8) as u8);
            }
            out.push(o as u8);
        }
        out.extend_from_slice(&[0u8; 6]);
        out.push(width);
        out.push(1);
        for v in [objects.len() as u64, top as u64, table as u64] {
            out.extend_from_slice(&v.to_be_bytes());
        }
        out
    }

    fn wide_16(high: i64, low: i64) -> Vec<u8> {
        let mut v = Vec::with_capacity(17);
        v.push(0x14);
        v.extend_from_slice(&(high as u64).to_be_bytes());
        v.extend_from_slice(&(low as u64).to_be_bytes());
        v
    }

    fn nested_arrays(depth: usize) -> Vec<u8> {
        let mut objects = Vec::with_capacity(depth + 1);
        for i in 0..depth {
            objects.push(std::vec![0xa1, (i + 1) as u8]);
        }
        objects.push(std::vec![0x10, 9]);
        raw_plist(&objects, 0)
    }

    #[test]
    fn wide_0x14_integers_match_java_bplist_contract() {
        let ok1 = raw_plist(&[wide_16(0, 0x0102_0304_0506_0708)], 0);
        let d1 = decode_validate(&ok1, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(d1.value(d1.root()), Some(BplistValue::Int(0x0102_0304_0506_0708)));

        let ok2 = raw_plist(&[wide_16(-1, -2)], 0);
        let d2 = decode_validate(&ok2, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(d2.value(d2.root()), Some(BplistValue::Int(-2)));

        let ok3 = raw_plist(&[wide_16(0, i64::MAX)], 0);
        let d3 = decode_validate(&ok3, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(d3.value(d3.root()), Some(BplistValue::Int(i64::MAX)));

        // 2^63 (high=0, low=i64::MIN) -> rejected!
        assert_eq!(
            decode_validate(&raw_plist(&[wide_16(0, i64::MIN)], 0), DEFAULT_BUDGET_BYTES)
                .unwrap_err(),
            BplistError::IntOutOfRange
        );
        // 2^64 (high=1, low=0) -> rejected!
        assert_eq!(
            decode_validate(&raw_plist(&[wide_16(1, 0)], 0), DEFAULT_BUDGET_BYTES).unwrap_err(),
            BplistError::IntOutOfRange
        );
        // high=-1, low=5 -> rejected!
        assert_eq!(
            decode_validate(&raw_plist(&[wide_16(-1, 5)], 0), DEFAULT_BUDGET_BYTES).unwrap_err(),
            BplistError::IntOutOfRange
        );
        // truncated 0x14 -> rejected!
        assert_eq!(
            decode_validate(&raw_plist(&[wide_16(0, 1)[..9].to_vec()], 0), DEFAULT_BUDGET_BYTES)
                .unwrap_err(),
            BplistError::Malformed
        );
        // 0x15 (32-byte int) -> rejected!
        assert_eq!(
            decode_validate(
                &raw_plist(&[std::vec![0x15, 0, 0, 0, 0, 0, 0, 0, 0]], 0),
                DEFAULT_BUDGET_BYTES
            )
            .unwrap_err(),
            BplistError::Malformed
        );
    }

    #[test]
    fn depth_64_cycle_detection_and_per_visit_shared_data_budget() {
        // 64 levels decode; 65 levels fail with Depth.
        let ok64 = nested_arrays(64);
        let doc64 = decode_validate(&ok64, DEFAULT_BUDGET_BYTES).unwrap();
        let mut cur = doc64.root();
        for _ in 0..64 {
            cur = doc64.array_get(cur, 0).unwrap();
        }
        assert_eq!(doc64.value(cur), Some(BplistValue::Int(9)));

        assert_eq!(
            decode_validate(&nested_arrays(65), DEFAULT_BUDGET_BYTES).unwrap_err(),
            BplistError::Depth
        );

        // Self-referencing array and 2-node cycle fail immediately with Cycle.
        assert_eq!(
            decode_validate(&raw_plist(&[std::vec![0xa1, 0]], 0), DEFAULT_BUDGET_BYTES)
                .unwrap_err(),
            BplistError::Cycle
        );
        assert_eq!(
            decode_validate(
                &raw_plist(&[std::vec![0xa1, 1], std::vec![0xa1, 0]], 0),
                DEFAULT_BUDGET_BYTES
            )
            .unwrap_err(),
            BplistError::Cycle
        );

        // Non-string dictionary key fails with NonStringKey.
        assert_eq!(
            decode_validate(
                &raw_plist(&[std::vec![0xd1, 1, 1], std::vec![0x10, 42]], 0),
                DEFAULT_BUDGET_BYTES
            )
            .unwrap_err(),
            BplistError::NonStringKey
        );

        // Shared data budget charged per visit (exact BplistUiSyncTest::sharedDataBudget parity).
        let mut data = std::vec![0u8; 130];
        data[0] = 0x4f;
        data[1] = 0x10;
        data[2] = 127;
        let once = raw_plist(&[std::vec![0xa1, 1], data.clone()], 0);
        let twice = raw_plist(&[std::vec![0xa2, 1, 1], data], 0);
        assert_eq!(
            decode_validate(&once, 384)
                .unwrap()
                .array_len(ObjRef(0)),
            Some(1)
        );
        assert_eq!(
            decode_validate(&twice, DEFAULT_BUDGET_BYTES)
                .unwrap()
                .array_len(ObjRef(0)),
            Some(2)
        );
        assert_eq!(
            decode_validate(&twice, 384).unwrap_err(),
            BplistError::Budget
        );
    }

    #[test]
    fn encoded_len_matches_encode_exactly_and_dict_entries_enumerate_in_order() {
        let zones: Vec<std::string::String> = (0..20).map(|i| std::format!("zone-{i}")).collect();
        let active: Vec<(&str, BplistEncode<'_>)> =
            zones.iter().map(|z| (z.as_str(), BplistEncode::Str("component"))).collect();
        let long = "x".repeat(300);
        let blob = [7u8; 70_000];
        let inner = [
            ("layoutID", BplistEncode::Str("L")),
            ("rawAppearanceMode", BplistEncode::Int(1)),
            ("appearanceMode", BplistEncode::Int(1)),
            ("big", BplistEncode::Int(70_000)),
            ("huge", BplistEncode::Int(1 << 40)),
            ("neg", BplistEncode::Int(-3)),
            ("real", BplistEncode::Real(0.5)),
            ("flag", BplistEncode::Bool(false)),
            ("null", BplistEncode::Null),
            ("ko", BplistEncode::Str("단풍")),
            ("u16", BplistEncode::Utf16Be(&[0, 0x41, 0, 0x42])),
            ("long", BplistEncode::Str(&long)),
            ("activeComponents", BplistEncode::Dict(&active)),
            ("list", BplistEncode::Array(&[BplistEncode::Int(1), BplistEncode::Str("a")])),
        ];
        let blob_root = [("blob", BplistEncode::Data(&blob))];
        let mut buf = std::vec![0u8; 80_000];
        for root in [
            BplistEncode::Dict(&[("type", BplistEncode::Int(5)), ("data", BplistEncode::Dict(&inner))]),
            BplistEncode::Dict(&blob_root),
            BplistEncode::Int(0),
            BplistEncode::Array(&[]),
        ] {
            let n = encode(&root, &mut buf).unwrap();
            assert_eq!(encoded_len(&root).unwrap(), n);
            let need = encoded_len(&root).unwrap();
            assert_eq!(encode(&root, &mut buf[..need - 1]).unwrap_err(), BplistError::Capacity);
        }
        let n = encode(&BplistEncode::Dict(&active), &mut buf).unwrap();
        let doc = decode_validate(&buf[..n], DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(doc.dict_len(doc.root()), Some(20));
        for (i, z) in zones.iter().enumerate() {
            let (k, v) = doc.dict_entry(doc.root(), i).unwrap();
            assert!(matches!(doc.value(k), Some(BplistValue::Str(s)) if s.eq_str(z)));
            assert!(matches!(doc.value(v), Some(BplistValue::Str(s)) if s.eq_str("component")));
        }
        assert!(doc.dict_entry(doc.root(), 20).is_none());
        assert!(doc.dict_len(ObjRef(1)).is_none());
        // Exactly 256 objects switch to 2-byte references; the size model follows. 257 are refused by both.
        let many: Vec<BplistEncode<'_>> = (0..255).map(BplistEncode::Int).collect();
        let root = BplistEncode::Array(&many);
        assert_eq!(encoded_len(&root).unwrap(), encode(&root, &mut buf).unwrap());
        let over: Vec<BplistEncode<'_>> = (0..256).map(BplistEncode::Int).collect();
        assert_eq!(encoded_len(&BplistEncode::Array(&over)), Err(BplistError::Capacity));
    }

    #[test]
    fn encode_appearance_update_and_utf16_strings_round_trip() {
        let mut buf = [0u8; 512];
        for (map_update, expected_type) in [
            (false, "uiAppearanceUpdate"),
            (true, "mapAppearanceUpdate"),
        ] {
            let n = encode_appearance_update(map_update, "Cluster_Display", 1, 2, &mut buf)
                .unwrap();
            let doc = decode_validate(&buf[..n], DEFAULT_BUDGET_BYTES).unwrap();
            let root = doc.root();
            assert!(doc.dict_get_str(root, "type").unwrap().eq_str(expected_type));
            let params = doc.dict_get(root, "params").unwrap();
            assert!(doc
                .dict_get_str(params, "uuid")
                .unwrap()
                .eq_str("Cluster_Display"));
            assert_eq!(doc.dict_get_i64(params, "appearanceMode"), Some(1));
            assert_eq!(doc.dict_get_i64(params, "appearanceSetting"), Some(2));
        }

        // Non-ASCII UTF-16BE string round-trip + negative integer round-trip.
        let entries = [
            ("neg", BplistEncode::Int(-7)),
            ("wide", BplistEncode::Int(300)),
            ("ko", BplistEncode::Str("단풍-테마")),
            ("flag", BplistEncode::Bool(true)),
        ];
        let n = encode(&BplistEncode::Dict(&entries), &mut buf).unwrap();
        let doc = decode_validate(&buf[..n], DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(doc.dict_get_i64(doc.root(), "neg"), Some(-7));
        assert_eq!(doc.dict_get_i64(doc.root(), "wide"), Some(300));
        assert_eq!(doc.dict_get_bool(doc.root(), "flag"), Some(true));
        let ko = doc.dict_get_str(doc.root(), "ko").unwrap();
        assert!(matches!(ko, BplistStr::Utf16Be(_)));
        assert!(ko.eq_str("단풍-테마"));
    }
}
