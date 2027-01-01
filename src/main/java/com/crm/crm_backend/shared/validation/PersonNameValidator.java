package com.crm.crm_backend.shared.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class PersonNameValidator implements ConstraintValidator<PersonName, String> {

	private boolean required;
	private String field;

	@Override
	public void initialize(PersonName annotation) {
		this.required = annotation.required();
		this.field = annotation.field();
	}

	@Override
	public boolean isValid(String value, ConstraintValidatorContext context) {
		String message = PersonNames.error(value, required, field);
		if (message.isEmpty()) {
			return true;
		}
		context.disableDefaultConstraintViolation();
		context.buildConstraintViolationWithTemplate(message).addConstraintViolation();
		return false;
	}
}
