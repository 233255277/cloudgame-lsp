package com.dsh.cloudgame.lsp;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 只存已知游戏入口标识；不保存 URL、查询参数、片段、Activity 或账号信息。 */
final class CloudLinkGuard {
    private final ThreadLocal<Set<String>> active = new ThreadLocal<>();

    static String entry(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                    || uri.getRawUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
            host = host.toLowerCase(Locale.ROOT);
            String path = uri.getRawPath();
            if (path == null) return null;
            switch (host) {
                case "ys.mihoyo.com":
                case "sr.mihoyo.com":
                case "endfield.hypergryph.com":
                    return landing(path, "/cloud") ? host : null;
                case "zzz.mihoyo.com":
                    return landing(path, "/cloud-feat") || landing(path, "/cloud") ? host : null;
                case "mhyy.mihoyo.com":
                case "cloud.mihoyo.com":
                case "cloud.endfield.hypergryph.com":
                case "cloud.hypergryph.com":
                    return landing(path, "") || landing(path, "/cloud") ? host : null;
                default:
                    return null;
            }
        } catch (URISyntaxException ignored) {
            return null;
        }
    }

    private static boolean landing(String path, String base) {
        return path.equals(base) || path.equals(base + "/");
    }

    boolean enter(String entry) {
        Set<String> entries = active.get();
        if (entries == null) {
            entries = new HashSet<>();
            active.set(entries);
        }
        return entries.add(entry);
    }

    void leave(String entry) {
        Set<String> entries = active.get();
        if (entries != null && entries.remove(entry) && entries.isEmpty()) active.remove();
    }
}
