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
import org.wso2.carbon.identity.core.util.IdentityDatabaseUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Data Access Object for the MAU tracking tables.
 *
 * <p>
 * Tables used:
 * <ul>
 * <li>{@code IDN_MAU_TRACKING} – one row per user per month, retained 60
 * days</li>
 * <li>{@code IDN_MAU_SUMMARY} – aggregated monthly counts, retained
 * indefinitely</li>
 * </ul>
 *
 * <p>
 * The class obtains JDBC connections via {@link IdentityDatabaseUtil} so that
 * it runs
 * within the same identity data source that WSO2 IS manages.
 */
public class MAUDataAccessObject {

    private static final Logger LOG = LoggerFactory.getLogger(MAUDataAccessObject.class);

    // ──────────────────────────── SQL ──────────────────────────────────────

    /**
     * Upsert: insert a new row or update LAST_LOGIN if the row already exists.
     * Works for MySQL/MariaDB. For other DBs the component adapts at runtime.
     */
    private static final String SQL_UPSERT_TRACKING = "INSERT INTO IDN_MAU_TRACKING (USER_ID, TENANT_DOMAIN, MONTH_YEAR, LAST_LOGIN) "
            +
            "VALUES (?, ?, ?, ?) " +
            "ON DUPLICATE KEY UPDATE LAST_LOGIN = GREATEST(LAST_LOGIN, VALUES(LAST_LOGIN))";

    /** Delete tracking rows whose month start is older than N days from today. */
    private static final String SQL_PURGE_TRACKING = "DELETE FROM IDN_MAU_TRACKING WHERE MONTH_YEAR = ?";

    /** Count distinct users for a given tenant and month. */
    private static final String SQL_COUNT_MAU = "SELECT COUNT(DISTINCT USER_ID) FROM IDN_MAU_TRACKING " +
            "WHERE TENANT_DOMAIN = ? AND MONTH_YEAR = ?";

    /** Upsert the monthly summary. */
    private static final String SQL_UPSERT_SUMMARY = "INSERT INTO IDN_MAU_SUMMARY (TENANT_DOMAIN, MONTH_YEAR, MAU_COUNT, CREATED_AT) "
            +
            "VALUES (?, ?, ?, ?) " +
            "ON DUPLICATE KEY UPDATE MAU_COUNT = VALUES(MAU_COUNT), CREATED_AT = VALUES(CREATED_AT)";

    /** Retrieve maU count from summary table. */
    private static final String SQL_GET_SUMMARY_COUNT = "SELECT MAU_COUNT FROM IDN_MAU_SUMMARY " +
            "WHERE TENANT_DOMAIN = ? AND MONTH_YEAR = ?";

    /** Distinct tenants present in the tracking table for a given month. */
    private static final String SQL_DISTINCT_TENANTS =
            "SELECT DISTINCT TENANT_DOMAIN FROM IDN_MAU_TRACKING WHERE MONTH_YEAR = ?";

    /** Sum of MAU counts across all tenants for a given month (system-level MAU). */
    private static final String SQL_TOTAL_SYSTEM_MAU =
            "SELECT COALESCE(SUM(MAU_COUNT), 0) FROM IDN_MAU_SUMMARY WHERE MONTH_YEAR = ?";

    /** Per-tenant MAU counts from the summary table, ordered descending by count. */
    private static final String SQL_ALL_TENANTS_SUMMARY =
            "SELECT TENANT_DOMAIN, MAU_COUNT FROM IDN_MAU_SUMMARY " +
            "WHERE MONTH_YEAR = ? ORDER BY MAU_COUNT DESC";

    // ──────────────────────────── Public API ───────────────────────────────

