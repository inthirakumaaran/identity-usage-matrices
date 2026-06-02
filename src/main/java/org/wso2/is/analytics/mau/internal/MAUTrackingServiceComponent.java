/*
 * Copyright (c) 2025, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package org.wso2.is.analytics.mau.internal;

import org.osgi.service.component.ComponentContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.wso2.carbon.identity.event.handler.AbstractEventHandler;
import org.wso2.carbon.identity.event.services.IdentityEventService;
import org.wso2.is.analytics.mau.MAUDataAccessObject;
import org.wso2.is.analytics.mau.MAUFlushTask;
import org.wso2.is.analytics.mau.MAULoginEventHandler;
import org.wso2.is.analytics.mau.MAUMonthlyAggregationTask;

import java.util.Dictionary;
import java.util.Hashtable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * OSGi Declarative Services component that wires together the MAU tracking
 * extension on bundle activation.
 *
 * <h3>Scheduler initialisation order (fixed)</h3>
 * <p>The {@link ScheduledExecutorService} is created here but intentionally
 * <em>not</em> started in {@link #activate}.  Instead, the scheduler and the
 * {@link MAUFlushTask} are injected into {@link MAULoginEventHandler} via its
 * constructor.  The handler starts the scheduler inside its {@code init()} method,
 * which the IS event framework calls <em>after</em> {@code activate()} and
 * <em>after</em> supplying the {@code deployment.toml} properties.  This ensures
 * the configured interval (not the compile-time default) is always used.
 *
 * <p>The service component retains ownership of the scheduler and shuts it down
 * in {@link #deactivate}.
 */
public class MAUTrackingServiceComponent {

    private static final Logger LOG = LoggerFactory.getLogger(MAUTrackingServiceComponent.class);

    private ScheduledExecutorService scheduler;
    private MAULoginEventHandler eventHandler;

    // ──────────────────────── OSGi Lifecycle ───────────────────────────────

    protected void activate(ComponentContext ctx) {
        LOG.info("[MAU] Activating MAU Tracking Service Component.");

        // Build the processing pipeline.
        MAUDataAccessObject       dao       = new MAUDataAccessObject();
        MAUMonthlyAggregationTask aggTask   = new MAUMonthlyAggregationTask(dao);
        MAUFlushTask              flushTask = new MAUFlushTask(dao, aggTask);

        // Create the scheduler but do NOT schedule yet.
        // MAULoginEventHandler.init() will call scheduleAtFixedRate() once it knows
        // the interval from deployment.toml.
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mau-flush-scheduler");
            t.setDaemon(true);
            return t;
        });

        // Construct the handler with injected scheduler and flush task.
        eventHandler = new MAULoginEventHandler(scheduler, flushTask);

        // Register as an OSGi service so the IS event framework discovers it,
        // calls init() with deployment.toml properties, and starts routing
        // AUTHENTICATION_SUCCESS events to handleEvent().
        Dictionary<String, Object> props = new Hashtable<>();
        props.put("name", eventHandler.getName());
        ctx.getBundleContext().registerService(
                AbstractEventHandler.class.getName(), eventHandler, props);

        LOG.info("[MAU] MAULoginEventHandler registered. Scheduler will start after init().");
    }

    protected void deactivate(ComponentContext ctx) {
        LOG.info("[MAU] Deactivating MAU Tracking Service Component.");

        if (eventHandler != null) {
            eventHandler.shutdown();
        }

        if (scheduler != null) {
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) {
                    LOG.warn("[MAU] Flush scheduler did not terminate in 30 s; forcing.");
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException ie) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        LOG.info("[MAU] MAU Tracking Service Component deactivated.");
    }

    // ──────────────────── OSGi Service References ──────────────────────────

    /**
     * Binds the IS event service (MANDATORY) so the DS runtime delays bundle
     * activation until the event framework is available.
     * Bind/unbind method names are declared in OSGI-INF/mau-tracking.xml.
     */
    protected void setIdentityEventService(IdentityEventService identityEventService) {
        LOG.debug("[MAU] IdentityEventService bound.");
    }

    protected void unsetIdentityEventService(IdentityEventService identityEventService) {
        LOG.debug("[MAU] IdentityEventService unbound.");
    }
}
