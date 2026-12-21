// SPDX-License-Identifier: GPL-3.0-or-later
//! Danpung on-device DEX porter. No Java VM or prebuilt app binaries.
#![cfg_attr(
    not(test),
    deny(
        clippy::print_stdout,
        clippy::print_stderr,
        clippy::unwrap_used,
        clippy::expect_used,
        clippy::panic,
        clippy::unreachable,
        clippy::todo,
        clippy::unimplemented,
        unsafe_op_in_unsafe_fn,
        clippy::undocumented_unsafe_blocks,
    )
)]
#![forbid(unsafe_code)]
#[cfg(feature = "tools")]
mod audit;
mod binary;
#[cfg(feature = "tools")]
mod compare;
mod deodex;
mod device;
#[path = "../../../d-native/crates/d-common/src/firmware.rs"]
mod firmware;
#[allow(dead_code)]
#[path = "../../../d-native/crates/d-common/src/hash.rs"]
mod hash;
mod hierarchy;
mod layout;
mod link;
mod model;
mod phone;
mod reader;
#[cfg(feature = "tools")]
mod replay;
mod roles;
mod rules;
#[cfg(all(test, feature = "tools"))]
mod tests;
mod writer;
use model::*;
use std::{io::Write as _, path::Path};

#[cfg(all(unix, test))]
fn md5(data: &[u8]) -> String {
    format!("{:x}", md5::compute(data))
}

#[derive(PartialEq, Eq)]
struct Ported {
    dex: Vec<u8>,
    #[cfg(unix)]
    boot: Vec<(String, Vec<u8>)>,
}

struct Source {
    pool: Pool,
    classes: Vec<Class>,
    #[cfg(unix)]
    boot: Vec<(String, Vec<u8>)>,
}

fn decode_stock(raw: &[u8], fw: &Path) -> Result<Source> {
    let mut pool = Pool::default();
    let input = binary::odex(raw)?;
    let mut classes = reader::parse(&mut pool, input.dex)?;
    let h = hierarchy::Hierarchy::load(&mut pool, &input, fw, &classes)?;
    #[cfg(unix)]
    let boot = input
        .deps
        .iter()
        .map(|(name, sig)| (name.to_string(), sig.to_vec()))
        .collect();
    deodex::normalize(&mut pool, &mut classes, h)?;
    Ok(Source {
        pool,
        classes,
        #[cfg(unix)]
        boot,
    })
}

impl Source {
    fn finish(mut self) -> Result<Ported> {
        Ok(Ported {
            dex: writer::build(&mut self.pool, &mut self.classes)?,
            #[cfg(unix)]
            boot: self.boot,
        })
    }
}

fn transform(plan: &[u8], file: &Path, fw: &Path) -> Result<Ported> {
    let mut source = decode_stock(&binary::read(file)?, fw)?;
    rules::apply(&mut source.pool, &mut source.classes, plan)?;
    source.finish()
}

