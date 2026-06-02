# WSO2 IS MAU Tracking Extension

An OSGi bundle for **Monthly Active Users (MAU)** tracking in **WSO2 Identity Server 7.2**.

## Overview

```
Login Event (AUTHENTICATION_SUCCESS)
    │  async (non-blocking)
    ▼
MAUCacheManager (dual in-memory ConcurrentHashMap)
    │  periodic flush (default: every 15 min)
    ▼
IDN_MAU_TRACKING (DB table – retained 60 days)
    │  month-end aggregation
    ▼
IDN_MAU_SUMMARY  (DB summary table)
    │  HTTP POST
    ▼
WSO2 Central
```

## Project Structure

```
src/main/java/org/wso2/is/analytics/mau/
├── MAULoginEventHandler.java          ← IS event handler (extends AbstractEventHandler)
├── MAUCacheManager.java               ← Thread-safe dual-map in-memory cache
├── MAUDataAccessObject.java           ← JDBC DAO for tracking + summary tables
├── MAUDataAccessException.java        ← Checked exception
├── MAUFlushTask.java                  ← Periodic cache-to-DB flush (Runnable)
├── MAUMonthlyAggregationTask.java     ← Month-end MAU calculation + publish (Runnable)
├── MAUDataPublisher.java              ← HTTP REST publisher to WSO2 central
└── internal/
    └── MAUTrackingServiceComponent.java  ← OSGi DS component (activator + wiring)

src/main/resources/db/
└── mau_schema.sql                     ← DDL for IDN_MAU_TRACKING and IDN_MAU_SUMMARY

docs/
└── deployment.toml.snippet            ← Configuration to add to IS deployment.toml
```

## Build

Requires Java 11+ and Maven 3.8+.

```bash
# Build the OSGi bundle
mvn clean package -DskipTests

# Run tests only
mvn clean test

# Build + tests
mvn clean install
```

The deployable artifact is: `target/org.wso2.is.analytics.mau-1.0.0.jar`

## Deployment

1. **Apply DB schema** (run once on the WSO2 Identity DB):
   ```bash
   mysql -u <user> -p <identity_db> < src/main/resources/db/mau_schema.sql
   ```

2. **Copy the bundle**:
   ```bash
   cp target/org.wso2.is.analytics.mau-1.0.0.jar \
      <IS_HOME>/repository/components/dropins/
   ```

3. **Configure** – append the contents of `docs/deployment.toml.snippet` to
   `<IS_HOME>/repository/conf/deployment.toml`.

4. **Restart IS**:
   ```bash
   <IS_HOME>/bin/wso2server.sh restart
   ```

5. **Verify** – look for the following lines in `wso2carbon.log`:
   ```
   [MAU] Activating MAU Tracking Service Component.
   [MAU] Flush scheduler started with interval=15min.
   [MAU] MAULoginEventHandler registered as OSGi service.
   ```

## Key Design Decisions

| Concern | Decision |
|---|---|
| Login-thread impact | Fully async via `SingleThreadExecutor`; `handleEvent()` returns in < 1ms |
| In-memory retention | Dual odd/even month maps; natural ~40-day overlap |
| Cache growth | Linear with active users; ~9 MB per 100 K users per month |
| DB write load | Batched upserts every 15 min; no per-login DB write |
| MAU correctness | Only `last_login` per user tracked; COUNT(DISTINCT) at month-end |
| Data published | Aggregated count only, no PII |

## Memory Estimates

| Users | Cache (1 month) | Cache (2 months) |
|---|---|---|
| 5 K  | ~0.5 MB | ~0.9 MB |
| 100 K | ~9 MB | ~18 MB |
| 500 K | ~45 MB | ~90 MB |

## Running Tests

```bash
mvn clean test
```

Tests use JUnit 5, Mockito, and an in-memory H2 database (no IS installation required).
