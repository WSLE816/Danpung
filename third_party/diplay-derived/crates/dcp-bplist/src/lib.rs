// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) shilapi (xcertplay)
// Copyright (C) shihabal3amri and DiPlay contributors
// 단풍 변경 (2026-12-10, r2 리뷰·r3 iOS 27 0x14 음수 부호 확장 반영). bplist00 작성기와 경계 제한 해독기, 0x13·0x14 정수 규격.
#![no_std]

//! Apple CFBinaryPlist(`bplist00`) 부분 코덱.
//!
//! # 정수 정준형
//! - 작성: `Unsigned`는 `0..=0xff` → `0x10`(1바이트), `..=0xffff` → `0x11`(2), `..=0xffff_ffff` →
//!   `0x12`(4), `..=0x7fff_ffff_ffff_ffff` → `0x13`(8), `0x8000_0000_0000_0000..=u64::MAX` →
//!   `0x14`(16바이트, 상위 8바이트 `0x00`). CF는 `0x13`을 부호 있는 64비트로 읽으므로 2^63 이상은
//!   반드시 `0x14`로 쓴다. `Signed`의 음수는 `0x13` 8바이트 2의 보수, 0 이상은 같은 값의
//!   `Unsigned`와 동일한 바이트로 쓴다.
//! - 해독: `0x10..=0x12`는 `Unsigned`, `0x13`은 `i64`로 읽어 음수면 `Signed`·0 이상이면
//!   `Unsigned`, `0x14`는 상위 8바이트가 `0`이면 `Unsigned`, 상위 8바이트가 `u64::MAX`이고
//!   하위 8바이트가 음수(`i64 < 0`)이면 `Signed`(iOS 27 음수 부호 확장, 그 밖은 `CodecErr::Range`).
//!   따라서 `Signed(n >= 0)`의 왕복 결과는 `Unsigned(n)`이다.
//!
//! # 참조·오프셋 폭
//! CF 판독기(`__CFBinaryPlistGetTopLevelInfo`)는 `1 << (8 * ref_size) <= 객체 수`와
//! `1 << (8 * offset_width) <= 오프셋 표 위치`를 거부한다. 작성기는 CF 작성기(`_byteCount`)와
//! 같이 객체 수와 오프셋 표 위치를 담는 1/2/4/8 폭을 쓴다. 해독기는 실제로 읽은 참조와 오프셋을
//! 하나씩 범위 검사하므로 더 좁은 폭을 쓴 입력도 받는다.
//!
//! # 해독 제한
//! - DiPlay `BplistCodec.decode`에서 옮김: 객체 읽기 `MAX_READS`와 입력 크기 비례 작업량
//!   (`WORK_PER_BYTE`·`WORK_BASE`), 반복 판독 페이로드 예산(`MAX_PAYLOAD_BYTES`,
//!   `SMALL_PAYLOAD_BYTES`), 초기 할당 상한(`INITIAL_CAPACITY`), 트레일러 검증과 해독 전 전체
//!   오프셋 표 범위 검사, 사전 개수 대비 읽기 예산 검사.
//! - 단풍 변경(r2 명세): 깊이 `MAX_DEPTH` = 64(업스트림 32), 조상 경로 재방문(순환) 명시 거부
//!   (업스트림은 깊이 한도에만 의존), 위 정수 정준형(업스트림은 `0x10..=0x13`만 부호 있는
//!   `Long`으로 읽고 `0x14`는 거부), `Signed`·`Real` 작성.
//!
//! 모든 인덱싱과 산술은 검사형이다. 문자열·바이트열은 입력을 복사하지 않고 빌린다.

use d_kitkat_rt::{AllocErr, FallibleVec};

/// 작성·해독 공통 최대 중첩 깊이(루트 = 0).
pub const MAX_DEPTH: usize = 64;
/// 한 입력에서 읽을 수 있는 객체 수와 선언 객체 수의 상한.
pub const MAX_READS: usize = 100_000;
/// 반복 판독 페이로드 총량 상한(4 MiB).
pub const MAX_PAYLOAD_BYTES: usize = 4_194_304;

const MAGIC: &[u8; 8] = b"bplist00";
const TRAILER: usize = 32;
const WORK_PER_BYTE: usize = 4;
const WORK_BASE: usize = 1024;
const SMALL_PAYLOAD_BYTES: usize = 64;
const INITIAL_CAPACITY: usize = 64;

