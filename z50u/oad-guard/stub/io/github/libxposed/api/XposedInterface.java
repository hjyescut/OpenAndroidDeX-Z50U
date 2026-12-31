package io.github.libxposed.api;
import java.lang.reflect.Executable;
public interface XposedInterface {
    interface Chain { Object getThisObject(); Object proceed(); }
    interface Hooker { Object intercept(Chain chain); }
    interface HookHandle { void unhook(); }
    interface HookBuilder { HookHandle intercept(Hooker hooker); }
    HookBuilder hook(Executable executable);
    void log(int priority, String tag, String msg, Throwable t);
}
