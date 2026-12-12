package android.os;

/** 호스트 시험에서 전달 필드와 복사 여부만 관찰하는 메시지 대역. */
public final class Message {
    public int what, arg1, arg2;
    public Object obj;

    public static Message obtain() {
        return new Message();
    }
}