    /**
     * Flushes in-memory cache entries to {@code IDN_MAU_TRACKING} in a single
     * batch transaction.
     *
     * @param entries   map of {@code "userId:tenantDomain" → lastLoginMillis}
     * @param monthYear MMYYYY string for the target month
     * @throws MAUDataAccessException on any SQL failure
     */
    public void batchUpsertLogins(Map<String, Long> entries, String monthYear)
            throws MAUDataAccessException {

        if (entries == null || entries.isEmpty()) {
            LOG.debug("[MAU-DAO] Nothing to flush for month {}.", monthYear);
            return;
        }

        Connection conn = null;
        try {
            conn = IdentityDatabaseUtil.getDBConnection(false);
            conn.setAutoCommit(false);

            try (PreparedStatement ps = conn.prepareStatement(SQL_UPSERT_TRACKING)) {
                for (Map.Entry<String, Long> entry : entries.entrySet()) {
                    // Use lastIndexOf so that userIds containing ':' are handled correctly.
                    // Tenant domains are RFC-1123 hostnames and never contain ':'.
                    String key = entry.getKey();
                    int sep = key.lastIndexOf(MAUCacheManager.KEY_SEPARATOR);
                    if (sep <= 0 || sep == key.length() - 1) {
                        LOG.warn("[MAU-DAO] Skipping malformed cache key: {}", key);
                        continue;
                    }
                    ps.setString(1, key.substring(0, sep));  // USER_ID
                    ps.setString(2, key.substring(sep + 1)); // TENANT_DOMAIN
                    ps.setString(3, monthYear);
                    ps.setLong(4, entry.getValue());
                    ps.addBatch();
                }
                int[] results = ps.executeBatch();
                conn.commit();
                LOG.info("[MAU-DAO] Flushed {} entries to IDN_MAU_TRACKING for month {}.",
                        results.length, monthYear);
            }

        } catch (SQLException e) {
            IdentityDatabaseUtil.rollbackTransaction(conn);
            throw new MAUDataAccessException(
                    "Failed to batch-upsert MAU tracking entries for month " + monthYear, e);
        } finally {
            IdentityDatabaseUtil.closeConnection(conn);
        }
    }

    /**
     * Deletes all {@code IDN_MAU_TRACKING} rows for months older than
     * {@code maxAgeDays} from today.
     *
     * @param maxAgeDays entries older than this many days are deleted
     * @throws MAUDataAccessException on any SQL failure
     */
    public void purgeOldEntries(int maxAgeDays) throws MAUDataAccessException {

        // Build the list of MMYYYY strings that are now expired.
        List<String> expiredMonths = buildExpiredMonthList(maxAgeDays);
        if (expiredMonths.isEmpty()) {
            return;
        }

        Connection conn = null;
        try {
            conn = IdentityDatabaseUtil.getDBConnection(false);
            conn.setAutoCommit(false);

            try (PreparedStatement ps = conn.prepareStatement(SQL_PURGE_TRACKING)) {
                for (String month : expiredMonths) {
                    ps.setString(1, month);
                    ps.addBatch();
                }
                int[] results = ps.executeBatch();
                conn.commit();
                LOG.info("[MAU-DAO] Purged rows for {} expired month(s): {}", results.length, expiredMonths);
            }

        } catch (SQLException e) {
            IdentityDatabaseUtil.rollbackTransaction(conn);
            throw new MAUDataAccessException("Failed to purge old MAU tracking entries.", e);
        } finally {
            IdentityDatabaseUtil.closeConnection(conn);
        }
    }

    /**
     * Calculates MAU for the given tenant and month and stores the result in
     * {@code IDN_MAU_SUMMARY}.
     *
     * @param tenantDomain tenant domain
     * @param monthYear    MMYYYY string
     * @return the calculated MAU count
     * @throws MAUDataAccessException on any SQL failure
     */
    public int summarizeAndStoreMAU(String tenantDomain, String monthYear)
            throws MAUDataAccessException {

        int mauCount = 0;
        Connection conn = null;
        try {
            conn = IdentityDatabaseUtil.getDBConnection(false);
            conn.setAutoCommit(false);

            // Step 1: count distinct users
            try (PreparedStatement ps = conn.prepareStatement(SQL_COUNT_MAU)) {
                ps.setString(1, tenantDomain);
                ps.setString(2, monthYear);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        mauCount = rs.getInt(1);
                    }
                }
            }

            // Step 2: upsert into summary table
            try (PreparedStatement ps = conn.prepareStatement(SQL_UPSERT_SUMMARY)) {
                ps.setString(1, tenantDomain);
                ps.setString(2, monthYear);
                ps.setInt(3, mauCount);
                ps.setLong(4, System.currentTimeMillis());
                ps.executeUpdate();
            }

