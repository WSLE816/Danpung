// SPDX-License-Identifier: GPL-3.0-or-later
//! 현재 프로세스에 적재된 모듈이 제공한 ABI v2 계약만 해석한다.
//!
//! 순수 해석 계층(`/proc/self/maps` 줄 판독, ELF 헤더·푸터·앵커 검증)은 대상과 무관하게
//! 컴파일되어 호스트 단위 시험으로 검증하고, `open`/`read`/`dl*` 호출만 Android 전용이다.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]
#![deny(unsafe_op_in_unsafe_fn)]
mod gate;
pub use gate::{BindConflict, Binding};

use crate::{
    abi_generated::{
        DAnchorV2, DTrampolineFooter, D_ANCHOR_V2_MAGIC, D_MICRO_ABI_VERSION,
        D_TRAMPOLINE_FOOTER_MAGIC,
    },
    FixedVec,
};
#[cfg(target_os = "android")]
use core::ffi::c_void;
use core::{
    ffi::CStr,
    mem::{align_of, size_of},
    ptr,
    sync::atomic::{AtomicU32, Ordering},
};

/// KitKat ARM 링커의 세그먼트 매핑 단위.
const PAGE: usize = 4096;
/// 경로(PATH_MAX 4096)를 포함한 정상 maps 줄은 이보다 짧다. 넘는 줄은 무관한 줄로 건너뛴다.
const LINE_MAX: usize = 4352;
/// 신호 폭주 시 무한 재시도를 막는 연속 EINTR 상한.
pub(crate) const MAX_EINTR: u32 = 1024;
const EINTR: i32 = 4;
const PT_LOAD: u32 = 1;
const PT_DYNAMIC: u32 = 2;
const PF_RX: u32 = 5;
const PF_RW: u32 = 6;

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub(crate) struct FileId {
    device_major: u32,
    device_minor: u32,
    inode: u64,
}
#[derive(Copy, Clone, Debug)]
pub(crate) struct Region {
    start: usize,
    end: usize,
    offset: usize,
    read: bool,
    write: bool,
    exec: bool,
    id: FileId,
}
impl Region {
    fn contains(&self, addr: usize, len: usize) -> bool {
        addr >= self.start && addr.checked_add(len).is_some_and(|end| end <= self.end)
    }
    fn read_only(&self) -> bool {
        self.read && !self.write
    }
    /// 이 VMA가 덮는 파일 범위 [offset, file_end).
    fn file_end(&self) -> Option<usize> {
        self.offset.checked_add(self.end.checked_sub(self.start)?)
    }
}
fn anonymous(m: &Region, path: &[u8]) -> bool {
    m.id.inode == 0 && (path.is_empty() || path.starts_with(b"[anon:"))
}
pub(crate) fn basename(path: &[u8]) -> &[u8] {
    path.rsplit(|b| *b == b'/').next().unwrap_or(path)
}
fn number(bytes: &[u8], radix: u64) -> Option<u64> {
    if bytes.is_empty() {
        return None;
    }
    bytes.iter().try_fold(0u64, |n, &b| {
        let d = match b {
            b'0'..=b'9' => b.wrapping_sub(b'0'),
            b'a'..=b'f' => b.wrapping_sub(b'a').wrapping_add(10),
            b'A'..=b'F' => b.wrapping_sub(b'A').wrapping_add(10),
            _ => return None,
        };
        if u64::from(d) >= radix {
            return None;
        }
        n.checked_mul(radix)?.checked_add(u64::from(d))
    })
}
fn pair(bytes: &[u8], delim: u8) -> Option<(&[u8], &[u8])> {
    let n = bytes.iter().position(|b| *b == delim)?;
    Some((bytes.get(..n)?, bytes.get(n.checked_add(1)?..)?))
}
fn word<'a>(s: &mut &'a [u8]) -> Option<&'a [u8]> {
    *s = s.trim_ascii_start();
    let n = s
        .iter()
        .position(u8::is_ascii_whitespace)
        .unwrap_or(s.len());
    let (first, rest) = s.split_at_checked(n)?;
    *s = rest;
    if first.is_empty() {
        None
    } else {
        Some(first)
    }
}
fn parse_map(mut line: &[u8]) -> Option<(Region, &[u8])> {
    let (lo, hi) = pair(word(&mut line)?, b'-')?;
    let perm = word(&mut line)?;
    let off = word(&mut line)?;
    let (major, minor) = pair(word(&mut line)?, b':')?;
    let inode = number(word(&mut line)?, 10)?;
    let id = FileId {
        device_major: u32::try_from(number(major, 16)?).ok()?,
        device_minor: u32::try_from(number(minor, 16)?).ok()?,
        inode,
    };
    let region = Region {
        start: usize::try_from(number(lo, 16)?).ok()?,
        end: usize::try_from(number(hi, 16)?).ok()?,
        offset: usize::try_from(number(off, 16)?).ok()?,
        read: perm.first() == Some(&b'r'),
        write: perm.get(1) == Some(&b'w'),
        exec: perm.get(2) == Some(&b'x'),
        id,
    };
    if region.start >= region.end {
        return None;
    }
    Some((region, line.trim_ascii_start()))
}

/// maps 원문 공급자의 한 번 읽기 결과.
pub(crate) enum Chunk {
    Data(usize),
    /// `read()`가 EINTR로 중단됨. 같은 위치에서 다시 읽는다.
    Interrupted,
    Failed,
}
pub(crate) trait MapsSource {
    fn fill(&mut self, buf: &mut [u8]) -> Chunk;
}

/// `read()` 반환값을 [`Chunk`]로 바꾼다. errno는 음수 반환일 때만 읽는다.
pub(crate) fn read_chunk(n: isize, cap: usize, errno: impl FnOnce() -> i32) -> Chunk {
    match usize::try_from(n) {
        Ok(n) if n <= cap => Chunk::Data(n),
        Ok(_) => Chunk::Failed,
        Err(_) if errno() == EINTR => Chunk::Interrupted,
        Err(_) => Chunk::Failed,
    }
}
/// `open()`을 EINTR이면 다시 부른다. 연속 `MAX_EINTR + 1`회 모두 EINTR이거나 다른 오류면 None.
pub(crate) fn open_retrying(mut open: impl FnMut() -> i32, errno: impl Fn() -> i32) -> Option<i32> {
    for _ in 0..=MAX_EINTR {
        let fd = open();
        if fd >= 0 {
            return Some(fd);
        }
        if errno() != EINTR {
            return None;
        }
    }
    None
}

/// maps 원문을 줄 단위로 해석한다. EINTR은 재시도하고, `LINE_MAX`를 넘는 줄은 다음 `\n`까지
/// 버린 뒤 그 줄만 건너뛴다. 정상 길이 줄의 해석 실패, 읽기 오류, 끝의 미완성 줄은 거부한다.
/// EINTR이 연속 `MAX_EINTR`회를 넘으면(신호 폭주) 무한 대기 대신 판독 실패로 끝나며, 바인딩은
/// `Rejected`가 된다(의도된 fail-closed 상한).
pub(crate) fn scan<S: MapsSource>(
    mut src: S,
    mut visit: impl FnMut(Region, &[u8]) -> Option<()>,
) -> Option<()> {
    let mut line = FixedVec::<u8, LINE_MAX>::new();
    let mut skipping = false;
    let mut interrupts = 0u32;
    let mut buf = [0u8; 1024];
    loop {
        let n = match src.fill(&mut buf) {
            Chunk::Data(n) => n,
            Chunk::Interrupted => {
                interrupts = interrupts.checked_add(1)?;
                if interrupts > MAX_EINTR {
                    return None;
                }
                continue;
            }
            Chunk::Failed => return None,
        };
        interrupts = 0;
        if n == 0 {
            return (line.is_empty() && !skipping).then_some(());
        }
        for &b in buf.get(..n)? {
            if b == b'\n' {
                if skipping {
                    skipping = false;
                } else {
                    let (r, path) = parse_map(&line)?;
                    visit(r, path)?;
                }
                line.clear();
            } else if !skipping && line.try_push(b).is_err() {
                line.clear();
                skipping = true;
            }
        }
    }
}

pub(crate) enum Identity {
    Missing,
    Unique(FileId),
    Ambiguous,
}
/// 기본 이름이 같은 offset 0 읽기 매핑을 찾는다. 같은 파일의 offset 0 매핑은 여러 개
/// (헤더 R + 텍스트 RX + RW 첫 페이지 등)여도 되지만, 서로 다른 파일이면 모호하다.
pub(crate) fn identify<S: MapsSource>(src: S, name: &[u8]) -> Option<Identity> {
    let mut found: Option<FileId> = None;
    let mut ambiguous = false;
    scan(src, |m, path| {
        if m.read && m.offset == 0 && m.id.inode != 0 && basename(path) == name {
            match found {
                Some(id) if id != m.id => ambiguous = true,
                _ => found = Some(m.id),
            }
        }
        Some(())
    })?;
    Some(match (found, ambiguous) {
        (_, true) => Identity::Ambiguous,
        (Some(id), false) => Identity::Unique(id),
        (None, false) => Identity::Missing,
    })
}
pub(crate) fn module_regions<S: MapsSource>(src: S, id: FileId) -> Option<FixedVec<Region, 32>> {
    let mut regions = FixedVec::new();
    scan(src, |m, _| {
        if m.id == id {
            regions.try_push(m).ok()?;
        }
        Some(())
    })?;
    Some(regions)
}

