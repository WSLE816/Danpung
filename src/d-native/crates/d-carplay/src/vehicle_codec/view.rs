// SPDX-License-Identifier: GPL-3.0-or-later
//! Ordered OPACK object comparison and bounded diagnostic rendering.
//! No transport side effects. A view is never accepted as a wire message.

use super::*;
const SCALAR: i32 = 12;

fn span(pool: &[u8], at: i32, length: i32) -> Option<&[u8]> {
    pool.get(usize::try_from(at).ok()?..)?
        .get(..usize::try_from(length).ok()?)
}

// A scalar is a per-comparison Java equality-class number, not a hash.
// Arrays and ordered map entries use the same preorder as the OPACK writer.
// Byte strings, including map keys, are compared by content.
fn equal(words: &[i32], split: usize, pool: &[u8]) -> Option<bool> {
    let (first, second) = words.split_at_checked(split)?;
    if first.len() != second.len() {
        return Some(false);
    }
    let (items, tail) = first.as_chunks::<3>();
    if !tail.is_empty() || items.len() > MAX_VISITS {
        return None;
    }
    let mut remaining = 1usize;
    let mut used = 0usize;
    for (&[kind, a, b], &[tag, c, d]) in items.iter().zip(second.as_chunks::<3>().0) {
        remaining = remaining.checked_sub(1)?;
        if tag != kind {
            return Some(false);
        }
        match kind {
            DATA => {
                if usize::try_from(a).ok()? != used {
                    return None;
                }
                let bytes = span(pool, a, b)?;
                if bytes != span(pool, c, d)? {
                    return Some(false);
                }
                used = used.checked_add(bytes.len())?;
            }
            SCALAR | ARRAY | MAP => {
                if a != c {
                    return Some(false);
                }
                if b != 0 || d != 0 || a < 0 {
                    return None;
                }
                if kind != SCALAR {
                    let arity = if kind == MAP { 2 } else { 1 };
                    remaining = remaining.checked_add((a as usize).checked_mul(arity)?)?;
                }
            }
            _ => return None,
        }
    }
    // Equal shapes and lengths imply identical byte offsets within each
    // subtree. Reject aliases into the first half or unused bytes.
    if remaining != 0 || used > MAX_OUTPUT_BYTES || used.checked_mul(2)? != pool.len() {
        return None;
    }
    for (&[kind, a, _], &[_, c, _]) in items.iter().zip(second.as_chunks::<3>().0) {
        if kind == DATA && (a as usize).checked_add(used)? != c as usize {
            return None;
        }
    }
    Some(true)
}

struct View {
    text: FallibleVec<u8>,
    bytes: usize,
    visits: usize,
}

impl View {
    fn push(&mut self, s: &[u8]) -> Option<()> {
        if self.text.len().checked_add(s.len())? > MAX_OUTPUT_BYTES {
            return None;
        }
        self.text.try_extend_from_slice(s).ok()
    }

    fn number(&mut self, kind: i32, lo: i32, hi: i32) -> Option<()> {
        if kind == INTEGER {
            // Budget the actual signed text including i64::MIN. No divide
            // runtime is needed on ARM. Only the VM spells a Dalvik Double.
            let mut digits = [0; 20];
            let mut line = d_kitkat_rt::numeric_line::Line(&mut digits, 0);
            line.long((i64::from(hi) << 32) | i64::from(lo as u32))?;
            return self.push(line.0.get(..line.1)?);
        }
        // A 0xff marker cannot occur within a validated UTF-8 span.
        self.push(&[0xff, NUMERIC as u8])?;
        self.push(&lo.to_le_bytes())?;
        self.push(&hi.to_le_bytes())
    }

    fn hex(&mut self, data: &[u8]) -> Option<()> {
        let digits = b"0123456789abcdef";
        for &b in data {
            self.push(&[
                *digits.get(usize::from(b >> 4))?,
                *digits.get(usize::from(b & 15))?,
            ])?;
        }
        Some(())
    }

    fn value(
        &mut self,
        all: &[[i32; 3]],
        index: &mut usize,
        pool: &[u8],
        depth: usize,
        summary: bool,
    ) -> Option<()> {
        if depth > DEPTH {
            return None;
        }
        self.visits = self.visits.checked_sub(1)?;
        let node = all.get(*index)?;
        let &[kind, a, b] = if node[0] == REF {
            all.get(..*index)?.get(usize::try_from(node[1]).ok()?)?
        } else {
            node
        };
        *index = index.checked_add(1)?;
        match kind {
            NULL => self.push(b"null"),
            YES => self.push(b"true"),
            NO => self.push(b"false"),
            INTEGER | NUMERIC => self.number(kind, a, b),
            TEXT => {
                let data = span(pool, a, b)?;
                core::str::from_utf8(data).ok()?;
                if summary {
                    return self.push(data);
                }
                self.push(b"\"")?;
                self.push(data)?;
                self.push(b"\"")
            }
            UUID => {
                self.push(b"uuid:")?;
                self.hex(span(pool, a, b)?)
            }
            DATA | RAW => {
                let data = span(pool, a, b)?;
                self.bytes = self.bytes.checked_sub(data.len())?;
                if summary && kind == DATA {
                    self.number(INTEGER, b, 0)?;
                    return self.push(b" B");
                }
                if !data.is_empty() {
                    if let Ok(decoded) = decode(data) {
                        if kind == DATA {
                            self.push(b"opack")?;
                        }
                        let mut pos = 0;
                        let (inner, tail) = decoded.as_chunks::<3>();
                        self.value(inner, &mut pos, data, depth.saturating_add(1), false)?;
                        return (pos == inner.len() && tail.is_empty()).then_some(());
                    }
                }
                self.push(b"<")?;
                self.number(INTEGER, b, 0)?;
                self.push(b" bytes")?;
                if data.len() <= 16 {
                    self.push(b" ")?;
                    self.hex(data)?;
                }
                self.push(b">")
            }
            MAP | ARRAY => {
                let map = kind == MAP;
                self.push(if map { b"{" } else { b"[" })?;
                for i in 0..usize::try_from(a).ok()? {
                    if i != 0 {
                        self.push(b", ")?;
                    }
                    if map {
                        self.value(all, index, pool, depth.saturating_add(1), false)?;
                        self.push(b": ")?;
                    }
                    self.value(all, index, pool, depth.saturating_add(1), false)?;
                }
                self.push(if map { b"}" } else { b"]" })
            }
            _ => None,
        }
    }
}

