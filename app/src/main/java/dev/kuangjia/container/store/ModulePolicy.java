package dev.kuangjia.container.store;

import java.util.Set;

public final class ModulePolicy {
    public static boolean accepts(ModuleSpec spec, boolean enabled, Set<String> selected, String target) {
        return supported(spec.getFamily(),spec.getMinApi(),spec.getTargetApi()) && enabled && selected.contains(target)
            && (!spec.getStaticScope() || spec.getDeclared().contains(target));
    }
    public static boolean accepts(int minApi, int targetApi, boolean enabled, boolean staticScope,
                                  Set<String> declared, Set<String> selected, String target) {
        return supported(minApi, targetApi) && enabled && selected.contains(target)
                && (!staticScope || declared.contains(target));
    }
    public static boolean supported(int minApi, int targetApi) {
        // Compatibility overload for existing callers; runtime records always carry family.
        return supported(targetApi == 82 || targetApi == 93 ? InterfaceFamily.LEGACY : InterfaceFamily.MODERN,minApi,targetApi);
    }
    public static boolean supported(InterfaceFamily family, int minApi, int targetApi) {
        if (minApi <= 0 || minApi > targetApi) return false;
        return family == InterfaceFamily.LEGACY ? targetApi <= LegacyMetadata.LEVEL
            : targetApi == 100 || targetApi == 101 || targetApi == 102;
    }
    public static boolean safePackage(String name) {
        return name != null && name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    }
}
