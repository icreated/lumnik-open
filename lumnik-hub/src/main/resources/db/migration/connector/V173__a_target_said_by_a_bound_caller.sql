-- V173 — Whether the last caller who said what an endpoint writes was bound to scopes (#2854).
--
-- A caller bound to scopes never reaches a connector without any, so what they write does not join a table such a one
-- writes. lm apply asks it, and so does the first write, which has no caller: the other writer may arrive in between. This
-- is what the first write reads. On the endpoint, which names the table: a connector has several, and one caller's say on
-- one of them is none on another. An endpoint stored before is taken as said by a caller who may join any table.

ALTER TABLE connector.connector_endpoint ADD COLUMN scope_bound boolean NOT NULL DEFAULT false;
