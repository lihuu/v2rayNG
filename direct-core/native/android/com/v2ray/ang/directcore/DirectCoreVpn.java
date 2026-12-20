package com.v2ray.ang.directcore;

import android.content.pm.PackageManager.NameNotFoundException;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

import java.io.IOException;

/**
 * Enforces the direct-core self-exclusion contract around VpnService.Builder.
 * Copy this file into the Android app together with DirectCore.java and
 * DirectCorePolicy.java; direct-core itself does not modify app code.
 */
public final class DirectCoreVpn {
    private DirectCoreVpn() {}

    /**
     * Applies the self-exclusion/allowlist rule, establishes the VPN, and
     * registers the resulting fd as eligible for DirectCore.start(). Returns
     * null when Builder.establish() returns null.
     */
    public static ParcelFileDescriptor establishGuarded(
            VpnService.Builder builder,
            VpnService owner,
            String... allowedTestPackages) throws IOException, NameNotFoundException {
        String selfPackage = owner.getPackageName();
        DirectCorePolicy.Mode mode =
                DirectCorePolicy.choose(selfPackage, allowedTestPackages);
        if (mode == DirectCorePolicy.Mode.DISALLOW_SELF) {
            builder.addDisallowedApplication(selfPackage);
        } else {
            for (String pkg : allowedTestPackages) {
                builder.addAllowedApplication(pkg);
            }
        }
        ParcelFileDescriptor pfd = builder.establish();
        if (pfd == null) {
            return null;
        }
        int fd = pfd.getFd();
        if (!DirectCore.markTunFdExcluded(fd)) {
            try {
                pfd.close();
            } catch (IOException ignored) {
                // Closing a just-created descriptor; nothing else to release.
            }
            throw new IllegalStateException("direct-core guard registration failed");
        }
        return pfd;
    }

    /** Unregisters and closes a descriptor returned by establishGuarded(). */
    public static void closeGuarded(ParcelFileDescriptor pfd) throws IOException {
        if (pfd == null) {
            return;
        }
        DirectCore.clearTunFdExcluded(pfd.getFd());
        pfd.close();
    }
}
