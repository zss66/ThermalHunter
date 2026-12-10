package com.thermalhunter.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** Looks up published stable versions and APKs in the official repository. */
public final class ReleaseUpdate {
    private static final String REPOSITORY = "https://github.com/zss66/ThermalHunter";
    private static final String API = "https://api.github.com/repos/zss66/ThermalHunter/releases/latest";
    private static final Pattern VERSION = Pattern.compile("v?[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}");
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;

    public final String version;
    public final String download;
    public final boolean newer;

    private ReleaseUpdate(String version, String download, boolean newer) {
        this.version = version;
        this.download = download;
        this.newer = newer;
    }

    public static ReleaseUpdate check(String installed) throws IOException, JSONException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(API).openConnection();
        try {
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(8_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "ThermalHunter");
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("GitHub HTTP " + status);
            try (InputStream in = connection.getInputStream();
                 ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (body.size() + count > MAX_RESPONSE_BYTES) throw new IOException("Release response too large");
                    body.write(buffer, 0, count);
                }
                return parse(installed, new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8)));
            }
        } finally {
            connection.disconnect();
        }
    }

    static ReleaseUpdate parse(String installed, JSONObject response) throws JSONException {
        String tag = response.getString("tag_name");
        boolean newer = compare(tag, installed) > 0;
        if (response.optBoolean("draft") || response.optBoolean("prerelease")) {
            throw new JSONException("Expected a published stable release");
        }
        String taggedRelease = REPOSITORY + "/releases/tag/" + tag;
        if (!newer) return new ReleaseUpdate(tag, taggedRelease, false);

        JSONArray assets = response.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name");
            String url = REPOSITORY + "/releases/download/" + tag + "/" + name;
            if (name.matches("ThermalHunter-[A-Za-z0-9._-]+\\.apk")
                    && "uploaded".equals(asset.optString("state")) && asset.optLong("size") > 0
                    && url.equals(asset.optString("browser_download_url"))) {
                return new ReleaseUpdate(tag, url, true);
            }
        }
        return new ReleaseUpdate(tag, taggedRelease, true);
    }

    public boolean hasApk() {
        return download.endsWith(".apk");
    }

    private static int compare(String first, String second) throws JSONException {
        if (!VERSION.matcher(first).matches() || !VERSION.matcher(second).matches()) {
            throw new JSONException("Invalid version");
        }
        String[] a = (first.startsWith("v") ? first.substring(1) : first).split("\\.");
        String[] b = (second.startsWith("v") ? second.substring(1) : second).split("\\.");
        for (int i = 0; i < a.length; i++) {
            int order = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (order != 0) return order;
        }
        return 0;
    }
}
