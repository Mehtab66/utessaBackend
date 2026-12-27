package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.operations.domain.StaffMember;

/** Look up fills the provider type and license type together, and the Medicare form reads both. */
class Cms855iGuessTest {

	private static String guess(String type, String license, String specialty) {
		StaffMember m = new StaffMember();
		m.setDesignation(type);
		m.setLicenseType(license);
		m.setSpecialty(specialty);
		return Cms855i.guess(m);
	}

	@Test
	void anAprnLicenseDoesNotMakeEveryNurseANursePractitioner() {
		assertThat(guess("Nurse practitioner (APRN / CRNP)", "APRN license", "Nurse Practitioner, Pediatrics")).isEqualTo("Nurse Practitioner");
		assertThat(guess("Certified nurse midwife (CNM)", "APRN license", "Advanced Practice Midwife")).isEqualTo("Certified Nurse Midwife (CNM)");
		assertThat(guess("Clinical nurse specialist (CNS)", "APRN license", null)).isEqualTo("Clinical Nurse Specialist (CNS)");
		assertThat(guess("Physician assistant (PA-C)", "PA license", null)).isEqualTo("Physician Assistant");
		assertThat(guess("Other provider", "APRN license", null)).isEqualTo("Nurse Practitioner");
		assertThat(guess("Physician (MD / DO)", "State medical license", "Family Medicine")).isEqualTo("Family Medicine");
	}
}
