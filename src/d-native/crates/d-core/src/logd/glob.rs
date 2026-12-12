// SPDX-License-Identifier: GPL-3.0-or-later
//! mksh R43 바이트 모드(`LC_ALL=C`) glob 일치기.
//!
//! 문법: `*` `?` `[..]`/`[!..]`(범위·`\` 이스케이프), 확장 glob `@(..|..)` `*(..)` `+(..)` `?(..)`,
//! `\x`는 리터럴. 셸의 따옴표 구간은 이 문법에서 특수 문자를 `\`로 이스케이프해 옮긴다.
//! 확장 glob이 없는 패턴은 별표 되돌림 일치기로, 있는 패턴은 스택 위 Thompson NFA로 선형 시간에 판정한다.

const MAX_NODES: usize = 512;
const WORDS: usize = MAX_NODES / 64;

#[derive(Clone, Copy)]
enum Tok {
    Lit(u8),
    Any,
    Star,
    /// 패턴 안 `[`·`]` 사이 내용의 [시작, 끝) 위치.
    Class(usize, usize),
    /// 종류 바이트와 괄호 안 [시작, 끝) 위치.
    Group(u8, usize, usize),
}

/// `p[i]`에서 시작하는 토큰과 길이.
fn tok(p: &[u8], i: usize) -> (Tok, usize) {
    let Some(&c) = p.get(i) else {
        return (Tok::Lit(0), 1);
    };
    match c {
        b'\\' => match p.get(i + 1) {
            Some(&n) => (Tok::Lit(n), 2),
            None => (Tok::Lit(b'\\'), 1),
        },
        b'@' | b'*' | b'+' | b'?' | b'!' if p.get(i + 1) == Some(&b'(') => match close_paren(p, i + 2) {
            Some(end) => (Tok::Group(c, i + 2, end), end + 1 - i),
            None if c == b'*' => (Tok::Star, 1),
            None if c == b'?' => (Tok::Any, 1),
            None => (Tok::Lit(c), 1),
        },
        b'*' => (Tok::Star, 1),
        b'?' => (Tok::Any, 1),
        b'[' => match close_class(p, i + 1) {
            Some(end) => (Tok::Class(i + 1, end), end + 1 - i),
            None => (Tok::Lit(b'['), 1),
        },
        _ => (Tok::Lit(c), 1),
    }
}

/// `[` 다음 위치에서 닫는 `]`의 위치. 첫 내용 글자(`!` 다음 포함)의 `]`는 리터럴이다.
fn close_class(p: &[u8], mut i: usize) -> Option<usize> {
    if p.get(i) == Some(&b'!') {
        i += 1;
    }
    if p.get(i) == Some(&b']') {
        i += 1;
    }
    while let Some(&c) = p.get(i) {
        match c {
            b'\\' => i += 2,
            b']' => return Some(i),
            _ => i += 1,
        }
    }
    None
}

fn close_paren(p: &[u8], mut i: usize) -> Option<usize> {
    let mut depth = 0usize;
    while let Some(&c) = p.get(i) {
        match c {
            b'\\' => i += 2,
            b'[' => match close_class(p, i + 1) {
                Some(end) => i = end + 1,
                None => i += 1,
            },
            b'(' => {
                depth += 1;
                i += 1;
            }
            b')' if depth == 0 => return Some(i),
            b')' => {
                depth -= 1;
                i += 1;
            }
            _ => i += 1,
        }
    }
    None
}

fn class_hit(p: &[u8], start: usize, end: usize, c: u8) -> bool {
    let body = p.get(start..end).unwrap_or_default();
    let (neg, body) = match body.first() {
        Some(b'!') => (true, body.get(1..).unwrap_or_default()),
        _ => (false, body),
    };
    let mut i = 0;
    let mut hit = false;
    while let Some(&b) = body.get(i) {
        let (lo, step) = match b {
            b'\\' => (body.get(i + 1).copied().unwrap_or(b'\\'), 2),
            _ => (b, 1),
        };
        i += step;
        if body.get(i) == Some(&b'-') && i + 1 < body.len() {
            let (hi, step) = match body.get(i + 1) {
                Some(b'\\') => (body.get(i + 2).copied().unwrap_or(b'\\'), 3),
                Some(&h) => (h, 2),
                None => (lo, 1),
            };
            i += step;
            hit |= lo <= c && c <= hi;
        } else {
            hit |= lo == c;
        }
    }
    hit != neg
}

