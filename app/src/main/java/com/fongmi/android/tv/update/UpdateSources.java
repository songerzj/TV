package com.fongmi.android.tv.update;

import com.fongmi.android.tv.BuildConfig;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Ordered download routes; the original GitHub URL is always the final fallback. */
public final class UpdateSources {

    private static final String REPOSITORY = normalizeRepository(BuildConfig.OTA_REPOSITORY);
    private static final String RELEASES = "https://github.com/" + REPOSITORY + "/releases/";
    private static final String POLICY = "https://raw.githubusercontent.com/" + REPOSITORY + "/ui/apple-tv-redesign/ota/policy.json";
    /** Package of the edition that installs side by side with FongMi/TV; it has its own OTA manifest and APKs. */
    public static final String COEXIST_PACKAGE = "com.wobuhui666.android.tv";

    private UpdateSources() {
    }

    public static String repository() {
        return REPOSITORY;
    }

    static String normalizeRepository(String value) {
        if (value == null) throw new IllegalArgumentException("Missing OTA repository");
        String trimmed = value.trim();
        if (!trimmed.matches("[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*") || trimmed.contains("..")) {
            throw new IllegalArgumentException("Invalid OTA repository");
        }
        return trimmed;
    }

    public static List<String> manifests(String mode) {
        return manifests(mode, null);
    }

    public static List<String> manifests(String mode, String packageName) {
        if (!("leanback".equals(mode) || "mobile".equals(mode))) throw new IllegalArgumentException("Unsupported mode");
        return mirrors(RELEASES + "latest/download/" + mode + suffix(packageName) + ".json");
    }

    /** File-name suffix shared by the coexist edition's OTA manifest and APK assets. */
    public static String suffix(String packageName) {
        return COEXIST_PACKAGE.equals(packageName) ? "-coexist" : "";
    }

    public static List<String> policies() {
        return mirrors(POLICY);
    }

    public static List<String> mirrors(String githubUrl) {
        validateSource(githubUrl);
        Set<String> sources = new LinkedHashSet<>();
        sources.add("https://gh-proxy.com/" + githubUrl);
        sources.add("https://ghfast.top/" + githubUrl);
        sources.add(githubUrl);
        return new ArrayList<>(sources);
    }

    private static void validateSource(String value) {
        if (value == null) throw new IllegalArgumentException("Missing GitHub URL");
        try {
            URI uri = new URI(value);
            if ((!value.startsWith(RELEASES) && !value.equals(POLICY)) ||
                    uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null ||
                    uri.getPort() != -1 || !uri.normalize().equals(uri) || uri.getRawPath().contains("%")) {
                throw new IllegalArgumentException("Unsupported GitHub update URL");
            }
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid GitHub update URL", e);
        }
    }
}
