package com.crm.crm_backend.operations.application;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.shared.exception.ApiException;

/** Allowed document-vault and library uploads: PDF, images, and office files. */
final class OpsUploadChecks {

	private static final Set<String> ALLOWED_EXT = Set.of(
			"pdf", "png", "jpg", "jpeg", "gif", "webp", "tif", "tiff",
			"doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "rtf", "odt", "ods", "odp");
	private static final Set<String> INVOICE_EXT = Set.of("pdf", "png", "jpg", "jpeg", "gif", "webp", "tif", "tiff");

	private OpsUploadChecks() {
	}

	static void requireAllowed(MultipartFile file) {
		requireAllowed(file, false);
	}

	static void requireInvoice(MultipartFile file) {
		requireAllowed(file, true);
	}

	static void requireAllowed(MultipartFile file, boolean invoice) {
		String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
		String ext = extension(name);
		if (invoice) {
			if (!INVOICE_EXT.contains(ext)) {
				throw ApiException.badRequest("Upload a PDF or image of the invoice.");
			}
		} else if (!ALLOWED_EXT.contains(ext)) {
			throw ApiException.badRequest("Upload a PDF, image, or office file.");
		}
		byte[] data;
		try {
			data = file.getBytes();
		} catch (IOException ex) {
			throw ApiException.badRequest("Could not read the uploaded file.");
		}
		if (looksLikeProgram(data)) {
			throw ApiException.badRequest("Upload a PDF, image, or office file.");
		}
	}

	private static String extension(String name) {
		int dot = name.lastIndexOf('.');
		if (dot < 0 || dot == name.length() - 1) {
			return "";
		}
		return name.substring(dot + 1).toLowerCase(Locale.US);
	}

	private static boolean looksLikeProgram(byte[] b) {
		if (b.length >= 2 && b[0] == 'M' && b[1] == 'Z') {
			return true;
		}
		if (b.length >= 4 && b[0] == 0x7F && b[1] == 'E' && b[2] == 'L' && b[3] == 'F') {
			return true;
		}
		return b.length >= 2 && b[0] == '#' && b[1] == '!';
	}
}
