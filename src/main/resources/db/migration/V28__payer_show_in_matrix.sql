-- Payers can be hidden from the credentialing matrix without being made inactive.
ALTER TABLE ops_payers ADD COLUMN show_in_matrix BOOLEAN NOT NULL DEFAULT TRUE;
