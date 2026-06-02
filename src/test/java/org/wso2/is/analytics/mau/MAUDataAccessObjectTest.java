/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 */

package org.wso2.is.analytics.mau;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.wso2.carbon.identity.core.util.IdentityDatabaseUtil;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/**
 * Integration tests for {@link MAUDataAccessObject} using an in-memory H2
 * database.
 *
 * <p>
 * Mocks {@link IdentityDatabaseUtil#getDBConnection(boolean)} to return H2
 * connections so no real WSO2 IS installation is required.
 */
class MAUDataAccessObjectTest {

    private static final String H2_URL = "jdbc:h2:mem:mau_test;DB_CLOSE_DELAY=-1;MODE=MySQL";

    private Connection conn;
    private MAUDataAccessObject dao;
    private MockedStatic<IdentityDatabaseUtil> mockUtil;

    @BeforeEach
    void setUp() throws Exception {
        // Create a persistent schema connection (kept open so the in-memory DB stays alive).
        conn = DriverManager.getConnection(H2_URL, "sa", "");
        createSchema(conn);
        dao = new MAUDataAccessObject();

        // Mock IdentityDatabaseUtil to return a fresh, non-auto-commit connection per call.
        // Each DAO call uses try-with-resources (closes the connection when done), so every
        // call must get its own connection from the same in-memory DB URL.
        mockUtil = mockStatic(IdentityDatabaseUtil.class);
        mockUtil.when(() -> IdentityDatabaseUtil.getDBConnection(anyBoolean()))
                .thenAnswer(inv -> {
                    Connection c = DriverManager.getConnection(H2_URL, "sa", "");
                    c.setAutoCommit(false);
                    return c;
                });
        mockUtil.when(() -> IdentityDatabaseUtil.commitTransaction(any(Connection.class)))
                .thenAnswer(invocation -> {
                    Connection c = invocation.getArgument(0);
                    c.commit();
                    return null;
                });
    }

    @AfterEach
    void tearDown() throws Exception {
        mockUtil.close();
        try (Statement st = conn.createStatement()) {
            st.execute("DROP ALL OBJECTS");
        }
        conn.close();
    }

    // ──────────────────────────── Tests ────────────────────────────────────

    @Test
    void testBatchUpsertInsertNewRows() throws Exception {
        Map<String, Long> entries = new HashMap<>();
        entries.put("alice:example.com", System.currentTimeMillis());
        entries.put("bob:example.com", System.currentTimeMillis());

        dao.batchUpsertLogins(entries, "022025");

        long count = queryCount("SELECT COUNT(*) FROM IDN_MAU_TRACKING WHERE MONTH_YEAR='022025'");
        assertEquals(2, count, "Should have inserted 2 rows");
    }

    @Test
    void testBatchUpsertUpdatesLastLogin() throws Exception {
        long originalTime = 1_000_000L;
        Map<String, Long> first = new HashMap<>();
        first.put("alice:example.com", originalTime);
        dao.batchUpsertLogins(first, "022025");

        long laterTime = originalTime + 60_000L;
        Map<String, Long> second = new HashMap<>();
        second.put("alice:example.com", laterTime);
        dao.batchUpsertLogins(second, "022025");

        long stored = queryLong(
                "SELECT LAST_LOGIN FROM IDN_MAU_TRACKING " +
                        "WHERE USER_ID='alice' AND TENANT_DOMAIN='example.com' AND MONTH_YEAR='022025'");
        // GREATEST() should keep the larger value
        assertTrue(stored >= laterTime, "LAST_LOGIN should be updated to latest timestamp");
    }

    @Test
    void testEmptyBatchUpsertIsNoop() {
        assertDoesNotThrow(() -> dao.batchUpsertLogins(new HashMap<>(), "022025"),
                "Empty flush should not throw");
    }

    @Test
    void testSummarizeAndStoreMAU() throws Exception {
        // Insert some tracking rows
        Map<String, Long> entries = new HashMap<>();
        entries.put("u1:corp.com", System.currentTimeMillis());
        entries.put("u2:corp.com", System.currentTimeMillis());
        entries.put("u3:corp.com", System.currentTimeMillis());
        dao.batchUpsertLogins(entries, "012025");

        int mau = dao.summarizeAndStoreMAU("corp.com", "012025");
        assertEquals(3, mau, "MAU count should be 3 distinct users");

        long summaryCount = queryCount(
                "SELECT COUNT(*) FROM IDN_MAU_SUMMARY WHERE TENANT_DOMAIN='corp.com' AND MONTH_YEAR='012025'");
        assertEquals(1, summaryCount, "Summary row should exist");
    }

    @Test
    void testGetMAUSummaryCount() throws Exception {
        Map<String, Long> entries = new HashMap<>();
        entries.put("u1:acme.com", System.currentTimeMillis());
        dao.batchUpsertLogins(entries, "012025");
        dao.summarizeAndStoreMAU("acme.com", "012025");

        int count = dao.getMAUSummaryCount("acme.com", "012025");
        assertEquals(1, count);
    }

