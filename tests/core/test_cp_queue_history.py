"""CP27/F02의 차단·중간 화면 종료·새로운 경로 전달을 하나의 가상 시간축에 연결한다."""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import select
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host
from tests.core.candidate_artifacts import profile_jobs


from tests.core.test_route_silence import compile_fixture
from tests.core.test_cp_lifecycle_history import screen_service
from tools.build import jdk, lane_host_main

HERE=Path(__file__).resolve().parent


class CpQueueHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from tests.core import carplay_guest_fixture as guests
        archive=os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain=os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        if not archive or not chain:
            raise unittest.SkipTest("INCOMPLETE 실제 후보 ZIP 및 복원 체인 필요")
        tmp=tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.work=Path(tmp.name)
        cls.classes=compile_fixture(cls.work,[HERE/"CpScreenRecovery.java",HERE/"CpQueuePeer.java"],screen_service)
        archive=Path(archive).resolve()
        chain=Path(chain).resolve()
        audio_name="libCarPlayAudio.so"
        native_path=guests.restored_native_path(chain,archive,audio_name)
        cls.audio=guests.pinned_native_bytes(native_path,audio_name,
                                             guests.native_output_pins(chain,archive))
        _,work,qemu,_=guests.stage(archive,guests.digest(archive.read_bytes()),chain)
        cls.guest_work,cls.qemu=work,qemu
        if path:=os.getenv("DANPUNG_UNICORN_PATH"):
            sys.path.insert(0,path)
        from tests.core import cp_audio_transition_arm
        cls.pcm=cp_audio_transition_arm
        cls.exe=cls.work/"frame"
        compile_host(HERE/"cp_queue_frame.c",cls.exe,screen=True)
        cls.appearance=cls.work/"appearance"
        compile_host(HERE.parent/"climate/cp_appearance_native.c",cls.appearance)

    def run_cases(self, cases):
        from tests.core.carplay_guest_fixture import frame_pages
        # frame_pages owns a temporary directory and run_mode creates a fresh
        # network/PID namespace for each ARM process. Replay on the main thread
        # in input order so each exception belongs to its original subtest.
        # Each ARM socket replay has a real 40 s deadline. Bound nested QEMU
        # concurrency when both archives and the other modules run together.
        jobs = min(2, len(cases), profile_jobs())
        if jobs == 1:
            for args in cases:
                with self.subTest(args=args), tempfile.TemporaryDirectory(dir=self.work) as work:
                    frames = frame_pages(self.guest_work, self.qemu, *args[:3])
                    self.run_case(Path(work), frames, *args)
            return
        with ThreadPoolExecutor(max_workers=jobs) as pool:
            futures = [pool.submit(frame_pages, self.guest_work, self.qemu, *args[:3]) for args in cases]
            for args, future in zip(cases, futures):
                with self.subTest(args=args), tempfile.TemporaryDirectory(dir=self.work) as work:
                    self.run_case(Path(work), future.result(), *args)

    def run_case(self,work,frames,delay,shared,fail,stalls,silence=False):
        pages,commands,dispatch=frames
        # ARM 합성 소유자의 미지원 결과와 양성 응답 경로를 각각 검사한다.
        # 공용 큐의 단일 작업은 풀릴 때 선택된 최신 모드만 제출한다.
        subprocess.run([self.appearance,"v2-setting"],cwd=work,check=True,timeout=20)
        desired=0 if shared else 1
        expected=[(target,desired,1,-6735) for target in (0,2,3)]
        self.assertEqual(dispatch,expected)
        page=work/"dps1"
        page.write_bytes(pages["start"])
        # Run the actual DiPO ownership veto on the final clear as well.
        # The two processes still exchange the same unmodified DPS1 pages.
        main = lane_host_main("com.ev6.cpwl.CpQueuePeer", str(page), aa=False)
        peer=subprocess.Popen([jdk("java"),"-Xcheck:jni","-cp",self.classes,*main],
                              stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,cwd=work)
        def answer():
            self.assertTrue(select.select([peer.stdout],[],[],10)[0],"JVM 응답 기한 초과")
            line=peer.stdout.readline().strip()
            self.assertTrue(line,"JVM 응답 누락")
            return line
        def step(at,op,image=None):
            if image:
                page.write_bytes(pages[image])
            peer.stdin.write(f"{at} {op}\n")
            peer.stdin.flush()
            line=answer()
            if op=="end":
                self.assertEqual(line,"end")
                return
            time,*values=map(int,line.split())
            self.assertEqual(time,at)
            return tuple(values)
        def frame(stalled,sequence):
            row=subprocess.check_output([self.exe,"stalled" if stalled else "ok",str(sequence)],
                                        text=True,timeout=10,cwd=work)
            self.assertEqual(tuple(map(int,row.split())),(-6722,20272,1500) if stalled else (0,197769,1))
        try:
            self.assertTrue(answer().endswith("476 0 0"))
            self.assertEqual(commands["hid"]["type"],"hidSendReport")
            self.assertEqual(commands["hid"]["hidReport"],bytes((1,2,3,4)))
            frame(False,1)
            self.assertEqual(step(0,"frame","frame1"),(1,3,0,0,476,0,0))
            blocks=self.pcm.seq(self.audio,48000,fail_nav=silence)
            self.assertEqual([r["blocks"] for r in blocks],[4,4,4,4])
            if not shared:
                self.assertEqual(step(0,"route")[4],431)
            for at in range(0,delay,250):
                step(at,"tick")
            now=delay
            if not silence:
                self.assertEqual(step(now,"route")[4],431)
            for n in range(1,stalls+1):
                frame(True,n)
                self.assertEqual(step(now,"stop",f"stop{n}")[:4],(n,15,n-1,n-1))
                self.assertEqual(step(now+349,"tick")[2:4],(n-1,n-1))
                self.assertEqual(step(now+350,"tick")[2:4],(n,n-1))
                self.assertEqual(step(now+350,"retire",f"retire{n}")[:4],(n,31,n,n-1))
                self.assertEqual(step(now+450,"tick")[2:4],(n,n))
                self.assertEqual(commands["ui"+str(n)]["type"],"requestUI")
                frame(False,n+1)
                self.assertEqual(step(now+451,"frame",f"frame{n+1}")[:4],(n+1,3,n,n))
                now+=451
            if silence:
                self.assertEqual(step(50000,"tick")[4:],(476,1,0))
                self.assertEqual(step(50020,"tick")[4:],(453,1,0))
                now=50020
            else:
                self.assertEqual(step(now,"tick")[4:],(431,0,0))
            step(now,"end")
            self.assertEqual(peer.wait(timeout=10),0)
        finally:
            if peer.poll() is None:
                peer.terminate()
                peer.wait(timeout=10)
            peer.stdin.close()
            peer.stdout.close()

    def test_f02_delayed_control_queue_and_independent_video_stall(self):
        self.run_cases(((0,False,False,0),(20000,False,False,0),(40000,False,True,0),
                        (20000,True,False,1),(40000,True,True,1),(0,False,False,1)))

    def test_cp27_combined_audio_route_and_video_stall(self):
        self.run_cases(((40000,True,True,2,True),(0,False,False,0)))

    def test_cp27_queued_old_generation(self):
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            self.skipTest("INCOMPLETE 후보 설치 ZIP 필요")
        from tests.core.carplay_guest_fixture import run_guest
        run_guest(archive, "arm-queue-stale")

    def test_cp27_unaccepted_job_and_whole_teardown(self):
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            self.skipTest("INCOMPLETE 후보 설치 ZIP 필요")
        from tests.core.carplay_guest_fixture import run_guest
        run_guest(archive, "arm-queue-expiry")


class AppearanceQueueHistory(unittest.TestCase):
    def replay(self, scenario):
        with tempfile.TemporaryDirectory() as name:
            work=Path(name)
            binary=work/"appearance"
            compile_host(HERE.parent/"climate/cp_appearance_native.c", binary)
            subprocess.run([binary,scenario],cwd=work,check=True,timeout=20)
        if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
            from tests.core.carplay_guest_fixture import run_guest
            run_guest(archive,"screen-replay")

    def test_f08_http_status_and_unrelated_callback(self):
        self.replay("http-status")
        if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
            from tests.core.carplay_guest_fixture import run_guest
            run_guest(archive, "arm-f08-numeric")

    def test_f08_runtime_targets_and_setting_transitions(self):
        self.replay("v2-setting")
