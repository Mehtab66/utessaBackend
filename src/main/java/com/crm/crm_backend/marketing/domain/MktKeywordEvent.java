package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** An inbound text checked for opt-out / help words. */
@Getter
@Setter
@Entity
@Table(name = "mkt_keyword_events")
public class MktKeywordEvent extends MktEntity {

	@Column(name = "message_id")
	private UUID messageId;

	@Column(name = "phone")
	private String phone;

	@Column(name = "keyword")
	private String keyword;

	@Column(name = "action")
	private String action;
}
