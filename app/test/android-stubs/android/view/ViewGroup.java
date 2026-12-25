package android.view;

public class ViewGroup extends View {
    public void addView(View child) { child.parent = this; }

    public void removeView(View child) { child.parent = null; }
}
