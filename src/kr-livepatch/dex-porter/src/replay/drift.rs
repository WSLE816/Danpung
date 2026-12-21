// SPDX-License-Identifier: GPL-3.0-or-later
//! PC-only name + body replay. Test inputs stay in memory. Build variants
//! independently of the installer's layout projection, then ask the actual
//! planner to check every binding and the graft before emitting a result.
use super::*;

fn probe(p: &mut Pool) -> [u32; 8] {
    let owner = p.sid(b"Landroid/util/Log;");
    let name = p.sid(b"d");
    let string = p.sid(b"Ljava/lang/String;");
    let ret = p.sid(b"I");
    let sig = p.protos.intern(Proto {
        args: vec![string, string],
        ret,
    });
    let log = p.methods.intern(Member { owner, name, sig });
    [
        0x1a,
        p.sid(b"DanpungReplay"),
        0x11a,
        p.sid(b"method entry"),
        0x2071,
        log,
        0x10,
        0,
    ]
}

// Independent input constructor. In these short, unprotected adapters
// introduce a fresh v1 and move the incoming register window up by one.
// Do not call the production rebasing routine to manufacture its own test.
fn reserve(code: &mut Code) -> Result<()> {
    if code.regs.checked_sub(code.ins) != Some(1) {
        return Ok(());
    }
    if !code.tries.is_empty() {
        return Err("unexpected protected adapter".into());
    }
    match code.units.as_mut_slice() {
        [0x22, _, cast @ 0x11f, _, 0x2070, _, args @ 0x10, 0x1071, _, 0, 0xe] if code.ins == 1 => {
            *cast = 0x21f;
            *args = 0x20;
        }
        [0x71, _, 0, 0xa, 0x39, _, 0xe, one @ 0x238, _, two @ 0x338, _, get @ 0x1054, _, 0x306e, _, send @ 0x320, jump]
            if code.ins == 3 && *jump as u8 == 0x28 =>
        {
            *one = 0x338;
            *two = 0x438;
            *get = 0x2054;
            *send = 0x430;
        }
        _ => return Err("unrecognized single-local adapter".into()),
    }
    code.regs += 1;
    // Source line numbers and the local-variable debug table are not
    // needed by the synthetic input. Its parameter locations have changed.
    code.debug = Debug::default();
    Ok(())
}

fn prepend(code: &mut Code, log: &[u32; 8]) -> Result<()> {
    if code.regs.saturating_sub(code.ins) < 2 {
        return Err("need two scratch registers".into());
    }
    let add = |offset: &mut u32| -> Result<()> {
        *offset = offset
            .checked_add(log.len() as u32)
            .ok_or("trace offset overflow")?;
        Ok(())
    };
    code.units.splice(..0, log.iter().copied());
    for t in &mut code.tries {
        add(&mut t.start)?;
        add(&mut t.end)?;
        for (_, pc) in &mut t.handlers {
            add(pc)?;
        }
    }
    for (pc, _) in &mut code.debug.events {
        add(pc)?;
    }
    Ok(())
}

// Prefer same-length invoke/range with contiguous, nonempty argument lists.
// Otherwise widen one literal outside any jump/handler interval. Reject
// unhandled shapes instead of reporting an identity transform as a pass.
fn reencode(code: &mut Code) -> Result<&'static str> {
    let mut literal = None;
    let mut first_target = usize::MAX;
    let mut pc = 0;
    let u = &mut code.units;
    while pc < u.len() {
        let size = width(u, pc)?;
        let w = u[pc];
        let op = w as u8;
        match op {
            0x6e..=0x72 => {
                let n = w >> 12;
                let packed = u[pc + 2] | ((w & 0xf00) << 8);
                let first = packed & 15;
                if (1..=5).contains(&n)
                    && packed >> (4 * n) == 0
                    && first + n <= 16
                    && (0..n).all(|i| (packed >> (4 * i)) & 15 == first + i)
                {
                    u[pc] = (n << 8) | u32::from(op + 6);
                    u[pc + 2] = first;
                    return Ok("range");
                }
            }
            0x12 if literal.is_none() => literal = Some(pc),
            0x32..=0x3d => {
                let to = pc
                    .checked_add_signed(u[pc + 1] as i16 as isize)
                    .ok_or("invalid branch")?;
                first_target = first_target.min(pc).min(to);
            }
            // A last backward goto may grow without moving its target.
            0x28 if pc + 1 == u.len() && w & 0x8000 != 0 && code.tries.is_empty() => {
                u[pc] = 0x29;
                u.push(u32::from((w >> 8) as i8 as i16 as u16));
                return Ok("goto");
            }
            0x26 | 0x28..=0x2c => first_target = 0,
            _ => {}
        }
        pc += size;
    }
    let pos = literal
        .filter(|i| *i < first_target && code.tries.is_empty())
        .ok_or("no safe encoding variation")?;
    let w = u[pos];
    let value = (w as i16 >> 12) as u16;
    u.splice(pos..=pos, [0x13 | (w & 0xf00), u32::from(value)]);
    for (start, _) in &mut code.debug.events {
        if *start > pos as u32 {
            *start = start.checked_add(1).ok_or("debug offset")?;
        }
    }
    Ok("literal")
}

