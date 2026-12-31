package io.github.libxposed.api;
import java.lang.reflect.Executable;
public class XposedInterfaceWrapper implements XposedInterface {
    public final HookBuilder hook(Executable executable) { return null; }
    public final void log(int priority, String tag, String msg, Throwable t) { }
}
