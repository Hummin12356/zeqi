package com.zeqi.application.diagnostics;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 选择可核实的探测路由。诊断报告只写代理配置来源。 */
final class DiagnosticProxySettings {
    private static final List<String> ENV_KEYS = List.of(
            "HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy");

    record Route(List<String> sources, InetSocketAddress address, boolean indeterminate) {
        boolean enabled() {
            return !sources.isEmpty();
        }

        Map<String, Object> summary() {
            return Map.of("enabled", enabled(), "sources", sources);
        }
    }

    private DiagnosticProxySettings() {}

    static Route detect(String osFamily, URI target) {
        List<Proxy> jvmProxies = List.of();
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector != null) {
                jvmProxies = selector.select(target);
            }
        } catch (RuntimeException ignored) {
        }
        Map<String, String> registry = "windows".equals(osFamily) ? readWindowsSettings() : Map.of();
        return resolve(System.getenv(), registry, jvmProxies, target.getHost());
    }

    static Route resolve(Map<String, String> env, Map<String, String> registry, List<Proxy> jvm, String host) {
        List<String> sources = new ArrayList<>();
        String envProxy = null;
        for (String key : ENV_KEYS) {
            String value = env.get(key);
            if (value != null && !value.isBlank()) {
                sources.add("ENV:" + key);
                if (envProxy == null) {
                    envProxy = value;
                }
            }
        }
        Proxy jvmProxy = jvm.stream()
                .filter(proxy -> proxy.type() != Proxy.Type.DIRECT)
                .findFirst().orElse(null);
        if (jvmProxy != null) {
            sources.add("JVM");
        }
        boolean manual = "0x1".equalsIgnoreCase(registry.get("ProxyEnable"));
        boolean automatic = "0x1".equalsIgnoreCase(registry.get("AutoDetect"))
                || !registry.getOrDefault("AutoConfigURL", "").isBlank();
        if (manual || automatic) {
            sources.add("WIN_INET");
        }

        List<String> publicSources = List.copyOf(sources);
        if (jvmProxy != null) {
            InetSocketAddress endpoint = jvmProxy.type() == Proxy.Type.HTTP
                    && jvmProxy.address() instanceof InetSocketAddress addr ? addr : null;
            return new Route(publicSources, endpoint, endpoint == null);
        }
        if (envProxy != null) {
            String bypass = env.getOrDefault("no_proxy", env.getOrDefault("NO_PROXY", ""));
            if (bypasses(bypass, host)) {
                return new Route(publicSources, null, false);
            }
            InetSocketAddress endpoint = httpAddress(envProxy);
            return new Route(publicSources, endpoint, endpoint == null);
        }
        if (automatic) {
            return new Route(publicSources, null, true);
        }
        if (manual && !bypasses(registry.getOrDefault("ProxyOverride", ""), host)) {
            InetSocketAddress endpoint = httpAddress(windowsHttpsProxy(registry.getOrDefault("ProxyServer", "")));
            return new Route(publicSources, endpoint, endpoint == null);
        }
        return new Route(publicSources, null, false);
    }

    private static boolean bypasses(String entries, String target) {
        for (String entry : entries.toLowerCase(Locale.ROOT).split("[;,]")) {
            String host = entry.trim();
            if ("*".equals(host)) {
                return true;
            }
            if (host.endsWith(":443")) {
                host = host.substring(0, host.length() - 4);
            }
            if (host.startsWith("*.")) {
                host = host.substring(1);
            }
            if (host.startsWith(".")) {
                host = host.substring(1);
            }
            if (!host.isEmpty() && (target.equalsIgnoreCase(host) || target.toLowerCase(Locale.ROOT).endsWith("." + host))) {
                return true;
            }
        }
        return false;
    }

    private static String windowsHttpsProxy(String entries) {
        if (!entries.contains("=")) {
            return entries;
        }
        for (String entry : entries.split(";")) {
            String[] pair = entry.split("=", 2);
            if (pair.length == 2 && "https".equalsIgnoreCase(pair[0].trim())) {
                return pair[1].trim();
            }
        }
        return "";
    }

    private static InetSocketAddress httpAddress(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            URI uri = URI.create(text.contains("://") ? text : "http://" + text);
            // 自动配置、代理认证和非 HTTP 出口交给实际使用系统代理的浏览器。
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (!uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
                return null;
            }
            return InetSocketAddress.createUnresolved(uri.getHost(), uri.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> readWindowsSettings() {
        Process process = null;
        try {
            process = new ProcessBuilder("reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(1_500, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                return Map.of();
            }
            Map<String, String> settings = new HashMap<>();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String line : output.split("\\R")) {
                String[] fields = line.trim().split("\\s+", 3);
                if (fields.length == 3 && fields[1].startsWith("REG_")) {
                    settings.put(fields[0], fields[2].trim());
                }
            }
            return settings;
        } catch (IOException e) {
            return Map.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
