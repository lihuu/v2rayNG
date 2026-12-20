import com.v2ray.ang.directcore.DirectCorePolicy;

public final class DirectCorePolicyTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void expectFail(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected IllegalArgumentException: " + msg);
    }

    public static void main(String[] args) {
        check(DirectCorePolicy.choose("com.example.app", null)
                == DirectCorePolicy.Mode.DISALLOW_SELF, "default disallow self");
        check(DirectCorePolicy.choose("com.example.app", new String[0])
                == DirectCorePolicy.Mode.DISALLOW_SELF, "empty allowlist disallow self");
        check(DirectCorePolicy.choose("com.example.app",
                new String[]{"com.example.test"})
                == DirectCorePolicy.Mode.ALLOWLIST, "allowlist test app");
        expectFail(() -> DirectCorePolicy.choose(null, null), "missing self package");
        expectFail(() -> DirectCorePolicy.choose("", null), "blank self package");
        expectFail(() -> DirectCorePolicy.choose("com.example.app",
                new String[]{"com.example.app"}), "allowlist must exclude self");
        expectFail(() -> DirectCorePolicy.choose("com.example.app",
                new String[]{"com.example.test", "com.example.test"}), "duplicate allowlist");
        expectFail(() -> DirectCorePolicy.choose("com.example.app",
                new String[]{""}), "empty allowlist entry");
        System.out.println("java policy tests passed");
    }
}
