package com.crm.crm_backend.crm.application;

import java.time.LocalDate;
import java.util.List;

/** The one connection point to a clearinghouse, so it can be changed later. Tests replace it. */
public interface EligibilityClient {

	/** gender: F, M or null. state: two letters or null. */
	record Person(String first, String last, LocalDate born, String gender, String state) {
	}

	/** relation of the patient to the person the insurance belongs to: 18 the same person, 01 spouse, 19 child, G8 other. */
	record Question(String payerId, String npi, String taxId, String practiceName, String memberId, String groupNumber, Person patient, String relation,
			LocalDate visitOn) {
	}

	/** One line of the benefits, e.g. "Office visit", "$40", "In network". */
	record Line(String what, String amount, String period, String network, String note) {
	}

	record Summary(String plan, LocalDate starts, LocalDate ends, List<Line> copay, List<Line> coinsurance, List<Line> deductible,
			List<Line> outOfPocket, List<String> authorization, List<String> notes) {
	}

	/** outcome: ACTIVE, INACTIVE or UNCONFIRMED. again: the insurer may answer later. */
	record Answer(String outcome, String code, String message, boolean again, Summary summary) {

		static Answer problem(String code, String message, boolean again) {
			return new Answer("UNCONFIRMED", code, message, again, null);
		}
	}

	record Payer(String id, String name) {
	}

	/** The clearinghouse account a check goes through. own: the practice's, not Utessa's. mode: OFF, TEST or LIVE. */
	record Account(boolean own, String mode, String clientId, String clientSecret, String scope, String base, int monthlyLimit) {

		boolean on() {
			return !"OFF".equals(mode);
		}

		boolean live() {
			return "LIVE".equals(mode);
		}

		/** Without the keys, so they can't end up in a log. */
		@Override
		public String toString() {
			return "Account[own=" + own + ", mode=" + mode + "]";
		}
	}

	enum SignIn {
		OK, REFUSED, BLOCKED, NO_ANSWER
	}

	/** Tries the account's keys. Asks no insurer. */
	SignIn signIn(Account account);

	/** Never throws for a refused or failed check: the answer says what went wrong. */
	Answer check(Account account, Question q);

	List<Payer> payers(Account account, String query);
}
