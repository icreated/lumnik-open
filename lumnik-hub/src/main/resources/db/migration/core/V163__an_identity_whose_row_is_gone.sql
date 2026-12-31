-- #2857: a source row that is gone kept its identity's entity: a row created in its place, on the same email, could not
-- join its customer, and both read as resolved. The identity now loses its entity and its keys and says `gone`. The row
-- itself stays: a correction addresses it (fk_entity_assertion), and a source row that comes back finds it again.
-- NOT VALID, then validated: every stored row passes already, and the second step does not block the readers.
ALTER TABLE core.entity_identity DROP CONSTRAINT ck_entity_identity_state;
ALTER TABLE core.entity_identity ADD CONSTRAINT ck_entity_identity_state
    CHECK (state IN ('resolved', 'ambiguous', 'unresolved_no_rule', 'unresolved_provider', 'gone')) NOT VALID;
ALTER TABLE core.entity_identity VALIDATE CONSTRAINT ck_entity_identity_state;

ALTER TABLE core.entity_resolution_evidence DROP CONSTRAINT ck_entity_resolution_evidence_outcome;
ALTER TABLE core.entity_resolution_evidence ADD CONSTRAINT ck_entity_resolution_evidence_outcome
    CHECK (outcome IN ('resolved', 'ambiguous', 'unresolved_no_rule', 'unresolved_provider', 'gone')) NOT VALID;
ALTER TABLE core.entity_resolution_evidence VALIDATE CONSTRAINT ck_entity_resolution_evidence_outcome;
