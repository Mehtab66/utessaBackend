package com.crm.crm_backend.timeclock.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** An in-app Time Clock alert for one person (also emailed when the practice allows it). */
@Getter
@Setter
@Entity
@Table(name = "tc_alerts")
public class TcAlert extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(nullable = false)
	private String kind;

	@Column(nullable = false)
	private String title;

	@Column(columnDefinition = "TEXT")
	private String body;

	private String link;

	@Column(name = "ref_key")
	private String refKey;

	@Column(name = "read_at")
	private Instant readAt;
}
