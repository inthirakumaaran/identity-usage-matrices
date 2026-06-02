/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package org.wso2.is.analytics.mau;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Scheduled task that periodically flushes the in-memory MAU cache to the
 * {@code IDN_MAU_TRACKING} database table.
 *
 * <p>On each invocation the task:
 * <ol>
 *   <li>Calls {@link MAUCacheManager#snapshotGroupedByMonth()} to obtain all
 *       cached entries partitioned by MMYYYY month, then writes each partition
 *       to the DB as a batch upsert.</li>
 *   <li>Triggers {@link MAUCacheManager#purgeExpiredEntries(int)} to evict stale
 *       in-memory entries.</li>
 *   <li>On the last day of the month at 23:xx UTC, triggers
 *       {@link MAUMonthlyAggregationTask} once per month.</li>
 * </ol>
 *
 * <p>Because {@link MAUCacheManager} now embeds the month in every cache key,
 * there is no parity logic here: data is routed to the correct DB partition
 * regardless of which month it was collected in.
 */
public class MAUFlushTask implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(MAUFlushTask.class);

    private final MAUDataAccessObject dao;
    private final MAUMonthlyAggregationTask aggregationTask;

    /**
     * MMYYYY of the last month for which month-end aggregation was triggered.
     * Prevents re-triggering within the same month-end window.
     */
    private final AtomicReference<String> lastAggregatedMonth = new AtomicReference<>("");

    public MAUFlushTask(MAUDataAccessObject dao, MAUMonthlyAggregationTask aggregationTask) {
        this.dao = dao;
        this.aggregationTask = aggregationTask;
    }

    @Override
    public void run() {
        LOG.debug("[MAU-Flush] Starting flush cycle.");
        try {
            flushAll();
            MAUCacheManager.getInstance().purgeExpiredEntries(MAUTrackingConfig.getCacheRetentionDays());

            if (isMonthEndFlushTime() && !hasAggregatedThisMonth()) {
                LOG.info("[MAU-Flush] Month-end detected. Triggering aggregation.");
                aggregationTask.run();
                lastAggregatedMonth.set(MAUCacheManager.currentMonthYear());
            }
        } catch (Exception e) {
            LOG.error("[MAU-Flush] Unexpected error during flush cycle.", e);
        }
    }

    // ──────────────────────────── Helpers ──────────────────────────────────

    /**
     * Snapshots all cached entries grouped by MMYYYY month, then flushes each
     * partition to the DB.  Handles both the current and any retained previous
     * month automatically — no parity logic required.
     */
    private void flushAll() {
        Map<String, Map<String, Long>> byMonth =
                MAUCacheManager.getInstance().snapshotGroupedByMonth();

        if (byMonth.isEmpty()) {
            LOG.debug("[MAU-Flush] Cache empty; nothing to flush.");
            return;
        }

        for (Map.Entry<String, Map<String, Long>> entry : byMonth.entrySet()) {
            String monthYear = entry.getKey();
            Map<String, Long> snapshot = entry.getValue();
            try {
                dao.batchUpsertLogins(snapshot, monthYear);
            } catch (MAUDataAccessException e) {
                LOG.error("[MAU-Flush] Flush failed for month {}.", monthYear, e);
            }
        }
    }

    /**
     * Returns {@code true} when it is the last calendar day of the month and
     * the current UTC hour is 23 (23:00–23:59 UTC).
     */
    private static boolean isMonthEndFlushTime() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int lastDay = now.toLocalDate().lengthOfMonth();
        return now.getDayOfMonth() == lastDay && now.getHour() == 23;
    }

    private boolean hasAggregatedThisMonth() {
        return MAUCacheManager.currentMonthYear().equals(lastAggregatedMonth.get());
    }
}
