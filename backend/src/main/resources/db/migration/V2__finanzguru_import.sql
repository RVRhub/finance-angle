ALTER TABLE transactions
    ADD COLUMN finanzguru_booking_id VARCHAR(128),
    ADD COLUMN finanzguru_account VARCHAR(128),
    ADD COLUMN finanzguru_account_name TEXT,
    ADD COLUMN finanzguru_currency CHAR(3),
    ADD COLUMN finanzguru_reported_balance NUMERIC(19, 2),
    ADD COLUMN finanzguru_category TEXT,
    ADD COLUMN finanzguru_subcategory TEXT,
    ADD COLUMN finanzguru_internal_transfer BOOLEAN,
    ADD CONSTRAINT uq_transactions_finanzguru_booking
        UNIQUE (finanzguru_account, finanzguru_booking_id);
