package com.crm.crm_backend.identity.api.dto;

import com.crm.crm_backend.shared.validation.PersonName;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record SignupRequest(
		@NotBlank(message = "Add your full name.")
		String fullName,

		@PersonName(required = false, field = "First name")
		String firstName,

		@PersonName(required = false, field = "Last name")
		String lastName,

		@NotBlank(message = "Enter a valid work email.")
		@Email(message = "Enter a valid work email.")
		String email,

		@NotBlank(message = "Use a password of at least 8 characters.")
		@Size(min = 8, max = 64, message = "Use a password of at least 8 characters.")
		String password,

		@NotBlank(message = "Add your practice name.")
		String organizationName,

		@NotNull(message = "Choose your team size.")
		@Min(value = 1, message = "Choose your team size.")
		Integer teamSizeBand,

		@NotBlank(message = "Enter your phone number.")
		String phone,

		@AssertTrue(message = "Accept the terms and BAA to create your account.")
		boolean termsAccepted,

		boolean newsOptIn
) {
}
