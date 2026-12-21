-- Some insurers ask for the practice's tax ID (9 digits) in an eligibility check through Availity
ALTER TABLE crm_eligibility_settings ADD COLUMN tax_id VARCHAR(9);