fn one(p: &[u8], t: Tok, c: u8) -> bool {
    match t {
        Tok::Lit(l) => l == c,
        Tok::Any => true,
        Tok::Class(a, b) => class_hit(p, a, b, c),
        Tok::Star | Tok::Group(..) => false,
    }
}

fn has_group(p: &[u8]) -> bool {
    let mut i = 0;
    while i < p.len() {
        let (t, n) = tok(p, i);
        if matches!(t, Tok::Group(..)) {
            return true;
        }
        i += n;
    }
    false
}

/// 확장 glob이 없는 패턴: 마지막 별표로 되돌아가는 일치기.
fn wild(s: &[u8], p: &[u8]) -> bool {
    let (mut si, mut pi) = (0usize, 0usize);
    let mut star: Option<(usize, usize)> = None;
    loop {
        if pi < p.len() {
            let (t, n) = tok(p, pi);
            if let Tok::Star = t {
                pi += n;
                star = Some((pi, si));
                continue;
            }
            if let Some(&c) = s.get(si) {
                if one(p, t, c) {
                    si += 1;
                    pi += n;
                    continue;
                }
            }
        } else if si == s.len() {
            return true;
        }
        match star {
            Some((sp, ss)) if ss < s.len() => {
                star = Some((sp, ss + 1));
                pi = sp;
                si = ss + 1;
            }
            _ => return false,
        }
    }
}

#[derive(Clone, Copy)]
enum Op {
    Tok(Tok),
    Split(u16, u16),
    Jmp(u16),
    Match,
}

struct Nfa<'p> {
    p: &'p [u8],
    ops: [Op; MAX_NODES],
    len: usize,
    ok: bool,
}

impl<'p> Nfa<'p> {
    fn build(p: &'p [u8]) -> Self {
        let mut nfa = Nfa {
            p,
            ops: [Op::Match; MAX_NODES],
            len: 1,
            ok: true,
        };
        let start = nfa.seq(0, p.len(), 0);
        nfa.ops[0] = Op::Jmp(start);
        // 0번은 시작 점프, Match 노드는 별도로 둔다.
        nfa
    }

    fn push(&mut self, op: Op) -> u16 {
        if self.len >= MAX_NODES {
            self.ok = false;
            return 0;
        }
        let at = self.len;
        self.ops[at] = op;
        self.len += 1;
        at as u16
    }

    fn set(&mut self, at: u16, op: Op) {
        if let Some(slot) = self.ops.get_mut(usize::from(at)) {
            *slot = op;
        }
    }

    /// p[a..b] 순서열을 `next`로 이어지게 컴파일하고 시작 노드를 돌려준다.
    fn seq(&mut self, a: usize, b: usize, next: u16) -> u16 {
        let next = if next == 0 { self.push(Op::Match) } else { next };
        let mut toks: [(Tok, usize); 200] = [(Tok::Any, 0); 200];
        let mut n = 0;
        let mut i = a;
        while i < b {
            let (t, len) = tok(self.p, i);
            if n >= toks.len() {
                self.ok = false;
                return next;
            }
            toks[n] = (t, len);
            n += 1;
            i += len;
        }
        let mut cont = next;
        while n > 0 {
            n -= 1;
            cont = self.elem(toks[n].0, cont);
        }
        cont
    }

    fn alts(&mut self, a: usize, b: usize, next: u16) -> u16 {
        // 최상위 `|`로 나눈 대안들을 Split 사슬로 묶는다.
        let mut cuts: [usize; 33] = [0; 33];
        let mut n = 0;
        let mut i = a;
        let mut depth = 0usize;
        while i < b {
            match self.p.get(i) {
                Some(b'\\') => i += 2,
                Some(b'[') => match close_class(self.p, i + 1) {
                    Some(end) if end < b => i = end + 1,
                    _ => i += 1,
                },
                Some(b'(') => {
                    depth += 1;
                    i += 1;
                }
                Some(b')') => {
                    depth = depth.saturating_sub(1);
                    i += 1;
                }
                Some(b'|') if depth == 0 => {
                    if n + 1 >= cuts.len() {
                        self.ok = false;
                        return next;
                    }
                    cuts[n] = i;
                    n += 1;
                    i += 1;
                }
                _ => i += 1,
            }
        }
        let mut start = 0u16;
        let mut hi = b;
        let mut k = n + 1;
        while k > 0 {
            k -= 1;
            let lo = if k == 0 { a } else { cuts[k - 1] + 1 };
            let s = self.seq(lo, hi, next);
            start = if start == 0 { s } else { self.push(Op::Split(s, start)) };
            hi = lo.saturating_sub(1);
        }
        start
    }

