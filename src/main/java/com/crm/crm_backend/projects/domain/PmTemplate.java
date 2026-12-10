package com.crm.crm_backend.projects.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A project template the practice saved (built-in templates live in code). */
@Getter
@Setter
@Entity
@Table(name = "pm_templates")
public class PmTemplate extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(columnDefinition = "TEXT")
	private String description;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false, columnDefinition = "jsonb")
	private List<TemplateTask> tasks = new ArrayList<>();

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;

	/** A task in a template. Dates are days after the project's start date. */
	public record TemplateTask(String title, String notes, Integer startDay, Integer dueDay, String priority, List<String> checklist) {
	}
}