    @Test
    void testGetMAUSummaryCountReturnsNegativeOneWhenMissing() throws Exception {
        int count = dao.getMAUSummaryCount("nonexistent.com", "012025");
        assertEquals(-1, count, "Should return -1 when no summary exists");
    }

    @Test
    void testGetDistinctTenants() throws Exception {
        Map<String, Long> entries = new HashMap<>();
        entries.put("u1:alpha.com", System.currentTimeMillis());
        entries.put("u1:beta.com", System.currentTimeMillis());
        dao.batchUpsertLogins(entries, "032025");

        List<String> tenants = dao.getDistinctTenants("032025");
        assertEquals(2, tenants.size(), "Should find 2 distinct tenants");
        assertTrue(tenants.contains("alpha.com"));
        assertTrue(tenants.contains("beta.com"));
    }

    @Test
    void testGetTotalSystemMAU() throws Exception {
        // Seed two tenants with known MAU counts.
        Map<String, Long> t1 = new HashMap<>();
        t1.put("u1:alpha.com", System.currentTimeMillis());
        t1.put("u2:alpha.com", System.currentTimeMillis());
        dao.batchUpsertLogins(t1, "042025");
        dao.summarizeAndStoreMAU("alpha.com", "042025");  // MAU = 2

        Map<String, Long> t2 = new HashMap<>();
        t2.put("u1:beta.com", System.currentTimeMillis());
        dao.batchUpsertLogins(t2, "042025");
        dao.summarizeAndStoreMAU("beta.com", "042025");   // MAU = 1

        int total = dao.getTotalSystemMAU("042025");
        assertEquals(3, total, "System MAU should be sum across all tenants");
    }

    @Test
    void testGetTotalSystemMAUReturnsZeroWhenNoData() throws Exception {
        int total = dao.getTotalSystemMAU("122099");
        assertEquals(0, total, "Should return 0 when no summary rows exist");
    }

    @Test
    void testGetAllTenantsMAUSummary() throws Exception {
        // alpha.com: 3 users, beta.com: 1 user
        Map<String, Long> entries = new HashMap<>();
        entries.put("u1:alpha.com", System.currentTimeMillis());
        entries.put("u2:alpha.com", System.currentTimeMillis());
        entries.put("u3:alpha.com", System.currentTimeMillis());
        entries.put("u1:beta.com",  System.currentTimeMillis());
        dao.batchUpsertLogins(entries, "052025");
        dao.summarizeAndStoreMAU("alpha.com", "052025");
        dao.summarizeAndStoreMAU("beta.com",  "052025");

        Map<String, Integer> summary = dao.getAllTenantsMAUSummary("052025");

        assertEquals(2, summary.size(), "Should have 2 tenants in summary");
        assertEquals(3, summary.get("alpha.com"), "alpha.com MAU should be 3");
        assertEquals(1, summary.get("beta.com"),  "beta.com MAU should be 1");

        // Verify order: highest MAU first.
        String first = summary.keySet().iterator().next();
        assertEquals("alpha.com", first, "alpha.com should be first (highest MAU)");
    }

    @Test
    void testGetAllTenantsMAUSummaryReturnsEmptyWhenNoData() throws Exception {
        Map<String, Integer> summary = dao.getAllTenantsMAUSummary("122099");
        assertTrue(summary.isEmpty(), "Should return empty map when no data exists");
    }

    // ──────────────────────────── Helpers ──────────────────────────────────

    private static void createSchema(Connection c) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute(
                    "CREATE TABLE IF NOT EXISTS IDN_MAU_TRACKING (" +
                            "  ID BIGINT NOT NULL AUTO_INCREMENT," +
                            "  USER_ID VARCHAR(255) NOT NULL," +
                            "  TENANT_DOMAIN VARCHAR(255) NOT NULL," +
                            "  MONTH_YEAR CHAR(6) NOT NULL," +
                            "  LAST_LOGIN BIGINT NOT NULL," +
                            "  PRIMARY KEY (ID)," +
                            "  UNIQUE KEY UK_MAU_TRACK (USER_ID, TENANT_DOMAIN, MONTH_YEAR)" +
                            ")");
            st.execute(
                    "CREATE TABLE IF NOT EXISTS IDN_MAU_SUMMARY (" +
                            "  ID BIGINT NOT NULL AUTO_INCREMENT," +
                            "  TENANT_DOMAIN VARCHAR(255) NOT NULL," +
                            "  MONTH_YEAR CHAR(6) NOT NULL," +
                            "  MAU_COUNT INT NOT NULL," +
                            "  CREATED_AT BIGINT NOT NULL," +
                            "  PRIMARY KEY (ID)," +
                            "  UNIQUE KEY UK_MAU_SUMMARY (TENANT_DOMAIN, MONTH_YEAR)" +
                            ")");
        }
        c.setAutoCommit(false);
    }

    private long queryCount(String sql) throws Exception {
        try (Statement st = conn.createStatement();
                java.sql.ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private long queryLong(String sql) throws Exception {
        try (Statement st = conn.createStatement();
                java.sql.ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
