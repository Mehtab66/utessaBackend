package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_checklist_template_items")
public class PmChecklistTemplateItem extends PmEntity {

	@Column(name = "template_id", nullable = false)
	private UUID templateId;

	@Column(nullable = false)
	private String text;

	@Column(name = "requires_sign_off", nullable = false)
	private boolean requiresSignOff;

	@Column(nullable = false)
	private int position;
}