/// 작성 입력.
pub enum Value<'a> {
    Bool(bool),
    Unsigned(u64),
    Signed(i64),
    Real(f64),
    Ascii(&'a str),
    Data(&'a [u8]),
    Array(&'a [Value<'a>]),
    Dict(&'a [(&'a str, Value<'a>)]),
}

/// 해독 결과. 문자열과 바이트열은 입력 버퍼를 빌린다.
pub enum Decoded<'a> {
    Null,
    Bool(bool),
    Unsigned(u64),
    Signed(i64),
    Real(f64),
    /// 2001-01-01 UTC 기준 초.
    Date(f64),
    Uid(u64),
    Ascii(&'a str),
    /// UTF-16BE 코드 단위 원문(서로게이트 검증 완료).
    Utf16(&'a [u8]),
    Data(&'a [u8]),
    /// 배열(`0xa`)과 집합(`0xc`).
    Array(FallibleVec<Decoded<'a>>),
    /// 키는 `Ascii` 또는 `Utf16`만 허용한다.
    Dict(FallibleVec<(Decoded<'a>, Decoded<'a>)>),
}

#[derive(Debug, PartialEq, Eq)]
pub enum CodecErr {
    Allocation,
    Depth,
    Size,
    NonAscii,
    /// 입력이 짧거나 값이 객체 영역을 넘는다.
    Truncated,
    Magic,
    Trailer,
    /// 참조·오프셋·정수 값이 허용 범위 밖이다.
    Range,
    /// 조상 객체를 다시 참조한다.
    Cycle,
    /// 객체 읽기 또는 페이로드 예산을 넘는다.
    Budget,
    Unsupported,
    /// 사전 키가 문자열이 아니다.
    Key,
    /// UTF-16 서로게이트가 올바르지 않다.
    Encoding,
}

impl From<AllocErr> for CodecErr {
    fn from(_: AllocErr) -> Self {
        Self::Allocation
    }
}

impl<'a> Decoded<'a> {
    /// 정준형 기준으로 작성 입력과 같은지 비교한다. 실수는 비트 단위로 비교한다.
    pub fn matches(&self, value: &Value<'_>) -> bool {
        match (self, value) {
            (Self::Bool(a), Value::Bool(b)) => a == b,
            (Self::Unsigned(a), Value::Unsigned(b)) => a == b,
            (Self::Unsigned(a), Value::Signed(b)) => u64::try_from(*b).is_ok_and(|b| *a == b),
            (Self::Signed(a), Value::Signed(b)) => *a < 0 && a == b,
            (Self::Real(a), Value::Real(b)) => a.to_bits() == b.to_bits(),
            (Self::Ascii(a), Value::Ascii(b)) => a == b,
            (Self::Data(a), Value::Data(b)) => a == b,
            (Self::Array(a), Value::Array(b)) => {
                a.len() == b.len() && a.iter().zip(b.iter()).all(|(x, y)| x.matches(y))
            }
            (Self::Dict(a), Value::Dict(b)) => {
                a.len() == b.len()
                    && a.iter()
                        .zip(b.iter())
                        .all(|((k, v), (key, item))| k.is_key(key) && v.matches(item))
            }
            _ => false,
        }
    }

    /// 사전에서 첫 번째로 일치하는 키의 값을 찾는다.
    pub fn get(&self, key: &str) -> Option<&Decoded<'a>> {
        match self {
            Self::Dict(pairs) => pairs.iter().find(|(k, _)| k.is_key(key)).map(|(_, v)| v),
            _ => None,
        }
    }

    fn is_key(&self, key: &str) -> bool {
        match self {
            Self::Ascii(s) => *s == key,
            Self::Utf16(raw) => {
                let mut units = utf16_units(raw);
                key.encode_utf16().all(|u| units.next() == Some(u)) && units.next().is_none()
            }
            _ => false,
        }
    }
}

// ───────────────────────────── 작성 ─────────────────────────────

/// 1/2/4/8 중 `value`를 담는 최소 폭.
fn int_width(value: u64) -> usize {
    if value <= u64::from(u8::MAX) {
        1
    } else if value <= u64::from(u16::MAX) {
        2
    } else if value <= u64::from(u32::MAX) {
        4
    } else {
        8
    }
}

/// CF `_byteCount(cnt)`: 객체 수 자체를 담는 참조 폭.
fn ref_width(count: usize) -> usize {
    int_width(count as u64)
}

/// CF `_byteCount(length_so_far)`: 오프셋 표 위치 자체를 담는 오프셋 폭.
fn offset_width(table: usize) -> usize {
    int_width(table as u64)
}

fn number(out: &mut FallibleVec<u8>, value: u64, bytes: usize) -> Result<(), CodecErr> {
    let raw = value.to_be_bytes();
    let start = raw.len().checked_sub(bytes).ok_or(CodecErr::Size)?;
    out.try_extend_from_slice(raw.get(start..).ok_or(CodecErr::Size)?)?;
    Ok(())
}

fn unsigned(out: &mut FallibleVec<u8>, value: u64) -> Result<(), CodecErr> {
    if i64::try_from(value).is_err() {
        // 2^63 이상: 0x13은 부호 있는 값이므로 16바이트 0x14에 상위 8바이트 0을 둔다.
        out.try_push(0x14)?;
        out.try_extend_from_slice(&[0; 8])?;
        return number(out, value, 8);
    }
    let size = int_width(value);
    out.try_push(0x10 | size.trailing_zeros() as u8)?;
    number(out, value, size)
}

fn signed(out: &mut FallibleVec<u8>, value: i64) -> Result<(), CodecErr> {
    match u64::try_from(value) {
        Ok(non_negative) => unsigned(out, non_negative),
        Err(_) => {
            out.try_push(0x13)?;
            out.try_extend_from_slice(&value.to_be_bytes())?;
            Ok(())
        }
    }
}

fn marker(out: &mut FallibleVec<u8>, tag: u8, count: usize) -> Result<(), CodecErr> {
    out.try_push(tag | count.min(15) as u8)?;
    if count >= 15 {
        unsigned(out, count as u64)?;
    }
    Ok(())
}

fn count_nodes(value: &Value<'_>, depth: usize) -> Result<usize, CodecErr> {
    if depth > MAX_DEPTH {
        return Err(CodecErr::Depth);
    }
    let next = depth.saturating_add(1);
    let mut count = 1usize;
    match value {
        Value::Array(items) => {
            for item in *items {
                count = count
                    .checked_add(count_nodes(item, next)?)
                    .ok_or(CodecErr::Size)?;
            }
        }
        Value::Dict(pairs) => {
            for (_, item) in *pairs {
                count = count.checked_add(1).ok_or(CodecErr::Size)?;
                count = count
                    .checked_add(count_nodes(item, next)?)
                    .ok_or(CodecErr::Size)?;
            }
        }
        _ => {}
    }
    Ok(count)
}

struct Writer {
    out: FallibleVec<u8>,
    offsets: FallibleVec<usize>,
    ref_size: usize,
}

impl Writer {
    fn position(&mut self) -> Result<usize, CodecErr> {
        let id = self.offsets.len();
        self.offsets.try_push(self.out.len())?;
        Ok(id)
    }

    fn object(&mut self, value: &Value<'_>) -> Result<usize, CodecErr> {
        match value {
            Value::Array(items) => {
                let mut refs = FallibleVec::try_with_capacity(items.len())?;
                for item in *items {
                    refs.try_push(self.object(item)?)?;
                }
                self.container(0xa0, items.len(), &refs)
            }
            Value::Dict(pairs) => {
                let mut refs = FallibleVec::try_with_capacity(
                    pairs.len().checked_mul(2).ok_or(CodecErr::Size)?,
                )?;
                for (key, _) in *pairs {
                    refs.try_push(self.object(&Value::Ascii(key))?)?;
                }
                for (_, item) in *pairs {
                    refs.try_push(self.object(item)?)?;
                }
                self.container(0xd0, pairs.len(), &refs)
            }
            _ => {
                let id = self.position()?;
                match value {
                    Value::Bool(b) => self.out.try_push(if *b { 9 } else { 8 })?,
                    Value::Unsigned(n) => unsigned(&mut self.out, *n)?,
                    Value::Signed(n) => signed(&mut self.out, *n)?,
                    Value::Real(r) => {
                        self.out.try_push(0x23)?;
                        self.out.try_extend_from_slice(&r.to_bits().to_be_bytes())?;
                    }
                    Value::Ascii(s) if s.is_ascii() => {
                        marker(&mut self.out, 0x50, s.len())?;
                        self.out.try_extend_from_slice(s.as_bytes())?;
                    }
                    Value::Ascii(_) => return Err(CodecErr::NonAscii),
                    Value::Data(bytes) => {
                        marker(&mut self.out, 0x40, bytes.len())?;
                        self.out.try_extend_from_slice(bytes)?;
                    }
                    _ => return Err(CodecErr::Size),
                }
                Ok(id)
            }
        }
    }

    fn container(&mut self, tag: u8, count: usize, refs: &[usize]) -> Result<usize, CodecErr> {
        let id = self.position()?;
        marker(&mut self.out, tag, count)?;
        for &child in refs {
            number(&mut self.out, child as u64, self.ref_size)?;
        }
        Ok(id)
    }
}

/// 사전 키 순서를 보존해 `bplist00`으로 작성한다.
pub fn encode(value: &Value<'_>) -> Result<FallibleVec<u8>, CodecErr> {
    let count = count_nodes(value, 0)?;
    let mut writer = Writer {
        out: FallibleVec::try_with_capacity(40)?,
        offsets: FallibleVec::try_with_capacity(count)?,
        ref_size: ref_width(count),
    };
    writer.out.try_extend_from_slice(MAGIC)?;
    let root = writer.object(value)?;
    let table = writer.out.len();
    let width = offset_width(table);
    for &offset in writer.offsets.as_slice() {
        number(&mut writer.out, offset as u64, width)?;
    }
    writer.out.try_extend_from_slice(&[0; 6])?;
    writer.out.try_push(width as u8)?;
    writer.out.try_push(writer.ref_size as u8)?;
    for field in [count, root, table] {
        number(&mut writer.out, field as u64, 8)?;
    }
    Ok(writer.out)
}

// ───────────────────────────── 해독 ─────────────────────────────

/// `bytes[at..at + size]`(최대 8바이트)를 빅엔디언 정수로 읽는다.
fn read_be(bytes: &[u8], at: usize, size: usize) -> Result<u64, CodecErr> {
    let start = 8usize.checked_sub(size).ok_or(CodecErr::Size)?;
    let end = at.checked_add(size).ok_or(CodecErr::Truncated)?;
    let raw = bytes.get(at..end).ok_or(CodecErr::Truncated)?;
    let mut buf = [0u8; 8];
    for (dst, src) in buf.iter_mut().skip(start).zip(raw) {
        *dst = *src;
    }
    Ok(u64::from_be_bytes(buf))
}

/// UTF-16BE 원문을 코드 단위로 읽는다(홀수 끝 바이트는 해독 단계에서 생기지 않는다).
fn utf16_units(raw: &[u8]) -> impl Iterator<Item = u16> + '_ {
    raw.as_chunks::<2>()
        .0
        .iter()
        .map(|&pair| u16::from_be_bytes(pair))
}

fn to_usize(value: u64) -> Result<usize, CodecErr> {
    usize::try_from(value).map_err(|_| CodecErr::Range)
}

struct Reader<'a> {
    /// 객체 영역 `bytes[..오프셋 표]`.
    body: &'a [u8],
    /// 오프셋 표 `bytes[오프셋 표..오프셋 표 + 객체 수 × 폭]`.
    table: &'a [u8],
    offset_size: usize,
    ref_size: usize,
    objects: usize,
    reads: usize,
    payload: usize,
    /// 깊이 `d` 컨테이너의 객체 번호를 `path[d]`에 둔다(순환 검사).
    path: [usize; MAX_DEPTH],
}

impl<'a> Reader<'a> {
    fn offset(&self, index: usize) -> Result<usize, CodecErr> {
        let at = index.checked_mul(self.offset_size).ok_or(CodecErr::Range)?;
        let offset = to_usize(read_be(self.table, at, self.offset_size)?)?;
        if offset < MAGIC.len() || offset >= self.body.len() {
            return Err(CodecErr::Range);
        }
        Ok(offset)
    }

    fn reference(&self, at: usize) -> Result<usize, CodecErr> {
        to_usize(read_be(self.body, at, self.ref_size)?)
    }

    fn remaining(&self, at: usize) -> Result<usize, CodecErr> {
        self.body.len().checked_sub(at).ok_or(CodecErr::Truncated)
    }

    fn slice(&self, at: usize, len: usize) -> Result<&'a [u8], CodecErr> {
        let end = at.checked_add(len).ok_or(CodecErr::Truncated)?;
        self.body.get(at..end).ok_or(CodecErr::Truncated)
    }

    /// 반복 판독 페이로드 예산. 짧은 값은 객체 읽기 1회로만 센다.
    fn charge(&mut self, size: usize) -> Result<(), CodecErr> {
        if size <= SMALL_PAYLOAD_BYTES {
            return Ok(());
        }
        self.payload = self.payload.checked_sub(size).ok_or(CodecErr::Budget)?;
        Ok(())
    }

    /// 표지 하위 4비트 또는 뒤따르는 정수 객체로 표현된 개수. `at`을 내용 시작으로 옮긴다.
    fn count(&self, nibble: u8, at: &mut usize) -> Result<usize, CodecErr> {
        let count = if nibble != 0x0f {
            usize::from(nibble)
        } else {
            let size_marker = *self.body.get(*at).ok_or(CodecErr::Truncated)?;
            if size_marker & 0xf0 != 0x10 || size_marker & 0x0f > 3 {
                return Err(CodecErr::Unsupported);
            }
            let size = 1usize
                .checked_shl(u32::from(size_marker & 0x0f))
                .ok_or(CodecErr::Unsupported)?;
            let start = at.checked_add(1).ok_or(CodecErr::Truncated)?;
            let value = to_usize(read_be(self.body, start, size)?)?;
            *at = start.checked_add(size).ok_or(CodecErr::Truncated)?;
            value
        };
        if count > self.remaining(*at)? {
            return Err(CodecErr::Truncated);
        }
        Ok(count)
    }

    fn object(&mut self, index: usize, depth: usize) -> Result<Decoded<'a>, CodecErr> {
        if depth > MAX_DEPTH {
            return Err(CodecErr::Depth);
        }
        self.reads = self.reads.checked_sub(1).ok_or(CodecErr::Budget)?;
        if index >= self.objects {
            return Err(CodecErr::Range);
        }
        if self
            .path
            .get(..depth)
            .ok_or(CodecErr::Depth)?
            .contains(&index)
        {
            return Err(CodecErr::Cycle);
        }
        let start = self.offset(index)?;
        let marker = *self.body.get(start).ok_or(CodecErr::Truncated)?;
        let mut at = start.checked_add(1).ok_or(CodecErr::Truncated)?;
        let nibble = marker & 0x0f;
        match marker & 0xf0 {
            0x00 => match nibble {
                0x0 => Ok(Decoded::Null),
                0x8 => Ok(Decoded::Bool(false)),
                0x9 => Ok(Decoded::Bool(true)),
                _ => Err(CodecErr::Unsupported),
            },
            0x10 => match nibble {
                0..=2 => {
                    let size = 1usize
                        .checked_shl(u32::from(nibble))
                        .ok_or(CodecErr::Unsupported)?;
                    Ok(Decoded::Unsigned(read_be(self.body, at, size)?))
                }
                3 => {
                    let raw = i64::from_be_bytes(read_be(self.body, at, 8)?.to_be_bytes());
                    Ok(match u64::try_from(raw) {
                        Ok(value) => Decoded::Unsigned(value),
                        Err(_) => Decoded::Signed(raw),
                    })
                }
                4 => {
                    let high = read_be(self.body, at, 8)?;
                    let low_at = at.checked_add(8).ok_or(CodecErr::Truncated)?;
                    let low = read_be(self.body, low_at, 8)?;
                    match high {
                        0 => Ok(Decoded::Unsigned(low)),
                        u64::MAX => {
                            let signed_low = i64::from_be_bytes(low.to_be_bytes());
                            if signed_low < 0 {
                                Ok(Decoded::Signed(signed_low))
                            } else {
                                Err(CodecErr::Range)
                            }
                        }
                        _ => Err(CodecErr::Range),
                    }
                }
                _ => Err(CodecErr::Unsupported),
            },
            0x20 => match nibble {
                2 => {
                    let bits =
                        u32::try_from(read_be(self.body, at, 4)?).map_err(|_| CodecErr::Range)?;
                    Ok(Decoded::Real(f64::from(f32::from_bits(bits))))
                }
                3 => Ok(Decoded::Real(f64::from_bits(read_be(self.body, at, 8)?))),
                _ => Err(CodecErr::Unsupported),
            },
            0x30 if nibble == 3 => Ok(Decoded::Date(f64::from_bits(read_be(self.body, at, 8)?))),
            0x40 => {
                let count = self.count(nibble, &mut at)?;
                let data = self.slice(at, count)?;
                self.charge(count)?;
                Ok(Decoded::Data(data))
            }
            0x50 => {
                let count = self.count(nibble, &mut at)?;
                let raw = self.slice(at, count)?;
                self.charge(count)?;
                if !raw.is_ascii() {
                    return Err(CodecErr::NonAscii);
                }
                core::str::from_utf8(raw)
                    .map(Decoded::Ascii)
                    .map_err(|_| CodecErr::NonAscii)
            }
            0x60 => {
                let count = self.count(nibble, &mut at)?;
                let bytes = count.checked_mul(2).ok_or(CodecErr::Truncated)?;
                let raw = self.slice(at, bytes)?;
                self.charge(bytes)?;
                if char::decode_utf16(utf16_units(raw)).any(|c| c.is_err()) {
                    return Err(CodecErr::Encoding);
                }
                Ok(Decoded::Utf16(raw))
            }
            0x80 if nibble <= 7 => {
                let size = usize::from(nibble).checked_add(1).ok_or(CodecErr::Range)?;
                Ok(Decoded::Uid(read_be(self.body, at, size)?))
            }
            0xa0 | 0xc0 => {
                let count = self.count(nibble, &mut at)?;
                let refs = count
                    .checked_mul(self.ref_size)
                    .ok_or(CodecErr::Truncated)?;
                if refs > self.remaining(at)? {
                    return Err(CodecErr::Truncated);
                }
                // 자기 참조 입력이 단계마다 `count`만큼 할당하지 않도록 초기 용량을 제한한다.
                let mut items =
                    FallibleVec::try_with_capacity(count.min(INITIAL_CAPACITY).min(self.reads))?;
                if count > 0 {
                    *self.path.get_mut(depth).ok_or(CodecErr::Depth)? = index;
                }
                let next = depth.checked_add(1).ok_or(CodecErr::Depth)?;
                for i in 0..count {
                    let ref_at = i
                        .checked_mul(self.ref_size)
                        .and_then(|o| at.checked_add(o))
                        .ok_or(CodecErr::Truncated)?;
                    let child = self.reference(ref_at)?;
                    items.try_push(self.object(child, next)?)?;
                }
                Ok(Decoded::Array(items))
            }
            0xd0 => {
                let count = self.count(nibble, &mut at)?;
                let objects = count.checked_mul(2).ok_or(CodecErr::Budget)?;
                if objects > self.reads {
                    return Err(CodecErr::Budget);
                }
                let refs = objects
                    .checked_mul(self.ref_size)
                    .ok_or(CodecErr::Truncated)?;
                if refs > self.remaining(at)? {
                    return Err(CodecErr::Truncated);
                }
                let mut pairs = FallibleVec::try_with_capacity(count.min(INITIAL_CAPACITY))?;
                if count > 0 {
                    *self.path.get_mut(depth).ok_or(CodecErr::Depth)? = index;
                }
                let next = depth.checked_add(1).ok_or(CodecErr::Depth)?;
                for i in 0..count {
                    let key_at = i
                        .checked_mul(self.ref_size)
                        .and_then(|o| at.checked_add(o))
                        .ok_or(CodecErr::Truncated)?;
                    let value_at = count
                        .checked_add(i)
                        .and_then(|j| j.checked_mul(self.ref_size))
                        .and_then(|o| at.checked_add(o))
                        .ok_or(CodecErr::Truncated)?;
                    let key_ref = self.reference(key_at)?;
                    let value_ref = self.reference(value_at)?;
                    let key = self.object(key_ref, next)?;
                    if !matches!(key, Decoded::Ascii(_) | Decoded::Utf16(_)) {
                        return Err(CodecErr::Key);
                    }
                    let value = self.object(value_ref, next)?;
                    pairs.try_push((key, value))?;
                }
                Ok(Decoded::Dict(pairs))
            }
            _ => Err(CodecErr::Unsupported),
        }
    }
}

