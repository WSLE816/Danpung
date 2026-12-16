"""후보 Bluetooth DEX에서 리스너 생성·accept·종료를 재생한다. 실제 RFCOMM은 대역이다."""
import hashlib
import io
import json
import os
from pathlib import Path
import struct
import sys
import unittest
import zipfile

from tests.core.candidate_artifacts import restore_delta, verified_image
from tools.package_format import read_fast_delta
from tests.core.test_cp_lifecycle_history import v039_delta

ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/"toolchain/chain"))
import dalvik_verify as dv

BT="Lcom/broadcom/bt/service/btcmservice/"
J,U=BT+"J;",BT+"u;"
TH="Ljava/lang/Thread;"


class Ref:
    def __init__(self,kind,**fields):
        self.kind=kind
        self.fields=fields


def sign(x,bits):
    return x-(1<<bits) if x&(1<<(bits-1)) else x


class IoFailure(Exception):
    pass


class Listener:
    """제품에서 실제로 만나는 Dalvik 명령만 처리한다. 알 수 없는 호출·연산은 실패다."""
    def __init__(self,dex,adapter=12,switching=False,state="TERMINATED"):
        self.d=dex;self.adapter=Ref("adapter",state=adapter)
        self.v040=getattr(dex,"neev_v040",False)
        self.owner=Ref(J,mAdapter=self.adapter,an=Ref("bcm",switching=switching),lc=Ref(U,state=state) if state else 0)
        self.jobs=[];self.events=[];self.fail_bind=False
        self.phone=Ref("selected-phone")
    def invoke(self,ref,args):
        owner,name,proto=ref
        if owner==U and name in ("<init>","run"):self.exec(U,name,proto,args);return 0
        if owner==TH:
            if name=="<init>":args[0].fields["state"]="NEW";return 0
            if name=="getState":return args[0].fields["state"]
            if name=="start":
                assert args[0].fields["state"]=="NEW"
                self.jobs.append(args[0]);self.events.append("start");args[0].fields["state"]="RUNNABLE";return 0
        if owner=="Ljava/lang/StringBuilder;" and name in ("<init>","append","toString"):return args[0]
        if owner=="Landroid/util/Log;" and name in ("d","i","e","w"):return 0
        if owner=="Landroid/bluetooth/BluetoothAdapter;":
            if name=="getState":return args[0].fields["state"]
            if name=="listenUsingRfcommWithServiceRecord":
                self.events.append("bind")
                if self.fail_bind:raise IoFailure()
                return Ref("listener")
        if ref==(BT+"HfDeviceBTCMService;","dY" if self.v040 else "dX","()Z"):
            return args[0].fields["switching"]
        if owner==J:
            if name=="b" and proto.endswith("BluetoothAdapter;"):return args[0].fields["mAdapter"]
            uuid_names=("eS","eT") if self.v040 else ("eR","eS")
            if name in uuid_names and proto=="()Ljava/util/UUID;":return Ref("service-uuid")
            if name=="aK":self.events.append("end");return 0
            if name=="b" and "BluetoothSocket;" in proto:
                assert args[1].kind=="socket" and args[2] is self.phone
                self.events.append("attach");return 0
        if owner=="Landroid/bluetooth/BluetoothServerSocket;":
            if name=="close":self.events.append("close");return 0
            if name=="accept":
                assert args[0].kind=="listener";self.events.append("accept");return Ref("socket",peer=self.phone)
        if owner=="Landroid/bluetooth/BluetoothSocket;" and name=="getRemoteDevice":return args[0].fields["peer"]
        raise AssertionError(ref)
    def on_io_exception(self,pc,off,count,tries):
        base=off+16+((count+1)&~1)*2
        for i in range(tries):
            at,length,handler=struct.unpack_from("<IHH",self.d.data,base+8*i)
            if at<=pc<at+length:
                pos=base+8*tries+handler
                # A typed IOException handler or Throwable umbrella is required.
                size,pos=dv._read_uleb128(self.d.data,pos)
                assert size in range(1,16)
                for _ in range(size):
                    typ,pos=dv._read_uleb128(self.d.data,pos);target,pos=dv._read_uleb128(self.d.data,pos)
                    if self.d.types[typ] in ("Ljava/io/IOException;","Ljava/lang/Throwable;"):return target
        raise AssertionError("OEM listener did not catch device-open failure")
    def exec(self,kind,name,proto,args,entry=0,init=None,bounds=None):
        off=self.d.classes[kind].methods[name,proto].code_off
        nreg,narg,_,tries=struct.unpack_from("<4H",self.d.data,off)
        count=struct.unpack_from("<I",self.d.data,off+12)[0]
        unit=struct.unpack_from("<%dH"%count,self.d.data,off+16)
        regs=[0]*nreg;assert narg==len(args);regs[-narg:]=args
        if init:
            for k,val in init.items():regs[k]=val
        pc=entry;result=0;locks=0
        for _ in range(600):
            if bounds is not None and not bounds[0]<=pc<bounds[1]:
                assert locks==0
                return pc
            ins=unit[pc];op=ins&255;ab=ins>>8;a=ab&15;b=ab>>4
            size=dv._INSN_WIDTH[op]
            if op==0x0e:assert locks==0;return
            elif op==0x0f:assert locks==0;return regs[ab]
            elif op==0x01:regs[a]=regs[b]
            elif op in (0xa,0xc,0xd):regs[ab]=result
            elif op==0x12:regs[a]=sign(b,4)
            elif op==0x13:regs[ab]=sign(unit[pc+1],16)
            elif op==0x1a:regs[ab]=self.d.strings[unit[pc+1]]
            elif op in (0x1d,0x1e):locks+=1 if op==0x1d else -1;assert locks>=0
            elif op==0x1f:pass
            elif op==0x21:regs[a]=len(regs[b])
            elif op==0x22:regs[ab]=Ref(self.d.types[unit[pc+1]])
            elif op==0x27:raise AssertionError(("throw",regs[ab]))
            elif op==0x28:pc+=sign(ab,8);continue
            elif op==0x29:pc+=sign(unit[pc+1],16);continue
            elif op in (0x32,0x33,0x34,0x35,0x36,0x37,0x38,0x39):
                if op==0x32:branch=regs[a]==regs[b]
                elif op==0x33:branch=regs[a]!=regs[b]
                elif op==0x34:branch=regs[a]<regs[b]
                elif op==0x35:branch=regs[a]>=regs[b]
                elif op==0x36:branch=regs[a]>regs[b]
                elif op==0x37:branch=regs[a]<=regs[b]
                else:branch=(regs[ab]==0)==(op==0x38)
                if branch:pc+=sign(unit[pc+1],16);continue
            elif op==0x48:
                bb=unit[pc+1]&255;cc=unit[pc+1]>>8
                regs[ab]=sign(regs[bb][regs[cc]],8)
            elif op==0xd8:
                bb=unit[pc+1]&255;cc=sign(unit[pc+1]>>8,8)
                regs[ab]=regs[bb]+cc
            elif op in (0x52,0x54,0x59,0x5b):
                owner,key,_=self.d.field_ids[unit[pc+1]]
                assert regs[b].kind==owner
                if op in (0x52,0x54):regs[a]=regs[b].fields.get(key,0)
                else:regs[b].fields[key]=regs[a]
            elif op==0x62:
                owner,key,_=self.d.field_ids[unit[pc+1]]
                assert (owner,key)==("Ljava/lang/Thread$State;","TERMINATED");regs[ab]=key
            elif op in (0x6e,0x70,0x71):
                packed=unit[pc+2];ids=[(packed>>(4*i))&15 for i in range(4)]+[a]
                try:result=self.invoke(self.d.method_ids[unit[pc+1]],[regs[k] for k in ids[:b]])
                except IoFailure:
                    result=Ref("IOException");pc=self.on_io_exception(pc,off,count,tries);continue
            else:raise AssertionError((name,pc,hex(op)))
            pc+=size
        raise AssertionError("unbounded listener method")
    def reopen(self):
        self.exec(J,"eR" if self.v040 else "eQ","()V",[self.owner])
        while self.jobs:
            job=self.jobs.pop()
            self.exec(U,"run","()V",[job]);job.fields["state"]="TERMINATED"