    fn elem(&mut self, t: Tok, next: u16) -> u16 {
        match t {
            Tok::Star => {
                let split = self.push(Op::Split(0, next));
                let any = self.push(Op::Tok(Tok::Any));
                // Any 다음은 split으로 돌아간다: 소비 노드의 다음은 Jmp로 표현한다.
                self.push(Op::Jmp(split));
                self.set(split, Op::Split(any, next));
                split
            }
            Tok::Group(kind, a, b) => match kind {
                b'@' => self.alts(a, b, next),
                b'?' => {
                    let g = self.alts(a, b, next);
                    self.push(Op::Split(g, next))
                }
                b'*' => {
                    let lp = self.push(Op::Split(0, next));
                    let g = self.alts(a, b, lp);
                    self.set(lp, Op::Split(g, next));
                    lp
                }
                b'+' => {
                    let lp = self.push(Op::Split(0, next));
                    let g = self.alts(a, b, lp);
                    self.set(lp, Op::Split(g, next));
                    g
                }
                _ => {
                    self.ok = false;
                    next
                }
            },
            t => {
                // 소비 노드의 다음 상태는 바로 뒤 칸의 Jmp다.
                let at = self.push(Op::Tok(t));
                self.push(Op::Jmp(next));
                at
            }
        }
    }

    fn add(&self, set: &mut [u64; WORDS], at: u16, stack: &mut [u16; 2 * MAX_NODES]) {
        let mut sp = 0usize;
        stack[0] = at;
        sp += 1;
        while sp > 0 {
            sp -= 1;
            let n = stack[sp];
            let (w, bit) = (usize::from(n) / 64, 1u64 << (n % 64));
            if set[w] & bit != 0 {
                continue;
            }
            set[w] |= bit;
            match self.ops[usize::from(n)] {
                Op::Split(x, y) if sp + 2 <= stack.len() => {
                    stack[sp] = y;
                    stack[sp + 1] = x;
                    sp += 2;
                }
                Op::Jmp(x) if sp < stack.len() => {
                    stack[sp] = x;
                    sp += 1;
                }
                _ => {}
            }
        }
    }

    /// s를 앞에서부터 먹으며 각 길이 k에서 전체 일치 여부를 `seen(k)`에 알린다. `seen`이 false를 돌려주면 멈춘다.
    fn run(&self, s: &[u8], mut seen: impl FnMut(usize) -> bool) {
        let mut stack = [0u16; 2 * MAX_NODES];
        let mut cur = [0u64; WORDS];
        self.add(&mut cur, 0, &mut stack);
        let mut k = 0usize;
        loop {
            if self.accepts(&cur) && !seen(k) {
                return;
            }
            let Some(&c) = s.get(k) else { return };
            let mut nxt = [0u64; WORDS];
            let mut any = false;
            for (w, &word) in cur.iter().enumerate() {
                let mut bits = word;
                while bits != 0 {
                let n = w * 64 + bits.trailing_zeros() as usize;
                bits &= bits - 1;
                if let Some(&Op::Tok(t)) = self.ops.get(n) {
                    if one(self.p, t, c) {
                        self.add(&mut nxt, (n + 1) as u16, &mut stack);
                        any = true;
                    }
                }
                }
            }
            if !any {
                return;
            }
            cur = nxt;
            k += 1;
        }
    }

    fn accepts(&self, set: &[u64; WORDS]) -> bool {
        (1..self.len).any(|n| matches!(self.ops[n], Op::Match) && set[n / 64] & (1u64 << (n % 64)) != 0)
    }
}

/// 전체 문자열 일치(`case "$s" in p)`).
pub fn gm(s: &[u8], p: &[u8]) -> bool {
    if !has_group(p) {
        return wild(s, p);
    }
    let nfa = Nfa::build(p);
    if !nfa.ok {
        return false;
    }
    let mut hit = false;
    nfa.run(s, |k| {
        hit = k == s.len();
        !hit
    });
    hit
}

#[cfg(test)]
/// s의 접두 중 p와 일치하는 가장 짧은/긴 길이.
pub fn prefix_len(s: &[u8], p: &[u8], longest: bool) -> Option<usize> {
    let mut best = None;
    if has_group(p) {
        let nfa = Nfa::build(p);
        if !nfa.ok {
            return None;
        }
        nfa.run(s, |k| {
            best = Some(k);
            longest
        });
        return best;
    }
    for k in 0..=s.len() {
        if wild(s.get(..k).unwrap_or_default(), p) {
            best = Some(k);
            if !longest {
                break;
            }
        }
    }
    best
}