            conn.commit();
            LOG.info("[MAU-DAO] Summarized MAU for tenant={} month={}: count={}.",
                    tenantDomain, monthYear, mauCount);

        } catch (SQLException e) {
            IdentityDatabaseUtil.rollbackTransaction(conn);
            throw new MAUDataAccessException(
                    "Failed to summarize MAU for tenant " + tenantDomain, e);
        } finally {
            IdentityDatabaseUtil.closeConnection(conn);
        }

        return mauCount;
    }

    /**
     * Reads the MAU count from the summary table.
     *
     * @param tenantDomain tenant domain
     * @param monthYear    MMYYYY string
     * @return MAU count, or {@code -1} if no summary row exists yet
     * @throws MAUDataAccessException on any SQL failure
     */
    public int getMAUSummaryCount(String tenantDomain, String monthYear)
            throws MAUDataAccessException {

        try (Connection conn = IdentityDatabaseUtil.getDBConnection(true);
                PreparedStatement ps = conn.prepareStatement(SQL_GET_SUMMARY_COUNT)) {

            ps.setString(1, tenantDomain);
            ps.setString(2, monthYear);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }

        } catch (SQLException e) {
            throw new MAUDataAccessException(
                    "Failed to read MAU summary for tenant " + tenantDomain, e);
        }
    }

    /**
     * Returns the distinct tenant domains that have login data for the given month.
     *
     * @param monthYear MMYYYY string
     * @return list of tenant domain strings
     * @throws MAUDataAccessException on any SQL failure
     */
    public List<String> getDistinctTenants(String monthYear) throws MAUDataAccessException {

        List<String> tenants = new ArrayList<>();
        try (Connection conn = IdentityDatabaseUtil.getDBConnection(true);
                PreparedStatement ps = conn.prepareStatement(SQL_DISTINCT_TENANTS)) {

            ps.setString(1, monthYear);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tenants.add(rs.getString(1));
                }
            }

        } catch (SQLException e) {
            throw new MAUDataAccessException(
                    "Failed to query distinct tenants for month " + monthYear, e);
        }
        return tenants;
    }

    /**
     * Returns the total system-level MAU for the given month by summing
     * {@code MAU_COUNT} across all tenants in {@code IDN_MAU_SUMMARY}.
     *
     * <p>This is useful for platform-level reporting: how many unique users
     * logged in across the entire deployment in a given month.
     *
     * @param monthYear MMYYYY string (e.g. "022026")
     * @return total MAU across all tenants, or {@code 0} if no data exists
     * @throws MAUDataAccessException on any SQL failure
     */
    public int getTotalSystemMAU(String monthYear) throws MAUDataAccessException {
        try (Connection conn = IdentityDatabaseUtil.getDBConnection(true);
                PreparedStatement ps = conn.prepareStatement(SQL_TOTAL_SYSTEM_MAU)) {

            ps.setString(1, monthYear);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }

        } catch (SQLException e) {
            throw new MAUDataAccessException(
                    "Failed to query total system MAU for month " + monthYear, e);
        }
    }

    /**
     * Returns the MAU count for every tenant that has a summary row for the
     * given month, ordered by count descending.
     *
     * <p>Use this for a per-tenant breakdown (tenant-level MAU) or to identify
     * the most active tenants for a given month.
     *
     * @param monthYear MMYYYY string
     * @return ordered map of {@code tenantDomain → mauCount}; empty if no data
     * @throws MAUDataAccessException on any SQL failure
     */
    public Map<String, Integer> getAllTenantsMAUSummary(String monthYear)
            throws MAUDataAccessException {

        Map<String, Integer> result = new LinkedHashMap<>();
        try (Connection conn = IdentityDatabaseUtil.getDBConnection(true);
                PreparedStatement ps = conn.prepareStatement(SQL_ALL_TENANTS_SUMMARY)) {

            ps.setString(1, monthYear);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1), rs.getInt(2));
                }
            }

        } catch (SQLException e) {
            throw new MAUDataAccessException(
                    "Failed to query all-tenants MAU summary for month " + monthYear, e);
        }
        return result;
    }

    // ──────────────────────────── Helpers ──────────────────────────────────

    /**
     * Builds a list of MMYYYY month strings that are older than {@code maxAgeDays}.
     * Walks backwards from today by month until the resulting month-start would be
     * older than the threshold.
     */
    private static List<String> buildExpiredMonthList(int maxAgeDays) {
        List<String> result = new ArrayList<>();
        LocalDate today = LocalDate.now();
        LocalDate threshold = today.minusDays(maxAgeDays);

        // Go back up to 24 months as a safety bound
        for (int i = 1; i <= 24; i++) {
            LocalDate candidate = today.minusMonths(i).with(TemporalAdjusters.firstDayOfMonth());
            if (candidate.isBefore(threshold) || candidate.isEqual(threshold)) {
                result.add(String.format("%02d%04d",
                        candidate.getMonthValue(), candidate.getYear()));
            }
        }
        return result;
    }
}
