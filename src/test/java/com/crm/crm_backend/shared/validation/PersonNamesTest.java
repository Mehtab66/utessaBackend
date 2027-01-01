package com.crm.crm_backend.shared.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.crm.crm_backend.shared.exception.ApiException;

class PersonNamesTest {

	@ParameterizedTest
	@ValueSource(strings = { "Ada", "McDonald", "O'Connor", "de Silva", "Anne-Marie", "José", "J.", "J. R.", "St. John", "李", "Mary Jane" })
	void acceptsLegalNameForms(String name) {
		assertThat(PersonNames.error(name, true, "First name")).isEmpty();
		assertThat(PersonNames.isValid(name, true)).isTrue();
	}

	@Test
	void trimsAndCollapsesSpacesWithoutChangingCapitalization() {
		assertThat(PersonNames.normalize("  McDonald  ")).isEqualTo("McDonald");
		assertThat(PersonNames.normalize("  O'Connor   de  Silva ")).isEqualTo("O'Connor de Silva");
		assertThat(PersonNames.require("  de Silva  ", true, "Last name")).isEqualTo("de Silva");
	}

	@Test
	void lastNameMayBeBlankForASingleLegalName() {
		assertThat(PersonNames.error("  ", false, "Last name")).isEmpty();
		assertThat(PersonNames.require("  ", false, "Last name")).isNull();
		assertThat(PersonNames.requireFullName("Madonna", "Name")).isEqualTo("Madonna");
	}

	@Test
	void rejectsMissingRequiredNamesAndOverlongNames() {
		assertThat(PersonNames.error("   ", true, "First name")).isEqualTo("First name is required.");
		assertThat(PersonNames.error("A".repeat(51), true, "First name")).isEqualTo("First name must be 50 characters or fewer.");
		assertThat(PersonNames.error("A".repeat(50), true, "First name")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = { "Ada1", "Ada😀", "Ada@Lovelace", "-Ada", "Ada-", "Ada'", "Anne--Marie", "O''Connor" })
	void rejectsInvalidNames(String name) {
		assertThat(PersonNames.error(name, true, "First name")).isNotBlank();
	}

	@Test
	void rejectsControlCharacters() {
		assertThat(PersonNames.error("Ada\u0007", true, "First name")).isEqualTo("First name cannot include control characters.");
	}

	@Test
	void requireThrowsTheSameMessageTheFormsShow() {
		assertThatThrownBy(() -> PersonNames.require("Ada1", true, "First name"))
				.isInstanceOf(ApiException.class)
				.hasMessage("First name can include letters, spaces, hyphens, apostrophes, and periods.");
	}

	@Test
	void fullNameAcceptsATitleAndRejectsANumericLastName() {
		assertThat(PersonNames.requireFullName("  Dr.  Ada Nguyen ", "Name")).isEqualTo("Dr. Ada Nguyen");
		assertThatThrownBy(() -> PersonNames.requireFullName("Ada 1", "Name"))
				.isInstanceOf(ApiException.class);
	}
}
