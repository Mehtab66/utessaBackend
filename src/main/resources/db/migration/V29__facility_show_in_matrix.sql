-- Facilities can be hidden from the hospital privileges matrix.
ALTER TABLE ops_facilities ADD COLUMN show_in_matrix BOOLEAN NOT NULL DEFAULT TRUE;
