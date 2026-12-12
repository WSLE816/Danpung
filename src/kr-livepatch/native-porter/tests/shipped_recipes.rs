//! Exercise Cargo's actual binary with the five release recipes if the firmware corpus is configured.
use std::path::Path;
use std::process::Command;

#[test]
fn all_shipped_recipes_handle_relinked_firmware() {
    if std::env::var_os("DANPUNG_TEST_STOCK").is_none() {
        eprintln!("set DANPUNG_TEST_STOCK for the private firmware corpus");
        return;
    }
    let repo = Path::new(env!("CARGO_MANIFEST_DIR")).ancestors().nth(3).unwrap();
    let outcome = Command::new("python3")
        .args(["-I", "-B"])
        .arg(repo.join("tests/porting/shipped_recipes.py"))
        .arg(env!("CARGO_BIN_EXE_lp-native-porter"))
        .status().expect("firmware verification requires Python 3");
    assert!(outcome.success());
}
