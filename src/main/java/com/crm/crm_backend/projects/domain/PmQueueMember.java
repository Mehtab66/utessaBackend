package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Extra person on a queue beyond everyone who holds the queue's role. */
@Getter
@Setter
@Entity
@Table(name = "pm_queue_members")
public class PmQueueMember extends PmEntity {

	@Column(name = "queue_id", nullable = false)
	private UUID queueId;

	@Column(name = "user_id", nullable = false)
	private UUID userId;
}
