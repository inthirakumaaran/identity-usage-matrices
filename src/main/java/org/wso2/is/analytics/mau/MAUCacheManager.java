/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in
 * writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS
 * OF ANY KIND, either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */

package org.wso2.is.analytics.mau;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Singleton in-memory cache manager for MAU tracking.
 *
 * <p>Uses a <em>single</em> {@link ConcurrentHashMap} whose keys encode both
 * the user identity and the calendar month:
 * <pre>
 *   cache key = userId + KEY_SEPARATOR + tenantDomain + MONTH_SEPARATOR + MMYYYY
 *   value     = last-login epoch milliseconds (long)
 * </pre>
 *
 * <p>Because the month is embedded in the key, each user has at most one entry
 * per calendar month. This is simpler than a dual odd/even-map strategy: there
 * is no parity logic anywhere in the flush path. The flush task calls
 * {@link #snapshotGroupedByMonth()} to obtain per-month partitions for DB writes,
 * and {@link #purgeExpiredEntries(int)} removes stale entries by comparing the
 * MMYYYY suffix against a computed expiry threshold.
 *
 * <p>All public snapshot methods strip the month suffix so callers receive the
 * {@code userId:tenantDomain → lastLoginMillis} format that
 * {@link MAUDataAccessObject} expects.
 */
public final class MAUCacheManager {

    private static final Logger LOG = LoggerFactory.getLogger(MAUCacheManager.class);

    /** Separator between userId and tenantDomain ({@code ":"}) . */
    public static final String KEY_SEPARATOR = ":";

    /**
     * Separator between the {@code userId:tenantDomain} portion and the
     * MMYYYY month tag in the full internal cache key ({@code "|"}).
     */
    public static final String MONTH_SEPARATOR = "|";

    /** Single map: fullKey → last-login epoch ms. */
    private final ConcurrentHashMap<String, Long> cache = new ConcurrentHashMap<>();

    // ──────────────────────────── Singleton ────────────────────────────────

    private static volatile MAUCacheManager instance;

    private MAUCacheManager() {}

    /** Returns the singleton instance (double-checked locking). */
    public static MAUCacheManager getInstance() {
        if (instance == null) {
            synchronized (MAUCacheManager.class) {
                if (instance == null) {
                    instance = new MAUCacheManager();
                }
            }
        }
        return instance;
    }

    // ──────────────────────────── Public API ───────────────────────────────

    /**
     * Records a successful login for the given user in the current month's cache slot.
     * Only the latest timestamp is retained per user per month.
     *
     * @param userId       user identifier (e.g. "john@example.com")
     * @param tenantDomain tenant domain (e.g. "carbon.super")
     */
    public void recordLogin(String userId, String tenantDomain) {
        String key = cacheKey(userId, tenantDomain, currentMonthYear());
        long now = System.currentTimeMillis();
        // merge keeps the maximum (latest) timestamp across concurrent calls.
        cache.merge(key, now, Math::max);
        if (LOG.isDebugEnabled()) {
            LOG.debug("[MAU] Recorded login: key={}, ts={}", key, now);
        }
    }

    /**
     * Returns a read-only snapshot of the current month's entries.
     * The MMYYYY suffix is stripped; keys are in {@code userId:tenantDomain} format.
     *
     * @return unmodifiable {@code userId:tenantDomain → lastLoginMillis}
     */
    public Map<String, Long> snapshotCurrentMonth() {
        String suffix = MONTH_SEPARATOR + currentMonthYear();
        return cache.entrySet().stream()
                .filter(e -> e.getKey().endsWith(suffix))
                .collect(Collectors.collectingAndThen(
                        Collectors.toMap(
                                e -> e.getKey().substring(0, e.getKey().lastIndexOf(MONTH_SEPARATOR)),
                                Map.Entry::getValue),
                        Collections::unmodifiableMap));
    }

    /**
     * Returns a read-only snapshot of all cached months merged into one map.
     * Where the same user appears in multiple months, the most recent timestamp wins.
     * The MMYYYY suffix is stripped; keys are in {@code userId:tenantDomain} format.
     *
     * @return unmodifiable {@code userId:tenantDomain → lastLoginMillis}
     */
    public Map<String, Long> snapshotBothMonths() {
        Map<String, Long> result = new HashMap<>();
        for (Map.Entry<String, Long> e : cache.entrySet()) {
            result.merge(stripMonth(e.getKey()), e.getValue(), Math::max);
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Returns a snapshot of all entries partitioned by MMYYYY month.
     * Within each partition the MMYYYY suffix is stripped so values are in
     * {@code userId:tenantDomain → lastLoginMillis} format ready for the DAO.
     *
     * <p>Used by {@link MAUFlushTask} to route each month's data to the correct
     * DB partition without any parity or current-month logic.
     *
     * @return {@code MMYYYY → (userId:tenantDomain → lastLoginMillis)}
     */
    public Map<String, Map<String, Long>> snapshotGroupedByMonth() {
        Map<String, Map<String, Long>> result = new HashMap<>();
        for (Map.Entry<String, Long> e : cache.entrySet()) {
            String fullKey = e.getKey();
            int sep = fullKey.lastIndexOf(MONTH_SEPARATOR);
            if (sep <= 0) {
                LOG.warn("[MAU] Malformed cache key (missing month suffix): {}", fullKey);
                continue;
            }
            String month  = fullKey.substring(sep + 1);
            String daoKey = fullKey.substring(0, sep);
            result.computeIfAbsent(month, k -> new HashMap<>()).put(daoKey, e.getValue());
        }
        return result;
    }

    /**
     * Removes entries whose MMYYYY month started more than {@code maxAgeDays}
     * days ago.  Called by the flush scheduler on each cycle.
     *
     * @param maxAgeDays maximum number of days a month's entries are retained
     */
    public void purgeExpiredEntries(int maxAgeDays) {
        Set<String> expiredMonths = buildExpiredMonthSet(maxAgeDays);
        if (expiredMonths.isEmpty()) {
            return;
        }
        int[] removed = {0};
        cache.entrySet().removeIf(e -> {
            int sep = e.getKey().lastIndexOf(MONTH_SEPARATOR);
            if (sep <= 0) return false;
            String month = e.getKey().substring(sep + 1);
            if (expiredMonths.contains(month)) {
                removed[0]++;
                return true;
            }
            return false;
        });
        if (removed[0] > 0) {
            LOG.info("[MAU] Purged {} expired cache entries (months: {}).",
                     removed[0], expiredMonths);
        }
    }

    /** Total number of entries across all cached months (for monitoring). */
    public int size() {
        return cache.size();
    }

    // ──────────────────────────── Static helpers ────────────────────────────

    /**
     * Builds the DAO-facing key (no month suffix).
     * This is the {@code userId:tenantDomain} format expected by
     * {@link MAUDataAccessObject#batchUpsertLogins}.
     */
    public static String buildKey(String userId, String tenantDomain) {
        return userId + KEY_SEPARATOR + tenantDomain;
    }

    /** Returns the current month-year string in {@code MMYYYY} format, e.g. {@code "022026"}. */
    public static String currentMonthYear() {
        return LocalDate.now().format(DateTimeFormatter.ofPattern("MMyyyy"));
    }

    /** Returns the previous calendar month in {@code MMYYYY} format. */
    public static String previousMonthYear() {
        return LocalDate.now().minusMonths(1).format(DateTimeFormatter.ofPattern("MMyyyy"));
    }

    /** Builds the full internal cache key, including the month suffix. */
    private static String cacheKey(String userId, String tenantDomain, String monthYear) {
        return buildKey(userId, tenantDomain) + MONTH_SEPARATOR + monthYear;
    }

    /** Strips the {@code |MMYYYY} suffix from a full cache key. */
    private static String stripMonth(String fullKey) {
        int sep = fullKey.lastIndexOf(MONTH_SEPARATOR);
        return (sep > 0) ? fullKey.substring(0, sep) : fullKey;
    }

    /**
     * Returns the set of MMYYYY month strings whose first day is older than
     * {@code maxAgeDays} days from today.  Scans up to 24 months back.
     */
    private static Set<String> buildExpiredMonthSet(int maxAgeDays) {
        LocalDate today     = LocalDate.now();
        LocalDate threshold = today.minusDays(maxAgeDays);
        Set<String> expired = ConcurrentHashMap.newKeySet();
        for (int i = 1; i <= 24; i++) {
            LocalDate candidate = today.minusMonths(i).withDayOfMonth(1);
            if (!candidate.isAfter(threshold)) {
                expired.add(String.format("%02d%04d",
                        candidate.getMonthValue(), candidate.getYear()));
            }
        }
        return expired;
    }
}
