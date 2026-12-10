package com.crm.crm_backend.projects.domain;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_custom_fields")
public class PmCustomField extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(name = "field_key", nullable = false)
	private String fieldKey;

	/** TEXT, NUMBER, DATE, SELECT, CHECKBOX */
	@Column(nullable = false)
	private String kind;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "options_json", columnDefinition = "jsonb")
	private String optionsJson;

	/** TASK or PROJECT */
	@Column(name = "applies_to", nullable = false)
	private String appliesTo = "TASK";

	@Column(nullable = false)
	private boolean required;

	@Column(nullable = false)
	private int position;

	@Column(nullable = false)
	private boolean active = true;
}
