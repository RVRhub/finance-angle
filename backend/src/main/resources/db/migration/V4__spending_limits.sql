CREATE TABLE spending_limit (
    cadence VARCHAR(5) PRIMARY KEY CHECK (cadence IN ('WEEK', 'MONTH')),
    amount_eur NUMERIC(19, 2) CHECK (amount_eur > 0)
);

INSERT INTO spending_limit (cadence) VALUES ('WEEK'), ('MONTH');

CREATE TABLE spending_limit_alert (
    cadence VARCHAR(5) NOT NULL REFERENCES spending_limit (cadence),
    period_start DATE NOT NULL,
    threshold SMALLINT NOT NULL CHECK (threshold IN (80, 100)),
    PRIMARY KEY (cadence, period_start, threshold)
);
