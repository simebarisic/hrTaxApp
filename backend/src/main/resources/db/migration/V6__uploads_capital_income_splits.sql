-- 1) Evidencija uploadova: svaki upload je "paket" s razdobljem koje pokriva.
--    Veza upload <-> transakcija je M:N jer se ista transakcija moze pojaviti u
--    vise preklapajucih exporta (dedup po external_id). Ponistavanje uploada
--    brise samo transakcije koje nijedan drugi upload ne sadrzi.
CREATE TABLE uploads (
    id              BIGSERIAL PRIMARY KEY,
    broker          VARCHAR(16)  NOT NULL,
    file_name       VARCHAR(255),
    uploaded_at     TIMESTAMP    NOT NULL DEFAULT now(),
    period_from     DATE,
    period_to       DATE,
    source_format   VARCHAR(32),
    parsed_count    INTEGER      NOT NULL DEFAULT 0,
    imported_count  INTEGER      NOT NULL DEFAULT 0,
    skipped_count   INTEGER      NOT NULL DEFAULT 0
);

CREATE TABLE upload_transactions (
    upload_id       BIGINT NOT NULL REFERENCES uploads (id) ON DELETE CASCADE,
    transaction_id  BIGINT NOT NULL REFERENCES transactions (id) ON DELETE CASCADE,
    PRIMARY KEY (upload_id, transaction_id)
);

CREATE INDEX idx_upload_transactions_transaction ON upload_transactions (transaction_id);

-- 2) Porez placen u inozemstvu (porez po odbitku) na dividendu, u EUR.
--    NULL = nepoznato (izvor ga ne navodi), 0 = izvor kaze da nije odbijen.
ALTER TABLE transactions ADD COLUMN withholding_tax_eur NUMERIC(24, 4);

-- 3) Rucno unesen split: kolicina se mnozi sa split_new / split_old,
--    nabavna cijena po komadu dijeli istim omjerom, datum stjecanja ostaje.
ALTER TABLE transactions ADD COLUMN split_new NUMERIC(24, 8);
ALTER TABLE transactions ADD COLUMN split_old NUMERIC(24, 8);

-- 4) Postojece (ranije uvezene) transakcije dobivaju jedan "stari" upload po
--    brokeru, s razdobljem od prve do zadnje transakcije - da se i one mogu
--    ponistiti i da se vide u pregledu pokrivenosti. Rucni unosi nisu upload.
INSERT INTO uploads (broker, file_name, uploaded_at, period_from, period_to, source_format,
                     parsed_count, imported_count, skipped_count)
SELECT broker,
       '(uvezeno prije evidencije uploadova)',
       now(),
       min(date_time)::date,
       max(date_time)::date,
       'LEGACY',
       count(*),
       count(*),
       0
FROM transactions
WHERE external_id NOT LIKE 'MANUAL:%'
GROUP BY broker;

INSERT INTO upload_transactions (upload_id, transaction_id)
SELECT u.id, t.id
FROM transactions t
JOIN uploads u ON u.broker = t.broker AND u.source_format = 'LEGACY'
WHERE t.external_id NOT LIKE 'MANUAL:%';
