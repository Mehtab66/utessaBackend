package com.crm.crm_backend.projects.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Cached AI (or heuristic) summary / deadline-risk for a task or project. */
@Getter
@Setter
@Entity
@Table(name = "pm_ai_summaries")
public class PmAiSummary extends PmEntity {

	@Column(name = "entity_type", nullable = false)
	private String entityType;

	@Column(name = "entity_id", nullable = false)
	private java.util.UUID entityId;

	@Column(nullable = false)
	private String kind;

	@Column(name = "summary_text", nullable = false, columnDefinition = "TEXT")
	private String summaryText;

	@Column(name = "risk_level")
	private String riskLevel;

	@Column
	private String model;

	@Column(name = "source_hash")
	private String sourceHash;
}
