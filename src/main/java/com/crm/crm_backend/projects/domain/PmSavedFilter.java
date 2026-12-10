package com.crm.crm_backend.projects.domain;

import java.util.UUID;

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
@Table(name = "pm_saved_filters")
public class PmSavedFilter extends PmEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(nullable = false)
	private String name;

	/** TASKS, PROJECTS, MINE */
	@Column(nullable = false)
	private String scope = "TASKS";

	@Column(name = "project_id")
	private UUID projectId;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "query_json", nullable = false, columnDefinition = "jsonb")
	private String queryJson = "{}";

	@Column(nullable = false)
	private boolean shared;
}
