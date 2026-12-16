package android.os;

public final class Message {
    public int what;
    /** Set by the test, standing in for the Binder caller's UID. */
    public int sendingUid = -1;
    public Messenger replyTo;
    private Bundle data;

    public static Message obtain(Handler h, int what) {
        Message m = new Message();
        m.what = what;
        return m;
    }

    public Bundle peekData() { return data; }

    public Bundle getData() {
        if (data == null) data = new Bundle();
        return data;
    }

    public void setData(Bundle data) { this.data = data; }
}
