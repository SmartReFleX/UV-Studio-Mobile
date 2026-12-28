package ro.reflex.uvstudio;

import android.content.Context;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 128x64 screen previews for the official overlay apps.
 *
 * The screenshots are published by the web client (js/app-screens.js, generated
 * by the firmware repository's app_screenshot.py). A copy is bundled with the
 * app as a plain "id base64" list; the catalog refreshes it from UV Studio's
 * site when online (three mirrors, first answer wins) and keeps the last good
 * copy in the app's files, so a new app gets its preview without an update.
 */
final class AppScreens {

    private static final String CACHE = "app-screens-cache.txt";
    private static final String[] MIRRORS = {
            "https://armel.github.io/uvstudio/js/app-screens.js",
            "https://raw.githubusercontent.com/armel/armel.github.io/master/uvstudio/js/app-screens.js",
            "https://cdn.jsdelivr.net/gh/armel/armel.github.io@master/uvstudio/js/app-screens.js"
    };
    private static final Pattern LITERAL = Pattern.compile(
            "(?m)^\\s*([A-Za-z0-9_-]+)\\s*:\\s*['\"]([A-Za-z0-9+/=]+)['\"]");
    private static final Pattern ASSIGN = Pattern.compile(
            "(?m)^\\s*screens\\.([A-Za-z0-9_-]+)\\s*=\\s*['\"]([A-Za-z0-9+/=]+)['\"]");
    private static final Pattern ALIAS = Pattern.compile(
            "(?m)^\\s*screens\\.([A-Za-z0-9_-]+)\\s*=\\s*screens\\.([A-Za-z0-9_-]+)\\s*;");

    private static Map<String, String> cache;

    private AppScreens() { }

    static synchronized String get(Context context, String appId) {
        if (cache == null) cache = load(context);
        return cache.get(appId);
    }

    /**
     * Downloads the current list from UV Studio's site and merges it over the
     * bundled screens. Safe to call from a worker thread; failures keep the
     * previous copy.
     */
    static void refresh(Context context) {
        Map<String, String> fresh = download();
        if (fresh == null || fresh.size() < 10) return;
        synchronized (AppScreens.class) {
            Map<String, String> map = cache != null ? cache : load(context);
            map.putAll(fresh);
            cache = map;
            saveCache(context, cache);
        }
    }

    private static Map<String, String> load(Context context) {
        Map<String, String> map = new HashMap<>();
        try (InputStream in = context.getAssets().open("app-screens.txt");
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            readLines(reader, map);
        } catch (Exception ignored) {
            /* no previews available: the catalog just shows text */
        }
        File file = new File(context.getFilesDir(), CACHE);
        if (file.isFile()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                readLines(reader, map);
            } catch (Exception ignored) {
                /* keep the bundled screens */
            }
        }
        return map;
    }

    private static void readLines(BufferedReader reader, Map<String, String> map) throws Exception {
        String line;
        while ((line = reader.readLine()) != null) {
            int split = line.indexOf(' ');
            if (split <= 0 || split + 1 >= line.length()) continue;
            String key = line.substring(0, split).trim();
            String value = line.substring(split + 1).trim();
            if (!key.isEmpty() && !value.isEmpty()) map.put(key, value);
        }
    }

    private static void saveCache(Context context, Map<String, String> map) {
        File target = new File(context.getFilesDir(), CACHE);
        File temp = new File(context.getFilesDir(), CACHE + ".tmp");
        try (OutputStream out = new FileOutputStream(temp)) {
            StringBuilder text = new StringBuilder();
            for (Map.Entry<String, String> item : map.entrySet()) {
                text.append(item.getKey()).append(' ').append(item.getValue()).append('\n');
            }
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            temp.delete();
            return;
        }
        if (target.exists() && !target.delete()) {
            temp.delete();
            return;
        }
        if (!temp.renameTo(target)) temp.delete();
    }

    private static Map<String, String> download() {
        final AtomicReference<Map<String, String>> answer = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(MIRRORS.length);
        for (final String url : MIRRORS) {
            Thread thread = new Thread(() -> {
                try {
                    Map<String, String> parsed = parse(fetch(url));
                    if (parsed != null) answer.compareAndSet(null, parsed);
                } catch (Exception ignored) {
                    /* this mirror did not answer */
                } finally {
                    latch.countDown();
                }
            }, "app-screens-" + url.hashCode());
            thread.setDaemon(true);
            thread.start();
        }
        try {
            while (!latch.await(100, TimeUnit.MILLISECONDS)) {
                if (answer.get() != null) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return answer.get();
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(3500);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("User-Agent", "UV-Studio-Mobile");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (connection.getResponseCode() != 200) throw new Exception("HTTP error");
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    if (out.size() > 512 * 1024) throw new Exception("too large");
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Reads js/app-screens.js: literal screens, inline screens.x = '...' and aliases. */
    static Map<String, String> parse(String js) {
        if (js == null || js.isEmpty()) return null;
        Map<String, String> out = new HashMap<>();
        Matcher m = LITERAL.matcher(js);
        while (m.find()) add(out, m.group(1), m.group(2));
        m = ASSIGN.matcher(js);
        while (m.find()) add(out, m.group(1), m.group(2));
        for (int pass = 0; pass < 3; pass++) {
            boolean changed = false;
            m = ALIAS.matcher(js);
            while (m.find()) {
                String source = out.get(m.group(2));
                if (source != null && !out.containsKey(m.group(1))) {
                    out.put(m.group(1), source);
                    changed = true;
                }
            }
            if (!changed) break;
        }
        return out.isEmpty() ? null : out;
    }

    private static void add(Map<String, String> map, String key, String value) {
        if (key == null || value == null || key.isEmpty()) return;
        try {
            byte[] raw = Base64.decode(value, Base64.DEFAULT);
            if (raw != null && raw.length == 1024) map.put(key, value);
        } catch (Exception ignored) {
            /* not a screen preview */
        }
    }

    /** "AF-Scope.app" -> "afscope", the same key the web client uses. */
    static String idFor(String fileName) {
        if (fileName == null) return "";
        String base = fileName.replaceAll("(?i)\\.app$", "");
        String id = base.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.US);
        /* DSC RX shipped as ATIS DSC RX before v8: one catalog identity, as in UV Studio. */
        return id.equals("dscrx") ? "atisdscrx" : id;
    }
}
