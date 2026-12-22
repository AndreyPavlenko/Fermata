package me.aap.fermata.auto;

import android.view.Surface;

interface IDesktopDisplay {
    int attach(in Surface surface, int width, int height, int dpi) = 0;
    void tap(float x, float y) = 1;
    void back() = 2;
    void close() = 3;
    void showLauncher() = 4;
    void touch(int action, float x, float y) = 5;
    void detachSurface() = 6;
    boolean detachIfCurrent(in Surface removed) = 7;
    boolean hasActiveOutput() = 8;
    void destroy() = 16777114;
}
