package com.dsh.cloudgame.lsp;

import java.util.concurrent.FutureTask;

/** No Android runtime or account is needed. */
public final class CloudLinkGuardTest {
    private static int checks;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        for (String url : new String[]{null, "", "https://ys.mihoyo.com.evil.example/cloud/",
                "https://ys.mihoyo.com@evil.example/cloud/", "https://user@ys.mihoyo.com/cloud/",
                "https://ys.mihoyo.com:8443/cloud/", "https://ys.mihoyo.com/cloud/login",
                "https://ys.mihoyo.com/cloud%2F", "https://passport.mihoyo.com/",
                "https://ys.mihoyo.com/news", "http://ys.mihoyo.com/cloud/", "foo://ys.mihoyo.com/cloud/",
                "https://ys.mihoyo.com/cloud/?bad=%"}) {
            check(CloudLinkGuard.entry(url) == null, "non-landing page must pass through");
        }
        for (String url : new String[]{"https://sr.mihoyo.com/cloud/", "https://zzz.mihoyo.com/cloud-feat/",
                "https://endfield.hypergryph.com/cloud", "https://mhyy.mihoyo.com", "https://cloud.mihoyo.com/",
                "https://cloud.hypergryph.com/", "https://cloud.endfield.hypergryph.com/"}) {
            check(CloudLinkGuard.entry(url) != null, "known landing page");
        }
        String a = CloudLinkGuard.entry("https://ys.mihoyo.com/cloud/?source=post#/");
        String again = CloudLinkGuard.entry("HTTPS://YS.MIHOYO.COM:443/cloud?source=page#/nav");
        String b = CloudLinkGuard.entry("https://sr.mihoyo.com/cloud/");
        check("ys.mihoyo.com".equals(a) && a.equals(again), "do not retain query or fragment");
        CloudLinkGuard guard = new CloudLinkGuard();
        check(guard.enter(a), "first click");
        try {
            check(!guard.enter(again), "nested duplicate");
            check(guard.enter(b), "different game");
            check(!guard.enter(a), "a -> b -> a");
            guard.leave(b);
            check(!guard.enter(a), "outer still owns a");
            FutureTask<Boolean> worker = new FutureTask<>(() -> {
                boolean first = guard.enter(a);
                guard.leave(a);
                return first;
            });
            new Thread(worker).start();
            check(worker.get(), "another thread is independent");
        } finally {
            guard.leave(a);
        }
        check(guard.enter(a), "immediate second click after return");
        try {
            throw new IllegalStateException("synthetic host failure");
        } catch (IllegalStateException expected) {
            guard.leave(a);
        }
        check(guard.enter(a), "retry after error");
        guard.leave(a);
        System.out.println("PASS: " + checks + " navigation assertions");
    }
}
