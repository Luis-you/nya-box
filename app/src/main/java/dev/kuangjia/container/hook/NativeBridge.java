package dev.kuangjia.container.hook;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;

public final class NativeBridge {
    static { System.loadLibrary("kuangjia"); }
    /** Read-only device facts; never initializes ART hooks. */
    public static native String diagnostics();
    public static native String runtimeImage();
    public static native String processAbi();
    /** Exposes platform Hidden APIs for the container's own reflection. Installs no hooks. */
    public static native boolean ensureHiddenApiExemptions();
    /** Installs LSPlant/ART hooks on first use; null when initialization fails. */
    public static native Method hook(Executable target, Object owner, Method callback);
    public static native boolean deoptimize(Executable target);
}