fn run() -> Result<()> {
    let args = std::env::args_os()
        .skip(1)
        .map(|arg| {
            arg.into_string()
                .map_err(|_| "invalid argument encoding".to_string())
        })
        .collect::<Result<Vec<_>>>()?;
    #[cfg(feature = "tools")]
    let mut pool = Pool::default();
    match args
        .iter()
        .map(String::as_str)
        .collect::<Vec<_>>()
        .as_slice()
    {
        #[cfg(feature = "tools")]
        ["compile", base, frag, spec, dest] => {
            let stock = binary::read(Path::new(base))?;
            let fragment = binary::read(Path::new(frag))?;
            binary::dex_header(&stock, false)?;
            binary::dex_header(&fragment, false)?;
            let classes = reader::parse(&mut pool, &stock)?;
            let mut patch = reader::parse(&mut pool, &fragment)?;
            let spec = std::fs::read_to_string(spec).map_err(|e| e.to_string())?;
            let plan = rules::compile(&mut pool, &classes, &mut patch, &spec)?;
            std::fs::write(dest, &plan).map_err(|e| e.to_string())?;
            writeln!(
                std::io::stdout().lock(),
                "{} bytes {}",
                plan.len(),
                binary::sha(&plan)
            )
            .map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["compare", file, ref_file] => {
            let data = binary::read(Path::new(file))?;
            binary::dex_header(&data, false)?;
            let classes = reader::parse(&mut pool, &data)?;
            compare::compare(&mut pool, &classes, Path::new(ref_file))?;
        }
        #[cfg(unix)]
        ["odex", app, input, output] if input != output => device::install(app, input, output)?,
        ["verify", app, generation, file, fw] => device::verify(app, generation, file, fw)?,
        ["verify-product", app, product, file, fw] => {
            device::verify_product(app, product, file, fw)?
        }
        #[cfg(feature = "tools")]
        ["port", recipe, file, fw, dest] => {
            let plan = binary::read(Path::new(recipe))?;
            let dex = transform(&plan, Path::new(file), Path::new(fw))?.dex;
            std::fs::write(dest, &dex).map_err(|e| e.to_string())?;
            writeln!(
                std::io::stdout().lock(),
                "{} bytes {}",
                dex.len(),
                binary::sha(&dex)
            )
            .map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["audit", rule, file] => {
            let report = audit::inspect(Path::new(rule), Path::new(file))?;
            std::io::stdout()
                .lock()
                .write_all(report.as_bytes())
                .map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["replay-drift", rule, file] => {
            let report = replay::drift::run(Path::new(rule), Path::new(file))?;
            std::io::stdout()
                .lock()
                .write_all(report.as_bytes())
                .map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["replay-roles", rule, file] => {
            let report = replay::replay(Path::new(rule), Path::new(file))?;
            std::io::stdout()
                .lock()
                .write_all(report.as_bytes())
                .map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["phone-roles", file] => {
            let data = binary::read(Path::new(file))?;
            binary::dex_header(&data, false)?;
            let classes = reader::parse(&mut pool, &data)?;
            let roles = phone::discover(&pool, &classes)?;
            let mut out = std::io::stdout().lock();
            for (role, name) in roles.report(&pool) {
                writeln!(out, "{role}\t{name}").map_err(|e| e.to_string())?;
            }
        }
        #[cfg(feature = "tools")]
        ["emit", file, out] => {
            let input = binary::read(Path::new(file))?;
            binary::dex_header(&input, false)?;
            let mut classes = reader::parse(&mut pool, &input)?;
            let dex = writer::build(&mut pool, &mut classes)?;
            std::fs::write(out, &dex).map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["normalize", file, fw, out] => {
            let raw = binary::read(Path::new(file))?;
            let input = binary::odex(&raw)?;
            let mut classes = reader::parse(&mut pool, input.dex)?;
            let h = hierarchy::Hierarchy::load(&mut pool, &input, Path::new(fw), &classes)?;
            deodex::normalize(&mut pool, &mut classes, h)?;
            let dex = writer::build(&mut pool, &mut classes)?;
            std::fs::write(out, &dex).map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["check", file, fw, other] => {
            let raw = binary::read(Path::new(file))?;
            let input = binary::odex(&raw)?;
            let mut classes = reader::parse(&mut pool, input.dex)?;
            let h = hierarchy::Hierarchy::load(&mut pool, &input, Path::new(fw), &classes)?;
            deodex::normalize(&mut pool, &mut classes, h)?;
            compare::compare(&mut pool, &classes, Path::new(other))?;
        }
        #[cfg(feature = "tools")]
        ["read", rest @ ..] => {
            for f in rest {
                let raw = binary::read(Path::new(f))?;
                let dex = if raw.starts_with(b"dey") {
                    binary::odex(&raw)?.dex
                } else {
                    binary::dex_header(&raw, false)?;
                    &raw
                };
                let classes = reader::parse(&mut pool, dex).map_err(|e| format!("{f}: {e}"))?;
                let methods = classes.iter().map(|c| c.methods.len()).sum::<usize>();
                writeln!(std::io::stdout().lock(), "{f} {} {methods}", classes.len())
                    .map_err(|e| e.to_string())?;
            }
        }
        _ => return Err("invalid DEX porter invocation".into()),
    }
    Ok(())
}
fn main() {
    if let Err(e) = run() {
        let _ = writeln!(std::io::stderr().lock(), "dex-porter: {e}");
        std::process::exit(1)
    }
}
