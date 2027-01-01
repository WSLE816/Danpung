// SPDX-License-Identifier: GPL-3.0-or-later
//! Volatile incident summaries never grant permission to write a log file.
pub fn enabled(key: i32, alias: i32, recent: i32, stopped: i32, incident: bool) -> bool {
    let value = if key < 0 { alias } else { key };
    value == 1 || incident && recent == 1 && stopped != 1
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn file_and_incident_paths_stay_distinct() {
        for key in -1..=2 {
            for alias in 0..=1 {
                let normal = key == 1 || key == -1 && alias == 1;
                assert_eq!(enabled(key, alias, 1, 0, false), normal);
                assert_eq!(enabled(key, alias, 1, 1, true), normal);
                assert!(enabled(key, alias, 1, 0, true));
            }
        }
    }
}
