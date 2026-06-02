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
import org.wso2.carbon.identity.base.IdentityRuntimeException;
import org.wso2.carbon.identity.core.bean.context.MessageContext;
import org.wso2.carbon.identity.core.handler.InitConfig;
import org.wso2.carbon.identity.event.IdentityEventException;
import org.wso2.carbon.identity.event.bean.ModuleConfiguration;
import org.wso2.carbon.identity.event.event.Event;
import org.wso2.carbon.identity.application.authentication.framework.model.AuthenticatedUser;
import org.wso2.carbon.identity.event.handler.AbstractEventHandler;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WSO2 IS Event Handler that listens for {@code AUTHENTICATION_SUCCESS} events
 * and asynchronously records the login in {@link MAUCacheManager}.
 *
 * <h3>Async design — zero impact on login flow</h3>
 * <ol>
 *   <li>{@link #handleEvent} submits a lightweight cache-update task to a
 *       single-thread executor ({@code cacheWriter}) and returns immediately.
 *       The login thread is never blocked.</li>
 *   <li>A {@link ScheduledExecutorService} (injected by
 *       {@link org.wso2.is.analytics.mau.internal.MAUTrackingServiceComponent})
 *       runs {@link MAUFlushTask} on a configurable interval to batch-write
 *       cached data to the DB and, at month-end, trigger MAU aggregation.</li>
 * </ol>
 *
 * <h3>Scheduler initialisation</h3>
 * <p>The scheduler is started inside {@link #init} — <em>after</em> the IS event
 * framework supplies the {@code deployment.toml} properties — so the configured
 * interval is always used rather than the compile-time default.
 *
 * <p>Configured in {@code deployment.toml}:
 * <pre>
 * [[event_handler]]
 * name          = "mauLoginEventHandler"
 * subscriptions = ["AUTHENTICATION_SUCCESS"]
 *
 * [event_handler.properties]
 * flushInterval     = 15
 * flushIntervalUnit = "MINUTES"   # MINUTES | HOURS | DAYS
 * cacheRetentionDays = 40
 * dbRetentionDays    = 60
 * centralEndpoint    = "https://central.wso2.com/api/v1/mau"
 * centralAuthToken   = ""
 * </pre>
 */
public class MAULoginEventHandler extends AbstractEventHandler {

    private static final Logger LOG = LoggerFactory.getLogger(MAULoginEventHandler.class);

    private static final String EVENT_AUTHENTICATION_SUCCESS = "AUTHENTICATION_SUCCESS";

    /**
     * Single-threaded executor: cache updates are submitted here so the login
     * thread returns in under 1 ms.
     */
    private final ExecutorService cacheWriter =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mau-cache-writer");
                t.setDaemon(true);
                return t;
            });

    /**
     * Scheduler injected by the service component.  Started inside {@link #init}
     * after the configured interval is known.  Shutdown is owned by the component.
     */
    private final ScheduledExecutorService scheduler;
    private final MAUFlushTask flushTask;
    private final AtomicBoolean schedulerStarted = new AtomicBoolean(false);

    /**
     * Constructor used by the OSGi service component.
     *
     * @param scheduler flush scheduler (lifecycle managed by the service component)
     * @param flushTask the task to schedule
     */
    public MAULoginEventHandler(ScheduledExecutorService scheduler, MAUFlushTask flushTask) {
        this.scheduler = scheduler;
        this.flushTask = flushTask;
    }

    // ──────────────────────── AbstractEventHandler ─────────────────────────

    @Override
    public String getName() {
        return "mauLoginEventHandler";
    }

    @Override
    public int getPriority(MessageContext messageContext) {
        // Run after all core authentication handlers (200 = late / low priority).
        return 200;
    }

    /**
     * Called by the IS event framework at startup with {@code [event_handler.properties]}
     * from {@code deployment.toml}.  Populates {@link MAUTrackingConfig} and then
     * starts the flush scheduler with the now-known interval.
     */
    @Override
    public void init(InitConfig configuration) throws IdentityRuntimeException {
        super.init(configuration);

        if (this.configs instanceof ModuleConfiguration) {
            Properties props = ((ModuleConfiguration) this.configs).getModuleProperties();
            if (props != null && !props.isEmpty()) {
                applyConfig(props);
            } else {
                LOG.info("[MAU] No handler properties in deployment.toml; using defaults.");
            }
        } else {
            LOG.warn("[MAU] configs is not ModuleConfiguration; using defaults.");
        }

        startSchedulerOnce();
    }

    /**
     * Handles incoming IS events. Only {@code AUTHENTICATION_SUCCESS} events
     * trigger any action; all others are silently ignored.
     */
    @Override
    public void handleEvent(Event event) throws IdentityEventException {
        if (event == null || !EVENT_AUTHENTICATION_SUCCESS.equals(event.getEventName())) {
            return;
        }

        Map<String, Object> eventProps = event.getEventProperties();
        if (eventProps == null) {
            LOG.warn("[MAU] AUTHENTICATION_SUCCESS event has null properties. Skipping.");
            return;
        }

        AuthenticatedUser user = extractAuthenticatedUser(eventProps);
        if (user == null) {
            LOG.warn("[MAU] Unable to extract AuthenticatedUser from event. Skipping.");
            return;
        }

        // Prefer the stable UUID userId; fall back to userName if unavailable.
        String userId;
        try {
            userId = user.getUserId();
        } catch (Exception e) {
            userId = null;
        }
        if (userId == null || userId.isBlank()) {
            userId = user.getUserName();
        }
        String tenantDomain = user.getTenantDomain();

        if (userId == null || tenantDomain == null) {
            LOG.warn("[MAU] Missing userId or tenantDomain in AuthenticatedUser. Skipping.");
            return;
        }

        // Submit asynchronously — the main login thread is never blocked.
        final String finalUserId = userId;
        final String finalTenant = tenantDomain;
        cacheWriter.submit(() -> {
            try {
                MAUCacheManager.getInstance().recordLogin(finalUserId, finalTenant);
                LOG.debug("[MAU] Cache updated: userId={} tenant={}", finalUserId, finalTenant);
            } catch (Exception e) {
                LOG.error("[MAU] Failed to record login: userId={} tenant={}",
                          finalUserId, finalTenant, e);
            }
        });
    }

    // ──────────────────────────── Lifecycle ────────────────────────────────

    /**
     * Gracefully shuts down the async cache-writer thread pool.
     * The flush scheduler lifecycle is managed by the service component.
     */
    public void shutdown() {
        cacheWriter.shutdown();
        try {
            if (!cacheWriter.awaitTermination(10, TimeUnit.SECONDS)) {
                LOG.warn("[MAU] Cache writer did not terminate within 10 s; forcing shutdown.");
                cacheWriter.shutdownNow();
            }
        } catch (InterruptedException ie) {
            cacheWriter.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ──────────────────────────── Helpers ──────────────────────────────────

    private static void applyConfig(Properties props) {
        MAUTrackingConfig.setFlushInterval(
                parseIntProp(props, MAUTrackingConfig.PROP_FLUSH_INTERVAL,
                             MAUTrackingConfig.getFlushInterval()));
        MAUTrackingConfig.setFlushIntervalUnit(
                parseTimeUnit(props.getProperty(MAUTrackingConfig.PROP_FLUSH_INTERVAL_UNIT)));
        MAUTrackingConfig.setCacheRetentionDays(
                parseIntProp(props, MAUTrackingConfig.PROP_CACHE_RETENTION,
                             MAUTrackingConfig.getCacheRetentionDays()));
        MAUTrackingConfig.setDbRetentionDays(
                parseIntProp(props, MAUTrackingConfig.PROP_DB_RETENTION,
                             MAUTrackingConfig.getDbRetentionDays()));
        MAUTrackingConfig.setCentralEndpoint(
                props.getProperty(MAUTrackingConfig.PROP_CENTRAL_ENDPOINT,
                                  MAUTrackingConfig.getCentralEndpoint()));
        MAUTrackingConfig.setCentralAuthToken(
                props.getProperty(MAUTrackingConfig.PROP_CENTRAL_TOKEN,
                                  MAUTrackingConfig.getCentralAuthToken()));

        LOG.info("[MAU] Config loaded: flushInterval={} {}, cacheRetention={}d, dbRetention={}d.",
                 MAUTrackingConfig.getFlushInterval(),
                 MAUTrackingConfig.getFlushIntervalUnit(),
                 MAUTrackingConfig.getCacheRetentionDays(),
                 MAUTrackingConfig.getDbRetentionDays());
    }

    /**
     * Schedules the flush task on the injected scheduler using the current
     * {@link MAUTrackingConfig} values.  Idempotent — only runs once.
     */
    private void startSchedulerOnce() {
        if (schedulerStarted.compareAndSet(false, true)) {
            long interval = MAUTrackingConfig.getFlushInterval();
            TimeUnit unit = MAUTrackingConfig.getFlushIntervalUnit();
            scheduler.scheduleAtFixedRate(flushTask, interval, interval, unit);
            LOG.info("[MAU] Flush scheduler started: interval={} {}.", interval, unit);
        }
    }

    private static AuthenticatedUser extractAuthenticatedUser(Map<String, Object> eventProps) {
        Object paramsObj = eventProps.get("params");
        if (paramsObj instanceof Map) {
            Object userObj = ((Map<?, ?>) paramsObj).get("user");
            if (userObj instanceof AuthenticatedUser) {
                return (AuthenticatedUser) userObj;
            }
        }
        return null;
    }

    private static int parseIntProp(Properties props, String key, int defaultValue) {
        String raw = props.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            LOG.warn("[MAU] Invalid integer '{}' for property '{}'; using default {}.",
                     raw, key, defaultValue);
            return defaultValue;
        }
    }

    /**
     * Parses the {@code flushIntervalUnit} value.  Accepts (case-insensitive)
     * {@code MINUTES}, {@code HOURS}, or {@code DAYS}.  Defaults to MINUTES.
     */
    private static TimeUnit parseTimeUnit(String raw) {
        if (raw == null || raw.isBlank()) {
            return TimeUnit.MINUTES;
        }
        switch (raw.trim().toUpperCase()) {
            case "HOURS": return TimeUnit.HOURS;
            case "DAYS":  return TimeUnit.DAYS;
            default:
                if (!"MINUTES".equalsIgnoreCase(raw.trim())) {
                    LOG.warn("[MAU] Unknown flushIntervalUnit '{}'; defaulting to MINUTES.", raw);
                }
                return TimeUnit.MINUTES;
        }
    }
}