#[repr(C)]
#[derive(Copy, Clone)]
struct Ehdr {
    ident: [u8; 16],
    kind: u16,
    machine: u16,
    version: u32,
    entry: u32,
    phoff: u32,
    shoff: u32,
    flags: u32,
    ehsize: u16,
    phentsize: u16,
    phnum: u16,
    shentsize: u16,
    shnum: u16,
    shstrndx: u16,
}
#[repr(C)]
#[derive(Copy, Clone, Debug)]
struct Phdr {
    kind: u32,
    offset: u32,
    vaddr: u32,
    paddr: u32,
    filesz: u32,
    memsz: u32,
    flags: u32,
    align: u32,
}
fn page_down(x: usize) -> usize {
    x & !(PAGE.wrapping_sub(1))
}
fn page_up(x: usize) -> Option<usize> {
    Some(page_down(x.checked_add(PAGE.wrapping_sub(1))?))
}
/// 세그먼트 p의 파일 범위와 겹치는 VMA m에서 적재 편향을 역산한다.
///
/// KitKat 링커는 `page_down(p_offset)` 파일 페이지를 `bias + page_down(p_vaddr)`에 매핑하므로
/// `bias = m.start + page_down(p_offset) - m.offset - page_down(p_vaddr)`이다.
/// p_vaddr != p_offset(.bss 페이지 확장, 0이 아닌 최소 가상주소)도 이 식으로 처리한다.
/// 세그먼트 첫 페이지를 덮는 VMA에서 p_vaddr가 페이지 정렬이면 작업지시서의
/// `rx_region.start - rx_phdr.vaddr`와 같고, 비정렬 p_vaddr(게스트 mock RX 0x11128)에서는
/// 그 식이 `p_vaddr % 4096`만큼 작게 나오므로 페이지 정규화 식을 쓴다.
fn segment_bias(m: &Region, p: &Phdr) -> Option<usize> {
    let off = usize::try_from(p.offset).ok()?;
    let va = usize::try_from(p.vaddr).ok()?;
    if !va.wrapping_sub(off).is_multiple_of(PAGE) {
        return None;
    }
    let file_lo = page_down(off);
    let file_hi = page_up(off.checked_add(usize::try_from(p.filesz).ok()?)?)?;
    let m_hi = m.file_end()?;
    if m.offset >= file_hi || m_hi <= file_lo {
        return None;
    }
    let va_lo = page_down(va);
    // 랩어라운드로 구한 뒤 checked 정방향 대조로만 채택한다.
    let bias = m
        .start
        .wrapping_add(file_lo)
        .wrapping_sub(m.offset)
        .wrapping_sub(va_lo);
    let mapped = if m.offset >= file_lo {
        bias.checked_add(va_lo)?
            .checked_add(m.offset.checked_sub(file_lo)?)?
            == m.start
    } else {
        bias.checked_add(va_lo)? == m.start.checked_add(file_lo.checked_sub(m.offset)?)?
    };
    (mapped && bias.is_multiple_of(PAGE)).then_some(bias)
}

/// 검증된 적재 이미지 한 개. 모든 주소 계산은 `bias + p_vaddr`로만 한다.
pub(crate) struct Image<'r> {
    regions: &'r [Region],
    id: FileId,
    bias: usize,
    loads: FixedVec<Phdr, 16>,
    rx: Phdr,
    dynamic: Option<Phdr>,
}
/// 파일 오프셋 [off, off + len)을 담은 PT_LOAD가 그 바이트를 두는 가상주소와 at이 같은지.
/// 이 PT_LOAD가 없으면 None.
fn placed_at(loads: &[Phdr], bias: usize, off: usize, len: usize, at: usize) -> Option<bool> {
    let end = off.checked_add(len)?;
    let p = loads.iter().find(|p| {
        let lo = p.offset as usize;
        lo <= off && (lo.checked_add(p.filesz as usize)).is_some_and(|hi| end <= hi)
    })?;
    let va = bias
        .checked_add(p.vaddr as usize)?
        .checked_add(off.checked_sub(p.offset as usize)?)?;
    Some(va == at)
}

impl<'r> Image<'r> {
    /// 파일 오프셋 [file_off, file_off + len)을 덮는 읽기 전용 파일 매핑의 가상주소 후보를
    /// 실행 VMA 우선으로 낸다(Ehdr·Phdr[] 전용).
    ///
    /// GNU_RELRO로 r--가 된 페이지는 재배치와 꼬리 0 채움을 거친 사본이라 같은 파일 오프셋이어도
    /// 바이트가 파일과 다를 수 있다. 호출자는 후보마다 [`placed_at`]으로 자기 일관성을 확인한다.
    fn vaddr_at_file_offset(
        regions: &[Region],
        file_off: usize,
        len: usize,
    ) -> impl Iterator<Item = usize> + '_ {
        let end = file_off.checked_add(len);
        let exec = regions.iter().filter(|m| m.exec);
        let rest = regions.iter().filter(|m| !m.exec);
        exec.chain(rest).filter_map(move |m| {
            if m.read_only() && m.offset <= file_off && end? <= m.file_end()? {
                m.start.checked_add(file_off.checked_sub(m.offset)?)
            } else {
                None
            }
        })
    }

    /// exec는 이 적재 인스턴스의 실행 VMA(예: 바인딩 심볼을 담은 VMA)다.
    ///
    /// # Safety
    /// regions는 현재 프로세스의 실제 매핑이고 호출 중 해제되지 않아야 한다.
    pub(crate) unsafe fn parse(regions: &'r [Region], id: FileId, exec: &Region) -> Option<Self> {
        if !exec.exec || !exec.read || exec.write || exec.id != id {
            return None;
        }
        let ehdr = size_of::<Ehdr>();
        for at in Self::vaddr_at_file_offset(regions, 0, ehdr) {
            // SAFETY: vaddr_at_file_offset covered the entire header in a
            // readable mapping. The integer-only ELF layout accepts arbitrary bytes.
            let h: Ehdr = unsafe { ptr::read_unaligned(at as *const Ehdr) };
            if h.ident.get(..7) != Some(b"\x7fELF\x01\x01\x01".as_slice())
                || h.kind != 3
                || h.machine != 40
                || h.version != 1
                || usize::from(h.ehsize) != ehdr
                || usize::from(h.phentsize) != size_of::<Phdr>()
                || h.phnum == 0
                || h.phnum > 256
            {
                continue;
            }
            let phoff = usize::try_from(h.phoff).ok()?;
            let table = usize::from(h.phnum).checked_mul(size_of::<Phdr>())?;
            for ph in Self::vaddr_at_file_offset(regions, phoff, table) {
                // SAFETY: the complete phnum * phentsize range is mapped.
                let Some(image) =
                    (unsafe { Self::from_table(regions, id, exec, ph, usize::from(h.phnum)) })
                else {
                    continue;
                };
                // 읽은 Ehdr·Phdr[]가 자신을 담은 PT_LOAD의 위치와 맞아야 파일 원본 바이트다.
                let ph_ok = placed_at(&image.loads, image.bias, phoff, table, ph) == Some(true);
                let eh_ok = placed_at(&image.loads, image.bias, 0, ehdr, at) != Some(false);
                if ph_ok && eh_ok {
                    return Some(image);
                }
            }
        }
        None
    }
    /// # Safety
    /// ph는 regions 안의 읽기 가능한 Phdr[phnum] 시작 주소여야 한다.
    unsafe fn from_table(
        regions: &'r [Region],
        id: FileId,
        exec: &Region,
        ph: usize,
        phnum: usize,
    ) -> Option<Self> {
        let mut loads = FixedVec::<Phdr, 16>::new();
        let mut dynamic = None;
        for i in 0..phnum {
            let at = ph.checked_add(i.checked_mul(size_of::<Phdr>())?)?;
            // SAFETY: i is inside the verified phnum range of plain ELF32 words.
            let p: Phdr = unsafe { ptr::read_unaligned(at as *const Phdr) };
            match p.kind {
                PT_LOAD => {
                    if p.memsz < p.filesz {
                        return None;
                    }
                    loads.try_push(p).ok()?;
                }
                PT_DYNAMIC if dynamic.is_none() => dynamic = Some(p),
                _ => (),
            }
        }
        // 주입 RX 세그먼트는 마지막 PT_LOAD(PF_R|PF_X)다.
        let rx = *loads.iter().rev().find(|p| p.flags == PF_RX)?;
        let mut bias = None;
        for p in loads.iter().filter(|p| p.flags == PF_RX) {
            if let Some(b) = segment_bias(exec, p) {
                if bias.is_some_and(|prior| prior != b) {
                    return None;
                }
                bias = Some(b);
            }
        }
        Some(Self {
            regions,
            id,
            bias: bias?,
            loads,
            rx,
            dynamic,
        })
    }
    pub(crate) fn bias(&self) -> usize {
        self.bias
    }
    /// addr이 어느 PT_LOAD의 [bias + p_vaddr, + p_memsz) 안에 있는지.
    pub(crate) fn contains(&self, addr: usize) -> bool {
        self.loads.iter().any(|p| {
            self.bias.checked_add(p.vaddr as usize).is_some_and(|lo| {
                lo <= addr && lo.checked_add(p.memsz as usize).is_some_and(|hi| addr < hi)
            })
        })
    }
    fn region(&self, addr: usize, len: usize, accept: impl Fn(&Region) -> bool) -> Option<&Region> {
        self.regions
            .iter()
            .find(|m| accept(m) && m.contains(addr, len))
    }

    fn table_fits(&self, addr: usize, bytes: usize) -> Option<()> {
        let start = self.bias.checked_add(self.rx.vaddr as usize)?;
        let relative_end = addr.checked_sub(start)?.checked_add(bytes)?;
        let end = (self.rx.filesz as usize).checked_sub(size_of::<DTrampolineFooter>())?;
        if addr == 0 || !addr.is_multiple_of(4) || bytes == 0 || relative_end > end {
            return None;
        }
        self.region(addr, bytes, |m| {
            m.exec && m.read_only() && segment_bias(m, &self.rx) == Some(self.bias)
        })?;
        Some(())
    }

    /// # Safety
    /// regions는 현재 프로세스의 실제 매핑이어야 한다.
    unsafe fn dynamic_entry(&self, addr: usize) -> Option<[u32; 2]> {
        if addr == 0 {
            return None;
        }
        self.region(addr, size_of::<[u32; 2]>(), |m| m.read)?;
        // SAFETY: both ELF32 words are initialized in the pinned mapping.
        // Integer fields avoid interpreting arbitrary bytes as a typed Rust object.
        Some(unsafe { ptr::read_unaligned(addr as *const [u32; 2]) })
    }

    /// RX 말미 푸터와 상대 오프셋으로 테이블·앵커를 찾는다. 앵커 [a, a + 32)는 같은 파일의
    /// RW 파일 VMA와 익명 .bss VMA가 빈틈없이 이어 덮어야 한다.
    ///
    /// # Safety
    /// regions와 open이 돌려주는 maps는 현재 프로세스의 실제 매핑이어야 한다.
    pub(crate) unsafe fn anchor<S: MapsSource>(
        &self,
        target: u32,
        build: u64,
        open: &mut impl FnMut() -> Option<S>,
    ) -> Option<(*mut DAnchorV2, usize)> {
        let rx = self.rx;
        let footer_len = size_of::<DTrampolineFooter>();
        let last = (rx.filesz as usize).checked_sub(footer_len)?;
        let addr = self
            .bias
            .checked_add(rx.vaddr as usize)?
            .checked_add(last)?;
        if !addr.is_multiple_of(align_of::<DTrampolineFooter>())
            || self
                .region(addr, footer_len, |m| {
                    m.exec && m.read_only() && segment_bias(m, &rx) == Some(self.bias)
                })
                .is_none()
        {
            return None;
        }
        // SAFETY: the complete integer-only footer lies in the checked RX segment.
        let footer: DTrampolineFooter =
            unsafe { ptr::read_unaligned(addr as *const DTrampolineFooter) };
        if footer.magic != D_TRAMPOLINE_FOOTER_MAGIC
            || footer.abi_ver != D_MICRO_ABI_VERSION
            || footer.target_id != target
            || footer.build_hash != build
        {
            return None;
        }
        let table = addr.checked_add_signed(footer.table_rel_off as isize)?;
        if !table.is_multiple_of(4) || table == addr || self.region(table, 4, |m| m.read).is_none()
        {
            return None;
        }
        let anchor = addr.checked_add_signed(footer.anchor_rel_off as isize)?;
        let bytes = size_of::<DAnchorV2>();
        let end = anchor.checked_add(bytes)?;
        if !anchor.is_multiple_of(align_of::<DAnchorV2>()) {
            return None;
        }
        let seg = *self.loads.iter().find(|p| {
            p.flags == PF_RW
                && self.bias.checked_add(p.vaddr as usize).is_some_and(|lo| {
                    lo <= anchor && lo.checked_add(p.memsz as usize).is_some_and(|hi| end <= hi)
                })
        })?;
        self.covered(anchor, end, &seg, open()?)?
            .then_some((anchor as *mut DAnchorV2, table))
    }
    /// [start, end)가 rw- 비실행 VMA(같은 파일·같은 편향 또는 익명)의 연속 합집합으로 덮이는지.
    fn covered<S: MapsSource>(&self, start: usize, end: usize, seg: &Phdr, src: S) -> Option<bool> {
        // 32 B 구간은 많아야 두 페이지에 걸친다. 여유분을 넘으면 거부한다.
        let mut hits = FixedVec::<Region, 4>::new();
        let mut foreign = false;
        scan(src, |m, path| {
            if m.start < end && start < m.end {
                let own = m.id == self.id && segment_bias(&m, seg) == Some(self.bias);
                if m.read && m.write && !m.exec && (own || anonymous(&m, path)) {
                    hits.try_push(m).ok()?;
                } else {
                    foreign = true;
                }
            }
            Some(())
        })?;
        if foreign {
            return Some(false);
        }
        let mut cursor = start;
        for _ in 0..hits.len() {
            if cursor >= end {
                break;
            }
            match hits.iter().find(|m| m.start <= cursor && cursor < m.end) {
                Some(m) => cursor = m.end,
                None => break,
            }
        }
        Some(cursor >= end)
    }
    /// PT_DYNAMIC의 DT_NEEDED 이름을 순서대로 방문한다.
    ///
    /// # Safety
    /// regions는 현재 프로세스의 실제 매핑이어야 한다.
    pub(crate) unsafe fn needed(&self, mut visit: impl FnMut(&[u8]) -> Option<()>) -> Option<()> {
        let Some(d) = self.dynamic else {
            return Some(());
        };
        let base = self.bias.checked_add(d.vaddr as usize)?;
        let count = (d.filesz as usize).checked_div(8)?.min(512);
        let entry = |i: usize| {
            let addr = base.checked_add(i.checked_mul(8)?)?;
            // SAFETY: the module owning PT_DYNAMIC remains loaded; the helper
            // checks each pair before reading it, even for a corrupted count.
            unsafe { self.dynamic_entry(addr) }
        };
        let (mut strtab, mut strsz) = (None, None);
        for i in 0..count {
            let [tag, value] = entry(i)?;
            match tag {
                0 => break,
                5 => strtab = Some(self.bias.checked_add(value as usize)?),
                10 => strsz = Some(value as usize),
                _ => (),
            }
        }
        let (strtab, strsz) = (strtab?, strsz?);
        if strtab == 0 || strsz == 0 || strsz > isize::MAX as usize {
            return None;
        }
        self.region(strtab, strsz, |m| m.read)?;
        // SAFETY: the pinned ELF string table is initialized, immutable while
        // loaded, entirely inside one readable region and bounded by isize::MAX.
        let table = unsafe { core::slice::from_raw_parts(strtab as *const u8, strsz) };
        for i in 0..count {
            let [tag, value] = entry(i)?;
            match tag {
                0 => break,
                1 => {
                    let rest = table.get(value as usize..)?;
                    let len = rest.iter().position(|b| *b == 0)?;
                    visit(rest.get(..len)?)?;
                }
                _ => (),
            }
        }
        Some(())
    }
}

