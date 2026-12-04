package com.crm.crm_backend.operations.domain;

import java.util.LinkedHashMap;
import java.util.Map;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** The practice's own folder tree for the provider (or staff) profile page: folders, sections and their design. */
@Getter
@Setter
@Entity
@Table(name = "ops_profile_layouts")
public class ProfileLayout extends OpsEntity {

	/** PROVIDER or STAFF. */
	@Column(nullable = false)
	private String scope;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false, columnDefinition = "jsonb")
	private Map<String, Object> layout = new LinkedHashMap<>();

	@Column(name = "updated_by")
	private String updatedBy;
}
