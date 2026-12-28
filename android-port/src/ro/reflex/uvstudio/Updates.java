package ro.reflex.uvstudio;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.view.Gravity;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Version state and in-app update.
 *
 * A small chip next to the home title shows whether the running build is the
 * published one; when it is not, tapping it downloads the signed APK and hands
 * it to the system installer through PackageInstaller, so the update happens
 * without leaving the app.
 */
final class Updates {

    private static final String LATEST =
            "https://api.github.com/repos/SmartReFleX/UV-Studio-Mobile/releases/latest";
    private static final String WEB =
            "https://github.com/SmartReFleX/UV-Studio-Mobile";

    private static TextView chip;
    private static String latestVersion = "";
    private static String latestApkUrl = "";
    private static String latestPageUrl = "";

    private Updates() { }

    /* ------------------------------- chip -------------------------------- */

    static TextView createChip(Activity activity) {
        TextView view = new TextView(activity);
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(px(activity, 10), px(activity, 5), px(activity, 10), px(activity, 5));
        view.setGravity(Gravity.CENTER);
        view.setTextColor(Ui.MUTED);
        view.setBackground(Ui.rounded(0x14101320, px(activity, 30), Ui.LINE, 1));
        view.setText("...");
        chip = view;
        return view;
    }

    static void refresh(final MainActivity app) {
        if (chip != null) {
            chip.setText("Checking...");
            chip.setTextColor(Ui.MUTED);
            chip.setBackground(Ui.rounded(0x14101320, px(app, 30), Ui.LINE, 1));
            chip.setOnClickListener(null);
        }
        Thread thread = new Thread(() -> {
            String version = "";
            String apkUrl = "";
            String pageUrl = "";
            try {
                JSONObject json = new JSONObject(fetch(LATEST));
                String tag = json.optString("tag_name", "").trim();
                pageUrl = json.optString("html_url", "").trim();
                if (!tag.isEmpty()) {
                    version = tag.replaceFirst("(?i)^v", "");
                    JSONArray assets = json.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject asset = assets.getJSONObject(i);
                            String name = asset.optString("name", "");
                            if (name.endsWith(".apk")) {
                                apkUrl = asset.optString("browser_download_url", "");
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                /* API rate limit or offline: try the release page below */
            }
            if (version.isEmpty()) {
                try {
                    String[] web = latestFromWeb();
                    if (web != null) {
                        version = web[0];
                        apkUrl = web[1];
                        pageUrl = web[2];
                    }
                } catch (Exception ignored) {
                    /* both ways failed: the chip offers a retry */
                }
            }
            final String foundVersion = version;
            final String foundApk = apkUrl;
            final String foundPage = pageUrl;
            if (foundVersion.isEmpty()) {
                app.runOnUiThread(() -> apply(app, "", "", "", false));
                return;
            }
            final boolean newer = Catalog.compareVersions(foundVersion, app.versionName()) > 0;
            app.runOnUiThread(() -> apply(app, foundVersion, foundApk, foundPage, newer));
        }, "update-check");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Reads the latest release from the ordinary GitHub pages when the API is
     * rate-limited (60 requests/hour per IP, shared on mobile networks):
     * /releases/latest redirects to /releases/tag/&lt;tag&gt;, and the tag's
     * expanded_assets fragment lists the downloadable APKs. No API quota.
     */
    private static String[] latestFromWeb() throws Exception {
        String url = WEB + "/releases/latest";
        String finalUrl = "";
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "UV-Studio-Mobile");
            connection.setInstanceFollowRedirects(false);
            try {
                int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) return null;
                    location = location.trim();
                    if (location.startsWith("https://") || location.startsWith("http://")) {
                        url = location;
                    } else if (location.startsWith("/")) {
                        url = "https://github.com" + location;
                    } else {
                        url = url.substring(0, url.lastIndexOf('/') + 1) + location;
                    }
                    continue;
                }
                if (code != 200) throw new Exception("HTTP " + code);
                finalUrl = url;
                break;
            } finally {
                connection.disconnect();
            }
        }
        int marker = finalUrl.indexOf("/releases/tag/");
        if (marker < 0) throw new Exception("No release tag");
        String tag = finalUrl.substring(marker + "/releases/tag/".length());
        int cut = tag.indexOf('?');
        if (cut >= 0) tag = tag.substring(0, cut);
        cut = tag.indexOf('#');
        if (cut >= 0) tag = tag.substring(0, cut);
        if (tag.isEmpty()) throw new Exception("No release tag");

