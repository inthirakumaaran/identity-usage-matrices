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

import java.util.List;

/**
 * Month-end aggregation task.
 *
 * <p>
 * Responsibilities:
 * <ol>
 * <li>For each tenant with login data in the previous month, calculate the MAU
 * count and store it in {@code IDN_MAU_SUMMARY}.</li>
 * <li>Publish the aggregated count to WSO2 central via
 * {@link MAUDataPublisher}.</li>
 * <li>Purge {@code IDN_MAU_TRACKING} rows older than 60 days.</li>
 * </ol>
 *
 * <p>
 * This task is triggered by {@link MAUFlushTask} once per month in the
 * last-day 23:xx UTC window, and can also be triggered manually via JMX.
 */
public class MAUMonthlyAggregationTask implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(MAUMonthlyAggregationTask.class);

    // DB retention days are read from MAUTrackingConfig at run-time (default 60).

    private final MAUDataAccessObject dao;

    public MAUMonthlyAggregationTask(MAUDataAccessObject dao) {
        this.dao = dao;
    }

    @Override
    public void run() {
        String previousMonth = MAUCacheManager.previousMonthYear();
        LOG.info("[MAU-Agg] Starting monthly aggregation for month={}.", previousMonth);

        try {
            aggregateAndPublish(previousMonth);
        } catch (Exception e) {
            LOG.error("[MAU-Agg] Aggregation failed for month={}.", previousMonth, e);
        }

        try {
            dao.purgeOldEntries(MAUTrackingConfig.getDbRetentionDays());
        } catch (MAUDataAccessException e) {
            LOG.error("[MAU-Agg] Purge of old DB entries failed.", e);
        }
    }

    // ──────────────────────────── Helpers ──────────────────────────────────

    private void aggregateAndPublish(String monthYear) throws MAUDataAccessException {
        List<String> tenants = dao.getDistinctTenants(monthYear);
        LOG.info("[MAU-Agg] Found {} tenant(s) with activity for month={}.",
                tenants.size(), monthYear);

        for (String tenant : tenants) {
            try {
                int mauCount = dao.summarizeAndStoreMAU(tenant, monthYear);
                LOG.info("[MAU-Agg] tenant={} month={} MAU={}.", tenant, monthYear, mauCount);
            } catch (MAUDataAccessException e) {
                // Log per-tenant failure but continue processing remaining tenants.
                LOG.error("[MAU-Agg] Failed to summarize/publish for tenant={}.", tenant, e);
            }
        }
    }
}