class BtListenerHistory(unittest.TestCase):
    def image(self):
        path=os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        if not path:self.skipTest("INCOMPLETE 이번 후보 체인의 DANPUNG_HISTORY_CHAIN_OUT 필요")
        out=Path(path)
        raw=(out/"bluetooth/Bluetooth.dex").read_bytes()
        receipt=json.loads((out/"bluetooth/bluetooth-receipt.json").read_bytes())
        self.assertTrue(receipt["pass"])
        self.assertEqual(hashlib.sha256(raw).hexdigest(),receipt["dex_sha256"])
        report=json.loads((out/"dalvik-verify-receipt.json").read_bytes())
        self.assertTrue(report["pass"])
        for name in ("Bluetooth","HKMC_DiPO"):
            result=report["apps"][name]
            self.assertTrue(result["pass"]);self.assertEqual(result["violations"],[])
            self.assertEqual(result["danpung_or_patched_unresolved"],0)
        return verified_image(raw)

    def images(self):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        if chain and archive and Path(archive).is_file():
            from .cp_packaged_history import fmt, profile_dex, profile_labels
            from .test_cp_lifecycle_history import _chain_matches_archive
            with zipfile.ZipFile(archive) as outer:
                build = json.loads(outer.read("BUILD_RECEIPT.json"))
            if build.get("wave") == fmt.WAVE:
                out = Path(chain)
                self.assertTrue(_chain_matches_archive(out, archive), "후보 ZIP과 체인 지문 불일치")
                stages = json.loads((out / "chain-receipt.json").read_bytes())["stages"]
                for label in profile_labels(build):
                    image = verified_image(profile_dex(out, stages, build, label, "Bluetooth"))
                    image.neev_v040 = label.endswith("040")
                    yield image
                return
        yield self.image()
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        stages = json.loads((out / "chain-receipt.json").read_bytes())["stages"]
        if "neev040-port" in stages:
            report = stages["neev040-port"]
            raw = (out / "neev040-port/dex/Bluetooth.dex").read_bytes()
            self.assertEqual(hashlib.sha256(raw).hexdigest(), report["dex_sha256"]["Bluetooth"])
            self.assertTrue(report["dalvik_verify"]["Bluetooth"]["pass"])
            image = verified_image(raw)
            image.neev_v040 = True
            yield image

    def test_cp04_dalvik_listener_restart_new_phone(self):
        for dex in self.images():
            self.check_listener(dex)

    def check_listener(self, dex):
        for adapter,switching in [(10,False),(12,True),(12,False)]:
            for state in [None,"NEW","RUNNABLE","TERMINATED"]:
                with self.subTest(state=state,adapter=adapter,switching=switching):
                    m=Listener(dex,adapter,switching,state);old=m.owner.fields["lc"];m.reopen()
                    if adapter==12 and not switching and state in (None,"TERMINATED"):
                        self.assertIsNot(m.owner.fields["lc"],old)
                        self.assertEqual([a for a in m.events if a in ("bind","start","accept","attach")],
                                         ["bind","start","accept","attach"])
                    else:self.assertIs(m.owner.fields["lc"],old);self.assertFalse(m.events)
        m=Listener(dex);m.fail_bind=True;m.reopen()
        self.assertNotIn("attach",m.events);self.assertIn("end",m.events)
        m.fail_bind=False;m.reopen()
        self.assertEqual(m.events.count("bind"),2);self.assertEqual(m.events.count("attach"),1)

    def test_cp04_android_acl_before_iphone_attach(self):
        from .test_cp_attach_history import OwnerAttachHistory
        for dex in self.images():
            self.check_acl(dex)
        OwnerAttachHistory.setUpClass()
        try:OwnerAttachHistory("test_cp02_registration_accept_reject_cancel_expire").replay("cross-acl")
        finally:OwnerAttachHistory.doClassCleanups()

    def check_acl(self, dex):
        cls=BT+"h;";proto="(Landroid/content/Context;Landroid/content/Intent;)V"
        m=dex.classes[cls].methods["onReceive",proto]
        u=struct.unpack_from("<%dH"%struct.unpack_from("<I",dex.data,m.code_off+12)[0],dex.data,m.code_off+16)
        calls=dv._iter_method_ops(dex,m.code_off)[1]
        labels={"skip auto cp spp open during aa","skip bond cp spp open during aa"}
        query=(BT+"HfDeviceBTCMService;","dN" if getattr(dex,"neev_v040",False) else "dM","()Z")
        starts=[(pc,dex.strings[u[pc+9]]) for pc,_,ref in calls if ref==query and
                u[pc+8]&255==0x1a and dex.strings[u[pc+9]] in labels]
        self.assertEqual({label for _,label in starts},labels)
        self.assertEqual(len(starts),2)
        for dM,label in starts:
            au=next(i for i,_,r in calls if i>dM and r[1]=="au")
            for aa in (False,True):
                caller=Ref(cls,aM=Ref(BT+"HfDeviceBTCMService;"))
                android=Ref("android-phone")
                class Broadcast(Listener):
                    def invoke(self,ref,args):
                        if ref==query:
                            self.events.append("query");return int(aa)
                        if ref==("Landroid/bluetooth/BluetoothDevice;","getAddress","()Ljava/lang/String;"):
                            assert args==[android];return "android-address"
                        if ref==(BT+"HfDeviceBTCMService;","au","(Ljava/lang/String;)Z"):
                            assert args==[caller.fields["aM"],"android-address"]
                            self.events.append("open android");return 1
                        return super().invoke(ref,args)
                vm=Broadcast(dex)
                vm.exec(cls,"onReceive",proto,[caller,0,0],entry=dM-4,init={0:android},bounds=(dM-4,au+3))
                self.assertEqual(vm.events,["query"] if aa else ["query","open android"],label)

    def test_cp04_spp_connected_thread_before_status2_broadcast(self):
        from .test_cp_lifecycle_history import _chain_matches_archive, _delta_method_block, _find_matching_stock_odex

        def verify_bt_dex(dex, label):
            peer_addr="AA:BB:CC:DD:EE:11"
            dev=Ref("Landroid/bluetooth/BluetoothDevice;",addr=peer_addr)
            sock=Ref("Landroid/bluetooth/BluetoothSocket;",peer=dev)
            payload=bytes([0x00,0x06,0x08,0x01,0x10,0x02])

            class SppOrderVm(Listener):
                def __init__(self, image):
                    super().__init__(image)
                    self.owner=Ref(J,lg=Ref("Ljava/util/LinkedHashMap;",backing={}),ld=0,le=0,lf=0,an=Ref("bcm"))
                    self.sync_write_results=[]
                    self.writes=[]
                    self.logs=[]
                def invoke(self, ref, args):
                    owner_cls,mname,proto=ref
                    if owner_cls=="Landroid/bluetooth/BluetoothDevice;" and mname=="getAddress":
                        return args[0].fields["addr"]
                    if owner_cls=="Ljava/util/LinkedHashMap;" and mname=="get":
                        return args[0].fields["backing"].get(args[1],0)
                    if owner_cls=="Ljava/util/HashMap;" and mname=="put":
                        prev=args[0].fields["backing"].get(args[1],0)
                        args[0].fields["backing"][args[1]]=args[2]
                        return prev
                    if owner_cls=="Ljava/util/HashMap;" and mname=="remove":
                        return args[0].fields["backing"].pop(args[1],0)
                    if owner_cls=="Lcom/android/bluetooth/a;" and mname=="i":
                        return 1
                    if owner_cls=="Ljava/lang/String;" and mname=="equals":
                        return int(args[0]==args[1])
                    if owner_cls==BT+"p;" and mname=="bM":
                        return args[0].fields["addr"]
                    if owner_cls==BT+"p;" and mname=="b" and proto=="(Ljava/lang/String;[B)V":
                        self.writes.append((args[1],args[2]))
                        self.events.append("p.b")
                        return 0
                    if owner_cls=="Landroid/util/Log;" and mname=="d":
                        self.logs.append(args[1])
                        return 0
                    if owner_cls==J and mname=="b" and proto=="(Landroid/bluetooth/BluetoothSocket;)V":
                        assert args[1] is sock
                        self.events.append("startConnectedThread")
                        self.owner.fields["ld"]=Ref(BT+"p;",addr=peer_addr,sock=sock)
                        return 0
                    if owner_cls==J and mname=="p" and proto=="(Landroid/bluetooth/BluetoothDevice;I)V":
                        assert args[1] is dev
                        self.events.append(("broadcastSppStatus",args[2]))
                        if args[2]==2:
                            ok=self.exec(J,"d","(Ljava/lang/String;[B)Z",[self.owner,peer_addr,payload])
                            self.sync_write_results.append(ok)
                        return 0
                    return super().invoke(ref,args)

            vm=SppOrderVm(dex)
            ret=vm.exec(J,"a","(Landroid/bluetooth/BluetoothDevice;Landroid/bluetooth/BluetoothSocket;)Z",
                        [vm.owner,dev,sock])
            self.assertEqual(ret,1,f"{label}: J.a(device, socket) must return true")
            self.assertIn("startConnectedThread",vm.events,f"{label}: J.a did not call J.b(socket)")
            self.assertIn(("broadcastSppStatus",2),vm.events,f"{label}: J.a did not call J.p(device, 2)")
            self.assertLess(
                vm.events.index("startConnectedThread"),
                vm.events.index(("broadcastSppStatus",2)),
                f"{label}: J.b(socket)/startConnectedThread must run BEFORE J.p(device, 2) broadcastSppStatus(2); "
                f"events={vm.events} sync_write={vm.sync_write_results} logs={vm.logs}",
            )
            self.assertEqual(
                vm.sync_write_results,[1],
                f"{label}: synchronous J.d(addr, bytes) during status=2 returned false (no connected socket); "
                f"events={vm.events} logs={vm.logs}",
            )
            self.assertEqual(vm.writes,[(peer_addr,payload)],f"{label}: synchronous SPP write payload mismatch")

        archive=os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env=os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified=False

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env),archive):
            chain_dir=Path(chain_env)
            dex_path=next((p for p in (
                chain_dir/"porter-fp/verify-neev/Bluetooth.rebuilt.dex",
                chain_dir/"bluetooth/Bluetooth.dex",
            ) if p.is_file()),None)
            if dex_path is not None:
                verify_bt_dex(verified_image(dex_path.read_bytes()),f"chain:{dex_path.name}")
                verified=True

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                build = json.loads(outer.read("BUILD_RECEIPT.json"))
                inner_bytes=outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names=set(inner.namelist())
                if "bin/lp-dex-porter" in names:
                    from .candidate_artifacts import native_outputs
                    for label, data in native_outputs(archive, inner, "Bluetooth"):
                        verify_bt_dex(verified_image(data), label)
                    verified = True
                elif v039_delta(names, "Bluetooth") in names:
                    delta_text=inner.read(v039_delta(names, "Bluetooth")).decode("utf-8")
                    block=_delta_method_block(
                        delta_text,
                        J,
                        "a(Landroid/bluetooth/BluetoothDevice;Landroid/bluetooth/BluetoothSocket;)Z",
                    )
                    self.assertIsNotNone(
                        block,
                        "Candidate Universal Bluetooth.delta missing patched J.a(BluetoothDevice,BluetoothSocket)Z "
                        "(still calls J.p(device, 2) before J.b(socket))",
                    )
                    idx_b=block.find(f"{J}->b(Landroid/bluetooth/BluetoothSocket;)V")
                    idx_p=block.find(f"{J}->p(Landroid/bluetooth/BluetoothDevice;I)V")
                    self.assertGreaterEqual(idx_b,0,"Bluetooth.delta J.a missing J.b(BluetoothSocket)V")
                    self.assertGreaterEqual(idx_p,0,"Bluetooth.delta J.a missing J.p(BluetoothDevice;I)V")
                    self.assertLess(
                        idx_b,idx_p,
                        "Candidate Universal Bluetooth.delta J.a calls J.p(device, 2) BEFORE J.b(socket)",
                    )
                    verified=True
                else:
                    lpd_names=sorted(n for n in names if n.startswith("patches/Bluetooth.") and n.endswith(".lpd"))
                    self.assertTrue(lpd_names,"Candidate Fast archive lacks Bluetooth LPD")
                    if str(ROOT/"tools") not in sys.path:
                        sys.path.insert(0,str(ROOT/"tools"))

                    from .cp_packaged_history import fmt, profile_labels
                    restored_inputs = []
                    for lpd_name in lpd_names:
                        delta = read_fast_delta(inner, lpd_name)
                        stock = _find_matching_stock_odex("Bluetooth", delta[8:24])
                        if stock is None:
                            continue
                        image = verified_image(restore_delta(stock, delta))
                        verify_bt_dex(image, lpd_name)
                        restored_inputs.append(hashlib.md5(stock).hexdigest())
                    if build.get("wave") == fmt.WAVE and (build.get("test_build") or
                            os.getenv("DANPUNG_CP_REQUIRE_ALL_STOCK") == "1"):
                        expected_inputs = set()
                        for label in profile_labels(build):
                            profile = ROOT / "profiles" / fmt.OFFICIAL_PROFILES[label] / "profile.json"
                            info = json.loads(profile.read_bytes())["stock"]["app/Bluetooth.odex"]
                            expected_inputs.add(info["md5"])
                        self.assertCountEqual(restored_inputs, expected_inputs)
                    elif build.get("test_build"):
                        self.assertEqual(len(restored_inputs), 2, "NEEV Bluetooth 두 입력의 복원 필요")
                    if not restored_inputs:
                        self.skipTest("INCOMPLETE Fast ZIP Bluetooth.lpd 복원용 순정 Bluetooth.odex 필요")
                    verified=True

        if not verified:
            verify_bt_dex(self.image(),"chain:Bluetooth.dex")
