ALTER TABLE arbeidssokerperiode
    ADD COLUMN arbeidssokerregisterperiode_id VARCHAR;

CREATE INDEX arbeidssokerperiode_arbeidssokerregisterperiode_id_idx
    ON arbeidssokerperiode (arbeidssokerregisterperiode_id);
