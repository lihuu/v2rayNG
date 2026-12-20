package com.v2ray.ang.directcore;

import java.util.HashSet;
import java.util.Set;

/** Pure self-exclusion policy used by the VpnService integration helper. */
public final class DirectCorePolicy {
    public enum Mode {
        DISALLOW_SELF,
        ALLOWLIST
    }

    private DirectCorePolicy() {}

    /**
     * Decides how the owning app is kept out of the VPN. With no test-app
     * allowlist the app package itself is disallowed. With a non-empty
     * allowlist only those test packages are allowed, and the app package must
     * not appear in it (otherwise traffic could loop back into the VPN).
     */
    public static Mode choose(String selfPackage, String[] allowedTestPackages) {
        if (selfPackage == null || selfPackage.trim().isEmpty()) {
            throw new IllegalArgumentException("selfPackage is required");
        }
        if (allowedTestPackages == null || allowedTestPackages.length == 0) {
            return Mode.DISALLOW_SELF;
        }
        Set<String> seen = new HashSet<>();
        for (String pkg : allowedTestPackages) {
            if (pkg == null || pkg.trim().isEmpty()) {
                throw new IllegalArgumentException("empty allowlist package");
            }
            if (pkg.equals(selfPackage)) {
                throw new IllegalArgumentException(
                        "allowlist must not contain the VPN app package " + selfPackage);
            }
            if (!seen.add(pkg)) {
                throw new IllegalArgumentException("duplicate allowlist package " + pkg);
            }
        }
        return Mode.ALLOWLIST;
    }
}
