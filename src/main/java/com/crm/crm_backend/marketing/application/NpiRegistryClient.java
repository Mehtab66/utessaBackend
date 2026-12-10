package com.crm.crm_backend.marketing.application;

import java.util.List;

import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;

/** Searches the public CMS NPI Registry. Tests replace it so they never call the internet. */
public interface NpiRegistryClient {

	/** kind: INDIVIDUAL, ORGANIZATION or null for both. */
	record Query(String firstName, String lastName, String organizationName, String taxonomy, String city, String state,
			String postalCode, String npi, String kind) {

		public Query(String firstName, String lastName, String organizationName, String taxonomy, String city, String state,
				String postalCode, String npi) {
			this(firstName, lastName, organizationName, taxonomy, city, state, postalCode, npi, null);
		}
	}

	List<NpiResult> search(Query q);
}
