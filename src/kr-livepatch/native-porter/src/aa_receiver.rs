//! Structural AA navigation/transport port. Only the signed, zero-linked feature is accepted.
use crate::assembly_slots::sha256;
use crate::cp_elf::{block, sum, word, Image, Ph, Result};
use crate::cp_projection::{named_veneer, Anchor};
use crate::thumb_branch::{decode, encode, Kind};

enum Binding {
    AnchorV2,
    Helper(u32),
    State(u32),
    SinkContinue,
    Symbol(&'static str),
    Plt(&'static str),
}

#[path = "aa_fingerprints.rs"]
mod recipe;
pub(crate) const RECIPE_SHA: &str = recipe::RECIPE_SHA;
const SONAME: &str = "libautoreceiver_infobank.so";
const EXTRA_RW: u32 = 300;
const UPSTREAM_TABLE: u32 = 0x40;
const UPSTREAM_CALL: usize = 0x2c;

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum AnchorId {
    VersionRequest,
    SendPriority,
    SinkDefault,
    UpstreamNav,
    SendClear,
    SendProtected,
    ControlChannel,
    MessageRoute,
    ManeuverEnum,
    VideoInput,
    VideoOutput,
    AacOutput,
    PcmOutput,
    StringAssign,
    StringDestroy,
}
impl AnchorId {
    fn from_label(label: &str) -> Option<Self> {
        use AnchorId::*;
        Some(match label {
            "version-request" => VersionRequest,
            "send-priority" => SendPriority,
            "format-default" => SinkDefault,
            "upstream-nav-route" => UpstreamNav,
            "send-clear" => SendClear,
            "send-protected" => SendProtected,
            "control-channel" => ControlChannel,
            "message-route" => MessageRoute,
            "upstream-maneuver-enum" => ManeuverEnum,
            "video-input" => VideoInput,
            "video-output" => VideoOutput,
            "aac-output" => AacOutput,
            "pcm-output" => PcmOutput,
            "upstream string assign" => StringAssign,
            "upstream string destructor" => StringDestroy,
            _ => return None,
        })
    }
}
#[derive(Clone, Copy)]
#[repr(usize)]
enum EntryId {
    VersionRequest,
    SinkDefault,
    RouteTap,
    RawPump,
    RawThread,
    SendClear,
    SendProtected,
    Control,
    VideoInput,
    VideoOutput,
    AacOutput,
    PcmOutput,
}
impl EntryId {
    const ALL: [Self; 12] = [
        Self::VersionRequest,
        Self::SinkDefault,
        Self::RouteTap,
        Self::RawPump,
        Self::RawThread,
        Self::SendClear,
        Self::SendProtected,
        Self::Control,
        Self::VideoInput,
        Self::VideoOutput,
        Self::AacOutput,
        Self::PcmOutput,
    ];
    fn address(self, code: &[u8], table: usize, base: u32) -> Result<u32> {
        let v = word(code, table + 4 + self as usize * 4)?;
        if v & 1 == 0 || v as usize >= table {
            return Err("invalid AA entry");
        }
        sum(base, v & !1)
    }
}

fn align(value: u32, unit: u32) -> Result<u32> {
    Ok(sum(value, unit - 1)? & !(unit - 1))
}
fn unique<'a>(mut it: impl Iterator<Item = &'a Ph>) -> Result<Ph> {
    let x = *it.next().ok_or("AA segment missing")?;
    if it.next().is_some() {
        return Err("ambiguous AA segment");
    }
    Ok(x)
}
fn put(data: &mut [u8], at: usize, val: u32) {
    data[at..at + 4].copy_from_slice(&val.to_le_bytes());
}
fn hook(kind: Kind, from: u32, to: u32) -> Result<[u8; 4]> {
    encode(kind, from, to).ok_or("AA hook branch outside Thumb range")
}
fn target(elf: &Image, name: &str) -> Result<u32> {
    let sym = elf.symbol(name)?;
    let (section, text) = elf.section(".text")?;
    if sym.kind != 2 || sym.section != section || sym.value & 1 == 0 || sym.size == 0 {
        return Err("incompatible AA callback type");
    }
    text.file(sym.value & !1, sym.size)?;
    Ok(sym.value)
}

struct Shape {
    name: &'static str,
    owner: &'static str,
    size: usize,
    sha: &'static str,
    edges: &'static [(u32, &'static str, &'static str)],
}

// NEEV V040.001.261103 moves the BL after routeMessage by one halfword
// relative to its caller. Keep both exact windows; only the hook is masked.
const MESSAGE_ROUTE_V040: &str = "f2d4bd854611134dcc3539b258272e1ca6a6bb51c450edace506baf677fbf6d6";
const MESSAGE_RELEASE: &[Shape] = &[
    Shape {
        name: "message-release",
        owner: "",
        size: 16,
        sha: "958759e2a84a2e260fd88257f26d5e3aa02c3482eb9dd73c66f1673d2f917ef7",
        edges: &[(8, "call-node", "release-buffer")],
    },
    Shape {
        name: "release-buffer",
        owner: "",
        size: 68,
        sha: "d0583b67f16342f43d2a56e7a5856805b6f84b8b06aa631b9fef83c7032b170b",
        edges: &[
            (36, "plt-call", "free"),
            (50, "plt-call", "_ZdlPv"),
            (60, "plt-call", "_ZdlPv"),
        ],
    },
];

fn text_bytes<'a>(elf: &Image<'a>, va: u32, len: usize) -> Result<&'a [u8]> {
    let (_, text) = elf.section(".text")?;
    block(elf.data, text.file(va, len as u32)?, len)
}

