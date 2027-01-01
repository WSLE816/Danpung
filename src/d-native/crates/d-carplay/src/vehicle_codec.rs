// SPDX-License-Identifier: GPL-3.0-or-later
//! VehicleState OPACK adapter, derived from the climate-only CarPlay
//! Ultra-Lite codec (cp-climate contributors) and LIVI by Lasse Heitgres.
//! Keep the VehicleState depth, visit, object and reference limits distinct
//! from the smaller UI Sync scratch buffer. Both use the same wire scalars
//! and writer. Java owns the ordered containers, not the wire format.
use core::{ffi::c_void, mem::MaybeUninit};
use d_danpung_cp::opack::{self, OpackValue, OpackWriter, MAX_OUTPUT_BYTES, MAX_VISITS};
use d_kitkat_rt::{
    jni::{ByteArray, IntArray, JniEnv, JniLocalFrameGuard, PrimitiveArray},
    FallibleVec,
};

pub(super) mod view;

const DEPTH: usize = 64;
const NULL: i32 = 0;
const YES: i32 = 1;
const NO: i32 = 2;
const INTEGER: i32 = 3;
const NUMERIC: i32 = 4;
const UUID: i32 = 5;
const TEXT: i32 = 6;
const DATA: i32 = 7;
const ARRAY: i32 = 8;
const MAP: i32 = 9;
const REF: i32 = 10;
const RAW: i32 = 11;
const BAD: i32 = -1;
const VISITS: i32 = -2;
const BUDGET: i32 = -3;
const DEEP: i32 = -4;

// Only the first eight envelope entries and 64 request entries, at most
// five container levels. Inspect dictionary keys and command tokens, never
// data or arbitrary string values. No raw text crosses the diagnostic path.
#[derive(Default)]
struct Inspection {
    skip: bool,
    visited: u8,
    hints: i32,
    command: Option<i32>,
    plugin: usize,
    payload: usize,
}

fn token(name: &[u8]) -> i32 {
    const NAMES: [&[u8]; 8] = [
        b"punchThrough",
        b"punchThroughUI",
        b"punchThroughIdentifier",
        b"requestUI",
        b"requestHostUI",
        b"deepLink",
        b"url",
        b"punchThroughRequest",
    ];
    NAMES
        .iter()
        .position(|v| name.eq_ignore_ascii_case(v))
        .map_or(0, |i| 1i32.wrapping_shl(i as u32))
}