#[cfg(test)]
/// `${s#p}`/`${s##p}`.
pub fn strip_prefix<'a>(s: &'a [u8], p: &[u8], longest: bool) -> &'a [u8] {
    match prefix_len(s, p, longest) {
        Some(k) => s.get(k..).unwrap_or_default(),
        None => s,
    }
}

#[cfg(test)]
/// `${s%p}`/`${s%%p}`.
pub fn strip_suffix<'a>(s: &'a [u8], p: &[u8], longest: bool) -> &'a [u8] {
    let n = s.len();
    let mut found = None;
    for k in 0..=n {
        // 가장 짧은 접미 = 시작 위치가 가장 뒤.
        let start = if longest { k } else { n - k };
        if gm(s.get(start..).unwrap_or_default(), p) {
            found = Some(start);
            break;
        }
    }
    match found {
        Some(start) => s.get(..start).unwrap_or_default(),
        None => s,
    }
}

#[cfg(test)]
/// `${s//p/r}`: 왼쪽부터 각 위치에서 가장 긴 비어 있지 않은 일치를 바꾼다.
pub fn replace_all(s: &[u8], p: &[u8], r: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        let rest = s.get(i..).unwrap_or_default();
        match prefix_len(rest, p, true) {
            Some(k) if k > 0 => {
                out.extend_from_slice(r);
                i += k;
            }
            _ => {
                out.extend_from_slice(rest.get(..1).unwrap_or_default());
                i += 1;
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn basics() {
        assert!(gm(b"abc", b"a*"));
        assert!(gm(b"abc", b"*c"));
        assert!(!gm(b"abc", b"*d*"));
        assert!(gm(b"a-b", b"a[:-]b"));
        assert!(gm(b"x]", b"x[]]"));
        assert!(gm(b"7", b"[!a-z]"));
        assert!(!gm(b"q", b"[!a-z]"));
        assert!(gm(b"*", b"\\*"));
        assert!(!gm(b"a", b"\\*"));
        assert!(gm(b"[", b"["));
        assert!(gm(b"a,b", b"*[,\\;\\|=:\\{\\}\\[\\]]*"));
        assert!(gm(b"a]b", b"*[,\\;\\|=:\\{\\}\\[\\]]*"));
    }

    #[test]
    fn groups() {
        assert!(gm(b"99", b"@(-1|[0-9]|99)"));
        assert!(gm(b"-1", b"@(-1|[0-9]|99)"));
        assert!(!gm(b"98", b"@(-1|[0-9]|99)"));
        assert!(gm(b"1.2.3.4", b"*+([0-9]).+([0-9]).+([0-9]).+([0-9])*"));
        assert!(!gm(b"1.2.3", b"*+([0-9]).+([0-9]).+([0-9]).+([0-9])*"));
        assert!(gm(b"danpung-0.9.7-r1a", b"danpung-+([0-9]).+([0-9]).+([0-9])?(-r+([0-9])?([a-z]))"));
        assert!(gm(b"danpung-0.9.7", b"danpung-+([0-9]).+([0-9]).+([0-9])?(-r+([0-9])?([a-z]))"));
        assert!(!gm(b"danpung-0.9.7-r", b"danpung-+([0-9]).+([0-9]).+([0-9])?(-r+([0-9])?([a-z]))"));
        assert!(gm(b"", b"*([0-9])"));
        assert!(gm(b"ab", b"?([0-9a-f])[0-9a-f]"));
    }

    #[test]
    fn expansions() {
        assert_eq!(strip_prefix(b"  \tx ", b"+([ \t])", true), b"x ");
        assert_eq!(strip_suffix(b"x \t ", b"+([ \t])", true), b"x");
        assert_eq!(strip_suffix(b"a b c", b" *", false), b"a b");
        assert_eq!(strip_suffix(b"a b c", b" *", true), b"a");
        assert_eq!(strip_prefix(b"a b c", b"* ", false), b"b c");
        assert_eq!(strip_prefix(b"a b c", b"* ", true), b"c");
        assert_eq!(replace_all(b"a1b22", b"[0-9]", b"#"), b"a#b##");
        assert_eq!(replace_all(b"x0x1234567890ABCDy", b"0[xX][0-9A-F][0-9A-F]*([0-9A-F])", b"0x<ID>"), b"x0x<ID>y");
    }
}