fn decoded(elf: &Image, pc: u32) -> Result<(Kind, u32)> {
    decode(pc, text_bytes(elf, pc, 4)?.try_into().map_err(|_| "truncated AA instruction")?).ok_or("invalid AA branch")
}

// Validate the entire normalized function body and resolve every masked
// transfer, including outlined helpers. The graph is compiled into the porter.
fn verify_shape(elf: &Image, va: u32, name: &str) -> Result<()> {
    let valid = recipe::ABI
        .iter()
        .chain(MESSAGE_RELEASE)
        .filter(|s| s.name == name && verify_body(elf, va, s).is_ok())
        .count();
    if valid == 1 {
        Ok(())
    } else {
        Err("unqualified AA function shape")
    }
}

fn verify_body(elf: &Image, va: u32, shape: &Shape) -> Result<()> {
    if !shape.owner.is_empty() && target(elf, shape.owner)? != (va | 1) {
        return Err("incorrect AA helper symbol");
    }
    let mut body = text_bytes(elf, va, shape.size)?.to_vec();
    for &(at, op, dest) in shape.edges {
        let (kind, to) = decoded(elf, sum(va, at)?)?;
        let valid = match op {
            "jump-symbol" => kind == Kind::Jump && to == target(elf, dest)? & !1,
            "call-node" | "jump-node" => {
                kind == (if op == "call-node" {
                    Kind::Call
                } else {
                    Kind::Jump
                }) && verify_shape(elf, to, dest).is_ok()
            }
            "plt-call" => kind == Kind::ArmCall && elf.plt.get(dest) == Some(&to),
            "plt-tail" => {
                kind == Kind::Jump
                    && named_veneer(
                        elf,
                        to,
                        *elf.plt.get(dest).ok_or("missing AA allocator import")?,
                    )?
            }
            _ => false,
        };
        if !valid {
            return Err("wrong AA helper destination");
        }
        body.get_mut(at as usize..at as usize + 4)
            .ok_or("invalid AA ABI edge")?
            .fill(0);
    }
    if crate::hex(&sha256(&body)) != shape.sha {
        return Err("wrong AA helper instructions");
    }
    Ok(())
}

fn local_callee(elf: &Image, pc: u32, variants: &[&str]) -> Result<u32> {
    let (kind, va) = decoded(elf, pc)?;
    if kind != Kind::Call
        || variants
            .iter()
            .filter(|name| verify_shape(elf, va, name).is_ok())
            .count()
            != 1
    {
        return Err("unqualified AA local call");
    }
    Ok(va)
}

fn locate(elf: &Image, anchor: &Anchor) -> Result<u32> {
    if anchor.label != "message-route" {
        return anchor.locate_with(elf, recipe::IMPORTS);
    }
    let pc = anchor.locate_variants(elf, recipe::IMPORTS, &[MESSAGE_ROUTE_V040])?;
    let first = target(elf, anchor.owner)? & !1;
    let end = sum(first, elf.symbol(anchor.owner)?.size)?;
    let begin = pc
        .checked_sub(anchor.back as u32)
        .ok_or("invalid AA route")?;
    if begin < first || sum(begin, anchor.len as u32)? > end {
        return Err("AA route outside caller");
    }
    // Walk Thumb instruction widths from the named function entry. Reject a
    // matching window starting in the second halfword of a wide instruction.
    let mut at = first;
    while at < begin {
        let hi = text_bytes(elf, at, 2)?[1];
        at = sum(at, if hi >= 0xe8 { 4 } else { 2 })?;
    }
    if at != begin {
        return Err("unaligned AA route window");
    }
    // The original route target (or installed hook) is checked at write 7.
    // Resolve the unmodified BL through both unnamed helpers to their PLT
    // targets on initial application and on retry.
    local_callee(elf, sum(pc, 6)?, &["message-release"])?;
    Ok(pc)
}

