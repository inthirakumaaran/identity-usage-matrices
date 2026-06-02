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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe holder for MAU tracking runtime configuration.
 *
 * <p>Initialised with defaults at class-load time.  Values are updated by
 * {@link MAULoginEventHandler#init} once the IS event framework supplies the
 * {@code [event_handler.properties]} block from {@code deployment.toml}.
 *
 * <p>All setters are package-private; only {@link MAULoginEventHandler} writes to them.
 *
 * <p>Example {@code deployment.toml} configuration:
 * <pre>
 * [[event_handler]]
 * name          = "mauLoginEventHandler"
 * subscriptions = ["AUTHENTICATION_SUCCESS"]
 *
 * [event_handler.properties]
 * # Numeric amount for the flush interval.  Pair with flushIntervalUnit.
 * flushInterval     = 15
 * # Time unit for the flush interval: MINUTES (default), HOURS, or DAYS.
 * # Use HOURS / DAYS for low-traffic deployments (e.g. "1 DAYS" = daily sync).
 * flushIntervalUnit = "MINUTES"
 * cacheRetentionDays = 40
 * dbRetentionDays    = 60
 * centralEndpoint    = "https://central.wso2.com/api/v1/mau"
 * centralAuthToken   = ""
 * </pre>
 */
public final class MAUTrackingConfig {

    // ── Property key names (must match deployment.toml [event_handler.properties]) ──

    public static final String PROP_FLUSH_INTERVAL      = "flushInterval";
    public static final String PROP_FLUSH_INTERVAL_UNIT = "flushIntervalUnit";
    public static final String PROP_CACHE_RETENTION     = "cacheRetentionDays";
    public static final String PROP_DB_RETENTION        = "dbRetentionDays";
    public static final String PROP_CENTRAL_ENDPOINT    = "centralEndpoint";
    public static final String PROP_CENTRAL_TOKEN       = "centralAuthToken";

    // ── Runtime values (defaults) ─────────────────────────────────────────

    private static final AtomicInteger              flushInterval     = new AtomicInteger(15);
    private static final AtomicReference<TimeUnit>  flushIntervalUnit = new AtomicReference<>(TimeUnit.MINUTES);
    private static final AtomicInteger              cacheRetentionDays = new AtomicInteger(40);
    private static final AtomicInteger              dbRetentionDays    = new AtomicInteger(60);
    private static final AtomicReference<String>    centralEndpoint    = new AtomicReference<>("");
    private static final AtomicReference<String>    centralAuthToken   = new AtomicReference<>("");

    private MAUTrackingConfig() {}

    // ── Getters ──────────────────────────────────────────────────────────────

    public static int      getFlushInterval()      { return flushInterval.get(); }
    public static TimeUnit getFlushIntervalUnit()  { return flushIntervalUnit.get(); }
    public static int      getCacheRetentionDays() { return cacheRetentionDays.get(); }
    public static int      getDbRetentionDays()    { return dbRetentionDays.get(); }
    public static String   getCentralEndpoint()    { return centralEndpoint.get(); }
    public static String   getCentralAuthToken()   { return centralAuthToken.get(); }

    // ── Package-private setters (called from MAULoginEventHandler.init) ──────

    static void setFlushInterval(int v)           { flushInterval.set(v); }
    static void setFlushIntervalUnit(TimeUnit v)  { flushIntervalUnit.set(v != null ? v : TimeUnit.MINUTES); }
    static void setCacheRetentionDays(int v)      { cacheRetentionDays.set(v); }
    static void setDbRetentionDays(int v)         { dbRetentionDays.set(v); }
    static void setCentralEndpoint(String v)      { centralEndpoint.set(v != null ? v : ""); }
    static void setCentralAuthToken(String v)     { centralAuthToken.set(v != null ? v : ""); }
}
