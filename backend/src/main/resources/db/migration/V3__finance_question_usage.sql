CREATE TABLE finance_question_inference_gate (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    active_attempt UUID,
    lease_until TIMESTAMP WITH TIME ZONE,
    CHECK ((active_attempt IS NULL) = (lease_until IS NULL))
);

INSERT INTO finance_question_inference_gate (id) VALUES (1);

CREATE TABLE finance_question_inference_attempt (
    id UUID PRIMARY KEY,
    utc_day DATE NOT NULL,
    reserved_usd NUMERIC(12, 6) NOT NULL CHECK (reserved_usd > 0)
);

CREATE INDEX finance_question_attempt_day_idx ON finance_question_inference_attempt (utc_day);
