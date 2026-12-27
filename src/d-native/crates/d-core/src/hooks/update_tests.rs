// SPDX-License-Identifier: GPL-3.0-or-later
//! 업데이트가 끝났을 때만 이전 버전의 기록을 비우는지 NEMESIS와 같은 순서로 훅을 실행해 확인한다.
use super::*;
use crate::ctl::collect::incidents;

const LOG: &str = "/data/nemesis/danpung-log";
const STAGE: &str = "/data/nemesis/tmp/stage";
const KEPT: &str = "/data/nemesis/apps/.danpung.old";
const PRODUCT: &str = "NX4.KOR.0000.V040.001.261103";

struct Car(PathBuf);
impl Drop for Car {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
impl Car {
    fn at(&self, p: &str) -> PathBuf {
        self.0.join(p.trim_start_matches('/'))
    }
    fn put(&self, p: &str, data: impl AsRef<[u8]>) {
        let p = self.at(p);
        fs::create_dir_all(p.parent().unwrap()).unwrap();
        fs::write(p, data).unwrap();
    }
    fn script(&self, p: &str, text: &str) {
        self.put(p, format!("#!/bin/sh\n{text}\n"));
        fs::set_permissions(self.at(p), fs::Permissions::from_mode(0o755)).unwrap();
    }
    fn step(&self, dir: &str, step: &str, rc: i32) {
        let ok = Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "hooks::update_tests::fixture", "--nocapture"])
            .current_dir(self.at(dir))
            .env("DANPUNG_FIXTURE_UPDATE", format!("{step} {rc}"))
            .env("DANPUNG_ROOT", &self.0)
            .env("DANPUNG_PROP_MOCK_DIR", self.at("props"))
            .env("DANPUNG_ALLOWED_MODELS", "nx4_kr")
            .envs(self.at("job").exists().then_some(("NEMESIS_JOB", "1")))
            .status()
            .unwrap()
            .success();
        assert!(ok, "{step}");
    }
    fn post(&self, version: &str, rc: i32) {
        let build = format!("danpung-{version} target=GEN5W variant=native tier=official-release wave={version}\n");
        self.put(&format!("{APP}/BUILD"), build);
        self.step(APP, "post", rc);
    }
    fn left(&self) -> [bool; 3] {
        let slot = fs::read_dir(self.at(LOG).join("incidents")).is_ok_and(|mut d| d.next().is_some());
        [self.at(LOG).join("seg/one/events.log").exists(), self.at(DIPO).join("danpung-lane.log").exists(), slot]
    }
}

#[test]
fn fixture() {
    let Ok(step) = std::env::var("DANPUNG_FIXTURE_UPDATE") else { return };
    let (step, rc) = step.split_once(' ').unwrap();
    match step {
        "pre" | "post" => assert_eq!(hook(step, false).to_string(), rc),
        "preun" => assert_eq!(hook(step, rc == "0").to_string(), "0"),
        // 앞선 버전이 남긴 일반 기록, 앱 기록, 오류 기록.
        "records" => {
            crate::ctl::dirs().unwrap();
            let log = path(LOG);
            fs::create_dir_all(log.join("seg/one")).unwrap();
            fs::write(log.join("seg/one/events.log"), "old\n").unwrap();
            fs::write(path(DIPO).join("danpung-lane.log"), "old\n").unwrap();
            let rows = crate::logd::Rows {
                events: Vec::new(), nav: Vec::new(), detail: Vec::new(), sessions: Vec::new(),
                dropped: 0, rate_dropped: 0,
            };
            incidents::save("incident_version=1\ncause=aa_ping_timeout\n".into(), rows, 0).unwrap().unwrap();
        }
        // 이 시험을 실행한 프로세스가 USB 저장 작업의 자리를 쥔다.
        "saving" => {
            let owner = crate::ctl::identity(crate::sys::process::parent() as u32).unwrap();
            let run = path(LOG).join("run");
            fs::create_dir(run.join("lock")).unwrap();
            for file in ["lock/owner", "job.pid"] {
                fs::write(run.join(file), format!("{owner}\n")).unwrap();
            }
        }
        // 이전 버전의 기록기가 멈추지 않은 채 설치가 끝난다.
        recorder => {
            let owner = crate::ctl::identity(recorder.parse().unwrap()).unwrap();
            fs::write(path(LOG).join("run/logd.pid"), format!("{owner}\n")).unwrap();
            fs::write(path(LOG).join("session"), "by hand\n").unwrap();
        }
    }
}