#[derive(Copy, Clone, Eq, PartialEq)]
enum Publish {
    New,
    Same,
    Fail,
}

#[derive(Debug, Copy, Clone, Eq, PartialEq)]
pub enum BindStatus {
    Bound,
    Deferred,
    Rejected,
}

#[cfg(target_os = "android")]
pub(crate) mod os {
    use super::{open_retrying, read_chunk, Chunk, MapsSource};
    use core::ffi::{c_char, c_int, c_void};

    extern "C" {
        fn open(path: *const c_char, flags: c_int, ...) -> c_int;
        fn read(fd: c_int, data: *mut u8, len: usize) -> isize;
        fn close(fd: c_int) -> c_int;
        // Bionic 전용 errno 접근자. glibc의 __errno_location은 금지 심볼이다.
        pub(crate) fn __errno() -> *mut c_int;
        pub(super) fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        pub(super) fn dlsym(handle: *mut c_void, name: *const c_char) -> *mut c_void;
        pub(super) fn dlclose(handle: *mut c_void) -> c_int;
        pub(super) fn dladdr(addr: *const c_void, info: *mut DlInfo) -> c_int;
    }
    #[repr(C)]
    pub(super) struct DlInfo {
        pub(super) fname: *const c_char,
        pub(super) fbase: *mut c_void,
        pub(super) sname: *const c_char,
        pub(super) saddr: *mut c_void,
    }
    fn errno() -> c_int {
        // SAFETY: Bionic returns a live per-thread errno pointer.
        unsafe { __errno().read() }
    }
    pub(super) struct Handle(pub(super) *mut c_void);
    impl Drop for Handle {
        fn drop(&mut self) {
            if !self.0.is_null() {
                // SAFETY: this non-null handle owns exactly one loader reference.
                unsafe {
                    dlclose(self.0);
                }
            }
        }
    }
    /// maps 열기·읽기 시스템 호출. 게스트 검사만 EINTR을 내는 가짜 호출을 주입한다.
    #[derive(Copy, Clone)]
    pub(crate) struct Sys {
        pub(crate) open: unsafe fn() -> c_int,
        pub(crate) read: unsafe fn(c_int, *mut u8, usize) -> isize,
    }
    /// O_RDONLY | O_CLOEXEC
    pub(crate) unsafe fn open_maps() -> c_int {
        // SAFETY: constant terminated path, read-only flags without O_CREAT.
        unsafe { open(c"/proc/self/maps".as_ptr(), 0x80000) }
    }
    pub(crate) unsafe fn read_fd(fd: c_int, data: *mut u8, len: usize) -> isize {
        // SAFETY: ProcMaps::fill forwards a valid mutable slice of len bytes.
        unsafe { read(fd, data, len) }
    }
    const REAL: Sys = Sys {
        open: open_maps,
        read: read_fd,
    };
    pub(crate) struct ProcMaps {
        fd: c_int,
        read: unsafe fn(c_int, *mut u8, usize) -> isize,
    }
    impl ProcMaps {
        pub(crate) fn open() -> Option<Self> {
            Self::open_with(REAL)
        }
        pub(crate) fn open_with(sys: Sys) -> Option<Self> {
            // SAFETY: the only providers implement open_maps or the test EINTR shim.
            let fd = open_retrying(|| unsafe { (sys.open)() }, errno)?;
            Some(Self { fd, read: sys.read })
        }
    }
    impl Drop for ProcMaps {
        fn drop(&mut self) {
            // SAFETY: ProcMaps exclusively owns the descriptor from a successful open.
            unsafe {
                close(self.fd);
            }
        }
    }
    impl MapsSource for ProcMaps {
        fn fill(&mut self, buf: &mut [u8]) -> Chunk {
            // SAFETY: the reader receives the live fd and the full unique output buffer.
            let n = unsafe { (self.read)(self.fd, buf.as_mut_ptr(), buf.len()) };
            read_chunk(n, buf.len(), errno)
        }
    }
}

