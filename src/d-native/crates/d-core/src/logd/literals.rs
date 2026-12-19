// SPDX-License-Identifier: GPL-3.0-or-later
//! Exact byte matches for small sets of fixed log markers. Build a prefix
//! index at compile time and scan the input once per set. Two keys can have
//! the same prefix or hash. Keep both and always compare the whole key.

const END: u8 = u8::MAX;
const MAX_KEYS: usize = 64;

pub(super) struct Literals {
    keys: &'static [&'static [u8]],
    heads: [u8; 256],
    next: [u8; MAX_KEYS],
}

const fn slot(a: u8, b: u8) -> usize {
    a.wrapping_mul(31).wrapping_add(b) as usize
}

impl Literals {
    pub(super) const fn new(keys: &'static [&'static [u8]]) -> Self {
        let mut index = Self {
            keys,
            heads: [END; 256],
            next: [END; MAX_KEYS],
        };
        assert!(keys.len() <= MAX_KEYS);
        let mut i = 0;
        while i < keys.len() {
            let key = keys[i];
            assert!(key.len() >= 2);
            let s = slot(key[0], key[1]);
            index.next[i] = index.heads[s];
            index.heads[s] = i as u8;
            i += 1;
        }
        index
    }

    pub(super) fn occurs_in(&self, mut text: &[u8]) -> bool {
        while let [a, b, ..] = text {
            let mut i = self.heads[slot(*a, *b)];
            while i != END {
                let j = usize::from(i);
                let (Some(key), Some(next)) = (self.keys.get(j), self.next.get(j)) else {
                    // The static constructor only emits links to earlier keys.
                    // Never silently ignore a privacy marker on a broken index.
                    return self.keys.iter().any(|k| super::shared::has(text, k));
                };
                if text.starts_with(key) {
                    return true;
                }
                i = *next;
            }
            text = &text[1..];
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn collisions_at_every_byte_boundary_match_independent_search() {
        const KEYS: &[&[u8]] = &[b"abc", b"aba", b"bC", b"abc", b"\xff\0x", b"\0\0", b"abxy"];
        static INDEX: Literals = Literals::new(KEYS);
        assert_eq!(slot(b'a', b'b'), slot(b'b', b'C'));
        let check = |s: &[u8]| {
            assert_eq!(
                INDEX.occurs_in(s),
                KEYS.iter()
                    .any(|k| s.windows(k.len()).any(|part| part == *k)),
                "{s:?}"
            );
        };
        for i in 0..=u16::MAX {
            let prefix = i.to_le_bytes();
            check(&prefix);
            check(&[&prefix[..], b"\xffabc"].concat());
        }
        for key in KEYS {
            for end in 0..=key.len() {
                check(&key[..end]);
                check(&[b"aaaaa".as_slice(), &key[..end], b"bab"].concat());
                check(&[&key[..end], key].concat());
            }
        }
    }
}
