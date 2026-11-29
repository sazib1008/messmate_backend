-- ==============================================================================
-- MessMate Database Proposed Changes
-- File: db_changes_proposed.sql
-- IMPORTANT: READ-ONLY AUDIT - DO NOT EXECUTE AUTOMATICALLY ON PRODUCTION NEON DB
-- ==============================================================================

-- 1. Formalize Unique Constraint on Daily Meal Statuses
-- Currently enforced via an index ("daily_meal_statuses_userId_date_session_key").
-- Adding an explicit named table constraint ensures cross-database consistency
-- (e.g. between PostgreSQL production and H2 in-memory test environments).
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'uq_daily_meal_statuses_user_date_session'
    ) THEN
        ALTER TABLE daily_meal_statuses
            ADD CONSTRAINT uq_daily_meal_statuses_user_date_session
            UNIQUE ("userId", date, session);
    END IF;
END $$;

-- 2. Performance Indexes for Query Optimization
-- Speeds up EffectiveMealService range queries and cycle settlements:
CREATE INDEX IF NOT EXISTS idx_daily_meal_statuses_user_cycle
    ON daily_meal_statuses ("userId", "cycleId");

CREATE INDEX IF NOT EXISTS idx_daily_meal_statuses_user_date
    ON daily_meal_statuses ("userId", date);

CREATE INDEX IF NOT EXISTS idx_expenses_cycle_date
    ON expenses ("cycleId", "expenseDate");

CREATE INDEX IF NOT EXISTS idx_deposits_cycle_status
    ON deposits ("cycleId", status);

-- 3. Balance Ledgers User & Mess Status Index
-- Accelerates pending settlement queries (getPendingSettlements, settleRefund, collectDue):
CREATE INDEX IF NOT EXISTS idx_balance_ledgers_user_mess_status
    ON balance_ledgers ("userId", "messId", status);

-- 4. Financial Settlement Tracking for Refund Due & Outstanding Dues
-- Tracks offline settlement of post-cycle refunds and dues without carrying money forward.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'balance_ledgers' AND column_name = 'status') THEN
        ALTER TABLE balance_ledgers ADD COLUMN status VARCHAR(20) DEFAULT 'PENDING';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'balance_ledgers' AND column_name = 'settledById') THEN
        ALTER TABLE balance_ledgers ADD COLUMN "settledById" VARCHAR(50);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'balance_ledgers' AND column_name = 'settledAt') THEN
        ALTER TABLE balance_ledgers ADD COLUMN "settledAt" TIMESTAMP;
    END IF;
END $$;

-- 5. Missing Schema Elements for JPA Entities (REVIEW BEFORE RUNNING)
-- The following idempotent statements ensure that all columns and tables required
-- by JPA entities are present in databases migrating with JPA_DDL_AUTO=validate.

-- 5.1 Push Notification Device Tokens Table
CREATE TABLE IF NOT EXISTS device_tokens (
    id VARCHAR(25) PRIMARY KEY,
    "userId" VARCHAR(25) NOT NULL,
    token TEXT NOT NULL,
    "deviceType" VARCHAR(50) NOT NULL DEFAULT 'ANDROID',
    "createdAt" TIMESTAMP NOT NULL DEFAULT NOW(),
    "updatedAt" TIMESTAMP NOT NULL DEFAULT NOW()
);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'uk_user_device_token'
    ) THEN
        ALTER TABLE device_tokens
            ADD CONSTRAINT uk_user_device_token
            UNIQUE ("userId", token);
    END IF;
END $$;

-- 5.2 Expense Allocations & Participants
ALTER TABLE expenses ADD COLUMN IF NOT EXISTS "targetMemberId" VARCHAR(255);
ALTER TABLE expenses ADD COLUMN IF NOT EXISTS "participantIds" TEXT;

-- 5.3 Meal Calculation Breakdown Columns
ALTER TABLE meal_calculations ADD COLUMN IF NOT EXISTS "mealVariableExpenses" NUMERIC(12, 2) DEFAULT 0;
ALTER TABLE meal_calculations ADD COLUMN IF NOT EXISTS "fixedOverheadExpenses" NUMERIC(12, 2) DEFAULT 0;
ALTER TABLE meal_calculations ADD COLUMN IF NOT EXISTS "individualDirectExpenses" NUMERIC(12, 2) DEFAULT 0;
ALTER TABLE meal_calculations ADD COLUMN IF NOT EXISTS "adHocSpecialExpenses" NUMERIC(12, 2) DEFAULT 0;