fn car(name: &str) -> Car {
    let car = Car(std::env::temp_dir().join(format!("dp-{name}-{}", std::process::id())));
    let _ = fs::remove_dir_all(&car.0);
    for dir in ["data/nemesis/danpung-native", "data/nemesis/danpung-control", "data/property",
                &format!("{APP}/bin")[1..], &format!("{APP}/dp-manager")[1..], &DIPO[1..]] {
        fs::create_dir_all(car.at(dir)).unwrap();
    }
    car.script(NEMESIS, "case \"$1\" in version) echo 1.17.4;; livepatch) echo 'wrapper=1 safe=0';; *) exit 1;; esac");
    for dir in [STAGE, KEPT] {
        car.script(&format!("{dir}/bin/lp-danpung"), "[ \"$1\" = audit-audio ] && [ -f \"$3\" ]");
        car.put(&format!("{dir}/NEMESIS.data"), format!("[nemesis]\nid=danpung\nos={PRODUCT}\nmodels=nx4_kr\n"));
    }
    car.put("system/framework/automotive.odex", pre::SYMBOLS.join(&0u8));
    for name in ["libCarPlayUtils.so", "libopus.so"] {
        car.put(&format!("system/lib/{name}"), "");
    }
    car.put("props/ro.build.product", PRODUCT);
    car.put("props/ro.mobis.targetdir", "nx4_kr");
    car.put("proc/sys/kernel/random/boot_id", "10000000-0000-4000-8000-000000000001\n");
    car.put("proc/sys/kernel/random/uuid", "30000000-0000-4000-8000-000000000003\n");
    car
}

