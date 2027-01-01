package eu.siacs.conversations.utils;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * Caches the last successful XMPP endpoint (IP, port, DirectTLS/STARTTLS mode and SNI hostname)
 * per account domain so that reconnects can skip the full DNS SRV lookup and try the cached
 * endpoint first (fast path) with an immediate fallback to {@link Resolver} on failure.
 */
public class EndpointCacheManager {
    private static final String PREFS_NAME = "xmpp_endpoint_cache";
    private static final long CACHE_TTL_MS = 24L * 60L * 60L * 1000L;

    private static final String KEY_IP = "ip";
    private static final String KEY_PORT = "port";
    private static final String KEY_DIRECT_TLS = "directTls";
    private static final String KEY_HOSTNAME = "hostname";
    private static final String KEY_TIMESTAMP_MS = "timestampMs";

    private EndpointCacheManager() {
        // utility class
    }

    /**
     * Returns the cached endpoint for the given domain or null if there is no record, the record
     * is incomplete or it is older than the cache TTL (24 hours).
     */
    public static CachedEndpoint getCachedEndpoint(final Context context, final String domain) {
        if (context == null || domain == null || domain.isEmpty()) {
            return null;
        }
        final SharedPreferences prefs =
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        final String key = domain.toLowerCase(Locale.ROOT);
        final long timestampMs = prefs.getLong(key + "." + KEY_TIMESTAMP_MS, 0L);
        if (timestampMs == 0L || System.currentTimeMillis() - timestampMs > CACHE_TTL_MS) {
            if (prefs.contains(key + "." + KEY_TIMESTAMP_MS)) {
                removeRecord(prefs, key);
            }
            return null;
        }
        final String ip = prefs.getString(key + "." + KEY_IP, null);
        final String hostname = prefs.getString(key + "." + KEY_HOSTNAME, null);
        final int port = prefs.getInt(key + "." + KEY_PORT, 0);
        if (ip == null || ip.isEmpty() || hostname == null || hostname.isEmpty() || port <= 0) {
            removeRecord(prefs, key);
            return null;
        }
        final boolean directTls = prefs.getBoolean(key + "." + KEY_DIRECT_TLS, false);
        return new CachedEndpoint(ip, port, directTls, hostname, timestampMs);
    }

    /** Saves a successfully used endpoint so the next reconnect can try it first. */
    public static void saveEndpoint(
            final Context context,
            final String domain,
            final String ip,
            final int port,
            final boolean directTls,
            final String hostname) {
        if (context == null
                || domain == null
                || domain.isEmpty()
                || ip == null
                || ip.isEmpty()
                || hostname == null
                || hostname.isEmpty()
                || port <= 0) {
            return;
        }
        final SharedPreferences prefs =
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        final String key = domain.toLowerCase(Locale.ROOT);
        prefs.edit()
                .putString(key + "." + KEY_IP, ip)
                .putInt(key + "." + KEY_PORT, port)
                .putBoolean(key + "." + KEY_DIRECT_TLS, directTls)
                .putString(key + "." + KEY_HOSTNAME, hostname)
                .putLong(key + "." + KEY_TIMESTAMP_MS, System.currentTimeMillis())
                .apply();
    }

    /** Removes the cached endpoint immediately (e.g. after a failed fast-path attempt). */
    public static void invalidate(final Context context, final String domain) {
        if (context == null || domain == null || domain.isEmpty()) {
            return;
        }
        final SharedPreferences prefs =
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        removeRecord(prefs, domain.toLowerCase(Locale.ROOT));
    }

    private static void removeRecord(final SharedPreferences prefs, final String key) {
        prefs.edit()
                .remove(key + "." + KEY_IP)
                .remove(key + "." + KEY_PORT)
                .remove(key + "." + KEY_DIRECT_TLS)
                .remove(key + "." + KEY_HOSTNAME)
                .remove(key + "." + KEY_TIMESTAMP_MS)
                .apply();
    }

    public static class CachedEndpoint {
        private final String ip;
        private final int port;
        private final boolean directTls;
        private final String hostname;
        private final long timestampMs;

        public CachedEndpoint(
                final String ip,
                final int port,
                final boolean directTls,
                final String hostname,
                final long timestampMs) {
            this.ip = ip;
            this.port = port;
            this.directTls = directTls;
            this.hostname = hostname;
            this.timestampMs = timestampMs;
        }

        public String getIp() {
            return ip;
        }

        public int getPort() {
            return port;
        }

        public boolean isDirectTls() {
            return directTls;
        }

        public String getHostname() {
            return hostname;
        }

        public long getTimestampMs() {
            return timestampMs;
        }

        @Override
        public String toString() {
            return ip
                    + ":"
                    + port
                    + " tls:"
                    + directTls
                    + " sni:"
                    + hostname
                    + " age:"
                    + (System.currentTimeMillis() - timestampMs)
                    + "ms";
        }
    }
}