fn command(name: &[u8]) -> i32 {
    // Exact byte equality is case-sensitive here, unlike the redaction list.
    const COMMANDS: [&[u8]; 5] = [
        b"configRequest", b"registerRequest", b"readRequest", b"writeRequest", b"controlRequest",
    ];
    COMMANDS.iter().position(|&key| key == name).map_or(0, |i| (i as i32).wrapping_add(1))
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
    inspect: Inspection,
    remaining: usize,
    nodes: FallibleVec<i32>,
    seen: FallibleVec<(i32, usize)>,
}
impl Reader<'_> {
    fn take(&mut self) -> Result<u8, i32> {
        let c = *self.bytes.get(self.at).ok_or(BAD)?;
        self.at = self.at.wrapping_add(1);
        Ok(c)
    }
    fn charge(&mut self, n: usize) -> Result<(), i32> {
        self.remaining = self.remaining.checked_sub(n).ok_or(BUDGET)?;
        Ok(())
    }
    fn add(&mut self, record: [i32; 3]) -> Result<(), i32> {
        self.nodes
            .try_extend_from_slice(&record)
            .map_err(|_| BUDGET)
    }
    fn leaf(&mut self, start: usize) -> Result<(), i32> {
        let (item, end) = opack::decode_leaf_at(self.bytes, start).map_err(|_| BAD)?;
        let number = |kind, n: i64| [kind, n as i32, (n >> 32) as i32];
        let span = |kind, len: usize| [kind, end.wrapping_sub(len) as i32, len as i32];
        let (node, charge) = match item {
            OpackValue::Int(x) => (number(INTEGER, x), 8),
            OpackValue::Float64(x) => (number(NUMERIC, x.to_bits() as i64), 8),
            OpackValue::Float32(x) => (number(NUMERIC, f64::from(x).to_bits() as i64), 8),
            OpackValue::Uuid(_) => (span(UUID, 16), 16),
            OpackValue::Data(bytes) => {
                (span(DATA, bytes.len()), 16usize.saturating_add(bytes.len()))
            }
            OpackValue::Str(s) => (span(TEXT, s.len()), 16usize.saturating_add(s.len())),
            _ => return Err(BAD),
        };
        self.at = end;
        self.charge(charge)?;
        self.seen
            .try_push(((self.nodes.len() / 3) as i32, charge))
            .map_err(|_| BUDGET)?;
        self.add(node)
    }
    fn at_node(&self, pos: usize) -> Option<&[i32; 3]> {
        let node = |i| self.nodes.get(i..)?.first_chunk::<3>();
        let first = node(pos)?;
        if first[0] == REF {
            node(usize::try_from(first[1]).ok()?.checked_mul(3)?)
        } else {
            Some(first)
        }
    }

    fn text_at(&self, pos: usize) -> Option<&[u8]> {
        let &[TEXT, start, len] = self.at_node(pos)? else { return None };
        if !(0..=32).contains(&len) {
            return None;
        }
        self.bytes.get(start as usize..)?.get(..len as usize)
    }

    fn container(&mut self, tag: u8, depth: usize) -> Result<(), i32> {
        let map = tag >= 0xe0;
        let count = usize::from(tag & 15);
        let open = count == 15;
        let pos = self.nodes.len().wrapping_add(1);
        self.charge(16)?;
        self.add([if map { MAP } else { ARRAY }, 0, 0])?;
        let mut n = 0usize;
        while open || n < count {
            if open && self.bytes.get(self.at) == Some(&3) {
                self.take()?;
                break;
            }
            self.charge(16)?;
            let skipped = self.inspect.skip;
            let inspect = !skipped && depth <= 5 && self.inspect.visited < 64;
            if inspect {
                self.inspect.visited = self.inspect.visited.saturating_add(1);
            }
            let key = self.nodes.len();
            let ordinal = self.inspect.visited;
            if map {
                self.inspect.skip = true;
                self.value(depth.wrapping_add(1))?;
                self.inspect.skip = skipped;
            }
            let value = self.nodes.len();
            self.value(depth.wrapping_add(1))?;
            if map && (inspect || depth == 1) {
                let key = self.text_at(key).unwrap_or_default();
                let is_command = key == b"command";
                let cmd = if is_command {
                    self.text_at(value).unwrap_or_default()
                } else {
                    &[]
                };
                let flags = if inspect { token(key) | token(cmd) } else { 0 };
                let kind = command(cmd);
                let hint = token(cmd);
                if depth == 1 {
                    // A top-level key may itself be an OPACK reference. Nested
                    // keys and duplicate envelope fields cannot select a plugin.
                    let slot = match key {
                        b"pluginID" => Some(&mut self.inspect.plugin),
                        b"pluginData" => Some(&mut self.inspect.payload),
                        _ => None,
                    };
                    if let Some(slot) = slot {
                        *slot = if *slot == 0 { value } else { usize::MAX };
                    }
                }
                if depth == 1 && is_command {
                    // Two root commands must not choose a write by map order.
                    self.inspect.command = Some(if self.inspect.command.is_none() {
                        kind
                    } else {
                        0
                    });
                }
                self.inspect.hints |= flags;
                if ordinal <= 8 {
                    self.inspect.hints |= flags << 8;
                }
                if depth == 1 && is_command {
                    self.inspect.hints |= hint << 16;
                }
            }
            n = n.wrapping_add(1);
        }
        *self.nodes.get_mut(pos).ok_or(BAD)? = n as i32;
        Ok(())
    }
    fn value(&mut self, depth: usize) -> Result<(), i32> {
        if depth > DEPTH {
            return Err(DEEP);
        }
        if self.nodes.len() >= 3 * MAX_VISITS {
            return Err(VISITS);
        }
        let start = self.at;
        let tag = self.take()?;
        let plain = match tag {
            1 => [YES, 0, 0],
            2 => [NO, 0, 0],
            4 => [NULL, 0, 0],
            8..=0x2f => [INTEGER, i32::from(tag.wrapping_sub(8)), 0],
            0xa0..=0xc4 => {
                let index =
                    opack::back_reference(self.bytes, &mut self.at, tag).map_err(|_| BAD)?;
                let &(node, charge) = self.seen.get(index).ok_or(BAD)?;
                self.charge(charge)?;
                return self.add([REF, node, 0]);
            }
            0xd0..=0xef => return self.container(tag, depth),
            _ => return self.leaf(start),
        };
        self.charge(8)?;
        self.add(plain)
    }
}