#[test]
fn only_a_finished_update_empties_the_records() {
    let car = car("update");
    // 설정과 NEMESIS가 보관하는 설치 ZIP은 어느 경우에도 남아야 한다.
    let zip = "data/nemesis/queue-zips/00000001.zip";
    let preset = format!("{CONTROL}/cc.preset.1");
    car.put(zip, "zip");
    car.put(&preset, "preset");
    let (all, none) = ([true; 3], [false; 3]);
    // 저장하는 로그에 남는 마지막 결과. 시각은 뺀다.
    let result = || fs::read_to_string(car.at(CONTROL).join("update.erase")).ok()
        .map(|s| s.strip_prefix("v=1 at=").unwrap().split_once(' ').unwrap().1.to_owned());
    let result_is = |rc: u8| assert_eq!(result(), Some(format!("by=0 rc={rc}\n")));
    let kept = |want: [bool; 3], why: &str| {
        assert_eq!(car.left(), want, "{why}");
        assert!(car.at(zip).exists() && car.at(&preset).exists() && car.at(CONTROL).join("settings.conf").exists(), "{why}");
    };

    car.step(APP, "records", 0);
    car.step(STAGE, "pre", 0);
    car.post("1.0.4-r0", 0);
    kept(all, "first install");
    assert_eq!(result(), None);

    for version in ["1.0.4-r1", "1.0.4-r1"] {
        car.step(APP, "records", 0);
        car.step(STAGE, "pre", 0);
        kept(all, "not installed yet");
        car.post(version, 0);
        kept(none, "an update or the same version again");
        result_is(0);
    }
    let last = fs::read_to_string(car.at(CONTROL).join("hooks.last")).unwrap();

    car.step(APP, "records", 0);
    car.step(STAGE, "pre", 0);
    // NEMESIS 1.17.4: 새 버전의 패치가 실패하면 보관한 이전 버전의 pre와 post를 실행한다.
    car.step(KEPT, "pre", 0);
    car.post("1.0.4-r1", 0);
    kept(all, "the old version came back");
    // 성공한 설치와 같은 줄이라 저장한 로그의 hooks.last로는 되돌린 설치를 알아보지 못한다.
    assert_eq!(fs::read_to_string(car.at(CONTROL).join("hooks.last")).unwrap(), last);

    car.step(STAGE, "pre", 0);
    car.post("../x", 1);
    kept(all, "the last step failed");

    car.step(STAGE, "pre", 0);
    car.step(APP, "saving", 0);
    car.post("1.0.4-r2", 0);
    kept(all, "a save to USB is running");
    result_is(1);
    // 저장 작업이 잠금을 넘겨받기 전이나 돌려준 다음이다.
    fs::remove_dir_all(car.at(LOG).join("run/lock")).unwrap();
    car.step(STAGE, "pre", 0);
    car.post("1.0.4-r2", 0);
    kept(all, "the save is still running");
    result_is(2);
    fs::remove_file(car.at(LOG).join("run/job.pid")).unwrap();

    // 비우지 못해도 설치는 성공이고, 어디까지 갔는지 남는다.
    for (blocked, rc) in [("run/paused", 3), ("marks.txt", 4)] {
        fs::create_dir(car.at(LOG).join(blocked)).unwrap();
        car.step(STAGE, "pre", 0);
        car.post("1.0.4-r2", 0);
        result_is(rc);
        fs::remove_dir(car.at(LOG).join(blocked)).unwrap();
    }
    let mut recorder = Command::new("sleep").arg("60").spawn().unwrap();
    car.step(APP, &recorder.id().to_string(), 0);
    car.step(STAGE, "pre", 0);
    car.post("1.0.4-r3", 0);
    let _ = recorder.kill();
    let stopped = recorder.wait().unwrap();
    kept(none, "the next update stops a recorder that is still running");
    result_is(0);
    assert_eq!(std::os::unix::process::ExitStatusExt::signal(&stopped), Some(15));

    // 사용자가 켠 수동 기록은 새 버전에서 이어진다. 끈 뒤의 업데이트는 다시 켜지 않는다.
    let session = car.at(LOG).join("session");
    let switch = || fs::read_to_string(car.at("props/persist.danpung.log")).unwrap();
    assert_eq!(fs::read_to_string(&session).ok().as_deref(), Some("by hand\n"), "a manual recording goes on");
    assert_eq!(switch(), "1");
    fs::remove_file(&session).unwrap();
    for (setting, on) in [("off", "0"), ("on", "1")] {
        let conf = car.at(CONTROL).join("settings.conf");
        let text = fs::read_to_string(&conf).unwrap();
        let rows = text.lines().map(|row| if row.starts_with("log=") { format!("log={setting}\n") } else { format!("{row}\n") });
        fs::write(&conf, rows.collect::<String>()).unwrap();
        car.step(APP, "records", 0);
        car.step(STAGE, "pre", 0);
        car.post("1.0.4-r4", 0);
        kept(none, "an update without a manual recording");
        assert!(!session.exists() && !car.at(LOG).join("run/paused").exists());
        assert_eq!(switch(), on);
        assert_eq!(fs::read_to_string(car.at("props/persist.danpung.lane.log")).unwrap(), on);
    }
}

