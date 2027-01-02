CREATE TABLE mig2900.shared (id int PRIMARY KEY, changed int NOT NULL);
INSERT INTO mig2900.shared VALUES (1, 0), (2, 0);
CREATE SEQUENCE mig2900.passes;
