# wineandroid.so registers its natives on this class by name (JNI_OnLoad) and
# calls its callbacks by name and signature (createDesktopView, createWindow,
# destroyWindow, windowPosChanged, setParent, setCursor, setPointerCapture,
# gamepadRumble, framePresented, setClipboardText).
-keep class build.amphora.sdk.internal.driver.WineDriver {
    native <methods>;
    public void createDesktopView();
    public void createWindow(int, boolean, boolean, int);
    public void destroyWindow(int);
    public void windowPosChanged(int, int, int, int, int, int, int, int, int, int, int, int, int, int, int, int, int);
    public void setParent(int, int);
    public void setCursor(int, int, int, int, int, int[]);
    public void setCursorPos(int, int);
    public void setPointerCapture(boolean);
    public void gamepadRumble(int, int, int, int);
    public void framePresented();
    public void setClipboardText(java.lang.String);
}

# OkHttp / Okio optional non-Android JVM platform classes
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