fn parse(bytes: &[u8]) -> Result<Reader<'_>, i32> {
    if bytes.len() > MAX_OUTPUT_BYTES {
        return Err(BUDGET);
    }
    let mut p = Reader {
        bytes,
        at: 0,
        inspect: Inspection::default(),
        remaining: MAX_OUTPUT_BYTES,
        nodes: FallibleVec::try_with_capacity(48).map_err(|_| BUDGET)?,
        seen: FallibleVec::try_new().map_err(|_| BUDGET)?,
    };
    p.value(1)?;
    if p.at != bytes.len() {
        return Err(BAD);
    }
    // The unused root map word carries only finite codes for VehicleState.
    // No offset, element count or reference number changes.
    if let Some([MAP, _, meta]) = p.nodes.first_chunk_mut::<3>() {
        *meta = p.inspect.hints | (p.inspect.command.unwrap_or(0) << 24);
    }
    Ok(p)
}

fn decode(bytes: &[u8]) -> Result<FallibleVec<i32>, i32> {
    Ok(parse(bytes)?.nodes)
}

fn message(bytes: &[u8], meta: &mut [i32; 2]) -> Result<FallibleVec<i32>, i32> {
    let (outer, offset, len) = {
        let doc = parse(bytes)?;
        let Some(&[MAP, _, outer]) = doc.nodes.first_chunk() else { return Err(BAD) };
        if doc.at_node(doc.inspect.plugin) != Some(&[INTEGER, 0, 0]) { return Err(BAD); }
        let Some(&[DATA, start, size]) = doc.at_node(doc.inspect.payload) else { return Err(BAD) };
        (outer, start, size)
    };
    // The inner reference table is independent. Keep the original packet
    // alive on the JVM and return offsets into it without copying pluginData.
    let data = bytes.get(offset as usize..).and_then(|b| b.get(..len as usize)).ok_or(BAD)?;
    let offset = offset.checked_add(meta[0]).ok_or(BAD)?;
    let mut body = decode(data)?;
    let Some(&[MAP, _, inner]) = body.first_chunk() else { return Err(BAD) };
    for [kind, start, _] in body.as_mut_slice().as_chunks_mut::<3>().0 {
        if matches!(*kind, TEXT | DATA | UUID) {
            *start = start.checked_add(offset).ok_or(BAD)?;
        }
    }
    *meta = [outer, inner];
    Ok(body)
}