/// 실제 바인더와 같은 FD 소유권 및 EINTR 처리로 현재 프로세스의 maps를 읽는다.
/// 카나리아는 첫 주소 구분자까지 확인하며 주소나 경로를 보관하지 않는다.
#[cfg(target_os = "android")]
pub fn rehearse_maps_read() -> bool {
    let Some(mut maps) = os::ProcMaps::open() else {
        return false;
    };
    let mut buf = [0u8; 32];
    let mut digits = 0u8;
    let mut interrupts = 0;
    loop {
        match maps.fill(&mut buf) {
            Chunk::Interrupted if interrupts < MAX_EINTR => {
                interrupts = interrupts.saturating_add(1);
            }
            Chunk::Data(n) if n != 0 => {
                interrupts = 0;
                let Some(bytes) = buf.get(..n) else {
                    return false;
                };
                for &b in bytes {
                    if b == b'-' {
                        return digits != 0;
                    }
                    if !b.is_ascii_hexdigit() || digits >= 16 {
                        return false;
                    }
                    digits = digits.saturating_add(1);
                }
            }
            _ => return false,
        }
    }
}

/// 바인딩 중 prepare 콜백에 전달되는 검증 완료 모듈.
///
/// 핸들 규약: `bind_with_table`은 대상 모듈을 `dlopen`으로 한 번 참조한다. 앵커를 처음
/// 게시(`Bound`)하면 그 참조를 프로세스 수명 동안 유지(`dlclose` 생략)해, 공개된 불변
/// 컨텍스트가 가리키는 모듈·의존 라이브러리 코드가 해제되지 않게 한다. 같은 ctx로 이미
/// 바인딩된 앵커를 다시 바인딩하거나 실패하면 그 호출의 참조는 즉시 반납한다. 따라서 첫
/// 성공 바인딩만 참조 계수를 1 늘린다.
#[cfg(target_os = "android")]
pub struct BoundModule<'a> {
    name: &'a CStr,
    handle: *mut c_void,
    image: &'a Image<'a>,
    table: *const c_void,
    anchor: *mut DAnchorV2,
}
#[cfg(target_os = "android")]
impl BoundModule<'_> {
    /// 검증된 푸터의 table_rel_off가 가리키는 테이블.
    pub fn table(&self) -> *const c_void {
        self.table
    }
    /// The footer proves only the first word. Require the entire contract
    /// (including trailing adapters) in read-only code before borrowing it.
    pub fn table_words<const N: usize>(&self) -> Option<&[i32; N]> {
        let p = self.table.cast::<[i32; N]>();
        self.image.table_fits(p.addr(), size_of::<[i32; N]>())?;
        // SAFETY: the loader reference pins this initialized, aligned RX range
        // for the borrow. Every bit pattern is a valid i32.
        Some(unsafe { &*p })
    }

    /// Local ARM/Thumb address, excluding the Thumb tag. A relative table
    /// must never turn an arbitrary data address into a callable function.
    pub fn local_code(&self, target: usize) -> bool {
        let addr = target & !1;
        addr != 0
            && self.image.contains(addr)
            && self
                .image
                .region(addr, 2, |m| m.exec && m.read_only())
                .is_some()
    }

    /// Local GOT slots and constant tables read by a trampoline.
    pub fn local_data(&self, target: usize, bytes: usize) -> bool {
        target != 0
            && self.image.contains(target)
            && self.image.region(target, bytes, |m| m.read).is_some()
    }
    /// 검증된 푸터의 anchor_rel_off가 가리키는 32 B DAnchorV2(이번 호출에서 게시 전).
    pub fn anchor(&self) -> *mut DAnchorV2 {
        self.anchor
    }
    pub fn load_bias(&self) -> usize {
        self.image.bias()
    }
    /// 바인딩이 쥔 `dlopen` 핸들. 호출자는 이 핸들을 `dlclose`하면 안 된다.
    pub fn handle(&self) -> *mut c_void {
        self.handle
    }
    /// 대상 모듈과 그 DT_NEEDED 폐포에서 심볼을 너비 우선으로 해석한다. 대상 모듈을 다시
    /// `dlopen`하지 않는다. 없거나 검증에 실패하면 null.
    ///
    /// KitKat의 `dlsym(handle)`은 해당 soinfo 자신의 정의만 찾고 의존 라이브러리를 보지 않는다
    /// (예: `libCarPlayCore.so` 핸들로는 `libCarPlayCoreUtils.so`의 CFLite 심볼이 null).
    /// 그래서 자신에게 없으면 DT_NEEDED를 너비 우선 순서로 찾는다. 각 의존 라이브러리는
    /// `/proc/self/maps`에서 기본 이름이 유일한 파일로 이미 적재되어 있을 때만 이름으로
    /// 참조(`find_loaded_library`)하고 그 참조는 즉시 반납한다. 따라서 새 파일을 매핑하거나
    /// 생성자를 실행하지 않는다. 파일로 적재되지 않은 의존(KitKat 링커 내장 `libdl.so` 등)이나
    /// 같은 이름이 둘 이상인 의존은 찾지도 펼치지도 않는다.
    ///
    /// 탐색 한도: 의존 라이브러리는 너비 우선 순서로 앞의 64개만 찾는다(V039
    /// `libCarPlayCore.so` 폐포는 37개). 넘친 뒤쪽은 탐색 순서상 항상 마지막이므로 앞에서
    /// 찾은 결과는 바뀌지 않고, 거기에만 있는 심볼은 null이다. 64 B 이상인 의존 이름을 만나면
    /// 탐색 순서를 보장할 수 없으므로 즉시 null이다. 비용은 의존 하나당 maps 판독 최대 2회다.
    ///
    /// 반환 포인터의 수명은 이번 바인딩이 `Bound`로 끝나 모듈 참조가 유지될 때만 보장된다.
    pub fn symbol(&self, name: &CStr) -> *const c_void {
        // SAFETY: this type is only constructed while its loader handle is pinned.
        unsafe { self.resolve(name).unwrap_or(ptr::null()) }
    }
    unsafe fn resolve(&self, name: &CStr) -> Option<*const c_void> {
        // SAFETY: the handle and the terminated symbol are live for this call.
        let own = unsafe { os::dlsym(self.handle, name.as_ptr()) } as *const c_void;
        if !own.is_null() {
            return self.image.contains((own as usize) & !1).then_some(own);
        }
        let mut deps = FixedVec::<Dep, DEPS_MAX>::new();
        let me = basename(self.name.to_bytes());
        // SAFETY: this handle pins the root module and the dependency closure.
        unsafe { push_needed(&mut deps, me, self.image) }?;
        let (mut looked, mut expanded) = (0usize, 0usize);
        loop {
            while let Some(dep) = deps.as_mut_slice().get_mut(looked) {
                // SAFETY: dep is a declared dependency of the retained module.
                if let Some(found) = unsafe { dep_lookup(dep, name) } {
                    return Some(found);
                }
                looked = looked.checked_add(1)?;
            }
            let dep = *deps.get(expanded)?;
            expanded = expanded.checked_add(1)?;
            // SAFETY: the dependency tree remains pinned by the root handle.
            unsafe { expand(&mut deps, me, &dep) }?;
        }
    }
}

const DEPS_MAX: usize = 64;
const NAME_MAX: usize = 64;
#[cfg(any(target_os = "android", test))]
#[derive(Copy, Clone)]
struct Dep {
    bytes: [u8; NAME_MAX],
    len: usize,
    /// dep_lookup이 maps에서 유일하게 확인한 파일. 확인 전이거나 실패하면 None.
    id: Option<FileId>,
}
#[cfg(any(target_os = "android", test))]
impl Dep {
    /// 순수 SONAME만 허용한다. `'/'`를 거부해 변칙 `DT_NEEDED` 경로가 `dlopen`으로 디스크를
    /// 새로 적재하는 가능성을 원천 차단한다(`bind_with_table`의 이름 가드와 동일).
    fn new(s: &[u8]) -> Option<Self> {
        if s.is_empty() || s.len() >= NAME_MAX || s.contains(&0) || s.contains(&b'/') {
            return None;
        }
        let mut bytes = [0u8; NAME_MAX];
        bytes.get_mut(..s.len())?.copy_from_slice(s);
        Some(Self {
            bytes,
            len: s.len(),
            id: None,
        })
    }
    fn as_bytes(&self) -> &[u8] {
        self.bytes.get(..self.len).unwrap_or(&[])
    }
    fn as_cstr(&self) -> Option<&CStr> {
        CStr::from_bytes_with_nul(self.bytes.get(..=self.len)?).ok()
    }
}
/// image의 DT_NEEDED를 순서대로 덧붙인다. 한도를 넘친 뒤쪽은 버리고(순서 보존), 64 B 이상
/// 이름이나 손상된 동적 구역이면 None(탐색 중단)이다.
#[cfg(target_os = "android")]
unsafe fn push_needed(
    deps: &mut FixedVec<Dep, DEPS_MAX>,
    me: &[u8],
    image: &Image<'_>,
) -> Option<()> {
    let visit = |n: &[u8]| {
        let base = basename(n);
        if base != me && !deps.iter().any(|d| basename(d.as_bytes()) == base) {
            let d = Dep::new(n)?;
            let _full = deps.try_push(d);
        }
        Some(())
    };
    // SAFETY: the caller keeps the entire dependency closure loaded.
    unsafe { image.needed(visit) }
}
/// 확인된 의존 라이브러리의 DT_NEEDED를 덧붙인다. 확인되지 않은 의존은 펼치지 않는다.
#[cfg(target_os = "android")]
unsafe fn expand(deps: &mut FixedVec<Dep, DEPS_MAX>, me: &[u8], dep: &Dep) -> Option<()> {
    let Some(id) = dep.id else {
        return Some(());
    };
    let Some(regions) = os::ProcMaps::open().and_then(|s| module_regions(s, id)) else {
        return Some(());
    };
    let Some(exec) = regions.iter().find(|m| m.exec && m.read && !m.write) else {
        return Some(());
    };
    // SAFETY: dep.id matched the process maps for this pinned DT_NEEDED module.
    match unsafe { Image::parse(&regions, id, exec) } {
        // SAFETY: the root module remains live while expanding its dependencies.
        Some(image) => unsafe { push_needed(deps, me, &image) },
        None => Some(()),
    }
}
#[cfg(target_os = "android")]
unsafe fn dep_lookup(dep: &mut Dep, name: &CStr) -> Option<*const c_void> {
    let base = basename(dep.as_bytes());
    // 이미 파일로 적재된 유일한 모듈만 참조한다. 이 확인 없이 dlopen하면 새로 적재할 수 있다.
    let Some(Identity::Unique(id)) = os::ProcMaps::open().and_then(|s| identify(s, base)) else {
        return None;
    };
    // SAFETY: dep is a terminated SONAME uniquely identified in the loaded closure.
    let lib = os::Handle(unsafe { os::dlopen(dep.as_cstr()?.as_ptr(), 0) });
    if lib.0.is_null() {
        return None;
    }
    dep.id = Some(id);
    // SAFETY: both the terminated symbol and the non-null handle are live.
    let sym = unsafe { os::dlsym(lib.0, name.as_ptr()) } as *const c_void;
    if sym.is_null() {
        return None;
    }
    let mut info = os::DlInfo {
        fname: ptr::null(),
        fbase: ptr::null_mut(),
        sname: ptr::null(),
        saddr: ptr::null_mut(),
    };
    // SAFETY: the resolved address remains mapped and info is writable.
    if unsafe { os::dladdr(sym, &mut info) } == 0 || info.fname.is_null() {
        return None;
    }
    // SAFETY: successful dladdr returns a loaded module's terminated filename.
    let owner = unsafe { CStr::from_ptr(info.fname) }.to_bytes();
    (basename(owner) == basename(dep.as_bytes())).then_some(sym)
}

