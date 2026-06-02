/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 */

package org.wso2.is.analytics.mau;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link MAUCacheManager}.
 *
 * <p>
 * Uses reflection to reset the singleton state between tests so each
 * test gets a fresh cache.
 */
class MAUCacheManagerTest {

    @BeforeEach
    void resetSingleton() throws Exception {
        // Reset the singleton instance so each test starts clean.
        Field field = MAUCacheManager.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    @Test
    void testRecordLoginAddsEntry() {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        cache.recordLogin("alice@example.com", "example.com");

        Map<String, Long> snapshot = cache.snapshotCurrentMonth();
        String expectedKey = MAUCacheManager.buildKey("alice@example.com", "example.com");

        assertTrue(snapshot.containsKey(expectedKey),
                "Expected cache to contain key for alice@example.com");
        assertTrue(snapshot.get(expectedKey) > 0,
                "Timestamp should be positive");
    }

    @Test
    void testRecordLoginUpdatesTimestamp() throws InterruptedException {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        cache.recordLogin("bob@example.com", "example.com");

        String key = MAUCacheManager.buildKey("bob@example.com", "example.com");
        long firstTimestamp = cache.snapshotCurrentMonth().get(key);

        Thread.sleep(5); // ensure time advances
        cache.recordLogin("bob@example.com", "example.com");
        long secondTimestamp = cache.snapshotCurrentMonth().get(key);

        assertTrue(secondTimestamp >= firstTimestamp,
                "Second login should have a later or equal timestamp");
    }

    @Test
    void testMultipleUsersTrackedIndependently() {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        cache.recordLogin("user1", "t1.com");
        cache.recordLogin("user2", "t1.com");
        cache.recordLogin("user1", "t2.com");

        Map<String, Long> snapshot = cache.snapshotCurrentMonth();
        assertEquals(3, snapshot.size(), "Expected 3 distinct entries");
    }

    @Test
    void testSnapshotIsReadOnly() {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        cache.recordLogin("carol@example.com", "example.com");

        Map<String, Long> snapshot = cache.snapshotCurrentMonth();
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.put("hacked", 123L),
                "Snapshot should be unmodifiable");
    }

    @Test
    void testSnapshotBothMonthsContainsAllEntries() {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        cache.recordLogin("user1", "t1.com");
        cache.recordLogin("user2", "t2.com");

        // Both months snapshot should contain at least current-month entries
        Map<String, Long> both = cache.snapshotBothMonths();
        assertFalse(both.isEmpty(), "Combined snapshot should not be empty");
    }

    @Test
    void testBuildKeyFormat() {
        String key = MAUCacheManager.buildKey("johndoe", "carbon.super");
        assertEquals("johndoe:carbon.super", key);
    }

    @Test
    void testCurrentMonthYearFormat() {
        String my = MAUCacheManager.currentMonthYear();
        // Should be 6 characters: MMYYYY
        assertEquals(6, my.length(), "MMYYYY format should be 6 chars");
        assertTrue(my.matches("\\d{6}"), "Should be all digits");
    }

    @Test
    void testPreviousMonthYearFormat() {
        String my = MAUCacheManager.previousMonthYear();
        assertEquals(6, my.length(), "MMYYYY format should be 6 chars");
    }

    @Test
    void testSizeReflectsEntries() {
        MAUCacheManager cache = MAUCacheManager.getInstance();
        assertEquals(0, cache.size(), "Fresh cache should be empty");
        cache.recordLogin("u1", "t.com");
        cache.recordLogin("u2", "t.com");
        assertTrue(cache.size() >= 2, "Size should reflect entries");
    }
}