struct Encoder<'a> {
    fields: core::slice::Iter<'a, [i32; 3]>,
    pool: &'a [u8],
    used: usize,
}
impl Encoder<'_> {
    fn value(&mut self, out: &mut OpackWriter<'_>, depth: usize) -> Option<()> {
        if depth > DEPTH {
            return None;
        }
        let &[kind, a, b] = self.fields.next()?;
        let number = (i64::from(b) << 32) | i64::from(a as u32);
        match kind {
            NULL => out.write_null().ok()?,
            YES | NO => out.write_bool(kind == YES).ok()?,
            INTEGER => out.write_int(number).ok()?,
            NUMERIC => out.write_f64(f64::from_bits(number as u64)).ok()?,
            DATA | TEXT | UUID | RAW => {
                let from = usize::try_from(a).ok()?;
                if from != self.used {
                    return None;
                }
                self.used = from.checked_add(usize::try_from(b).ok()?)?;
                let bytes = self.pool.get(from..self.used)?;
                match kind {
                    DATA => out.write_data(bytes).ok()?,
                    TEXT => out.write_str(core::str::from_utf8(bytes).ok()?).ok()?,
                    UUID => out.write_uuid(bytes.try_into().ok()?).ok()?,
                    _ => out.write_raw(bytes).ok()?,
                }
            }
            ARRAY | MAP => {
                let count = usize::try_from(a).ok()?;
                let children = if kind == MAP {
                    count.checked_mul(2)?
                } else {
                    count
                };
                if children > self.fields.len() {
                    return None;
                }
                let open = out
                    .begin_container(if kind == MAP { 0xe0 } else { 0xd0 }, count)
                    .ok()?;
                for _ in 0..children {
                    self.value(out, depth.wrapping_add(1))?
                }
                out.end_container(open).ok()?
            }
            _ => return None,
        }
        Some(())
    }
}
// Set on the root type by the VM adapter, never read from a phone packet.
// A JNI-only record, never accepted by the wire decoder. The next three
// nodes are the transaction, values (raw table for config), and errors.
// Keep the order and empty-map semantics identical to the phone protocol.
const RESPONSE: i32 = 13;

impl Encoder<'_> {
    fn response(&mut self, out: &mut OpackWriter<'_>) -> Option<(u8, usize)> {
        let &[RESPONSE, op @ 1..=6, 0] = self.fields.next()? else { return None };
        let name = match op {
            1 => "configResponse",
            2 => "registerResponse",
            3 => "readResponse",
            4 => "writeResponse",
            5 => "controlResponse",
            _ => "updateNotify",
        };
        out.begin_container(0xe0, 0).ok()?; // patch the count after optional maps
        out.write_str("command").ok()?;
        out.write_str(name).ok()?;
        let mut count = 1u8;
        let mut visits = 2usize; // implicit keys less the RESPONSE node
        if op != 6 {
            out.write_str("transactionID").ok()?;
            self.value(out, 2)?;
            visits = visits.wrapping_add(1);
            count = 2;
        } else {
            if self.fields.next()? != &[NULL, 0, 0] { return None; }
            visits = visits.checked_sub(1)?;
        }
        for (key, required, absent) in [
            ("values", matches!(op, 1 | 2 | 6), op == 4),
            ("errors", op == 4, matches!(op, 1 | 6)),
        ] {
            match self.fields.as_slice().first()? {
                [NULL, 0, 0] if absent => { self.fields.next()?; visits = visits.checked_sub(1)?; continue; }
                [MAP, 0, 0] if !required && !absent => { self.fields.next()?; visits = visits.checked_sub(1)?; continue; }
                [MAP, 0..=i32::MAX, 0] if !absent && op != 1 => {}
                [RAW, _, 1..=i32::MAX] if op == 1 && required => {}
                _ => return None,
            }
            out.write_str(key).ok()?;
            if op == 1 {
                out.begin_container(0xe0, 1).ok()?;
                out.write_str("accessories").ok()?;
                visits = visits.wrapping_add(2);
            }
            self.value(out, 2)?;
            visits = visits.wrapping_add(1);
            count = count.wrapping_add(1);
        }
        // The synthetic record and omitted arguments do not use wire visits.
        Some((0xe0 | count, visits))
    }
}

const PLUGIN: i32 = 1 << 8;
const HEADROOM: usize = 27;

fn envelope_prefix(dst: &mut [u8], body: usize) -> Option<usize> {
    let mut temp = [0u8; HEADROOM];
    let mut header = OpackWriter::new(&mut temp);
    if header.begin_container(0xe0, 2).ok()? { return None; }
    header.write_str("pluginID").ok()?;
    header.write_int(0).ok()?;
    header.write_str("pluginData").ok()?;
    header.write_data_header(body).ok()?;
    let size = header.position();
    if body.checked_add(size)? > MAX_OUTPUT_BYTES { return None; }
    let start = dst.len().checked_sub(size)?;
    for (d, s) in dst.get_mut(start..)?.iter_mut().zip(temp) { *d = s; }
    Some(start)
}