pub(crate) fn apply(soname: &str, input: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    if soname != SONAME || crate::hex(&sha256(payload)) != recipe::PAYLOAD_SHA {
        return Err("unapproved AA feature");
    }
    let elf = Image::read(input, soname)?;
    let (_, text) = elf.section(".text")?;
    let ph = unique(elf.ph.iter().filter(|p| p.kind == 6))?;
    let rw = unique(elf.ph.iter().filter(|p| p.kind == 1 && p.flags == 6))?;
    let rx = unique(
        elf.ph
            .iter()
            .filter(|p| p.kind == 1 && p.flags == 5 && p.range.file(text.va, text.size).is_ok()),
    )?;
    let phoff = word(input, 28)?;
    let n = elf.ph.len();
    if n > 512
        || ph.range.off != phoff
        || ph.range.size as usize != n * 32
        || ph.mem != ph.range.size
        || ph.flags != 4
        || word(input, ph.at + 28)? != 4
    {
        return Err("invalid AA program table descriptor");
    }
    let others: Vec<_> = elf
        .ph
        .iter()
        .filter(|p| p.kind == 1 && p.flags == 5 && p.at != rx.at)
        .collect();
    let installed = match others.as_slice() {
        [] => false,
        [p] if p.range.off == phoff
            && p.range.va == ph.range.va
            && p.at == phoff as usize + (n - 1) * 32 =>
        {
            true
        }
        _ => return Err("unrecognized AA executable segments"),
    };
    if !installed && rx.range.file(ph.range.va, ph.range.size)? != phoff as usize {
        return Err("original AA program table not in its mapped segment");
    }
    let (_, bss) = elf.section(".bss")?;
    let state = sum(bss.va, bss.size)?;
    let anchor_va = align(sum(state, EXTRA_RW)?, 8)?;
    let rw_end = sum(anchor_va, 32)?;
    if state % 4 != 0
        || state < sum(rw.range.va, rw.range.size)?
        || sum(rw.range.va, rw.mem)? != (if installed { rw_end } else { state })
    {
        return Err("unqualified AA writable tail");
    }
    let base = if installed {
        phoff
    } else {
        let mut high = (input.len() as u32).max(rw_end);
        for p in elf.ph.iter().filter(|p| p.kind == 1) {
            high = high.max(sum(p.range.va, p.mem)?);
        }
        align(high, 4096)?
    };
    if base & 4095 != 0 || rw_end > base || (installed && ph.range.va != base) {
        return Err("invalid AA added RX base");
    }
    let count = if installed { n } else { n + 1 };
    let table_size = (count * 32) as u32;
    let helper_va = sum(base, table_size)?;
    let code_va = align(sum(helper_va, recipe::HELPER as u32)?, 256)?;
    let (h, t) = payload.split_at(recipe::HELPER);
    let total = sum(code_va, t.len() as u32)?;
    if total as usize > crate::MAX_FILE {
        return Err("AA feature too large");
    }
    if installed {
        let added = others[0];
        if total as usize != input.len()
            || sum(base, added.range.size)? != total
            || added.mem != added.range.size
        {
            return Err("unexpected AA installed feature size");
        }
    }
    use AnchorId::*;
    let mut locations = std::collections::BTreeMap::new();
    for anchor in recipe::ANCHORS {
        let mut address = locate(&elf, anchor)?;
        let Some(id) = AnchorId::from_label(anchor.label) else {
            continue;
        };
        if let Some(&(_, name, delta)) = recipe::WORKERS.iter().find(|(k,_,_)| *k == id) {
            let caller = target(&elf, name)? & !1;
            if delta.checked_add(4).is_none_or(|n| n > elf.symbol(name).map_or(0, |s| s.size))
                || address != sum(caller, delta)?
            {
                return Err("AA media call outside its worker");
            }
        }
        if matches!(id, StringAssign | StringDestroy) {
            let owner = elf.symbol(anchor.owner)?;
            let begin = address
                .checked_sub(anchor.back as u32)
                .ok_or("invalid AA caller")?;
            let start = owner.value & !1;
            if begin < start || sum(begin, anchor.len as u32)? > sum(start, owner.size)? {
                return Err("AA helper call is outside its owner");
            }
            let (inline, split, label) = match id {
                StringAssign => ("assign-inline", "assign-split", "inline allocator entry"),
                _ => (
                    "release-inline",
                    "release-split",
                    "inline deallocator entry",
                ),
            };
            address = local_callee(&elf, address, &[inline, split])?;
            let guard = recipe::INLINE_GUARDS
                .iter()
                .find(|g| g.label == label)
                .ok_or("AA inline guard missing")?;
            if verify_shape(&elf, address, inline).is_ok()
                && guard.locate_with(&elf, recipe::IMPORTS)? != address
            {
                return Err("ambiguous inline AA string helper");
            }
        }
        if locations.insert(id, address).is_some() {
            return Err("duplicate AA anchor");
        }
    }
    let loc = |id| locations.get(&id).copied().ok_or("missing AA anchor");
    local_callee(&elf, sum(loc(VersionRequest)?, 22)?, &["queue"])?;
    let (_, code) = elf.section(".text")?;
    let mut helper = h.to_vec();
    let mut transport = t.to_vec();
    let footer = t.len().checked_sub(32).ok_or("short AA footer")?;
    if footer % 8 != 0 || block(t, footer, 24)? != b"DPTRMP02\x02\0\0\0\x03\0\0\0DAA105i9" {
        return Err("invalid AA ABI footer");
    }
    let table = footer.checked_sub(52).ok_or("short AA table")?;
    if block(t, table, 4)? != b"LFE4" {
        return Err("missing AA entry table");
    }
    let entry = |id: EntryId| id.address(t, table, code_va);
    for id in EntryId::ALL {
        entry(id)?;
    }
    let callbacks = [
        target(&elf, recipe::CALLBACKS[0])?,
        target(&elf, recipe::CALLBACKS[1])?,
        sum(loc(StringAssign)?, 1)?,
        sum(loc(StringDestroy)?, 1)?,
        sum(loc(UpstreamNav)?, 5)?,
    ];
    let table_va = sum(helper_va, UPSTREAM_TABLE)?;
    for (i, entry) in callbacks.iter().enumerate() {
        put(
            &mut helper,
            UPSTREAM_TABLE as usize + 4 * i,
            entry.wrapping_sub(table_va),
        );
    }
    helper[UPSTREAM_CALL..UPSTREAM_CALL + 4].copy_from_slice(&hook(
        Kind::Call,
        sum(helper_va, UPSTREAM_CALL as u32)?,
        code_va,
    )?);
    // Each table entry is a distance from the feature. Apply the linker's retained
    // R_ARM_REL32 addend at each literal used by its Thumb load or PLT call.
    let mut aanav_table = Vec::new();
    for binding in recipe::BINDINGS {
        let addr = match binding {
            Binding::Helper(offset) => sum(helper_va, *offset)?,
            Binding::AnchorV2 => anchor_va,
            Binding::State(offset) => sum(state, *offset)?,
            Binding::SinkContinue => sum(loc(SinkDefault)?, 5)?,
            Binding::Symbol(name) => target(&elf, name)?,
            Binding::Plt(name) => *elf.plt.get(*name).ok_or("required AA PLT import missing")?,
        };
        aanav_table.push(addr.wrapping_sub(code_va));
    }
    for &(field, role) in recipe::REL32 {
        let i = usize::from(field);
        put(
            &mut transport,
            i,
            word(t, i)?.wrapping_add(aanav_table[role]),
        );
    }
    let mut writes = Vec::new();
    let footer_va = sum(code_va, footer as u32)?;
    if word(&transport, footer + 28)?.wrapping_add(footer_va) != anchor_va {
        return Err("invalid AA anchor displacement");
    }
    let host_va = word(&transport, footer + 24)?.wrapping_add(footer_va);
    let host_off = host_va
        .checked_sub(code_va)
        .ok_or("invalid AA host table")?;
    if host_off % 4 != 0
        || host_off as usize >= table
        || !block(&transport, host_off as usize, 4)?
            .as_chunks::<2>().0.iter()
            .all(|h| h[1] & 0xf8 == 0xe0)
    {
        return Err("invalid AA host veneers");
    }
    for &(id, original_sha) in recipe::ORIGINAL {
        let va = loc(id)?;
        let bytes = match id {
            VersionRequest => {
                let mut v = hook(Kind::Call, va, entry(EntryId::VersionRequest)?)?.to_vec();
                v.extend_from_slice(&[
                    7, 70, 14, 70, 33, 70, 6, 34, 0, 191, 0, 191, 0, 191, 0, 191,
                ]);
                v
            }
            SendPriority => vec![4, 33],
            SinkDefault => hook(Kind::Jump, va, entry(EntryId::SinkDefault)?)?.to_vec(),
            UpstreamNav => hook(Kind::Jump, va, helper_va)?.to_vec(),
            SendClear => hook(Kind::Call, va, entry(EntryId::SendClear)?)?.to_vec(),
            SendProtected => hook(Kind::Call, va, entry(EntryId::SendProtected)?)?.to_vec(),
            ControlChannel => hook(Kind::Call, va, entry(EntryId::Control)?)?.to_vec(),
            MessageRoute => hook(Kind::Call, va, entry(EntryId::RouteTap)?)?.to_vec(),
            VideoInput => hook(Kind::Call, va, entry(EntryId::VideoInput)?)?.to_vec(),
            VideoOutput => hook(Kind::Call, va, entry(EntryId::VideoOutput)?)?.to_vec(),
            AacOutput => hook(Kind::Call, va, entry(EntryId::AacOutput)?)?.to_vec(),
            PcmOutput => hook(Kind::Call, va, entry(EntryId::PcmOutput)?)?.to_vec(),
            ManeuverEnum => vec![3],
            StringAssign | StringDestroy => return Err("helper is not a patch site"),
        };
        let off = code.file(va, bytes.len() as u32)?;
        let old = block(input, off, bytes.len())?;
        if elf
            .rel
            .range(va.saturating_sub(3)..sum(va, bytes.len() as u32)?)
            .next()
            .is_some()
        {
            return Err("AA hook overlaps a loader relocation");
        }
        if writes.iter().any(|(pos, data): &(usize, Vec<u8>)| {
            off < pos + data.len() && *pos < off + bytes.len()
        }) {
            return Err("overlapping AA hooks");
        }
        if installed {
            if old != bytes {
                return Err("AA installed hook differs from its binding");
            }
        } else if matches!(id, AacOutput | PcmOutput) {
            let expected = *elf.plt.get(recipe::AUDIO_WRITE).ok_or("AA audio import")?;
            if decoded(&elf,va)? != (Kind::ArmCall,expected) {
                return Err("AA audio worker destination mismatch");
            }
        } else if let Some((_, name)) = recipe::CALL_TARGETS.iter().find(|(site, _)| *site == id) {
            if decode(va, old.try_into().map_err(|_| "invalid AA call length")?) != Some((Kind::Call, target(&elf, name)? & !1)) {
                return Err("AA original call target mismatch");
            }
        } else if crate::hex(&sha256(old)) != original_sha {
            return Err("AA original hook instructions differ");
        }
        writes.push((off, bytes));
    }
    let h_off = helper_va as usize;
    let t_off = code_va as usize;
    if installed {
        if input.get(h_off..h_off + helper.len()) != Some(&helper[..])
            || input.get(t_off..) != Some(&transport[..])
            || block(input, h_off + helper.len(), t_off - h_off - helper.len())?
                .iter()
                .any(|b| *b != 0)
        {
            return Err("AA installed payload does not match resolved imports");
        }
        return Ok(input.to_vec());
    }
    let mut out = input.to_vec();
    let mut table = block(input, phoff as usize, n * 32)?.to_vec();
    let p = ph.at - phoff as usize;
    for field in [4, 8, 12] {
        put(&mut table, p + field, base);
    }
    for field in [16, 20] {
        put(&mut table, p + field, table_size);
    }
    put(
        &mut table,
        rw.at - phoff as usize + 20,
        rw_end - rw.range.va,
    );
    for v in [1, base, base, base, total - base, total - base, 5, 4096] {
        table.extend_from_slice(&v.to_le_bytes());
    }
    put(&mut out, 28, base);
    out[44..46].copy_from_slice(&(count as u16).to_le_bytes());
    for (off, b) in writes {
        out[off..off + b.len()].copy_from_slice(&b);
    }
    out.resize(base as usize, 0);
    out.extend_from_slice(&table);
    out.extend_from_slice(&helper);
    out.resize(t_off, 0);
    out.extend_from_slice(&transport);
    Ok(out)
}
