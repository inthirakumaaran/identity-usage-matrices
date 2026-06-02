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
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.wso2.carbon.identity.application.authentication.framework.model.AuthenticatedUser;
import org.wso2.carbon.identity.event.IdentityEventException;
import org.wso2.carbon.identity.event.event.Event;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link MAULoginEventHandler}.
 *
 * <p>Verifies that:
 * <ul>
 * <li>Non-{@code AUTHENTICATION_SUCCESS} events are ignored.</li>
 * <li>The cache is updated asynchronously on a success event.</li>
 * <li>Missing userName/tenantDomain are handled gracefully.</li>
 * <li>The login thread is never blocked (async assertion).</li>
 * </ul>
 */
class MAULoginEventHandlerTest {

    private MAULoginEventHandler handler;
    private ScheduledExecutorService scheduler;
    private AutoCloseable mocks;

    @Mock
    private MAUFlushTask mockFlushTask;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        // Provide a real scheduler and a mock flush task; the scheduler is never
        // actually started in these tests because init() is not called.
        scheduler = Executors.newSingleThreadScheduledExecutor();
        handler = new MAULoginEventHandler(scheduler, mockFlushTask);

        // Reset cache singleton so each test starts with an empty cache.
        Field field = MAUCacheManager.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        handler.shutdown();
        scheduler.shutdownNow();
        mocks.close();
    }

    @Test
    void testHandlerNameIsCorrect() {
        assertEquals("mauLoginEventHandler", handler.getName());
    }

    @Test
    void testNonAuthSuccessEventIsIgnored() throws IdentityEventException, InterruptedException {
        Event event = buildEvent("PRE_AUTHENTICATION", "alice", "example.com");
        handler.handleEvent(event);

        TimeUnit.MILLISECONDS.sleep(100);

        assertEquals(0, MAUCacheManager.getInstance().size(),
                "Non-success event should not populate cache");
    }

    @Test
    void testNullEventIsIgnored() throws IdentityEventException {
        assertDoesNotThrow(() -> handler.handleEvent(null),
                "Null event should not throw");
    }

    @Test
    void testAuthSuccessUpdatesCache() throws IdentityEventException, InterruptedException {
        Event event = buildEvent("AUTHENTICATION_SUCCESS", "bob@corp.com", "corp.com");
        handler.handleEvent(event);

        TimeUnit.MILLISECONDS.sleep(300);

        String key = MAUCacheManager.buildKey("bob@corp.com", "corp.com");
        Map<String, Long> snapshot = MAUCacheManager.getInstance().snapshotCurrentMonth();
        assertTrue(snapshot.containsKey(key),
                "Cache should contain entry for authenticated user");
    }

    @Test
    void testMissingParamsDoesNotThrow() throws IdentityEventException {
        // No "params" key in the event — extractAuthenticatedUser returns null.
        Event event = new Event("AUTHENTICATION_SUCCESS", new HashMap<>());
        assertDoesNotThrow(() -> handler.handleEvent(event));
    }

    @Test
    void testMissingUserInParamsDoesNotThrow() throws IdentityEventException {
        // "params" present but no "user" key inside it.
        Map<String, Object> props = new HashMap<>();
        props.put("params", new HashMap<>());
        Event event = new Event("AUTHENTICATION_SUCCESS", props);
        assertDoesNotThrow(() -> handler.handleEvent(event));
    }

    @Test
    void testHandleEventIsNonBlocking() throws IdentityEventException {
        Event event = buildEvent("AUTHENTICATION_SUCCESS", "fast@user.com", "fast.com");
        long start = System.currentTimeMillis();
        handler.handleEvent(event);
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 100,
                "handleEvent should return within 100ms (async); took " + elapsed + "ms");
    }

    // ──────────────────────── Helpers ──────────────────────────────────────

    private static Event buildEvent(String name, String userName, String tenantDomain) {
        AuthenticatedUser user = new AuthenticatedUser();
        user.setUserName(userName);
        user.setTenantDomain(tenantDomain);

        Map<String, Object> params = new HashMap<>();
        params.put("user", user);

        Map<String, Object> props = new HashMap<>();
        props.put("params", params);
        return new Event(name, props);
    }
}
