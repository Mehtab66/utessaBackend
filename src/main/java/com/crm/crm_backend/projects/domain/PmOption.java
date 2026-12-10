package com.crm.crm_backend.projects.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A practice list item: a task category, department, location or label. */
@Getter
@Setter
@Entity
@Table(name = "pm_options")
public class PmOption extends PmEntity {

	/** CATEGORY, DEPARTMENT, LOCATION, LABEL */
	@Column(nullable = false)
	private String kind;

	@Column(nullable = false)
	private String name;

	@Column(nullable = false)
	private String tone = "gray";

	@Column(nullable = false)
	private int position;
}