/// NEMESIS 1.17.2~1.17.4의 순서. 서비스를 모두 멈추고, 이전 버전의 preun, 새 버전의 pre와 post, 서비스 시작이 이어진다.
#[test]
fn the_old_climate_server_runs_until_the_restart() {
    let car = car("climate");
    // 실행 중인 서비스는 그대로 두고, 멈춘 서비스는 설치된 파일로 시작한다. 감독자는 시작할 때만 퓨즈를 읽는다.
    car.script(NEMESIS, "case \"$1\" in version) echo 1.17.4; exit;; livepatch) echo \"wrapper=1 safe=$(cat \"$DANPUNG_ROOT/safe\")\"; exit;; esac
svc=\"$DANPUNG_ROOT/running\"
case \"$*\" in
'service start danpung/dp-climate') [ -f \"$svc\" ] || case \"$(cat \"$DANPUNG_ROOT/data/nemesis/danpung-control/dcrash.climate\")\" in
'10000000-0000-4000-8000-000000000001 2') echo 'parked ' > \"$svc\";;
*) cp \"$DANPUNG_ROOT/data/nemesis/apps/danpung/BUILD\" \"$svc\";;
esac;;
'service stop danpung/dp-climate') rm -f \"$svc\";;
'service stop '*) ;;
*) exit 1;;
esac");
    car.put("safe", "0");
    car.put("props/sys.boot_completed", "1");
    let service = |what: &str| {
        let ok = Command::new(car.at(NEMESIS)).args(["service", what, "danpung/dp-climate"]).env("DANPUNG_ROOT", &car.0).status();
        assert!(ok.unwrap().success());
    };
    let running = || fs::read_to_string(car.at("running")).ok().map(|s| s.split(' ').next().unwrap().to_owned());
    let fuse = format!("{CONTROL}/dcrash.climate");
    let used = "10000000-0000-4000-8000-000000000001 2\n";
    let steps = |from: &str, to: &str, crashed: bool| {
        let build = |v: &str| format!("danpung-{v} target=GEN5W variant=native tier=official-release wave={v}\n");
        car.put(&format!("{APP}/BUILD"), build(from));
        service("start");
        service("stop");
        car.step(APP, "preun", 0);
        let between = running();
        if crashed {
            car.put(&fuse, used);
            car.put("running", "parked ");
        }
        car.step(STAGE, "pre", 0);
        car.post(to, 0);
        service("start");
        (between, running())
    };
    let update = |from: &str, to: &str| steps(from, to, false);
    let is = |v: &str| Some(format!("danpung-{v}"));
    let dex = |jar: &str| format!("data/dalvik-cache/data@nemesis@apps@danpung@dp-manager@{jar}.jar@classes.dex");
    let (guidance, climate) = (dex("DTbtBinder"), dex("DClimateBinder"));
    car.put(&guidance, "old");
    car.put(&climate, "old");

    car.put("job", "");
    assert_eq!(update("1.0.4-r2", "1.0.4-r3"), (is("1.0.4-r2"), is("1.0.4-r2")), "the apps are still 1.0.4-r2");
    // 이전 안내 도우미가 쓰는 캐시를 새 도우미가 그 자리에서 다시 쓰지 않는다.
    assert!(!car.at(&guidance).exists() && car.at(&climate).exists());
    // 다시 시작하지 않고 한 번 더 업데이트한다. 앞의 설치가 파일을 이미 바꿨다.
    assert_eq!(update("1.0.4-r3", "1.0.4-r2"), (is("1.0.4-r3"), is("1.0.4-r3")), "an older version is no exception");
    service("stop");

    // 앱을 바로 바꾸는 설치에서는 새 서버만 앱과 같은 버전이다.
    fs::remove_file(car.at("job")).unwrap();
    assert_eq!(update("1.0.4-r2", "1.0.4-r3"), (None, is("1.0.4-r3")), "outside a NEMESIS job the apps change at once");
    service("stop");
    car.put("job", "");
    car.put("props/sys.boot_completed", "");
    assert_eq!(update("1.0.4-r2", "1.0.4-r3"), (None, is("1.0.4-r3")), "before Android is up the apps change at once");
    service("stop");
    car.put("props/sys.boot_completed", "1");
    for off in ["D.off", "D.off.safemode", "DCore.off", "DClimate.off"] {
        car.put("safe", if off == "D.off.safemode" { "1" } else { "0" });
        car.put(&format!("{CONTROL}/{off}"), "");
        assert_eq!(update("1.0.4-r2", "1.0.4-r3").0, None, "{off}");
        service("stop");
        fs::remove_file(car.at(CONTROL).join(off)).unwrap();
    }
    car.put("safe", "0");
    // 두 번 충돌해 퓨즈를 다 쓴 감독자는 서버 없이 기다리기만 한다. post가 퓨즈를 지우면 새 버전으로 다시 시작한다.
    car.put(&fuse, used);
    assert_eq!(update("1.0.4-r3", "1.0.4-r4"), (Some("parked".into()), is("1.0.4-r4")), "the fuse was used before the update");
    assert!(!car.at(&fuse).exists());
    service("stop");
    assert_eq!(steps("1.0.4-r4", "1.0.4-r5", true), (is("1.0.4-r4"), is("1.0.4-r5")), "the fuse was used during the update");
    service("stop");
    // 한 번 충돌했거나 지난 부팅의 퓨즈면 서버가 실행 중이므로 그대로 둔다.
    for (record, from, to) in [(used.replace(" 2", " 1"), "1.0.4-r5", "1.0.4-r6"), (used.replace("10000000", "20000000"), "1.0.4-r6", "1.0.4-r7")] {
        car.put(&fuse, &record);
        assert_eq!(update(from, to), (is(from), is(from)), "{record}");
        service("stop");
    }
    // 제거는 공조 서버를 남기지 않는다.
    service("start");
    car.step(APP, "preun", 1);
    assert_eq!(running(), None, "a removal stops the server");
}
