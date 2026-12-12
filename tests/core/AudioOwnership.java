package com.ev6.cpwl;

/** 상대가 MainAudio 인계 전에 받은 Play를 버리는 경우를 실제 오너에 재생한다. */
public final class AudioOwnership {
    static final class Peer extends OwnerRegressionSuite.FakeAutoOps {
        boolean autoPlay,autoEnter,ready;
        int early, dataFrames;
        public String prop(String key) {
            return (key.endsWith("autoplay") ? autoPlay : autoEnter) ? "1":"0";
        }
        public void requestMainAudio(Object svc) { mainAudioCalls++; if(ready)mainAudio=1; }
        public void playExplicit(Object svc) {
            playCalls++;
            if(mainAudio!=1) {early++;return;}
            musicPlaying=true;
        }
        void render() { if(musicPlaying && mainAudio==1)dataFrames+=128; }
    }
    public static void run() {
        for(int mode=0;mode<4;mode++)for(int delay=0;delay<4;delay++) {
            OwnerRegressionSuite.reset(false);
            Peer p=new Peer();Object svc=new Object();
            p.autoPlay=(mode&1)!=0;p.autoEnter=(mode&2)!=0;p.ready=delay==0;
            if(delay==3){p.mainAudio=1;p.musicPlaying=true;}
            DanpungProjectionOwner.AutoCarPlay.useOps(p);
            DanpungProjectionOwner.cpAutoActivated(svc,1);DanpungProjectionOwner.cpAutoScreenEnabled(svc);
            p.clock.advance(600);p.render();
            if(delay==1 && p.mainAudioCalls==1)p.mainAudio=1;
            p.clock.advance(1500);p.render();
            p.clock.advance(5000);
            OwnerRegressionSuite.check(p.early==0 && p.mainAudioCalls<=1,"early Play or duplicate main request");
            OwnerRegressionSuite.check(p.playCalls==(p.autoPlay && delay<2 ? 1:0),"Play count");
            OwnerRegressionSuite.check((p.dataFrames>0)==(delay==3 || p.autoPlay && delay<2),"peer playback data");
            DanpungProjectionOwner.cpAutoFinalized(svc);
        }
        DanpungProjectionOwner.AutoCarPlay.useOps(null);
    }
}
