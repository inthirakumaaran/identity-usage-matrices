-- ============================================================
-- MAU Tracking Schema for WSO2 Identity Server 7.2
-- Apply to the WSO2 Identity DB (WSO2IDENTITY_DB)
-- ============================================================

-- Primary tracking table: one row per user per month.
-- Retention: ~60 days (two months), purged by scheduled job.
CREATE TABLE IF NOT EXISTS IDN_MAU_TRACKING (
    ID            BIGINT        NOT NULL AUTO_INCREMENT,
    USER_ID       VARCHAR(255)  NOT NULL,
    TENANT_DOMAIN VARCHAR(255)  NOT NULL,
    MONTH_YEAR    CHAR(6)       NOT NULL,   -- Format: MMYYYY  e.g. 012025
    LAST_LOGIN    BIGINT        NOT NULL,   -- Epoch millis of the last login
    PRIMARY KEY (ID),
    UNIQUE KEY UK_MAU_TRACK (USER_ID, TENANT_DOMAIN, MONTH_YEAR),
    INDEX IDX_MAU_TRACK_MONTH (MONTH_YEAR)
);

-- Summary table: one row per tenant per month, retained indefinitely.
CREATE TABLE IF NOT EXISTS IDN_MAU_SUMMARY (
    ID            BIGINT        NOT NULL AUTO_INCREMENT,
    TENANT_DOMAIN VARCHAR(255)  NOT NULL,
    MONTH_YEAR    CHAR(6)       NOT NULL,   -- Format: MMYYYY
    MAU_COUNT     INT           NOT NULL,
    CREATED_AT    BIGINT        NOT NULL,   -- Epoch millis when this record was written
    PRIMARY KEY (ID),
    UNIQUE KEY UK_MAU_SUMMARY (TENANT_DOMAIN, MONTH_YEAR)
);