fn render(words: &[i32], pool: &[u8], summary: bool) -> Option<FallibleVec<u8>> {
    let (nodes, tail) = words.as_chunks::<3>();
    if !tail.is_empty() || nodes.len() > MAX_VISITS || pool.len() > MAX_OUTPUT_BYTES {
        return None;
    }
    let mut out = View {
        text: FallibleVec::try_with_capacity(128).ok()?,
        bytes: MAX_OUTPUT_BYTES,
        visits: MAX_VISITS,
    };
    if let Some(&[ARRAY, count, ..]) = nodes.first() {
        if summary && count > 4 {
            out.number(INTEGER, count, 0)?;
            out.push(b" items")?;
            return Some(out.text);
        }
    }
    let mut at = 0;
    out.value(nodes, &mut at, pool, 1, summary)?;
    if at != nodes.len() {
        return None;
    }
    Some(out.text)
}

/// # Safety
/// Both arrays are local references passed directly by the registered bridge.
pub(crate) unsafe extern "system" fn native_opack_view(
    env: JniEnv,
    _: *mut c_void,
    mode: i32,
    nodes: *mut c_void,
    bytes: *mut c_void,
) -> *mut c_void {
    let run = || {
        // SAFETY: JNI supplies the int[] and keeps it live during this call.
        let (frame, array) = unsafe { JniLocalFrameGuard::with_words(&env, nodes) }.ok()?;
        // SAFETY: the same local frame covers the caller's byte array.
        let data = unsafe { ByteArray::open(&env, bytes) }.ok()?;
        let (word_limit, byte_limit) = if mode > 0 {
            (6 * MAX_VISITS, 2 * MAX_OUTPUT_BYTES)
        } else {
            (3 * MAX_VISITS, MAX_OUTPUT_BYTES)
        };
        let (words, pool) = transfer(array, data, word_limit, byte_limit)?;
        if mode > 0 {
            let ok = equal(&words, mode as usize, &pool)?;
            return frame.return_bytes(&[u8::from(ok)]).ok();
        }
        if mode < -1 {
            return None;
        }
        let text = render(&words, &pool, mode == -1)?;
        frame.return_bytes(&text).ok()
    };
    run().unwrap_or(core::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn same_bytes_not_same_reference_and_ordered_keys() {
        let mut pair = [
            MAP, 1, 0, SCALAR, 3, 0, DATA, 0, 2, MAP, 1, 0, SCALAR, 3, 0, DATA, 2, 2,
        ];
        assert_eq!(equal(&pair, 9, b"xyxy"), Some(true));
        assert_eq!(equal(&pair, 9, b"xyyx"), Some(false));
        pair[16] = 0;
        assert_eq!(equal(&pair, 9, b"xyxy"), None);
        pair[13] = 4;
        assert_eq!(equal(&pair, 9, b"xyxy"), Some(false));
        assert_eq!(equal(&[ARRAY, 4, 0, ARRAY, 4, 0], 3, &[]), None);
        assert_eq!(equal(&[SCALAR, 1, 0], usize::MAX, &[]), None);
        for split in 0..=6 {
            let rows = [SCALAR, 0, 0, SCALAR, 0, 0];
            assert_eq!(equal(&rows, split, &[]) == Some(true), split == 3);
        }
        assert_eq!(equal(&[DATA, 0, -1, DATA, 1, -1], 3, &[3, 3]), None);
        assert_eq!(equal(&[DATA, 0, 1, DATA, 1, 1], 3, &[3, 3, 3]), None);
    }

    #[test]
    fn signed_counts_are_bounded_utf8_even_in_summary_mode() {
        for n in [i64::MIN, -1, 0, 23, 1_i64 << 32, i64::MAX] {
            let v = [INTEGER, n as i32, (n >> 32) as i32];
            for summary in [true, false] {
                let bytes = render(&v, &[], summary).unwrap();
                assert_eq!(&*bytes, std::string::ToString::to_string(&n).as_bytes());
            }
        }
        assert_eq!(&*render(&[DATA, 0, 4], b"test", true).unwrap(), b"4 B");
        let v = [NUMERIC, 0, i32::MIN];
        assert_eq!(&*render(&v, &[], false).unwrap(), &[255, 4, 0, 0, 0, 0, 0, 0, 0, 128]);
    }

    #[test]
    fn nested_opack_uses_shared_limits_and_valid_spans() {
        let row = [ARRAY, 2, 0, DATA, 0, 1, RAW, 1, 1];
        assert_eq!(
            &*render(&row, &[1, 2], false).unwrap(),
            b"[opacktrue, false]"
        );
        assert!(render(&row, &[1], false).is_none());
        assert!(render(&[TEXT, 0, 1], &[255], false).is_none());
        assert!(render(&[REF, 0, 0], &[], false).is_none());
        assert!(render(&[RAW, -1, 0], &[], false).is_none());
        let mut deep = [ARRAY, 1, 0].repeat(64);
        deep.extend([YES, 0, 0]);
        assert!(render(&deep, &[], false).is_none());
    }
}
