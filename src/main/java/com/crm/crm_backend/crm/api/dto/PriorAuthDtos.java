package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.crm.crm_backend.crm.application.PriorAuthAnswers.Ask;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** Prior authorization tests in Availity's sandbox. */
public final class PriorAuthDtos {

	private PriorAuthDtos() {
	}

	/** One of Availity's made-up orders. */
	public record Story(String key, String order, String code, String patient) {
	}

	/** number: the authorization number, or the reference while the insurer decides. */
	public record Test(UUID id, String story, String status, String message, List<Ask> questions, Map<String, String> answers, String number,
			Instant submittedAt, String requestedByName, Instant createdAt, Instant updatedAt) {
	}

	/** available: the practice's Availity account is in test mode. */
	public record Info(boolean available, List<Story> stories, List<Test> tests) {
	}

	public record StartBody(@NotBlank(message = "Choose a test order.") String story) {
	}

	public record AccessBody(@NotBlank(message = "Choose the insurer from the list.") @Pattern(regexp = "[\\x21-\\x7e]{1,80}", message = "This payer ID is not right.") String payerId) {
	}

	/** result: AVAILABLE, NO_PERMISSION, KEYS, BLOCKED or UNCLEAR. detail: what Availity said, when it is not clear. */
	public record Access(String result, String detail) {
	}

	/** The answers by question ID. */
	public record AnswersBody(@NotNull(message = "Answer the questions first.") Map<String, String> answers) {
	}
}
