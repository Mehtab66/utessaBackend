package com.crm.crm_backend.operations.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One changed license, DEA, NPI, CAQH or board detail of a person. */
@Getter
@Setter
@Entity
@Table(name = "ops_credential_changes")
public class CredentialChange extends OpsEntity {

	@Column(name = "staff_id", nullable = false)
	private UUID staffId;

	@Column(nullable = false)
	private String field;

	@Column(name = "old_value", columnDefinition = "TEXT")
	private String oldValue;

	@Column(name = "new_value", columnDefinition = "TEXT")
	private String newValue;

	@Column(name = "changed_by")
	private String changedBy;
}
