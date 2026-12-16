// SPDX-License-Identifier: GPL-3.0-or-later
//! Danpung on-device DEX porter. No Java VM or prebuilt app binaries.
#![forbid(unsafe_code)]
mod binary;
#[cfg(feature = "tools")]
mod compare;
mod deodex;
mod device;
#[allow(dead_code)]
#[path = "../../../d-native/crates/d-common/src/hash.rs"]
mod hash;
mod hierarchy;
mod link;
mod model;
mod reader;
mod rules;
#[cfg(all(test, feature = "tools"))]
mod tests;
mod writer;
use model::*;
use std::path::Path;

#[cfg(all(unix, test))]
fn md5(data: &[u8]) -> String {
    format!("{:x}", md5::compute(data))
}

fn transform(plan: &[u8], file: &Path, fw: &Path) -> Result<Vec<u8>> {
    let mut pool = Pool::default();
    let raw = binary::read(file)?;
    let input = binary::odex(&raw)?;
    let mut classes = reader::parse(&mut pool, input.dex, false)?;
    let h = hierarchy::Hierarchy::load(&mut pool, &input, fw, &classes)?;
    drop(raw);
    deodex::normalize(&mut pool, &mut classes, h)?;
    rules::apply(&mut pool, &mut classes, plan)?;
    writer::build(&mut pool, &mut classes)
}

fn run() -> Result<()> {
    let args: Vec<_> = std::env::args().skip(1).collect();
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
            let classes = reader::parse(&mut pool, &stock, false)?;
            let mut patch = reader::parse(&mut pool, &fragment, false)?;
            let spec = std::fs::read_to_string(spec).map_err(|e| e.to_string())?;
            let plan = rules::compile(&mut pool, &classes, &mut patch, &spec)?;
            std::fs::write(dest, &plan).map_err(|e| e.to_string())?;
            println!("{} bytes {}", plan.len(), binary::sha(&plan));
        }
        #[cfg(feature = "tools")]
        ["compare", file, ref_file] => {
            let data = binary::read(Path::new(file))?;
            binary::dex_header(&data, false)?;
            let classes = reader::parse(&mut pool, &data, false)?;
            compare::compare(&mut pool, &classes, Path::new(ref_file))?;
        }
        #[cfg(unix)]
        ["odex", app, input, output] if input != output => device::install(app, input, output)?,
        ["verify", app, generation, file, fw] => device::verify(app, generation, file, fw)?,
        #[cfg(feature = "tools")]
        ["port", recipe, file, fw, dest] => {
            let plan = binary::read(Path::new(recipe))?;
            let dex = transform(&plan, Path::new(file), Path::new(fw))?;
            std::fs::write(dest, &dex).map_err(|e| e.to_string())?;
            println!("{} bytes {}", dex.len(), binary::sha(&dex));
        }
        #[cfg(feature = "tools")]
        ["emit", file, out] => {
            let input = binary::read(Path::new(file))?;
            binary::dex_header(&input, false)?;
            let mut classes = reader::parse(&mut pool, &input, false)?;
            let dex = writer::build(&mut pool, &mut classes)?;
            std::fs::write(out, &dex).map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["normalize", file, fw, out] => {
            let raw = binary::read(Path::new(file))?;
            let input = binary::odex(&raw)?;
            let mut classes = reader::parse(&mut pool, input.dex, false)?;
            let h = hierarchy::Hierarchy::load(&mut pool, &input, Path::new(fw), &classes)?;
            deodex::normalize(&mut pool, &mut classes, h)?;
            let dex = writer::build(&mut pool, &mut classes)?;
            std::fs::write(out, &dex).map_err(|e| e.to_string())?;
        }
        #[cfg(feature = "tools")]
        ["check", file, fw, other] => {
            let raw = binary::read(Path::new(file))?;
            let input = binary::odex(&raw)?;
            let mut classes = reader::parse(&mut pool, input.dex, false)?;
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
                let classes =
                    reader::parse(&mut pool, dex, false).map_err(|e| format!("{f}: {e}"))?;
                let methods = classes.iter().map(|c| c.methods.len()).sum::<usize>();
                println!("{f} {} {methods}", classes.len());
            }
        }
        _ => return Err("invalid DEX porter invocation".into()),
    }
    Ok(())
}
fn main() {
    if let Err(e) = run() {
        eprintln!("dex-porter: {e}");
        std::process::exit(1)
    }
}