fn method<'a>(classes: &'a mut [Class], r: &Rename) -> Result<&'a mut Code> {
    classes[r.owner].methods[r.method]
        .code
        .as_deref_mut()
        .ok_or_else(|| "missing replay code".into())
}

pub(crate) fn run(rule: &Path, file: &Path) -> Result<String> {
    let mut p = Pool::default();
    let stock = binary::read(file)?;
    binary::dex_header(&stock, false)?;
    let mut classes = reader::parse(&mut p, &stock)?;
    let plan = binary::read(rule)?;
    let rules::Prepared {
        targets,
        layout_targets,
        ..
    } = rules::prepare(&mut p, &classes, &plan)?;
    let mut rows = changes(&mut p, &classes, &targets)?;
    rows.retain(|r| layout_targets.contains_key(&r.source));
    let mut report = String::new();
    let trace = probe(&mut p);
    for one in &rows {
        one.switch(&mut classes, true)?;
        let initial = method(&mut classes, one)?.clone();
        let mut variant = initial.clone();
        let form = reencode(&mut variant)?;
        let moved = std::slice::from_ref(one);
        *method(&mut classes, one)? = variant.clone();
        check(&mut p, &classes, &plan, &targets, moved)?;
        variant = initial.clone();
        reserve(&mut variant)?;
        *method(&mut classes, one)? = variant.clone();
        prepend(method(&mut classes, one)?, &trace)?;
        check(&mut p, &classes, &plan, &targets, moved)?;
        reencode(&mut variant)?;
        prepend(&mut variant, &trace)?;
        *method(&mut classes, one)? = variant;
        check(&mut p, &classes, &plan, &targets, moved)?;
        method(&mut classes, one)?.units[6] = 0; // Duplicate v0 instead of passing v0,v1.
        if rules::prepare(&mut p, &classes, &plan).is_ok() {
            return Err("incorrect log operands were accepted".into());
        }
        *method(&mut classes, one)? = initial;
        one.switch(&mut classes, false)?;
        writeln!(
            report,
            "drift\t{}\t{}\t{}\t{}\t{}",
            layout_targets[&one.source],
            p.desc(p.methods[one.source], true),
            p.text(p.methods[one.renamed].name),
            form,
            one.uses.len()
        )
        .map_err(|e| e.to_string())?;
    }
    check(&mut p, &classes, &plan, &targets, &[])?;
    // Finish a simultaneous run through the actual writer. Move all
    // references before any width change invalidates the saved call sites.
    for one in &rows {
        one.switch(&mut classes, true)?;
    }
    for one in &rows {
        let body = method(&mut classes, one)?;
        reserve(body)?;
        reencode(body)?;
        prepend(body, &trace)?;
    }
    check(&mut p, &classes, &plan, &targets, &rows)?;
    rules::apply(&mut p, &mut classes, &plan)?;
    let bytes = writer::build(&mut p, &mut classes)?;
    binary::dex_header(&bytes, false)?;
    let mut dest = Pool::default();
    let actual = reader::parse(&mut dest, &bytes)?;
    let mut expected: HashSet<_> = rows
        .iter()
        .map(|r| p.desc(p.methods[r.renamed], true))
        .collect();
    let rebuilt = probe(&mut dest);
    for m in actual.iter().flat_map(|c| &c.methods) {
        if expected.remove(&dest.desc(dest.methods[m.id], true))
            && !m
                .code
                .as_ref()
                .is_some_and(|b| b.units.starts_with(&rebuilt))
        {
            return Err("original trace missing from replay output".into());
        }
    }
    if !expected.is_empty() {
        return Err("missing remapped methods".into());
    }
    writeln!(
        report,
        "verified\t{}\t{}\t{}",
        rows.len(),
        3 * rows.len(),
        rows.len()
    )
    .map_err(|e| e.to_string())?;
    Ok(report)
}
