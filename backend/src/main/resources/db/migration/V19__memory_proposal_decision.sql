-- U1-2: one memory proposal per merchant decision.
ALTER TABLE memory_proposal
    ADD COLUMN decision_id uuid;

ALTER TABLE memory_proposal
    ADD CONSTRAINT memory_proposal_decision_fk
    FOREIGN KEY (merchant_id, decision_id) REFERENCES merchant_decision(merchant_id, id);

CREATE UNIQUE INDEX memory_proposal_decision_uq
    ON memory_proposal (merchant_id, decision_id)
    WHERE decision_id IS NOT NULL;
