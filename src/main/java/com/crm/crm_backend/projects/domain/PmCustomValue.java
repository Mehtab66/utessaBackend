package com.crm.crm_backend.projects.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_custom_values")
public class PmCustomValue extends PmEntity {

	@Column(name = "field_id", nullable = false)
	private UUID fieldId;

	@Column(name = "entity_type", nullable = false)
	private String entityType;

	@Column(name = "entity_id", nullable = false)
	private UUID entityId;

	@Column(name = "value_text", columnDefinition = "TEXT")
	private String valueText;

	@Column(name = "value_number")
	private BigDecimal valueNumber;

	@Column(name = "value_date")
	private LocalDate valueDate;

	@Column(name = "value_bool")
	private Boolean valueBool;
}
