"""V039 네이티브 오디오 작업자와 합성 PCM 장치의 음악·안내·통화 왕복."""
import hashlib
import json
import struct
import sys
from pathlib import Path

from unicorn import Uc, UC_ARCH_ARM, UC_MODE_THUMB, UC_HOOK_CODE
from unicorn.arm_const import (UC_ARM_REG_C1_C0_2, UC_ARM_REG_FPEXC, UC_ARM_REG_R0,
                               UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3, UC_ARM_REG_PC,
                               UC_ARM_REG_SP, UC_ARM_REG_LR)

A, RAM = 0x10000, 0x90000
SRC, END = RAM+512, RAM+1024
H=RAM+0x20000;key=0x7e28
sha=lambda b:hashlib.sha256(b).hexdigest()
def seq(raw,rate,fail_nav=False):
    u=Uc(UC_ARCH_ARM,UC_MODE_THUMB);u.mem_map(0,0x1000);u.mem_map(A,0x20000);u.mem_map(RAM,0x30000)
    ph=struct.unpack_from('<I',raw,28)[0]
    for i in range(struct.unpack_from('<H',raw,44)[0]):
        t,o,v,_,n=struct.unpack_from('<5I',raw,ph+32*i)
        if t==1:u.mem_write(A+v,raw[o:o+n])
    w=lambda p,n:u.mem_write(p,struct.pack('<I',n&0xffffffff))
    read=lambda p,n:bytes(u.mem_read(p,n))
    r=u.reg_read
    def ret(n):u.reg_write(UC_ARM_REG_R0,n&0xffffffff);u.reg_write(UC_ARM_REG_PC,r(UC_ARM_REG_LR))
    def string(p):return read(p+8,64).split(b'\0',1)[0]
    for off in (0xa048,0xa088,0xa0c8):w(A+off,999)
    u.reg_write(UC_ARM_REG_C1_C0_2,0xf00000);u.reg_write(UC_ARM_REG_FPEXC,0x40000000)
    u.mem_map(0x100000,0x400000);serial=0;heap=0x100000;allocs={};active=[];opens=[];writes=[];expected=[];rows=[]
    failed=[]
    def hook(cpu,pc,size,_):
        nonlocal serial,heap
        a,b,c,d=(r(n) for n in [UC_ARM_REG_R0,UC_ARM_REG_R1,UC_ARM_REG_R2,UC_ARM_REG_R3])
        if pc==SRC:
            addr,n=struct.unpack('<II',read(r(UC_ARM_REG_SP),8));count=n//2
            assert count>0 and n<=32768
            source=[track*4096+(len(expected)+1)*64+i%61 for i in range(count)]
            u.mem_write(addr,struct.pack('<%dh'%count,*source))
            result=source if channels==2 else [x for x in source for j in (0,1)]
            expected.append(struct.pack('<%dh'%len(result),*result));ret(0);return
        k=pc-A
        if k in (0x25a8,0x25cc,0x27c4,0x27f4,0x2800,0x280c,0x2818,0x2830,0x283c,0x5778,0x4d9c,0x2878):ret(0)
        elif k==0x26ec:ret(int(string(a)==string(b)))
        elif k==0x271c:u.mem_write(a,bytes([b])*c);ret(a)
        elif k==0x2848:
            ptr=heap;allocs[ptr]=a;heap+=((a+15)//16)*16;assert heap<0x500000,(track,a,heap,opens);ret(ptr)
        elif k==0x28a8:del allocs[a];ret(0)
        elif k==0x2740:
            serial+=1;u.reg_write(UC_ARM_REG_R1,0);ret(serial*1000000)
        elif k==0x2824:ret(0)
        elif k==0x2854:
            assert not active and a==0 and c==4
            config=struct.unpack('<9I',read(d,36));opens.append((b,config));active.append(H+track*64)
            ret(active[0])
        elif k==0x2860:assert active==[a];ret(1)
        elif k==0x286c:assert active==[a];active.clear();ret(0)
        elif k==0x2884:
            assert active==[a];cfg=opens[-1][1];ret(cfg[2]*cfg[3])
        elif k==0x2890:ret(16)
        elif k==0x289c:
            assert active==[a] and len(writes)<len(expected)
            out=read(b,c);assert out==expected[len(writes)],(track,c,len(expected[-1]))
            if fail_nav and label=="nav" and len(writes)==1 and not failed:
                failed.append(out);ret(-32);return
            if fail_nav and label=="nav" and len(writes)==1:assert failed==[out]
            writes.append(out)
            if len(writes)==4:u.mem_write(obj+136,b'\1')
            ret(0)
        else:raise AssertionError(('unhandled import',hex(k)))
    for lo,hi in [(SRC,SRC),(A+0x2580,A+0x28e0),(A+0x5778,A+0x5778),(A+0x4d9c,A+0x4d9c)]:u.hook_add(UC_HOOK_CODE,hook,begin=lo,end=hi)
    def call(addr,*args):
        for reg,v in zip([UC_ARM_REG_R0,UC_ARM_REG_R1,UC_ARM_REG_R2,UC_ARM_REG_R3],args):u.reg_write(reg,v)
        u.reg_write(UC_ARM_REG_SP,RAM+0x2e000);u.reg_write(UC_ARM_REG_LR,END|1)
        u.emu_start(A+addr+1,END,count=1500000)
        assert r(UC_ARM_REG_PC)==END
        return r(UC_ARM_REG_R0)
    for track,(label,id,typ,hz,channels) in enumerate([('music',100,'media',rate,2),('nav',101,'',48000,1),('call',100,'telephony',16000,1),('music_again',100,'media',rate,2)],1):
        obj=RAM+0x3000+track*2048
        if typ:
            val=raw.index(typ.encode()+b'\0',key)-8
            assert string(A+val)==typ.encode()
            assert call(0x5058,obj,A+key,A+val)==0
        subtype=struct.unpack('<I',read(obj+80,4))[0]
        assert subtype=={'media':2,'telephony':3,'':0}[typ],(label,subtype)
        for off,v in [(8,1),(24,SRC|1),(36,hz),(56,channels*2),(60,channels),(64,16),(76,id)]:w(obj+off,v)
        writes.clear();expected.clear();assert not active and not allocs
        assert call(0x54fc,obj)==0 and call(0x5800,obj)==0
        assert not active and not allocs and len(writes)==len(expected)==4
        dev,cfg=opens[-1]
        rows.append(dict(track=label,stream=id,subtype=subtype,input_rate=hz,device=dev,config=cfg,blocks=len(writes),bytes=[len(x) for x in writes],marker=sha(b''.join(writes))))
    assert rows[0]['config']==rows[3]['config'] and rows[0]['bytes']==rows[3]['bytes'] and rows[0]['marker']!=rows[3]['marker']
    if fail_nav:assert len(failed)==1
    return rows

def compare(base,candidate):
    # V039 offsets and mocked PCM imports belong only to this released input.
    if sha(base)!="b527b2e4c5cd90b30d0d47ec345b4295f8c86e878bc6fc599f7bcca7c46aad7e":
        raise ValueError("V039 배포본 오디오 지문 불일치")
    result={}
    for rate in [44100,48000]:
        before=seq(base,rate);after=seq(candidate,rate)
        for i in (0,2,3):
            assert before[i]==after[i]
        assert before[1]["marker"]==after[1]["marker"]
        assert before[1]["config"][3]==2 and after[1]["config"][3]==4
        result[str(rate)]=dict(r0=before,candidate=after)
    return result


if __name__=="__main__":
    print(json.dumps(compare(*(Path(s).read_bytes() for s in sys.argv[1:3])),separators=(",",":")))
