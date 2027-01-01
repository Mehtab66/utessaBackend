package com.crm.crm_backend.shared.exception;

import java.time.Instant;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class GlobalExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

	@ExceptionHandler(ApiException.class)
	public ResponseEntity<ErrorResponse> handleApi(ApiException ex, HttpServletRequest request) {
		return build(ex.getStatus(), ex.getMessage(), request.getRequestURI());
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
		String message = ex.getBindingResult().getFieldErrors().stream()
				.map(GlobalExceptionHandler::friendlyFieldError)
				.collect(Collectors.joining(" "));
		return build(HttpStatus.BAD_REQUEST, message, request.getRequestURI());
	}

	@ExceptionHandler({
			MethodArgumentTypeMismatchException.class,
			HttpMessageNotReadableException.class,
			MissingServletRequestParameterException.class,
			IllegalArgumentException.class
	})
	public ResponseEntity<ErrorResponse> handleBadInput(Exception ex, HttpServletRequest request) {
		String message = ex instanceof MissingServletRequestParameterException missing
				? "Missing required parameter: " + missing.getParameterName()
				: "Some values in the request are not valid.";
		return build(HttpStatus.BAD_REQUEST, message, request.getRequestURI());
	}

	@ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
	public ResponseEntity<ErrorResponse> handleTooLarge(HttpServletRequest request) {
		return build(HttpStatus.PAYLOAD_TOO_LARGE, "File is too big. Files can be up to 10 MB.", request.getRequestURI());
	}

	@ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
	public ResponseEntity<ErrorResponse> handleMethod(HttpServletRequest request) {
		return build(HttpStatus.METHOD_NOT_ALLOWED, "That action is not available.", request.getRequestURI());
	}

	@ExceptionHandler({
			org.springframework.web.servlet.resource.NoResourceFoundException.class,
			org.springframework.web.servlet.NoHandlerFoundException.class
	})
	public ResponseEntity<ErrorResponse> handleNotFound(Exception ex, HttpServletRequest request) {
		return build(HttpStatus.NOT_FOUND, "Not found.", request.getRequestURI());
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<ErrorResponse> handleGeneric(Exception ex, HttpServletRequest request) {
		log.error("Unhandled error on {}", request.getRequestURI(), ex);
		return build(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected server error", request.getRequestURI());
	}

	private static String friendlyFieldError(FieldError error) {
		String message = error.getDefaultMessage();
		if (message != null && message.startsWith("size must be between")) {
			String label = fieldLabel(error.getField());
			Integer max = null;
			if (error.getArguments() != null) {
				for (Object arg : error.getArguments()) {
					if (arg instanceof Integer n && (max == null || n > max)) {
						max = n;
					}
				}
			}
			return max == null ? label + " is too long." : label + " can be at most " + max + " characters.";
		}
		if (message != null && (message.startsWith("must be greater than or equal to")
				|| message.startsWith("must be less than or equal to"))) {
			return fieldLabel(error.getField()) + ": " + message + ".";
		}
		return message;
	}

	private static String fieldLabel(String field) {
		if (field == null || field.isBlank()) {
			return "This field";
		}
		if ("mrn".equalsIgnoreCase(field)) {
			return "MRN";
		}
		if ("npi".equalsIgnoreCase(field) || field.toLowerCase().endsWith("npi")) {
			return "NPI";
		}
		String spaced = field.replaceAll("([a-z])([A-Z])", "$1 $2").replace('_', ' ');
		return spaced.substring(0, 1).toUpperCase() + spaced.substring(1);
	}

	private ResponseEntity<ErrorResponse> build(HttpStatus status, String message, String path) {
		ErrorResponse body = new ErrorResponse(
				Instant.now(),
				status.value(),
				status.getReasonPhrase(),
				message,
				path
		);
		return ResponseEntity.status(status).body(body);
	}
}