        String html = fetch(WEB + "/releases/expanded_assets/" + tag);
        String apkUrl = "";
        Matcher m = Pattern.compile("href=\"(/[^\"]*/releases/download/[^\"]+\\.apk)\"").matcher(html);
        if (m.find()) {
            apkUrl = "https://github.com" + m.group(1);
        }
        return new String[] {tag.replaceFirst("(?i)^v", ""), apkUrl, finalUrl};
    }

    private static void apply(final MainActivity app, String version, String apkUrl,
                              String pageUrl, boolean newer) {
        latestVersion = version;
        latestApkUrl = apkUrl;
        latestPageUrl = pageUrl;
        if (chip == null) return;
        if (version.isEmpty()) {
            chip.setText("Check failed");
            chip.setTextColor(Ui.MUTED);
            chip.setBackground(Ui.rounded(0x14101320, px(app, 30), Ui.LINE, 1));
            chip.setOnClickListener(v -> refresh(app));
            return;
        }
        if (!newer) {
            chip.setText("Up to date");
            chip.setTextColor(Ui.OK);
            chip.setBackground(Ui.rounded(0x1A34D399, px(app, 30), 0x5534D399, 1));
            chip.setOnClickListener(null);
            return;
        }
        chip.setText("Update " + version);
        chip.setTextColor(Ui.ACCENT);
        chip.setBackground(Ui.rounded(Ui.ACCENT_SOFT, px(app, 30), Ui.ACCENT_LINE, 1));
        chip.setOnClickListener(v -> ask(app));
    }

    private static void ask(final MainActivity app) {
        new AlertDialog.Builder(app)
                .setTitle("Update to " + latestVersion + "?")
                .setMessage("UV Studio Mobile " + latestVersion + " will be downloaded and "
                        + "handed to the system installer. Back up nothing: your radio data "
                        + "and settings stay untouched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Update", (dialog, which) -> {
                    if (latestApkUrl.isEmpty()) {
                        openPage(app);
                        return;
                    }
                    download(app);
                })
                .setNeutralButton("Release page", (dialog, which) -> openPage(app))
                .show();
    }

    private static void openPage(MainActivity app) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(latestPageUrl));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(intent);
        } catch (Exception ignored) {
            app.toast("No browser available");
        }
    }

    /* ----------------------------- download ------------------------------ */

    private static void download(final MainActivity app) {
        app.toast("Downloading " + latestVersion + "...");
        Thread thread = new Thread(() -> {
            try {
                byte[] apk = fetchBytes(latestApkUrl);
                install(app, apk);
            } catch (Exception e) {
                app.runOnUiThread(() -> app.toast("Download failed: " + e.getMessage()));
            }
        }, "update-download");
        thread.setDaemon(true);
        thread.start();
    }

    private static void install(final MainActivity app, byte[] apk) {
        try {
            /* Write the APK where the provider can serve it, then let the system
             * installer do the work. PackageInstaller sessions were unreliable
             * here: the status callback never reached the app. */
            final String name = "update-" + latestVersion + ".apk";
            File file = new File(app.getCacheDir(), name);
            try (OutputStream out = new java.io.FileOutputStream(file)) {
                out.write(apk);
            }

            /* Check what was actually downloaded before handing it over: a stale
             * or truncated file would otherwise look like a silent failure. */
            android.content.pm.PackageInfo info = app.getPackageManager()
                    .getPackageArchiveInfo(file.getAbsolutePath(), 0);
            if (info == null) {
                app.runOnUiThread(() -> app.toast("Downloaded file is not a valid APK"));
                return;
            }
            String found = info.versionName + " (" + info.versionCode + "), "
                    + Math.round(apk.length / 1024f) + " KB";
            app.runOnUiThread(() -> app.toast("Downloaded " + found));

            Uri uri = ApkProvider.uriFor(name);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(intent);
        } catch (Exception e) {
            app.runOnUiThread(() -> app.toast("Install failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage()
                    + "\nAllow \"Install unknown apps\" for UV Studio Mobile and try again."));
        }
    }

    /* ------------------------------ helpers ------------------------------ */

    private static int px(Context context, int dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    private static String fetch(String url) throws Exception {
        return new String(fetchBytes(url), "UTF-8");
    }

    private static byte[] fetchBytes(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", "UV-Studio-Mobile");
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }
}
