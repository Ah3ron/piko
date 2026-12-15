package app.morphe.extension.newx.timeline;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.settings.NewXLogger;
import app.morphe.extension.shared.Utils;

/**
 * Hides timeline posts whose author has an X-Posed-reported location containing a blocked country
 * or region name. Locations come from the public X-Posed community cache.
 *
 * shortcut: unknown authors stay visible for one timeline pass while their location is fetched in
 * the background, and cached locations never expire; add a refresh pass or TTL if that becomes a problem.
 */
public final class RegionFilter {
    private static final String ENABLED_SETTING = "newx.content.region_filter.enabled";
    private static final String BLOCKED_SETTING = "newx.content.region_filter.blocked";
    private static final String CACHE_API = "https://x-posed-cache.xaitax.workers.dev/lookup?users=";
    private static final String PREFERENCES_NAME = "piko_newx_region_filter";
    private static final String CACHE_KEY = "cache";
    private static final int BATCH_SIZE = 100;
    private static final int TIMEOUT_MS = 5000;
    private static final long CONFIG_TTL_MS = 1500;

    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, String> LOCATIONS = new ConcurrentHashMap<>();
    private static final Set<String> PENDING = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean LOOKUP_RUNNING = new AtomicBoolean();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "piko-region-filter");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile boolean enabled;
    private static volatile List<String> blockedPatterns = Collections.emptyList();
    private static volatile long configLoadedAt;
    private static boolean cacheLoaded;

    private RegionFilter() {
    }

    /** Returns true when the post author's cached location matches a blocked entry. */
    public static boolean shouldHidePost(Object post, TimelineModelAccess modelAccess) {
        refreshConfig();
        if (!enabled || blockedPatterns.isEmpty()) return false;

        String handle;
        try {
            handle = modelAccess.getPostAuthorScreenName(post);
        } catch (RuntimeException exception) {
            return false;
        }
        if (handle == null) return false;
        handle = handle.trim().toLowerCase(Locale.ROOT);
        if (handle.startsWith("@")) handle = handle.substring(1);
        if (handle.isEmpty()) return false;

        String location = cachedLocation(handle);
        if (location == null) {
            queueLookup(handle);
            return false;
        }
        if (location.isEmpty()) return false;
        for (String pattern : blockedPatterns) {
            if (location.contains(pattern)) return true;
        }
        return false;
    }

    private static void refreshConfig() {
        long now = System.currentTimeMillis();
        if (now - configLoadedAt < CONFIG_TTL_MS) return;
        synchronized (RegionFilter.class) {
            if (now - configLoadedAt < CONFIG_TTL_MS) return;
            boolean nextEnabled = SettingsRegistry.isRegistered(ENABLED_SETTING)
                    && SettingsRegistry.getBooleanOrDefault(ENABLED_SETTING, false);
            String raw = SettingsRegistry.isRegistered(BLOCKED_SETTING)
                    ? SettingsRegistry.getStringOrDefault(BLOCKED_SETTING, "")
                    : "";
            List<String> patterns = new ArrayList<>();
            if (nextEnabled && raw != null) {
                for (String token : raw.split("[,;\\n]")) {
                    String pattern = token.trim().toLowerCase(Locale.ROOT);
                    if (!pattern.isEmpty()) patterns.add(pattern);
                }
            }
            enabled = nextEnabled;
            blockedPatterns = Collections.unmodifiableList(patterns);
            configLoadedAt = now;
        }
    }

    private static String cachedLocation(String handle) {
        ensureCacheLoaded();
        return LOCATIONS.get(handle);
    }

    private static void ensureCacheLoaded() {
        synchronized (CACHE_LOCK) {
            if (cacheLoaded) return;
            cacheLoaded = true;
            SharedPreferences preferences = preferences();
            if (preferences == null) return;
            String raw = preferences.getString(CACHE_KEY, null);
            if (raw == null || raw.isEmpty()) return;
            try {
                JSONObject object = new JSONObject(raw);
                Iterator<String> keys = object.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    LOCATIONS.put(key, object.optString(key, ""));
                }
            } catch (Exception ignored) {
                // A corrupt cache is rebuilt by lookups.
            }
        }
    }

    private static void persistCache() {
        SharedPreferences preferences = preferences();
        if (preferences == null) return;
        try {
            JSONObject object = new JSONObject();
            for (Map.Entry<String, String> entry : LOCATIONS.entrySet()) {
                object.put(entry.getKey(), entry.getValue());
            }
            preferences.edit().putString(CACHE_KEY, object.toString()).apply();
        } catch (Exception ignored) {
            // Persistence is best effort; the in-memory cache still works for this session.
        }
    }

    private static SharedPreferences preferences() {
        try {
            Context context = Utils.getContext();
            if (context == null) return null;
            return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static void queueLookup(String handle) {
        PENDING.add(handle);
        if (LOOKUP_RUNNING.compareAndSet(false, true)) {
            try {
                EXECUTOR.execute(RegionFilter::drainLookups);
            } catch (RuntimeException exception) {
                LOOKUP_RUNNING.set(false);
            }
        }
    }

    private static void drainLookups() {
        try {
            while (true) {
                List<String> batch = new ArrayList<>();
                for (String handle : PENDING) {
                    if (batch.size() >= BATCH_SIZE) break;
                    if (PENDING.remove(handle)) batch.add(handle);
                }
                if (batch.isEmpty()) break;
                fetchBatch(batch);
            }
        } catch (RuntimeException exception) {
            NewXLogger.printInfo(() -> "Region filter lookup failed", exception);
        } finally {
            LOOKUP_RUNNING.set(false);
            if (!PENDING.isEmpty() && LOOKUP_RUNNING.compareAndSet(false, true)) {
                try {
                    EXECUTOR.execute(RegionFilter::drainLookups);
                } catch (RuntimeException exception) {
                    LOOKUP_RUNNING.set(false);
                }
            }
        }
    }

    private static void fetchBatch(List<String> handles) {
        HttpURLConnection connection = null;
        try {
            String users = URLEncoder.encode(String.join(",", handles), "UTF-8");
            connection = (HttpURLConnection) new URL(CACHE_API + users).openConnection();
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "piko-region-filter/1.0");

            String body = "";
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                InputStream stream = connection.getInputStream();
                StringBuilder builder = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) builder.append(line);
                }
                body = builder.toString();
            }

            Map<String, String> locations = new ConcurrentHashMap<>();
            if (!body.isEmpty()) {
                try {
                    JSONObject results = new JSONObject(body).optJSONObject("results");
                    if (results != null) {
                        Iterator<String> keys = results.keys();
                        while (keys.hasNext()) {
                            String rawKey = keys.next();
                            String key = rawKey.toLowerCase(Locale.ROOT);
                            JSONObject entry = results.optJSONObject(rawKey);
                            if (entry == null) continue;
                            String location = entry.optString("l", "").trim();
                            String source = entry.optString("d", "").trim();
                            locations.put(key, (location + " " + source).trim().toLowerCase(Locale.ROOT));
                        }
                    }
                } catch (Exception ignored) {
                    // Treat malformed responses as misses so lookups are not retried in a loop.
                }
            }

            ensureCacheLoaded();
            for (String handle : handles) {
                String location = locations.get(handle);
                LOCATIONS.put(handle, location != null ? location : "");
            }
            persistCache();
        } catch (Exception exception) {
            NewXLogger.printInfo(() -> "Region filter request failed", exception);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