fn encode(words: &[i32], pool: &[u8], plugin: bool) -> Option<(FallibleVec<u8>, core::ops::Range<usize>)> {
    let (nodes, tail) = words.as_chunks::<3>();
    if !tail.is_empty()
        || nodes.is_empty()
        || nodes.len() > MAX_VISITS
        || pool.len() > MAX_OUTPUT_BYTES
    {
        return None;
    }
    // At most nine wire bytes in addition to a leaf's span. The writer
    // checks the exact end for every field. No borrowed span may be reused.
    let prefix = if plugin { HEADROOM } else { 0 };
    let response = matches!(nodes.first(), Some([RESPONSE, _, _]));
    if response && !plugin { return None; }
    let capacity = pool.len().checked_add(nodes.len().checked_mul(9)?)?
        .checked_add(if response { 88 } else { 0 })?
        .min(MAX_OUTPUT_BYTES).checked_add(prefix)?;
    let mut out = FallibleVec::try_zeroed(capacity).ok()?;
    let mut source = Encoder {
        fields: nodes.iter(),
        pool,
        used: 0,
    };
    // Leave room for the outer dictionary, then backfill it. No second
    // allocation of pluginData or round trip through the Dalvik heap.
    let (space, payload) = out.as_mut_slice().split_at_mut_checked(prefix)?;
    let mut writer = OpackWriter::new(payload);
    let marker = if response {
        let (marker, added) = source.response(&mut writer)?;
        if nodes.len().checked_add(added)? > MAX_VISITS {
            return None;
        }
        Some(marker)
    } else {
        source.value(&mut writer, 1)?;
        None
    };
    if !source.fields.as_slice().is_empty() || source.used != pool.len() {
        return None;
    }
    let written = writer.position();
    if let Some(first) = marker {
        *payload.first_mut()? = first;
    }
    let start = if plugin { envelope_prefix(space, written)? } else { 0 };
    Some((out, start..prefix.checked_add(written)?))
}

// One bounded GetArrayRegion directly into owned storage. Never pin
// the Dalvik heap while allocating or walking a variable-sized message.
fn copy<T: Copy>(src: PrimitiveArray<'_, T>, limit: usize) -> Option<FallibleVec<T>> {
    FallibleVec::try_from_region(&src, 0, src.length(), limit).ok()
}

// The exact-array calling convention has three words per node. A counted
// transfer adds two words, keeping the old shape unambiguous. The upper bits
// identify this local record. Its lengths never reach the vehicle wire.
const FRAME: i32 = 0x4450_0000;
const WORDS: i32 = (1 << 18) - 1;

fn sizes(header: [i32; 2], words: i32, bytes: i32) -> Option<(i32, i32)> {
    let [descriptor, used] = header;
    let count = descriptor & WORDS;
    if descriptor & !WORDS != FRAME
        || count == 0
        || count % 3 != 0
        || count.checked_add(2)? > words
        || used < 0
        || used > bytes
    {
        return None;
    }
    Some((count, used))
}

fn transfer(
    array: IntArray<'_>,
    bytes: ByteArray<'_>,
    word_limit: usize,
    byte_limit: usize,
) -> Option<(FallibleVec<i32>, FallibleVec<u8>)> {
    let length = array.length();
    if length % 3 == 0 {
        return Some((copy(array, word_limit)?, copy(bytes, byte_limit)?));
    }
    if length % 3 != 2
        || length as usize > word_limit.checked_add(2)?
        || bytes.length() as usize > byte_limit
    {
        return None;
    }
    let mut buf = [MaybeUninit::uninit(); 2];
    let header = *array.read(0, &mut buf).ok()?.first_chunk()?;
    let (count, used) = sizes(header, length, bytes.length())?;
    Some((
        FallibleVec::try_from_region(&array, 2, count, word_limit).ok()?,
        FallibleVec::try_from_region(&bytes, 0, used, byte_limit).ok()?,
    ))
}

