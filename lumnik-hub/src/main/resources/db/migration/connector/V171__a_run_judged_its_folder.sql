-- V171 — What a folder's run changed is judged once (#2856).
--
-- A row met again in a more recent file changes something only when its key shows other rows than before, which is known
-- when the folder is read to its end. A run that stops before leaves that to the next one, with what it moved: the rows
-- they touch say the first run of the lot (_file_run). folder_judged is set in the transaction of the judgement, on the run
-- that made it; its status could not tell, a run that ends Partial having judged as well as one that ends Completed.
--
-- Every run stored so far counts as judged: none left anything to the next.

ALTER TABLE connector.connector_run ADD COLUMN folder_judged boolean NOT NULL DEFAULT true;
ALTER TABLE connector.connector_run ALTER COLUMN folder_judged SET DEFAULT false;
