package android.os;

/** 호스트 시험 전용 대역: 0x5703 직렬화는 Iap2NotiMsg 대역이 기록하므로 바이트는 담지 않는다. */
public final class Parcel {
    public static Parcel obtain() {
        return new Parcel();
    }

    public void recycle() { }
}
