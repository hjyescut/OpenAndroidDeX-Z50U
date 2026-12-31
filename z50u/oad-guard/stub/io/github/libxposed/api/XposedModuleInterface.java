package io.github.libxposed.api;
public interface XposedModuleInterface {
    interface ModuleLoadedParam {
        String getProcessName();
        boolean isSystemServer();
    }
    interface PackageLoadedParam {
        String getPackageName();
        boolean isFirstPackage();
        ClassLoader getDefaultClassLoader();
    }
    interface PackageReadyParam extends PackageLoadedParam {
        ClassLoader getClassLoader();
    }
    default void onModuleLoaded(ModuleLoadedParam param) { }
    default void onPackageLoaded(PackageLoadedParam param) { }
    default void onPackageReady(PackageReadyParam param) { }
}