pub(super) unsafe extern "system" fn native_opack_decode(
    env: JniEnv,
    _: *mut c_void,
    bytes: *mut c_void,
    envelope: *mut c_void,
) -> *mut c_void {
    let run = || {
        // SAFETY: the registered byte[] input belongs to this JNI invocation.
        let (frame, input) = unsafe { JniLocalFrameGuard::with_bytes(&env, bytes) }.ok()?;
        let result = if envelope.is_null() {
            decode(&copy(input, MAX_OUTPUT_BYTES)?)
        } else {
            // SAFETY: registered optional int[] in the same frame, used only for two metadata words.
            let hints = unsafe { IntArray::open(&env, envelope) }.ok()?;
            if hints.length() != 2 { return None; }
            let mut scratch = [MaybeUninit::uninit(); 2];
            let &[base, len] = hints.read_all(&mut scratch).ok()?.first_chunk()?;
            let packet = FallibleVec::try_from_region(&input, base, len, MAX_OUTPUT_BYTES).ok()?;
            let mut meta = [base, len];
            let parsed = message(&packet, &mut meta);
            if parsed.is_ok() { hints.write(0, &meta).ok()?; }
            parsed
        };
        match result {
            Ok(words) => frame.return_words(&words).ok(),
            Err(error) => frame.return_words(&[error]).ok(),
        }
    };
    run().unwrap_or(core::ptr::null_mut())
}
pub(super) unsafe extern "system" fn native_opack_encode(
    env: JniEnv,
    _: *mut c_void,
    nodes: *mut c_void,
    bytes: *mut c_void,
) -> *mut c_void {
    let run = || {
        // SAFETY: these int[] and byte[] references are the two actual
        // arguments of this call. Both reads finish before the result.
        let (frame, array) = unsafe { JniLocalFrameGuard::with_words(&env, nodes) }.ok()?;
        // SAFETY: the live byte[] and its JNI thread are covered by frame.
        let pool = unsafe { ByteArray::open(&env, bytes) }.ok()?;
        let (mut words, input) = transfer(array, pool, 3 * MAX_VISITS, MAX_OUTPUT_BYTES)?;
        let root = words.as_mut_slice().first_mut()?;
        let plugin = *root & PLUGIN != 0;
        *root &= !PLUGIN;
        let (out, span) = encode(&words, &input, plugin)?;
        frame.return_bytes(out.get(span)?).ok()
    };
    run().unwrap_or(core::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn count_header_never_promotes_slack_to_input() {
        for n in [3, 96, 98_304, 196_608] {
            assert_eq!(sizes([FRAME | n, 4], n + 2, 4), Some((n, 4)));
            assert_eq!(sizes([FRAME | n, 0], n + 8, 4), Some((n, 0)));
            assert_eq!(sizes([FRAME | n, 4], n + 1, 4), None);
            assert_eq!(sizes([FRAME | n, 4], n + 2, 3), None);
            assert_eq!(sizes([FRAME | n, -1], n + 2, 4), None);
        }
        for bad in [0, 3, -1, FRAME, FRAME | 2, FRAME | 4, FRAME | 0x4_0003] {
            assert_eq!(sizes([bad, 1], 98, 2), None);
        }
    }

    use std::vec;
    #[test]
    fn envelope_includes_its_prefix_in_the_output_budget() {
        let mut dst = [0; HEADROOM];
        let offset = envelope_prefix(&mut dst, 0x1_0000).unwrap();
        let limit = MAX_OUTPUT_BYTES - (HEADROOM - offset);
        assert_eq!(envelope_prefix(&mut dst, limit), Some(offset));
        assert!(envelope_prefix(&mut dst, limit + 1).is_none());
        assert!(envelope_prefix(&mut dst, usize::MAX).is_none());
        assert!(envelope_prefix(&mut [], 7).is_none());
    }
    #[test]
    fn command_and_hint_metadata_cannot_promote_values_to_actions() {
        let root=|data:&[u8]|decode(data).unwrap()[2];
        assert_eq!(root(b"\xe1\x47command\x4cwriteRequest"),4<<24);
        assert_eq!(root(b"\xe2\x47command\x4breadRequest\xa0\x4cwriteRequest") >> 24,0);
        assert_eq!(root(b"\xe1\x44name\x4cwriteRequest"),0);
        assert_eq!(root(b"\xe1\x46values\xe1\x47command\x4cwriteRequest"),0);
        assert_eq!(root(b"\xe1\x46values\xe1\x43url\x4cpunchThrough"),64|(64<<8));
        assert_eq!(root(b"\xe1\x46values\xd1\xd1\xd1\xd1\xe1\x43url\x40"),0);
    }

    #[test]
    fn plugin_requires_exact_identity_and_a_single_top_level_data_map() {
        let mut meta = [0; 2];
        let envelope = b"\xe2\x48pluginID\x08\x4apluginData\x7d\xe1\x47command\x43one";
        let nodes = message(envelope, &mut meta).unwrap();
        assert_eq!(meta, [0, 0]);
        assert_eq!(nodes[4] as usize, envelope.len() - 11);
        assert_eq!(&envelope[nodes[7] as usize..], b"one");
        for bad in [
            b"\xe2\x48pluginID\x09\x4apluginData\x71\xe0".as_slice(),
            b"\xe2\x48pluginID\x01\x4apluginData\x71\xe0",
            b"\xe2\x48pluginID\x08\x4apluginData\x71\xd0",
            b"\xe2\x48pluginID\x08\x4apluginData\x72\xe0\x08",
            b"\xe3\x48pluginID\x08\xa0\x08\x4apluginData\x71\xe0",
            b"\xe3\x48pluginID\x08\x4apluginData\x71\xe0\xa1\xa2",
            b"\xe2\x48pluginID\x08\x41x\xe1\x4apluginData\x71\xe0",
        ] {
            assert_eq!(message(bad, &mut meta).err(), Some(BAD));
        }
        // A valid back-reference targets data from this envelope.
        let linked = b"\xe3\x41a\x71\xe0\x48pluginID\x08\x4apluginData\xa1";
        assert_eq!(&*message(linked, &mut meta).unwrap(), &[MAP, 0, 0]);
    }

    #[test]
    fn ordered_map_containers_and_signed_words() {
        let doc = [0xe1, 0x41, b'a', 0xd2, 0x30, 0xf0, 0x04];
        let words = decode(&doc).unwrap();
        assert_eq!(
            &*words,
            &[MAP, 1, 0, TEXT, 2, 1, ARRAY, 2, 0, INTEGER, -16, -1, NULL, 0, 0]
        );
        let input = [
            MAP, 1, 0, TEXT, 0, 1, ARRAY, 2, 0, INTEGER, -16, -1, NULL, 0, 0,
        ];
        let (bytes, end) = encode(&input, b"a", false).unwrap();
        assert_eq!(bytes.get(end), Some(doc.as_slice()));
    }
    #[test]
    fn reference_preserves_original_node_and_charges_each_use() {
        let words = decode(&[0xd4, 9, 0x71, 7, 0xa0, 0xc1, 0]).unwrap();
        assert_eq!(words.get(9..), Some([REF, 2, 0, REF, 2, 0].as_slice()));
        let mut source = vec![0xdf, 0x92, 0, 4];
        source.resize(1028, 8);
        source.resize(4000, 0xa0);
        source.push(3);
        assert_eq!(decode(&source).err(), Some(BUDGET));
        assert_eq!(decode(&[0xa0]).err(), Some(BAD));
    }
    #[test]
    fn container_and_value_limits_are_independent() {
        let mut source = vec![0xd1; DEPTH - 1];
        source.push(4);
        assert!(decode(&source).is_ok());
        source.insert(0, 0xd1);
        assert_eq!(decode(&source).err(), Some(DEEP));
        let mut flat = vec![0xdf];
        flat.resize(MAX_VISITS, 1);
        flat.push(3);
        assert!(decode(&flat).is_ok());
        flat.insert(1, 1);
        assert_eq!(decode(&flat).err(), Some(VISITS));
        assert!(encode(&[MAP, 1, 0, ARRAY, 0, 0], b"", false).is_none());
        assert!(encode(&[RAW, 1, 3], b"abcd", false).is_none());
        assert!(encode(&[DATA, 0, 1, DATA, 0, 1], b"x", false).is_none());
    }
}