/// # Safety
/// 호출자는 원래 모듈의 로더 참조를 전 호출 동안 유지하고 ctx를 모듈 종료까지 유효하게 유지해야 한다.
/// 지정 빌드의 앵커는 다른 목적으로 사용하지 않는 0 초기화된 ABI v2 슬롯이어야 한다.
#[cfg(target_os = "android")]
pub unsafe fn bind_loaded(
    name: &CStr,
    symbol: &CStr,
    target: u32,
    build: u64,
    ctx: u32,
) -> BindStatus {
    if ctx == 0 || !ctx.is_multiple_of(4) {
        return BindStatus::Rejected;
    }
    // SAFETY: the caller supplies the verified, process-lifetime context.
    unsafe { bind_with_table(name, symbol, target, build, |_| Some(ctx)) }
}

/// 검증된 푸터의 상대 오프셋으로 찾은 테이블에서 불변 컨텍스트를 작성한 뒤 공개한다.
///
/// prepare는 [`BoundModule`]로 테이블과 대상 모듈(및 DT_NEEDED)의 심볼을 대상 모듈의 재
/// `dlopen` 없이 얻는다. 핸들 유지 규약은 [`BoundModule`] 문서를 따른다.
///
/// # Safety
/// 원래 모듈 참조를 호출 중 유지하고, 반환한 컨텍스트를 모듈 종료까지 유지해야 한다.
/// prepare는 해당 빌드 계약에 지정된 테이블 크기와 실제 공급자 포인터를 확인해야 한다.
#[cfg(target_os = "android")]
pub unsafe fn bind_with_table(
    name: &CStr,
    symbol: &CStr,
    target: u32,
    build: u64,
    prepare: impl FnOnce(&BoundModule<'_>) -> Option<u32>,
) -> BindStatus {
    // SAFETY: the caller owns publication for this anchor. Unbindable
    // endpoints use Binding::bind so cancellation also covers this last step.
    unsafe { bind_inner(name, symbol, target, build, prepare, None) }
}

#[cfg(target_os = "android")]
unsafe fn bind_inner(
    name: &CStr,
    symbol: &CStr,
    target: u32,
    build: u64,
    prepare: impl FnOnce(&BoundModule<'_>) -> Option<u32>,
    attempt: Option<&gate::Attempt<'_>>,
) -> BindStatus {
    if name.to_bytes().is_empty() || name.to_bytes().contains(&b'/') {
        return BindStatus::Rejected;
    }
    let id = match os::ProcMaps::open().and_then(|s| identify(s, name.to_bytes())) {
        Some(Identity::Unique(id)) => id,
        Some(Identity::Missing) => return BindStatus::Deferred,
        Some(Identity::Ambiguous) | None => return BindStatus::Rejected,
    };
    // SAFETY: the verified module is already resident, and name is terminated.
    let handle = os::Handle(unsafe { os::dlopen(name.as_ptr(), 0) });
    if handle.0.is_null() {
        return BindStatus::Rejected;
    }
    // SAFETY: the non-null loader handle stays pinned through publication.
    let sym = unsafe { os::dlsym(handle.0, symbol.as_ptr()) } as usize;
    if sym == 0 {
        return BindStatus::Rejected;
    }
    let Some(regions) = os::ProcMaps::open().and_then(|s| module_regions(s, id)) else {
        return BindStatus::Rejected;
    };
    let Some(exec) = regions
        .iter()
        .find(|m| m.exec && m.read && !m.write && m.contains(sym & !1, 1))
    else {
        return BindStatus::Rejected;
    };
    // SAFETY: the owned handle pins the file identified by these readable maps.
    let Some(image) = (unsafe { Image::parse(&regions, id, exec) }) else {
        return BindStatus::Rejected;
    };
    // SAFETY: the validated image and its file mappings are still pinned.
    let Some((anchor, table)) = (unsafe { image.anchor(target, build, &mut os::ProcMaps::open) })
    else {
        return BindStatus::Rejected;
    };
    let module = BoundModule {
        name,
        handle: handle.0,
        image: &image,
        table: table as *const c_void,
        anchor,
    };
    let Some(ctx) = prepare(&module) else {
        return BindStatus::Rejected;
    };
    // SAFETY: anchor is the aligned unique ABI slot in the verified writable
    // mapping. Only successful publication retains this mapping permanently.
    let published = unsafe {
        match attempt {
            Some(attempt) => attempt.publish(anchor, ctx),
            None => publish_state(anchor, ctx),
        }
    };
    match published {
        Publish::New => {
            // 첫 게시만 모듈 참조를 프로세스 수명 동안 유지한다.
            core::mem::forget(handle);
            BindStatus::Bound
        }
        Publish::Same => BindStatus::Bound,
        Publish::Fail => BindStatus::Rejected,
    }
}

unsafe fn publish_state(anchor: *mut DAnchorV2, ctx: u32) -> Publish {
    if anchor.is_null() || !anchor.is_aligned() || ctx == 0 || !ctx.is_multiple_of(4) {
        return Publish::Fail;
    }
    // SAFETY: aligned, writable, non-overlapping, atomic-only ABI fields.
    let (epoch, slot) = unsafe {
        (
            AtomicU32::from_ptr(ptr::addr_of_mut!((*anchor).bind_epoch)),
            AtomicU32::from_ptr(ptr::addr_of_mut!((*anchor).ctx)),
        )
    };
    if epoch
        .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return if slot.load(Ordering::Acquire) == ctx {
            Publish::Same
        } else {
            Publish::Fail
        };
    }
    // SAFETY: the epoch winner has exclusive access to the other fields
    // until the release store to ctx. Cancellation cannot overlap this step.
    unsafe {
        if (*anchor).bound_magic != 0
            || (*anchor).abi_ver != 0
            || (*anchor).flags != 0
            || (*anchor).reserved != 0
            || (*anchor).diag_drops != 0
            || slot.load(Ordering::Relaxed) != 0
        {
            epoch.store(0, Ordering::Release);
            return Publish::Fail;
        }
        (*anchor).bound_magic = D_ANCHOR_V2_MAGIC;
        (*anchor).abi_ver = D_MICRO_ABI_VERSION;
        (*anchor).flags = 1;
    }
    slot.store(ctx, Ordering::Release);
    Publish::New
}
/// # Safety
/// anchor는 검증된 ABI의 전용 정렬된 쓰기 가능 앵커이고 ctx는 프로세스 수명의 불변 컨텍스트이다.
pub unsafe fn publish(anchor: *mut DAnchorV2, ctx: u32) -> bool {
    // SAFETY: the caller owns a dedicated, zeroed, process-lifetime slot.
    unsafe { publish_state(anchor, ctx) != Publish::Fail }
}
/// # Safety
/// 이미 검증된 매핑이 유지되는 동안만 이 원자 슬롯을 읽을 수 있다.
pub unsafe fn acquire_context(anchor: *mut DAnchorV2) -> u32 {
    // SAFETY: the caller pins the mapped aligned atomic slot for this read.
    unsafe { AtomicU32::from_ptr(ptr::addr_of_mut!((*anchor).ctx)).load(Ordering::Acquire) }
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
    use super::*;
    use std::{
        alloc::{alloc_zeroed, dealloc, Layout},
        format,
        string::String,
        vec,
        vec::Vec,
    };

    const MODULE: &str = "libDanpungSynth.so";
    const INODE: u64 = 4242;
    const TARGET: u32 = 1;
    const BUILD: u64 = 0x1234;

    struct Buf {
        ptr: *mut u8,
        layout: Layout,
    }
    impl Buf {
        fn new(len: usize) -> Self {
            let layout = Layout::from_size_align(len, PAGE).unwrap();
            let ptr = unsafe { alloc_zeroed(layout) };
            assert!(!ptr.is_null());
            Self { ptr, layout }
        }
        fn base(&self) -> usize {
            self.ptr as usize
        }
        fn put(&self, off: usize, bytes: &[u8]) {
            assert!(off + bytes.len() <= self.layout.size());
            unsafe { ptr::copy_nonoverlapping(bytes.as_ptr(), self.ptr.add(off), bytes.len()) }
        }
    }
    impl Drop for Buf {
        fn drop(&mut self) {
            unsafe { dealloc(self.ptr, self.layout) }
        }
    }

    #[derive(Clone)]
    struct Map {
        lo: usize,
        hi: usize,
        perm: &'static str,
        off: usize,
        inode: u64,
        path: String,
    }
    fn render(maps: &[Map]) -> Vec<u8> {
        let mut sorted = maps.to_vec();
        sorted.sort_by_key(|m| m.lo);
        let mut out = Vec::new();
        for m in sorted {
            let dev = if m.inode == 0 { "00:00" } else { "1f:03" };
            out.extend(
                format!(
                    "{:08x}-{:08x} {} {:08x} {} {:<10} {}\n",
                    m.lo, m.hi, m.perm, m.off, dev, m.inode, m.path
                )
                .bytes(),
            );
        }
        out
    }

    /// 조각 크기·EINTR·읽기 실패를 주입하는 maps 공급자.
    struct Src<'a> {
        data: &'a [u8],
        pos: usize,
        chunk: usize,
        eintr_every: usize,
        calls: usize,
        fail_after: Option<usize>,
    }
    impl<'a> Src<'a> {
        fn new(data: &'a [u8]) -> Self {
            Self::with(data, 1024, 0)
        }
        fn with(data: &'a [u8], chunk: usize, eintr_every: usize) -> Self {
            Self {
                data,
                pos: 0,
                chunk,
                eintr_every,
                calls: 0,
                fail_after: None,
            }
        }
    }
    impl MapsSource for Src<'_> {
        fn fill(&mut self, buf: &mut [u8]) -> Chunk {
            self.calls += 1;
            if self.eintr_every != 0 && self.calls.is_multiple_of(self.eintr_every) {
                return Chunk::Interrupted;
            }
            if self.fail_after.is_some_and(|n| self.pos >= n) {
                return Chunk::Failed;
            }
            let n = self.chunk.min(buf.len()).min(self.data.len() - self.pos);
            buf[..n].copy_from_slice(&self.data[self.pos..self.pos + n]);
            self.pos += n;
            Chunk::Data(n)
        }
    }

    fn ehdr(phoff: u32, phnum: u16) -> Vec<u8> {
        let mut v = b"\x7fELF\x01\x01\x01".to_vec();
        v.resize(16, 0);
        v.extend(3u16.to_le_bytes());
        v.extend(40u16.to_le_bytes());
        v.extend(1u32.to_le_bytes());
        v.extend(0u32.to_le_bytes());
        v.extend(phoff.to_le_bytes());
        v.extend(0u32.to_le_bytes());
        v.extend(0x0500_0000u32.to_le_bytes());
        v.extend(52u16.to_le_bytes());
        v.extend(32u16.to_le_bytes());
        v.extend(phnum.to_le_bytes());
        v.extend([40u8, 0, 0, 0, 0, 0]);
        assert_eq!(v.len(), 52);
        v
    }
    #[derive(Clone, Copy)]
    struct Ph(u32, u32, u32, u32, u32, u32);
    fn phdr(p: Ph) -> Vec<u8> {
        let Ph(kind, off, va, filesz, memsz, flags) = p;
        [
            kind,
            off,
            va,
            va,
            filesz,
            memsz,
            flags,
            if kind == PT_LOAD { 0x1000 } else { 4 },
        ]
        .iter()
        .flat_map(|w| w.to_le_bytes())
        .collect()
    }
    fn footer(table_rel: i32, anchor_rel: i32, build: u64) -> Vec<u8> {
        let mut v = D_TRAMPOLINE_FOOTER_MAGIC.to_le_bytes().to_vec();
        v.extend(D_MICRO_ABI_VERSION.to_le_bytes());
        v.extend(TARGET.to_le_bytes());
        v.extend(build.to_le_bytes());
        v.extend(table_rel.to_le_bytes());
        v.extend(anchor_rel.to_le_bytes());
        v
    }

    /// KitKat 링커처럼 파일을 적재한 합성 모듈. 버퍼 0은 page_down(최소 p_vaddr)이다.
    struct Synth {
        buf: Buf,
        min: usize,
        maps: Vec<Map>,
    }
    impl Synth {
        fn load(file: &[u8], phdrs: &[Ph], span: usize) -> Self {
            let loads: Vec<Ph> = phdrs.iter().copied().filter(|p| p.0 == PT_LOAD).collect();
            let min = page_down(loads.iter().map(|p| p.2 as usize).min().unwrap());
            let buf = Buf::new(span);
            let mut maps = Vec::new();
            for Ph(_, off, va, filesz, memsz, flags) in loads {
                let (off, va, filesz, memsz) =
                    (off as usize, va as usize, filesz as usize, memsz as usize);
                let lo = page_down(va) - min;
                buf.put(lo, &file[page_down(off)..off + filesz]);
                let file_hi = page_up(va + filesz).unwrap() - min;
                let perm = match flags {
                    4 => "r--p",
                    5 => "r-xp",
                    6 => "rw-p",
                    _ => unreachable!(),
                };
                maps.push(Map {
                    lo: buf.base() + lo,
                    hi: buf.base() + file_hi,
                    perm,
                    off: page_down(off),
                    inode: INODE,
                    path: format!("/system/lib/{MODULE}"),
                });
                let mem_hi = page_up(va + memsz).unwrap() - min;
                if mem_hi > file_hi {
                    maps.push(Map {
                        lo: buf.base() + file_hi,
                        hi: buf.base() + mem_hi,
                        perm: "rw-p",
                        off: 0,
                        inode: 0,
                        path: String::new(),
                    });
                }
            }
            Self { buf, min, maps }
        }
        fn addr(&self, va: usize) -> usize {
            self.buf.base() + va - self.min
        }
        fn bias(&self) -> usize {
            self.buf.base() - self.min
        }
        fn find(&self, va: usize) -> usize {
            let at = self.addr(va);
            self.maps
                .iter()
                .position(|m| m.lo <= at && at < m.hi)
                .unwrap()
        }
    }
    fn unrelated() -> Vec<Map> {
        vec![
            Map {
                lo: 0x1000,
                hi: 0x2000,
                perm: "r-xp",
                off: 0,
                inode: 77,
                path: "/system/lib/libc.so".into(),
            },
            Map {
                lo: 0x2000,
                hi: 0x3000,
                perm: "rw-p",
                off: 0,
                inode: 0,
                path: "[heap]".into(),
            },
        ]
    }

    /// Android 바인딩 경로에서 dlopen/dlsym만 뺀 순수 해석 단계를 그대로 수행한다.
    fn resolve(
        text: &[u8],
        sym: usize,
        chunk: usize,
        eintr: usize,
    ) -> Result<(usize, usize, usize), &'static str> {
        let id = match identify(Src::with(text, chunk, eintr), MODULE.as_bytes()) {
            Some(Identity::Unique(id)) => id,
            Some(Identity::Missing) => return Err("deferred"),
            Some(Identity::Ambiguous) => return Err("ambiguous"),
            None => return Err("scan"),
        };
        let regions = module_regions(Src::with(text, chunk, eintr), id).ok_or("regions")?;
        let exec = regions
            .iter()
            .find(|m| m.exec && m.read && !m.write && m.contains(sym & !1, 1))
            .ok_or("symbol")?;
        let image = unsafe { Image::parse(&regions, id, exec) }.ok_or("image")?;
        let (anchor, table) =
            unsafe { image.anchor(TARGET, BUILD, &mut || Some(Src::with(text, chunk, eintr))) }
                .ok_or("anchor")?;
        Ok((anchor as usize, table, image.bias()))
    }

    /// 실제 neev V039 libCarPlayAudio.so의 프로그램 헤더 형태(RW p_vaddr = p_offset + 0x1000,
    /// GNU_RELRO로 rw 세그먼트가 r--/rw- 두 VMA로 분할)를 재현한다.
    fn carplay_audio() -> Synth {
        let phdrs = [
            Ph(6, 0x34, 0x34, 0x100, 0x100, 4),
            Ph(3, 0x134, 0x134, 0x13, 0x13, 4),
            Ph(PT_LOAD, 0, 0, 0x89e0, 0x89e0, 5),
            Ph(PT_LOAD, 0x8d84, 0x9d84, 0x384, 0x3b0, 6),
            Ph(PT_DYNAMIC, 0x8db4, 0x9db4, 0x100, 0x100, 6),
            Ph(0x6474_e551, 0, 0, 0, 0, 6),
            Ph(0x7000_0001, 0x6c60, 0x6c60, 0x198, 0x198, 4),
            Ph(0x6474_e552, 0x8d84, 0x9d84, 0x27c, 0x27c, 4),
        ];
        let mut file = vec![0u8; 0x9108];
        file[..52].copy_from_slice(&ehdr(0x34, phdrs.len() as u16));
        for (i, p) in phdrs.iter().enumerate() {
            file[0x34 + i * 32..0x54 + i * 32].copy_from_slice(&phdr(*p));
        }
        file[0x89b8..0x89c0].copy_from_slice(&[2, 0, 0, 0, 1, 0, 0, 0]);
        file[0x89c0..0x89e0].copy_from_slice(&footer(-8, 0xa110 - 0x89c0, BUILD));
        let mut s = Synth::load(&file, &phdrs, 0xb000);
        // GNU_RELRO 보호 뒤의 실제 VMA 분할: [0x9000,0xa000) r--, [0xa000,0xb000) rw-.
        let rw = s.find(0x9d84);
        let mut tail = s.maps[rw].clone();
        s.maps[rw].hi = s.addr(0xa000);
        s.maps[rw].perm = "r--p";
        tail.lo = s.addr(0xa000);
        tail.off = 0x9000;
        s.maps.push(tail);
        s
    }

    #[test]
    fn carplay_audio_shape_binds_through_relro_split() {
        let s = carplay_audio();
        let mut maps = s.maps.clone();
        maps.extend(unrelated());
        let text = render(&maps);
        let (anchor, table, bias) = resolve(&text, s.addr(0x1000), 1024, 0).unwrap();
        assert_eq!(bias, s.bias());
        assert_eq!(anchor, s.addr(0xa110));
        assert_eq!(table, s.addr(0x89b8));
        unsafe {
            let a = anchor as *mut DAnchorV2;
            assert!(publish(a, 0x1000));
            assert_eq!(acquire_context(a), 0x1000);
            assert_eq!((*a).bound_magic, D_ANCHOR_V2_MAGIC);
            assert!(publish(a, 0x1000), "같은 ctx 재바인딩");
            assert!(!publish(a, 0x2000), "다른 ctx 거부");
        }
    }

    /// Phdr[]가 p_vaddr != p_offset 세그먼트 안에 있으면 `base + e_phoff`는 매핑 틈을 가리킨다.
    #[test]
    fn phdr_table_is_read_by_file_offset() {
        let phdrs = [
            Ph(PT_LOAD, 0, 0, 0x40, 0x40, 4),
            Ph(PT_LOAD, 0x1000, 0x3000, 0x1000, 0x1000, 5),
            Ph(PT_LOAD, 0x2000, 0x5000, 0x100, 0x100, 6),
        ];
        let mut file = vec![0u8; 0x2100];
        file[..52].copy_from_slice(&ehdr(0x1010, 3));
        for (i, p) in phdrs.iter().enumerate() {
            file[0x1010 + i * 32..0x1030 + i * 32].copy_from_slice(&phdr(*p));
        }
        file[0x1fd8..0x1fe0].copy_from_slice(&[2, 0, 0, 0, 1, 0, 0, 0]);
        file[0x1fe0..0x2000].copy_from_slice(&footer(-8, 0x5040 - 0x3fe0, BUILD));
        let mut s = Synth::load(&file, &phdrs, 0x6000);
        s.maps.push(Map {
            lo: s.addr(0x1000),
            hi: s.addr(0x3000),
            perm: "---p",
            off: 0,
            inode: 0,
            path: String::new(),
        });
        s.maps.push(Map {
            lo: s.addr(0x4000),
            hi: s.addr(0x5000),
            perm: "---p",
            off: 0,
            inode: 0,
            path: String::new(),
        });
        let text = render(&s.maps);
        let id = match identify(Src::new(&text), MODULE.as_bytes()) {
            Some(Identity::Unique(id)) => id,
            _ => panic!("identity"),
        };
        let regions = module_regions(Src::new(&text), id).unwrap();
        let ph = Image::vaddr_at_file_offset(&regions, 0x1010, 32)
            .next()
            .unwrap();
        assert_eq!(ph, s.addr(0x3010));
        // 구 계산(base + e_phoff)은 PROT_NONE 틈이다.
        let old = s.addr(0) + 0x1010;
        assert!(!regions.iter().any(|m| m.read && m.contains(old, 32)));
        let (anchor, table, bias) = resolve(&text, s.addr(0x3100), 1024, 0).unwrap();
        assert_eq!(
            (anchor, table, bias),
            (s.addr(0x5040), s.addr(0x3fd8), s.bias())
        );
    }

    /// 게스트 mock.ld와 같은 배치: 최소 p_vaddr 0x10000, 헤더 R·RX·RW가 모두 파일 offset 0 페이지를
    /// 매핑하고, 앵커 [0x12ff0, 0x13010)이 파일 기반 .data 페이지와 익명 .bss 페이지에 걸친다.
    fn straddle(build: u64) -> Synth {
        let phdrs = [
            Ph(PT_LOAD, 0, 0x10000, 0x200, 0x200, 4),
            Ph(PT_LOAD, 0x200, 0x11200, 0x200, 0x200, 5),
            Ph(PT_LOAD, 0x400, 0x12400, 0x80, 0xc10, 6),
            Ph(PT_DYNAMIC, 0x400, 0x12400, 0x30, 0x30, 6),
        ];
        let mut file = vec![0u8; 0x480];
        file[..52].copy_from_slice(&ehdr(0x34, phdrs.len() as u16));
        for (i, p) in phdrs.iter().enumerate() {
            file[0x34 + i * 32..0x54 + i * 32].copy_from_slice(&phdr(*p));
        }
        let strtab = b"\0libCarPlayCore.so\0libc.so\0";
        file[0x100..0x100 + strtab.len()].copy_from_slice(strtab);
        let dynamic: Vec<u8> = [
            1u32,
            1,
            1,
            19,
            5,
            0x10100,
            10,
            strtab.len() as u32,
            0,
            0,
            1,
            1,
        ]
        .iter()
        .flat_map(|w| w.to_le_bytes())
        .collect();
        file[0x400..0x430].copy_from_slice(&dynamic);
        file[0x3d8..0x3e0].copy_from_slice(&[2, 0, 0, 0, 1, 0, 0, 0]);
        file[0x3e0..0x400].copy_from_slice(&footer(-8, 0x12ff0 - 0x113e0, build));
        Synth::load(&file, &phdrs, 0x4000)
    }

    #[test]
    fn nonzero_min_vaddr_multiple_offset_zero_and_bss_straddle() {
        let s = straddle(BUILD);
        assert_eq!(
            s.maps
                .iter()
                .filter(|m| m.off == 0 && m.inode == INODE)
                .count(),
            3
        );
        let text = render(&s.maps);
        let (anchor, table, bias) = resolve(&text, s.addr(0x11210), 1024, 0).unwrap();
        assert_eq!(bias, s.bias());
        assert_ne!(bias, s.addr(0x10000), "편향은 offset 0 VMA 시작이 아니다");
        assert_eq!((anchor, table), (s.addr(0x12ff0), s.addr(0x113d8)));
        // .data 파일 페이지와 익명 .bss 페이지의 경계를 가로지른다.
        assert_eq!(page_up(anchor).unwrap(), anchor + 16);
        unsafe {
            assert!(publish(anchor as *mut DAnchorV2, 0x40));
            assert_eq!(acquire_context(anchor as *mut DAnchorV2), 0x40);
        }
    }

    #[test]
    fn table_must_fit_before_the_footer_in_the_same_rx_segment() {
        let s = straddle(BUILD);
        let text = render(&s.maps);
        let Some(Identity::Unique(id)) = identify(Src::new(&text), MODULE.as_bytes()) else {
            panic!("identity");
        };
        let regions = module_regions(Src::new(&text), id).unwrap();
        let exec = regions.iter().find(|r| r.exec).unwrap();
        // SAFETY: s owns every file mapping while the synthetic image is used.
        let image = unsafe { Image::parse(&regions, id, exec) }.unwrap();
        let table = s.addr(0x113d8);
        assert_eq!(image.table_fits(table, 8), Some(()));
        for (addr, bytes) in [
            (0, 4),
            (table, 0),
            (table + 1, 4),
            (table, 12),
            (table, usize::MAX),
            (s.addr(0x10000), 4),
            (s.addr(0x12ff0), 4),
        ] {
            assert_eq!(image.table_fits(addr, bytes), None);
        }
    }

    #[test]
    fn dynamic_needed_names_follow_load_bias() {
        let s = straddle(BUILD);
        let text = render(&s.maps);
        let Some(Identity::Unique(id)) = identify(Src::new(&text), MODULE.as_bytes()) else {
            panic!("identity");
        };
        let regions = module_regions(Src::new(&text), id).unwrap();
        let exec = regions.iter().find(|m| m.exec).unwrap();
        let image = unsafe { Image::parse(&regions, id, exec) }.unwrap();
        let mut names = Vec::new();
        unsafe {
            image.needed(|n| {
                names.push(n.to_vec());
                Some(())
            })
        }
        .unwrap();
        assert_eq!(names, [b"libCarPlayCore.so".to_vec(), b"libc.so".to_vec()]);
        assert!(image.contains(s.addr(0x13000)), ".bss 범위도 모듈 이미지");
        assert!(!image.contains(s.addr(0x13010) + 0x1000));
    }

    #[test]
    fn anchor_coverage_rejects_gaps_and_foreign_vmas() {
        let s = straddle(BUILD);
        let bss = s.find(0x13000);
        let sym = s.addr(0x11210);
        let mut cases: Vec<(&str, Vec<Map>)> = Vec::new();
        let mut gap = s.maps.clone();
        gap.remove(bss);
        cases.push(("bss 누락", gap));
        let mut rwx = s.maps.clone();
        rwx[bss].perm = "rwxp";
        cases.push(("실행 가능 bss", rwx));
        let mut foreign = s.maps.clone();
        foreign[bss].inode = 99;
        foreign[bss].path = "/data/foreign.bin".into();
        cases.push(("다른 파일", foreign));
        let mut heap = s.maps.clone();
        heap[bss].path = "[heap]".into();
        cases.push(("힙", heap));
        let mut ro = s.maps.clone();
        let data = s.find(0x12ff0);
        ro[data].perm = "r--p";
        cases.push(("읽기 전용 .data", ro));
        let mut shifted = s.maps.clone();
        shifted[data].off = 0x1000;
        cases.push(("편향 불일치 .data", shifted));
        for (what, maps) in cases {
            assert_eq!(
                resolve(&render(&maps), sym, 1024, 0),
                Err("anchor"),
                "{what}"
            );
        }
        let anon_named = {
            let mut m = s.maps.clone();
            m[bss].path = "[anon:.bss]".into();
            m
        };
        assert!(resolve(&render(&anon_named), sym, 1024, 0).is_ok());
    }

    #[test]
    fn identity_and_footer_rejections() {
        let s = straddle(BUILD);
        let sym = s.addr(0x11210);
        let mut twin = s.maps.clone();
        twin.push(Map {
            lo: 0x7000_0000,
            hi: 0x7000_1000,
            perm: "r-xp",
            off: 0,
            inode: INODE + 1,
            path: format!("/vendor/lib/{MODULE}"),
        });
        assert_eq!(resolve(&render(&twin), sym, 1024, 0), Err("ambiguous"));
        assert_eq!(
            resolve(&render(&unrelated()), sym, 1024, 0),
            Err("deferred")
        );
        assert_eq!(
            resolve(&render(&s.maps), s.addr(0x10010), 1024, 0),
            Err("symbol")
        );
        let wrong = straddle(BUILD + 1);
        assert_eq!(
            resolve(&render(&wrong.maps), wrong.addr(0x11210), 1024, 0),
            Err("anchor")
        );
        // RX VMA의 파일 offset이 세그먼트와 맞지 않으면 편향을 정할 수 없다.
        let mut skew = s.maps.clone();
        let rx = s.find(0x11210);
        skew[rx].off = 0x3000;
        assert_eq!(resolve(&render(&skew), sym, 1024, 0), Err("image"));
    }

    /// RX VMA가 둘로 갈라지고 푸터가 든 뒷부분의 파일 offset만 어긋나면(다른 인스턴스의 페이지)
    /// 심볼 VMA로 구한 편향은 유효해도 푸터는 거부해야 한다.
    #[test]
    fn footer_vma_bias_mismatch_is_rejected() {
        let s = carplay_audio();
        let sym = s.addr(0x1000);
        let rx = s.find(0x1000);
        let mut split = s.maps.clone();
        let mut tail = split[rx].clone();
        split[rx].hi = s.addr(0x8000);
        tail.lo = s.addr(0x8000);
        tail.off = 0x8000;
        let mut good = split.clone();
        good.push(tail.clone());
        assert!(resolve(&render(&good), sym, 1024, 0).is_ok(), "정상 분할");
        tail.off = 0x9000;
        split.push(tail);
        assert_eq!(resolve(&render(&split), sym, 1024, 0), Err("anchor"));
    }

    /// GNU_RELRO r-- 페이지는 재배치·꼬리 0 채움을 거친 사본이다. 같은 파일 오프셋을 덮는 더 낮은
    /// 주소의 RELRO 사본에서 Phdr[]를 읽으면 안 된다(0 채움, 또는 파일과 다른 그럴듯한 바이트).
    #[test]
    fn relro_copy_does_not_shadow_phdr_table() {
        let phdrs = [
            Ph(PT_LOAD, 0, 0, 0x1000, 0x1000, 5),
            Ph(PT_LOAD, 0x1d00, 0x2d00, 0x80, 0x1400, 6),
            Ph(PT_LOAD, 0x1e00, 0x6e00, 0x100, 0x100, 4),
        ];
        let table: Vec<u8> = phdrs.iter().flat_map(|p| phdr(*p)).collect();
        let mut file = vec![0u8; 0x2000];
        file[..52].copy_from_slice(&ehdr(0x1e00, 3));
        file[0x1e00..0x1e60].copy_from_slice(&table);
        file[0xfd8..0xfe0].copy_from_slice(&[2, 0, 0, 0, 1, 0, 0, 0]);
        file[0xfe0..0x1000].copy_from_slice(&footer(-8, 0x3100 - 0xfe0, BUILD));
        let mut decoy = phdrs;
        decoy[1].4 = 0x80; // 앵커를 덮지 못하는 그럴듯한 표
        let decoy: Vec<u8> = decoy.iter().flat_map(|p| phdr(*p)).collect();
        for shadow in [None, Some(decoy)] {
            let mut s = Synth::load(&file, &phdrs, 0x7000);
            let rw = s.find(0x2d00);
            s.maps[rw].perm = "r--p";
            if let Some(bytes) = &shadow {
                s.buf.put(0x2e00, bytes);
            }
            let text = render(&s.maps);
            let Some(Identity::Unique(id)) = identify(Src::new(&text), MODULE.as_bytes()) else {
                panic!("identity");
            };
            let regions = module_regions(Src::new(&text), id).unwrap();
            // 첫 후보는 RELRO 사본이다. 첫 일치만 쓰면 이 사본을 읽는다.
            let first = Image::vaddr_at_file_offset(&regions, 0x1e00, 0x60).next();
            assert_eq!(first, Some(s.addr(0x2e00)));
            assert_eq!(
                resolve(&text, s.addr(0x100), 1024, 0),
                Ok((s.addr(0x3100), s.addr(0xfd8), s.bias())),
                "decoy={}",
                shadow.is_some()
            );
        }
    }

    #[test]
    fn syscall_results_map_to_chunks_and_open_retries() {
        let never = || -> i32 { panic!("성공 시 errno를 읽으면 안 된다") };
        assert!(matches!(read_chunk(5, 10, never), Chunk::Data(5)));
        assert!(matches!(read_chunk(0, 10, never), Chunk::Data(0)));
        assert!(matches!(read_chunk(11, 10, never), Chunk::Failed));
        assert!(matches!(read_chunk(-1, 10, || EINTR), Chunk::Interrupted));
        assert!(matches!(read_chunk(-1, 10, || 5), Chunk::Failed));

        let counter = core::cell::Cell::new(0u32);
        let calls = &counter;
        let script = |seq: &'static [i32]| {
            move || {
                let i = calls.get() as usize;
                calls.set(calls.get() + 1);
                seq.get(i).copied().unwrap_or(-1)
            }
        };
        assert_eq!(open_retrying(script(&[-1, -1, 3]), || EINTR), Some(3));
        assert_eq!(counter.replace(0), 3);
        assert_eq!(open_retrying(script(&[-1, 3]), || 13), None);
        assert_eq!(counter.replace(0), 1, "EINTR 외 오류는 재시도하지 않는다");
        assert_eq!(open_retrying(script(&[]), || EINTR), None);
        assert_eq!(counter.replace(0), MAX_EINTR + 1);
    }

    fn long_line(len: usize) -> Vec<u8> {
        let mut v = b"00001000-00002000 r--p 00000000 1f:03 9 /".to_vec();
        v.resize(len, b'a');
        v
    }

    #[test]
    fn maps_reader_retries_eintr_and_skips_long_lines() {
        let s = straddle(BUILD);
        let sym = s.addr(0x11210);
        let mut text = long_line(LINE_MAX + 700);
        text.push(b'\n');
        let body = render(&s.maps);
        let cut = body.iter().position(|b| *b == b'\n').unwrap() + 1;
        text.extend(&body[..cut]);
        text.extend(long_line(9000));
        text.push(b'\n');
        text.extend(&body[cut..]);
        for chunk in [1, 7, 1024] {
            for eintr in [0, 2, 3] {
                assert_eq!(
                    resolve(&text, sym, chunk, eintr),
                    Ok((s.addr(0x12ff0), s.addr(0x113d8), s.bias())),
                    "chunk={chunk} eintr={eintr}"
                );
            }
        }
    }

    fn count(text: &[u8]) -> Option<usize> {
        let mut n = 0;
        scan(Src::with(text, 5, 2), |_, _| {
            n += 1;
            Some(())
        })
        .map(|()| n)
    }

    #[test]
    fn maps_reader_line_limits_and_failures() {
        let ok = render(&unrelated());
        assert_eq!(count(&ok), Some(2));
        // 정확히 LINE_MAX 바이트 줄은 해석하고, 1바이트 더 길면 그 줄만 건너뛴다.
        for (len, expected) in [(LINE_MAX, 3), (LINE_MAX + 1, 2)] {
            let mut text = long_line(len);
            text.push(b'\n');
            text.extend(&ok);
            assert_eq!(count(&text), Some(expected), "len={len}");
        }
        // 끝의 미완성 줄(긴 줄 포함)은 잘린 판독으로 보고 거부한다.
        let mut tail = ok.clone();
        tail.extend(long_line(LINE_MAX + 5));
        assert_eq!(count(&tail), None);
        let mut short = ok.clone();
        short.extend(b"00001000-00002000 r--p 0 00:00 0");
        assert_eq!(count(&short), None);
        // 정상 길이 줄의 형식 오류는 전체 거부.
        let mut bad = ok.clone();
        bad.extend(b"zz-00002000 r--p 0 00:00 0\n");
        assert_eq!(count(&bad), None);
        // 끝없는 EINTR과 읽기 오류.
        assert_eq!(scan(Src::with(&ok, 5, 1), |_, _| Some(())), None);
        let mut failing = Src::new(&ok);
        failing.fail_after = Some(10);
        failing.chunk = 10;
        assert_eq!(scan(failing, |_, _| Some(())), None);
    }

    #[test]
    fn dep_new_rejects_paths_nul_empty_and_oversize() {
        let ok = Dep::new(b"libCarPlayCoreUtils.so").expect("유효한 SONAME");
        assert_eq!(ok.as_bytes(), b"libCarPlayCoreUtils.so");
        assert_eq!(ok.as_cstr(), Some(c"libCarPlayCoreUtils.so"));
        assert!(ok.id.is_none());

        let max_valid = [b'a'; NAME_MAX - 1];
        assert!(Dep::new(&max_valid).is_some());
        let oversize = [b'a'; NAME_MAX];
        assert!(Dep::new(&oversize).is_none());

        for rejected in [
            &b""[..],
            b"libc\0.so",
            b"/system/lib/libc.so",
            b"/data/local/tmp/libc.so",
            b"../libc.so",
            b"./libc.so",
            b"dir/libc.so",
            b"/",
            b"libc.so/",
        ] {
            assert!(Dep::new(rejected).is_none(), "거부되어야 함: {rejected:?}");
        }
    }
}