/// 상대가 보낸 `bplist00`을 경계 제한 아래 해독한다.
pub fn decode(bytes: &[u8]) -> Result<Decoded<'_>, CodecErr> {
    let header = MAGIC.len().checked_add(TRAILER).ok_or(CodecErr::Size)?;
    if bytes.len() < header {
        return Err(CodecErr::Truncated);
    }
    if bytes.get(..MAGIC.len()) != Some(&MAGIC[..]) {
        return Err(CodecErr::Magic);
    }
    let trailer_at = bytes
        .len()
        .checked_sub(TRAILER)
        .ok_or(CodecErr::Truncated)?;
    let trailer = bytes.get(trailer_at..).ok_or(CodecErr::Truncated)?;
    let offset_size = usize::from(*trailer.get(6).ok_or(CodecErr::Truncated)?);
    let ref_size = usize::from(*trailer.get(7).ok_or(CodecErr::Truncated)?);
    if !(1..=8).contains(&offset_size) || !(1..=8).contains(&ref_size) {
        return Err(CodecErr::Trailer);
    }
    let objects = read_be(trailer, 8, 8)?;
    let top = read_be(trailer, 16, 8)?;
    let table = read_be(trailer, 24, 8)?;
    let table = usize::try_from(table).map_err(|_| CodecErr::Trailer)?;
    if table <= MAGIC.len() || table > trailer_at {
        return Err(CodecErr::Trailer);
    }
    // 객체마다 최소 1바이트이므로 객체 영역보다 많은 선언은 거짓이다.
    let area = table.checked_sub(MAGIC.len()).ok_or(CodecErr::Trailer)?;
    let objects = usize::try_from(objects).map_err(|_| CodecErr::Trailer)?;
    if objects == 0 || objects > area || objects > MAX_READS {
        return Err(CodecErr::Trailer);
    }
    let top = usize::try_from(top).map_err(|_| CodecErr::Trailer)?;
    if top >= objects {
        return Err(CodecErr::Trailer);
    }
    let table_len = objects.checked_mul(offset_size).ok_or(CodecErr::Trailer)?;
    let table_end = table.checked_add(table_len).ok_or(CodecErr::Trailer)?;
    if table_end > trailer_at {
        return Err(CodecErr::Trailer);
    }
    let allowance = bytes
        .len()
        .saturating_mul(WORK_PER_BYTE)
        .saturating_add(WORK_BASE);
    let mut reader = Reader {
        body: bytes.get(..table).ok_or(CodecErr::Trailer)?,
        table: bytes.get(table..table_end).ok_or(CodecErr::Trailer)?,
        offset_size,
        ref_size,
        objects,
        reads: allowance.min(MAX_READS),
        payload: allowance.min(MAX_PAYLOAD_BYTES),
        path: [0; MAX_DEPTH],
    };
    for index in 0..objects {
        reader.offset(index)?;
    }
    reader.object(top, 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    // 단풍 2026-12-19. 시험 입력 생성 실패를 파서의 거부 결과와 분리해 전파한다.
    type R<T = ()> = Result<T, CodecErr>;

    fn bytes(v: &[u8]) -> R<FallibleVec<u8>> {
        let mut out = FallibleVec::try_new()?;
        out.try_extend_from_slice(v)?;
        Ok(out)
    }

    fn trailer_byte(data: &[u8], from_end: usize) -> R<u8> {
        let at = data.len().checked_sub(from_end).ok_or(CodecErr::Trailer)?;
        data.get(at).copied().ok_or(CodecErr::Trailer)
    }

    fn trailer_field(data: &[u8], index: usize) -> R<u64> {
        let fields = data.last_chunk::<24>().ok_or(CodecErr::Trailer)?;
        let offset = index.checked_mul(8).ok_or(CodecErr::Trailer)?;
        read_be(fields, offset, 8)
    }

    /// 객체 본문 목록으로 bplist를 직접 조립한다(오프셋 폭은 표 위치 기준).
    fn plist(objects: &[&[u8]], ref_size: u8, top: u64) -> R<FallibleVec<u8>> {
        let mut out = bytes(MAGIC)?;
        let mut offsets = [0usize; 512];
        let entries = offsets.get_mut(..objects.len()).ok_or(CodecErr::Size)?;
        for (offset, body) in entries.iter_mut().zip(objects) {
            *offset = out.len();
            out.try_extend_from_slice(body)?;
        }
        let table = out.len();
        let width = offset_width(table);
        for &offset in entries.iter() {
            number(&mut out, offset as u64, width)?;
        }
        out.try_extend_from_slice(&[0; 6])?;
        out.try_push(width as u8)?;
        out.try_push(ref_size)?;
        for field in [objects.len() as u64, top, table as u64] {
            number(&mut out, field, 8)?;
        }
        Ok(out)
    }

    fn roundtrip(value: &Value<'_>) -> Result<FallibleVec<u8>, CodecErr> {
        let data = encode(value)?;
        assert!(decode(&data)?.matches(value), "왕복 불일치");
        Ok(data)
    }

    fn integer_body(data: &[u8]) -> R<&[u8]> {
        let table = trailer_field(data, 2)? as usize;
        data.get(8..table).ok_or(CodecErr::Range)
    }

    #[test]
    fn unsigned_widths_follow_cf_sign_rule() -> R {
        let cases: [(u64, &[u8]); 10] = [
            (0, b"\x10\x00"),
            (0xff, b"\x10\xff"),
            (0x100, b"\x11\x01\x00"),
            (0xffff, b"\x11\xff\xff"),
            (0x1_0000, b"\x12\x00\x01\x00\x00"),
            (0xffff_ffff, b"\x12\xff\xff\xff\xff"),
            (0x1_0000_0000, b"\x13\x00\x00\x00\x01\x00\x00\x00\x00"),
            (
                0x7fff_ffff_ffff_ffff,
                b"\x13\x7f\xff\xff\xff\xff\xff\xff\xff",
            ),
            (
                1u64 << 63,
                b"\x14\x00\x00\x00\x00\x00\x00\x00\x00\x80\x00\x00\x00\x00\x00\x00\x00",
            ),
            (
                u64::MAX,
                b"\x14\x00\x00\x00\x00\x00\x00\x00\x00\xff\xff\xff\xff\xff\xff\xff\xff",
            ),
        ];
        for (value, expected) in cases {
            let data = roundtrip(&Value::Unsigned(value))?;
            assert_eq!(integer_body(&data)?, expected, "{value:#x}");
            assert!(matches!(decode(&data)?, Decoded::Unsigned(v) if v == value));
        }
        Ok(())
    }

    #[test]
    fn sixteen_byte_unsigned_and_root_trailer() -> R {
        let data = encode(&Value::Unsigned(1u64 << 63))?;
        assert_eq!(data.get(..9), Some(&b"bplist00\x14"[..]));
        assert_eq!(data.get(9..17), Some(&[0u8; 8][..]));
        assert_eq!(data.get(17..25), Some(&(1u64 << 63).to_be_bytes()[..]));
        assert_eq!(data.get(25), Some(&8));
        assert_eq!(data.len(), 25 + 1 + 32);
        assert_eq!(trailer_field(&data, 0)?, 1);
        assert_eq!(trailer_field(&data, 1)?, 0);
        assert_eq!(data.last(), Some(&25));
        Ok(())
    }

    #[test]
    fn negative_signed_is_eight_byte_twos_complement() -> R {
        for (value, expected) in [
            (-1i64, [0xffu8; 8]),
            (i64::MIN, [0x80, 0, 0, 0, 0, 0, 0, 0]),
            (-256, [0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x00]),
        ] {
            let data = roundtrip(&Value::Signed(value))?;
            let body = integer_body(&data)?;
            assert_eq!(body.first(), Some(&0x13));
            assert_eq!(body.get(1..).ok_or(CodecErr::Truncated)?, &expected[..]);
            assert!(matches!(decode(&data)?, Decoded::Signed(v) if v == value));
        }
        Ok(())
    }

    #[test]
    fn non_negative_signed_takes_unsigned_canonical_form() -> R {
        for value in [0i64, 5, 0x100, i64::MAX] {
            let signed_bytes = roundtrip(&Value::Signed(value))?;
            let unsigned_bytes = encode(&Value::Unsigned(value as u64))?;
            assert_eq!(signed_bytes.as_slice(), unsigned_bytes.as_slice());
            assert!(matches!(decode(&signed_bytes)?, Decoded::Unsigned(v) if v == value as u64));
        }
        // 0x13으로 쓴 비음수도 Unsigned로 정준화한다.
        let data = plist(&[b"\x13\x00\x00\x00\x00\x00\x00\x00\x05"], 1, 0)?;
        assert!(matches!(decode(&data)?, Decoded::Unsigned(5)));
        Ok(())
    }

    fn int128_object(high: u64, low: u64) -> [u8; 17] {
        let mut raw = [0u8; 17];
        raw[0] = 0x14;
        raw[1..9].copy_from_slice(&high.to_be_bytes());
        raw[9..17].copy_from_slice(&low.to_be_bytes());
        raw
    }

    #[test]
    fn sixteen_byte_integer_requires_zero_high_half() -> R {
        for expected in [-1i64, -2i64, i64::MIN] {
            let raw = int128_object(u64::MAX, u64::from_be_bytes(expected.to_be_bytes()));
            assert!(
                matches!(decode(&plist(&[&raw], 1, 0)?), Ok(Decoded::Signed(v)) if v == expected),
                "{expected}"
            );
        }
        for non_neg in [0i64, 5i64, i64::MAX] {
            let raw = int128_object(u64::MAX, u64::from_be_bytes(non_neg.to_be_bytes()));
            assert_eq!(
                decode(&plist(&[&raw], 1, 0)?).err(),
                Some(CodecErr::Range),
                "{non_neg}"
            );
        }
        for bad_high in [1u64, u64::MAX - 1] {
            let raw = int128_object(bad_high, 0);
            assert_eq!(decode(&plist(&[&raw], 1, 0)?).err(), Some(CodecErr::Range));
        }
        assert_eq!(
            decode(&plist(&[b"\x15\x00"], 1, 0)?).err(),
            Some(CodecErr::Unsupported)
        );
        Ok(())
    }

    #[test]
    fn reals_round_trip_bitwise() -> R {
        for value in [
            0.0f64,
            -0.0,
            1.5,
            -2.25e300,
            f64::INFINITY,
            f64::MIN_POSITIVE,
            f64::NAN,
        ] {
            let data = roundtrip(&Value::Real(value))?;
            let body = integer_body(&data)?;
            assert_eq!(body.first(), Some(&0x23));
            assert_eq!(
                body.get(1..).ok_or(CodecErr::Truncated)?,
                &value.to_bits().to_be_bytes()[..]
            );
        }
        let single = plist(&[b"\x22\x3f\xc0\x00\x00"], 1, 0)?;
        assert!(matches!(decode(&single)?, Decoded::Real(v) if v == 1.5));
        Ok(())
    }

    #[test]
    fn reference_width_boundary_at_256_objects() -> R {
        const T: Value<'static> = Value::Bool(true);
        // 배열 1개 + 원소 254개 = 255개 → 참조 1바이트.
        let items = [T; 255];
        let data = roundtrip(&Value::Array(&items[..254]))?;
        assert_eq!(trailer_field(&data, 0)?, 255);
        assert_eq!(trailer_byte(&data, 25)?, 1);
        // 256개 → CF 판독기 조건(1 << 8 <= 256 거부)에 따라 2바이트.
        let data = roundtrip(&Value::Array(&items[..255]))?;
        assert_eq!(trailer_field(&data, 0)?, 256);
        assert_eq!(trailer_byte(&data, 25)?, 2);
        let table = trailer_field(&data, 2)? as usize;
        // 루트 배열: 0xaf 0x10 0xff 다음 2바이트 참조 255개.
        let refs = table.checked_sub(510).ok_or(CodecErr::Range)?;
        let header = data.get(..refs).and_then(|v| v.last_chunk::<3>());
        assert_eq!(header, Some(b"\xaf\x10\xff"));
        Ok(())
    }

    #[test]
    fn offset_width_follows_offset_table_position() -> R {
        // 오프셋 표가 255에서 시작 → 1바이트.
        let payload = [0x5au8; 245];
        let data = roundtrip(&Value::Data(&payload[..244]))?;
        assert_eq!(trailer_field(&data, 2)?, 255);
        assert_eq!(trailer_byte(&data, 26)?, 1);
        // 256에서 시작 → 최대 객체 오프셋(8)과 무관하게 2바이트.
        let data = roundtrip(&Value::Data(&payload[..245]))?;
        assert_eq!(trailer_field(&data, 2)?, 256);
        assert_eq!(trailer_byte(&data, 26)?, 2);
        Ok(())
    }

    #[test]
    fn widths_are_only_one_two_four_eight() {
        for (value, width) in [
            (0usize, 1usize),
            (0xff, 1),
            (0x100, 2),
            (0xffff, 2),
            (0x1_0000, 4),
            (usize::MAX, if usize::BITS == 64 { 8 } else { 4 }),
        ] {
            assert_eq!(ref_width(value), width);
            assert_eq!(offset_width(value), width);
        }
    }

    #[test]
    fn dictionary_preserves_insertion_order() -> R {
        let out = encode(&Value::Dict(&[
            ("b", Value::Bool(true)),
            ("a", Value::Bool(false)),
        ]))?;
        assert_eq!(
            out.get(8..19),
            Some(&b"\x51b\x51a\x09\x08\xd2\x00\x01\x02\x03"[..])
        );
        Ok(())
    }

    #[test]
    fn mixed_tree_round_trips() -> R {
        let long = "abcdefghijklmnopqrstuvwxyz0123456789";
        let blob = [7u8; 300];
        let inner = [
            Value::Unsigned(0x1234),
            Value::Signed(-1),
            Value::Real(-0.5),
            Value::Data(&blob),
            Value::Array(&[]),
            Value::Dict(&[]),
        ];
        let tree = Value::Dict(&[
            ("speechMode", Value::Signed(-1)),
            ("maxFPS", Value::Unsigned(60)),
            ("big", Value::Unsigned(u64::MAX)),
            ("ratio", Value::Real(1.25)),
            ("name", Value::Ascii(long)),
            ("enabled", Value::Bool(false)),
            ("list", Value::Array(&inner)),
        ]);
        let data = roundtrip(&tree)?;
        let decoded = decode(&data)?;
        assert!(matches!(
            decoded.get("speechMode"),
            Some(Decoded::Signed(-1))
        ));
        assert!(matches!(
            decoded.get("big"),
            Some(Decoded::Unsigned(u64::MAX))
        ));
        assert!(decoded.get("missing").is_none());
        Ok(())
    }

    fn nest(level: usize, inner: &Value<'_>, check: &mut dyn FnMut(&Value<'_>) -> R) -> R {
        if let Some(next) = level.checked_sub(1) {
            let outer = Value::Array(core::slice::from_ref(inner));
            nest(next, &outer, check)
        } else {
            check(inner)
        }
    }

    #[test]
    fn encode_depth_limit() -> R {
        // 배열 64겹 + 잎 → 잎 깊이 64 허용.
        nest(64, &Value::Bool(true), &mut |v| {
            let data = encode(v)?;
            assert!(decode(&data)?.matches(v));
            Ok(())
        })?;
        nest(65, &Value::Bool(true), &mut |v| {
            assert_eq!(encode(v).err(), Some(CodecErr::Depth));
            Ok(())
        })
    }

    fn chain(arrays: usize) -> R<FallibleVec<u8>> {
        let mut bodies = [[0u8; 2]; 128];
        for (next, body) in (1u8..).zip(bodies.iter_mut()).take(arrays) {
            *body = [0xa1, next];
        }
        *bodies.get_mut(arrays).ok_or(CodecErr::Size)? = [0x09, 0x00];
        let refs = bodies.each_ref().map(|body| body.as_slice());
        plist(refs.get(..=arrays).ok_or(CodecErr::Size)?, 1, 0)
    }

    #[test]
    fn decode_depth_limit() -> R {
        assert!(matches!(decode(&chain(64)?)?, Decoded::Array(_)));
        assert_eq!(decode(&chain(65)?).err(), Some(CodecErr::Depth));
        assert_eq!(decode(&chain(100)?).err(), Some(CodecErr::Depth));
        Ok(())
    }

    #[test]
    fn cycles_are_rejected() -> R {
        // 자기 참조 배열.
        assert_eq!(
            decode(&plist(&[b"\xa1\x00"], 1, 0)?).err(),
            Some(CodecErr::Cycle)
        );
        // A → B → A.
        assert_eq!(
            decode(&plist(&[b"\xa1\x01", b"\xa1\x00"], 1, 0)?).err(),
            Some(CodecErr::Cycle)
        );
        // 사전 값이 자신을 가리킴.
        assert_eq!(
            decode(&plist(&[b"\xd1\x01\x00", b"\x51k"], 1, 0)?).err(),
            Some(CodecErr::Cycle)
        );
        Ok(())
    }

    #[test]
    fn shared_children_are_allowed() -> R {
        // 순환이 아닌 공유 참조(DAG)는 허용.
        let data = plist(&[b"\xa2\x01\x01", b"\x09"], 1, 0)?;
        assert!(matches!(decode(&data)?, Decoded::Array(items) if items.len() == 2));
        Ok(())
    }

    #[test]
    fn fan_out_exhausts_read_budget() -> R {
        // 12단계 × 15개 공유 참조 → 15^12 읽기. 0xaf는 확장 개수(0x10 15)를 뒤따르게 한다.
        let mut storage = [[0u8; 18]; 13];
        for (next, body) in (1u8..=12).zip(&mut storage) {
            body[..3].copy_from_slice(&[0xaf, 0x10, 15]);
            body[3..].fill(next);
        }
        storage[12][0] = 0x09;
        let mut refs = storage.each_ref().map(|body| body.as_slice());
        refs[12] = &storage[12][..1];
        assert_eq!(decode(&plist(&refs, 1, 0)?).err(), Some(CodecErr::Budget));
        Ok(())
    }

    #[test]
    fn repeated_large_payload_exhausts_payload_budget() -> R {
        let mut text = [b'a'; 102];
        text[0] = 0x5f;
        text[1] = 0x10;
        text[2] = 99;
        let mut root = [1u8; 23];
        root[0] = 0xaf;
        root[1] = 0x10;
        root[2] = 20;
        let data = plist(&[&root, &text[..]], 1, 0)?;
        assert_eq!(decode(&data).err(), Some(CodecErr::Budget));
        // 한 번만 읽으면 통과.
        let mut once = [1u8; 4];
        once[0] = 0xa1;
        assert!(decode(&plist(&[&once[..2], &text[..]], 1, 0)?).is_ok());
        Ok(())
    }

    #[test]
    fn dictionary_entry_count_is_bounded_by_reads() -> R {
        // 개수 0xffff 사전: 개수가 남은 데이터보다 커 개수 판독 단계에서 먼저 거부된다.
        let data = plist(&[b"\xdf\x11\xff\xff"], 1, 0)?;
        assert_eq!(decode(&data).err(), Some(CodecErr::Truncated));
        let mut big = bytes(b"\xdf\x12\x00\x01\x00\x00")?;
        for _ in 0..(2 * 0x1_0000) {
            big.try_push(0)?;
        }
        assert_eq!(decode(&plist(&[&big], 1, 0)?).err(), Some(CodecErr::Budget));
        Ok(())
    }

    #[test]
    fn truncated_inputs_are_rejected() -> R {
        let data = encode(&Value::Dict(&[
            ("a", Value::Unsigned(u64::MAX)),
            ("b", Value::Signed(-1)),
            ("c", Value::Array(&[Value::Real(2.0), Value::Data(b"xyz")])),
        ]))?;
        for len in 0..data.len() {
            assert!(
                decode(data.get(..len).ok_or(CodecErr::Truncated)?).is_err(),
                "길이 {len}"
            );
        }
        assert!(decode(&data).is_ok());
        Ok(())
    }

    #[test]
    fn mutated_inputs_never_panic() -> R {
        let data = encode(&Value::Dict(&[
            ("speechMode", Value::Signed(-1)),
            ("big", Value::Unsigned(1u64 << 63)),
            (
                "x",
                Value::Array(&[Value::Real(2.0), Value::Ascii("abcdefghijklmnopq")]),
            ),
        ]))?;
        let mut copy = bytes(&data)?;
        for at in 0..copy.len() {
            for mask in [0x01u8, 0x0f, 0x10, 0x80, 0xff] {
                *copy.get_mut(at).ok_or(CodecErr::Range)? ^= mask;
                let _ = decode(&copy);
                *copy.get_mut(at).ok_or(CodecErr::Range)? ^= mask;
            }
        }
        // 의사 난수 입력.
        let mut seed = 0x2545_f491_4f6c_dd1du64;
        let mut buf = [0u8; 160];
        for round in 0..4000 {
            for b in buf.iter_mut() {
                seed ^= seed << 13;
                seed ^= seed >> 7;
                seed ^= seed << 17;
                *b = seed as u8;
            }
            buf[..8].copy_from_slice(MAGIC);
            let len = 40 + round % 120;
            let _ = decode(buf.get(..len).ok_or(CodecErr::Truncated)?);
        }
        Ok(())
    }

    #[test]
    fn trailer_is_validated() -> R {
        let good = encode(&Value::Array(&[Value::Bool(true)]))?;
        let n = good.len();
        assert!(decode(&good).is_ok());
        let mutate = |at: usize, value: u8| -> R<Option<CodecErr>> {
            let mut copy = bytes(&good)?;
            *copy.get_mut(at).ok_or(CodecErr::Range)? = value;
            Ok(decode(&copy).err())
        };
        assert_eq!(mutate(0, b'x')?, Some(CodecErr::Magic));
        assert_eq!(mutate(7, b'1')?, Some(CodecErr::Magic));
        assert_eq!(mutate(n - 26, 0)?, Some(CodecErr::Trailer)); // 오프셋 폭 0
        assert_eq!(mutate(n - 26, 9)?, Some(CodecErr::Trailer)); // 오프셋 폭 9
        assert_eq!(mutate(n - 25, 0)?, Some(CodecErr::Trailer)); // 참조 폭 0
        assert_eq!(mutate(n - 25, 9)?, Some(CodecErr::Trailer)); // 참조 폭 9
        assert_eq!(mutate(n - 17, 0)?, Some(CodecErr::Trailer)); // 객체 0개
        assert_eq!(mutate(n - 17, 200)?, Some(CodecErr::Trailer)); // 객체 수 > 객체 영역
        assert_eq!(mutate(n - 9, 2)?, Some(CodecErr::Trailer)); // 루트 >= 객체 수
        assert_eq!(mutate(n - 1, 8)?, Some(CodecErr::Trailer)); // 표가 객체 영역 없음
        assert_eq!(mutate(n - 1, 200)?, Some(CodecErr::Trailer)); // 표가 트레일러 뒤
        assert_eq!(mutate(n - 24, 1)?, Some(CodecErr::Trailer)); // 64비트 초과 객체 수
                                                                 // 오프셋이 오프셋 표 또는 머리말을 가리킴.
        let table = trailer_field(&good, 2)? as usize;
        assert_eq!(mutate(table, table as u8)?, Some(CodecErr::Range));
        assert_eq!(mutate(table, 3)?, Some(CodecErr::Range));
        // 범위 밖 참조.
        assert_eq!(mutate(10, 7)?, Some(CodecErr::Range));
        assert_eq!(decode(b"bplist00").err(), Some(CodecErr::Truncated));
        Ok(())
    }

    #[test]
    fn unreachable_bad_offset_is_rejected() -> R {
        // 루트(객체 0, 부울)는 객체 1을 참조하지 않는다. 지연 검사만으로는 객체 1의 잘못된
        // 오프셋을 놓치므로 해독 전 전체 오프셋 표 검사가 이를 거부해야 한다.
        let good = plist(&[b"\x09", b"\x08"], 1, 0)?;
        assert!(matches!(decode(&good)?, Decoded::Bool(true)));
        let table = trailer_field(&good, 2)? as usize;
        assert_eq!(offset_width(table), 1);
        for bad in [table as u8, (table + 1) as u8, 0xff, 3, 0] {
            let mut copy = bytes(&good)?;
            *copy.get_mut(table + 1).ok_or(CodecErr::Range)? = bad;
            assert_eq!(decode(&copy).err(), Some(CodecErr::Range), "오프셋 {bad}");
        }
        Ok(())
    }

    #[test]
    fn declared_objects_are_capped() -> R {
        let mut data = bytes(MAGIC)?;
        for _ in 0..(MAX_READS + 1) {
            data.try_push(0x09)?;
        }
        let table = data.len();
        for _ in 0..(MAX_READS + 1) {
            data.try_extend_from_slice(&[0, 8, 0, 0])?;
        }
        data.try_extend_from_slice(&[0; 6])?;
        data.try_push(4)?;
        data.try_push(4)?;
        for field in [(MAX_READS + 1) as u64, 0, table as u64] {
            number(&mut data, field, 8)?;
        }
        assert_eq!(decode(&data).err(), Some(CodecErr::Trailer));
        Ok(())
    }

    #[test]
    fn extended_types_decode() -> R {
        assert!(matches!(decode(&plist(&[b"\x00"], 1, 0)?)?, Decoded::Null));
        assert!(matches!(
            decode(&plist(&[b"\x08"], 1, 0)?)?,
            Decoded::Bool(false)
        ));
        assert!(matches!(
            decode(&plist(&[b"\x33\x41\xd0\x00\x00\x00\x00\x00\x00"], 1, 0)?)?,
            Decoded::Date(v) if v == 1_073_741_824.0
        ));
        assert!(matches!(
            decode(&plist(&[b"\x81\x01\x02"], 1, 0)?)?,
            Decoded::Uid(0x0102)
        ));
        assert!(matches!(
            decode(&plist(&[b"\xc1\x01", b"\x09"], 1, 0)?)?,
            Decoded::Array(_)
        ));
        // UTF-16 키 "단" 조회.
        let raw = plist(&[b"\xd1\x01\x02", b"\x61\xb2\xe8", b"\x09"], 1, 0)?;
        let dict = decode(&raw)?;
        assert!(matches!(dict.get("단"), Some(Decoded::Bool(true))));
        assert!(dict.get("다").is_none());
        // 짝 없는 상위 서로게이트.
        assert_eq!(
            decode(&plist(&[b"\x61\xd8\x00"], 1, 0)?).err(),
            Some(CodecErr::Encoding)
        );
        Ok(())
    }

    #[test]
    fn malformed_objects_are_rejected() -> R {
        let cases: [(&[&[u8]], CodecErr); 9] = [
            (&[b"\x51\x80"], CodecErr::NonAscii),
            (&[b"\xd1\x01\x02", b"\x10\x01", b"\x09"], CodecErr::Key),
            (&[b"\x70"], CodecErr::Unsupported),
            (&[b"\x01"], CodecErr::Unsupported),
            (&[b"\x24\x00\x00"], CodecErr::Unsupported),
            (&[b"\x88\x00"], CodecErr::Unsupported),
            (&[b"\x5f\x20\x01a"], CodecErr::Unsupported),
            (&[b"\x45ab"], CodecErr::Truncated),
            (&[b"\xa2\x01"], CodecErr::Truncated),
        ];
        for (objects, err) in cases {
            assert_eq!(decode(&plist(objects, 1, 0)?).err(), Some(err));
        }
        Ok(())
    }
}
