package com.crm.crm_backend.identity.api.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(
		@NotBlank @Email String email,
		@NotBlank String password,
		Boolean rememberMe
) {
	public boolean remember() {
		return Boolean.TRUE.equals(rememberMe);
	}
}
