// SPDX-License-Identifier: GPL-3.0-or-later
//! Test-only comparison by resolved symbols, not file indices.
use crate::{binary, model::*, reader};
use std::{io::Write as _, path::Path};
pub fn compare(p: &mut Pool, classes: &[Class], oracle: &Path) -> Result<()> {
    let data = binary::read(oracle)?;
    binary::dex_header(&data, false)?;
    let other = reader::parse(p, &data)?;
    let map: std::collections::HashMap<_, _> = other.iter().map(|c| (c.ty, c)).collect();
    let (mut errors, mut methods) = (0, 0);
    if classes.len() != other.len() {
        return Err("different class count".into());
    }
    for c in classes {
        let Some(&d) = map.get(&c.ty) else {
            return Err(format!("missing class {}", p.text(c.ty)));
        };
        if c.flags != d.flags
            || c.parent != d.parent
            || c.file != d.file
            || c.interfaces != d.interfaces
            || c.anns != d.anns
            || c.fields != d.fields
        {
            if errors < 12 {
                let _ = writeln!(std::io::stderr().lock(),
                    "class {} flags {:x}/{:x} parent {} file {} interfaces {} anns {} fields {}",
                    p.text(c.ty),
                    c.flags,
                    d.flags,
                    c.parent == d.parent,
                    c.file == d.file,
                    c.interfaces == d.interfaces,
                    c.anns == d.anns,
                    c.fields == d.fields
                );
            }
            errors += 1;
        }
        if c.methods.len() != d.methods.len() {
            return Err(format!("method count {}", p.text(c.ty)));
        }
        for a in &c.methods {
            methods += 1;
            let Some(b) = d.methods.iter().find(|m| m.id == a.id) else {
                return Err(format!("missing {}", p.desc(p.methods[a.id], true)));
            };
            if a != b {
                if errors < 12 {
                    let desc = p.desc(p.methods[a.id], true);
                    let _ = writeln!(std::io::stderr().lock(),
                        "method {desc} flags={} ann={} params={}",
                        a.flags == b.flags,
                        a.anns == b.anns,
                        a.params == b.params
                    );
                    if let (Some(x), Some(y)) = (&a.code, &b.code) {
                        let _ = writeln!(std::io::stderr().lock(),
                            " regs {}/{} units {}/{} tries={} debug={}",
                            x.regs,
                            y.regs,
                            x.units.len(),
                            y.units.len(),
                            x.tries == y.tries,
                            x.debug == y.debug
                        );
                        let mut i = 0;
                        while i < x.units.len() && i < y.units.len() {
                            let n = width(&x.units, i)?;
                            let m = width(&y.units, i)?;
                            if x.units[i..i + n] != y.units[i..i + m] {
                                for z in [x, y] {
                                    let t = match reference(z.units[i] as u8) {
                                        Some(Ref::Method) => {
                                            p.desc(p.methods[z.units[i + 1]], true)
                                        }
                                        Some(Ref::Field) => p.desc(p.fields[z.units[i + 1]], false),
                                        Some(_) => p.text(z.units[i + 1]).to_owned(),
                                        None => String::new(),
                                    };
                                    let _ = writeln!(std::io::stderr().lock(),
                                        "  @{i} {:x?} {t}",
                                        &z.units[i..(i + width(&z.units, i)?).min(i + 5)]
                                    );
                                }
                                break;
                            }
                            i += n;
                        }
                    }
                }
                errors += 1;
            }
        }
    }
    if errors > 0 {
        return Err(format!("{errors} semantic differences"));
    }
    writeln!(std::io::stdout().lock(), "matched {} classes {} methods", classes.len(), methods).map_err(|e| e.to_string())?;
    Ok(())
}
