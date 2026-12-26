package com.droidmux.app;

import android.app.Application;

/** Runs before any activity or service: moves the old data layout into files/Apps/0 (see Inst.migrate). */
public final class DroidMuxApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Inst.migrate(this);
    }
}