-- 5.4 Student Cycle Summary Cost Breakdown Columns
ALTER TABLE student_cycle_summaries ADD COLUMN IF NOT EXISTS "fixedOverheadCost" NUMERIC(10, 2) DEFAULT 0;
ALTER TABLE student_cycle_summaries ADD COLUMN IF NOT EXISTS "individualDirectCost" NUMERIC(10, 2) DEFAULT 0;
ALTER TABLE student_cycle_summaries ADD COLUMN IF NOT EXISTS "adHocSpecialCost" NUMERIC(10, 2) DEFAULT 0;

-- 5.5 Meal Session Serving Times
ALTER TABLE meal_session_configs ADD COLUMN IF NOT EXISTS "servingStartTime" VARCHAR(20);
ALTER TABLE meal_session_configs ADD COLUMN IF NOT EXISTS "servingEndTime" VARCHAR(20);

-- 5.6 User Profile Columns Required by User Entity
ALTER TABLE users ADD COLUMN IF NOT EXISTS "studentId" VARCHAR(100);
ALTER TABLE users ADD COLUMN IF NOT EXISTS department VARCHAR(100);
ALTER TABLE users ADD COLUMN IF NOT EXISTS university VARCHAR(150);
ALTER TABLE users ADD COLUMN IF NOT EXISTS "roomNumber" VARCHAR(50);
ALTER TABLE users ADD COLUMN IF NOT EXISTS "isProfileComplete" BOOLEAN NOT NULL DEFAULT FALSE;

-- 6. Deprecate defaultCarryForward Column from Configurations (REVIEW BEFORE RUNNING)
-- Money carry-forward across cycles is replaced by offline settlement (REFUND_DUE / DUES).
-- Sticky meal state does not use defaultCarryForward. Retained temporarily for JPA_DDL_AUTO=validate compatibility;
-- only drop after removing the field from DiningConfiguration / CycleConfiguration entities:
-- ALTER TABLE dining_configurations DROP COLUMN IF EXISTS "defaultCarryForward";
-- ALTER TABLE cycle_configurations DROP COLUMN IF EXISTS "defaultCarryForward";

-- 7. Expense Corrections (REVIEW BEFORE RUNNING)
-- Supports immutable add-only expenses where errors are fixed with negative correction entries.
ALTER TABLE expenses ADD COLUMN IF NOT EXISTS "correctsExpenseId" VARCHAR(255);
CREATE INDEX IF NOT EXISTS idx_expenses_corrects_expense_id ON expenses ("correctsExpenseId");

-- 8. Term-Based Mess Model (previousMessId & rejoin membership history)
-- Supports linking a new term mess to a previous term and retaining multi-period join/leave history
-- on mess_memberships (no deposit corrections in this model).
ALTER TABLE messes ADD COLUMN IF NOT EXISTS "previousMessId" VARCHAR(25);

ALTER TABLE mess_memberships DROP CONSTRAINT IF EXISTS "mess_memberships_messId_userId_key";
DROP INDEX IF EXISTS "mess_memberships_messId_userId_key";

DO $$
DECLARE
    con_name TEXT;
BEGIN
    FOR con_name IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON c.conrelid = t.oid
        WHERE t.relname = 'mess_memberships'
          AND c.contype = 'u'
          AND (
              SELECT array_agg(a.attname::text ORDER BY a.attname::text)
              FROM pg_attribute a
              WHERE a.attrelid = t.oid AND a.attnum = ANY(c.conkey)
          ) = ARRAY['messId', 'userId']
    LOOP
        EXECUTE format('ALTER TABLE mess_memberships DROP CONSTRAINT IF EXISTS %I', con_name);
    END LOOP;
END $$;

CREATE INDEX IF NOT EXISTS idx_mess_memberships_mess_user
    ON mess_memberships ("messId", "userId");
