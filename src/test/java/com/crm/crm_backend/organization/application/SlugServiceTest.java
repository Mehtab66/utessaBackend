package com.crm.crm_backend.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;

class SlugServiceTest {

	private static final String WEB_NAME = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";

	private static SlugService withTaken(String... taken) {
		OrganizationRepository repo = mock(OrganizationRepository.class);
		when(repo.existsBySlug(anyString())).thenAnswer(i -> Set.of(taken).contains(i.<String>getArgument(0)));
		return new SlugService(repo);
	}

	@Test
	void ordinaryAndRepeatedNamesStayAsBefore() {
		assertThat(withTaken().uniqueSlug("Smith Clinic")).isEqualTo("smith-clinic");
		assertThat(withTaken("smith-clinic").uniqueSlug("Smith Clinic")).isEqualTo("smith-clinic-1");
		assertThat(withTaken().uniqueSlug("***")).isEqualTo("org");
	}

	@Test
	void addressesUtessaNeedsAreNeverGivenToAPractice() {
		for (String name : SlugService.RESERVED) {
			assertThat(withTaken().uniqueSlug(name)).isEqualTo(name + "-1");
		}
	}

	@Test
	void longNamesFitAWebAddressEvenWithANumber() {
		String name = "a".repeat(62) + " clinic";
		String first = withTaken().uniqueSlug(name);
		assertThat(first).isEqualTo("a".repeat(62)).matches(WEB_NAME);
		String longest = "b".repeat(200);
		assertThat(withTaken("b".repeat(63)).uniqueSlug(longest)).hasSize(63).endsWith("-1").matches(WEB_NAME);
	}
}
