package rikka.shizuku.server;

import java.util.Collection;

/** Prevent an unrelated app receiving a persisted grant after Android reuses an uninstalled UID. */
public final class ConsentPackagePolicy {
    private ConsentPackagePolicy() {}
    public static boolean stillBelongsToUid(Collection<String> approvedPackages, Collection<String> currentPackages) {
        if (approvedPackages == null || currentPackages == null || approvedPackages.isEmpty()) return false;
        for (String approved : approvedPackages) {
            if (approved != null && currentPackages.contains(approved)) return true;
        }
        return false;
    }
}
