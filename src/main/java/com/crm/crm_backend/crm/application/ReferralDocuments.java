package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.OutsideDtos.OutsideFile;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.DocumentInfo;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.FileCipher;

/** Files attached to a referral: what is sent with it and the report that comes back. */
@Component
public class ReferralDocuments {

	public record Stored(String fileName, String contentType, byte[] data, String documentType) {
	}

	private final JdbcTemplate jdbc;
	private final ReferralPdf pdf;
	private final FileGuard guard;
	private final FileCipher cipher;

	public ReferralDocuments(JdbcTemplate jdbc, ReferralPdf pdf, FileGuard guard, FileCipher cipher) {
		this.guard = guard;
		this.cipher = cipher;
		this.jdbc = jdbc;
		this.pdf = pdf;
	}

	public List<DocumentInfo> list(UUID orgId, UUID referralId) {
		return jdbc.query("SELECT id, kind, document_type, file_name, content_type, file_size, uploaded_by_name, created_at, link_id, share_id, shared_at "
				+ "FROM crm_referral_documents WHERE organization_id = ? AND referral_id = ? ORDER BY created_at",
				(rs, i) -> new DocumentInfo(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("document_type"),
						rs.getString("file_name"), rs.getString("content_type"), rs.getInt("file_size"), rs.getString("uploaded_by_name"),
						rs.getTimestamp("created_at").toInstant(), rs.getObject("link_id") != null || rs.getObject("share_id") != null,
						rs.getTimestamp("shared_at") == null ? null : rs.getTimestamp("shared_at").toInstant()), orgId, referralId);
	}

	/** Checks the file really opens (so a fax never fails later because of it) and saves it. */
	public UUID add(UUID orgId, UUID referralId, String kind, String documentType, MultipartFile file, String uploadedBy) {
		if (file == null || file.isEmpty()) {
			throw ApiException.badRequest("Choose a file.");
		}
		if (file.getSize() > ReferralPdf.MAX_FILE_BYTES) {
			throw ApiException.badRequest("Files can be up to 10 MB.");
		}
		String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
		if (!ReferralPdf.FILE_TYPES.contains(type)) {
			throw ApiException.badRequest("Files must be PDF, TIFF, JPG or PNG.");
		}
		byte[] data;
		try {
			data = file.getBytes();
		} catch (IOException ex) {
			throw ApiException.badRequest("The file could not be read.");
		}
		guard.scan(data);
		pdf.toPdf(data, type);
		return save(orgId, referralId, kind, documentType, CrmSupport.clean(file.getOriginalFilename()), type, data, uploadedBy, null);
	}

	/** Saves pages that were already checked, such as a received fax. */
	public void save(UUID orgId, UUID referralId, String kind, String documentType, String name, String type, byte[] data, String uploadedBy) {
		save(orgId, referralId, kind, documentType, name, type, data, uploadedBy, null);
	}

	/** {@code linkId}: the secure link an outside office used to send it. */
	public UUID save(UUID orgId, UUID referralId, String kind, String documentType, String name, String type, byte[] data, String uploadedBy, UUID linkId) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_referral_documents (id, organization_id, referral_id, kind, document_type, file_name, content_type, "
				+ "file_size, file_data, uploaded_by_name, link_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, orgId, referralId, kind,
				CrmSupport.truncate(CrmSupport.clean(documentType) == null ? "Document" : documentType.trim(), 80),
				CrmSupport.truncate(name == null ? "document" : name, 255), type, data.length, cipher.encrypt(data), uploadedBy, linkId);
		return id;
	}

	/** Lets the sending office open our newest report through its link. */
	public void shareReport(UUID orgId, UUID referralId) {
		jdbc.update("UPDATE crm_referral_documents SET shared_at = NOW() WHERE id = (SELECT id FROM crm_referral_documents WHERE organization_id = ? "
				+ "AND referral_id = ? AND kind = 'REPORT' ORDER BY created_at DESC LIMIT 1)", orgId, referralId);
	}

	/**
	 * Files an outside office may open: what it sent itself, plus the documents of our referral (receiver) or the
	 * reports we shared (sender).
	 */
	public List<OutsideFile> forOffice(UUID orgId, UUID referralId, UUID linkId, boolean receiver) {
		return jdbc.query("SELECT id, document_type, file_name, link_id, created_at FROM crm_referral_documents WHERE " + FOR_OFFICE + " ORDER BY created_at",
				(rs, i) -> new OutsideFile(rs.getObject("id", UUID.class), rs.getString("document_type"), linkId.equals(rs.getObject("link_id", UUID.class)),
						rs.getTimestamp("created_at").toInstant()), orgId, referralId, linkId, receiver, receiver);
	}

	public Stored fileForOffice(UUID orgId, UUID referralId, UUID linkId, boolean receiver, UUID documentId) {
		Integer ok = jdbc.queryForObject("SELECT COUNT(*) FROM crm_referral_documents WHERE " + FOR_OFFICE + " AND id = ?", Integer.class, orgId,
				referralId, linkId, receiver, receiver, documentId);
		if (ok == null || ok == 0) {
			throw ApiException.notFound("Document not found.");
		}
		return file(orgId, referralId, documentId);
	}

	public boolean isSharedReport(UUID orgId, UUID referralId, UUID documentId) {
		Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM crm_referral_documents WHERE organization_id = ? AND referral_id = ? AND id = ? "
				+ "AND kind = 'REPORT' AND shared_at IS NOT NULL", Integer.class, orgId, referralId, documentId);
		return n != null && n > 0;
	}

	private static final String FOR_OFFICE = "organization_id = ? AND referral_id = ? AND (link_id = ? OR (? AND kind = 'DOCUMENT') "
			+ "OR (NOT ? AND kind = 'REPORT' AND shared_at IS NOT NULL))";

	public Stored file(UUID orgId, UUID referralId, UUID documentId) {
		List<Stored> rows = jdbc.query("SELECT file_name, content_type, file_data, document_type FROM crm_referral_documents "
				+ "WHERE organization_id = ? AND referral_id = ? AND id = ?",
				(rs, i) -> new Stored(rs.getString(1), rs.getString(2), cipher.decrypt(rs.getBytes(3)), rs.getString(4)), orgId, referralId, documentId);
		if (rows.isEmpty()) {
			throw ApiException.notFound("Document not found.");
		}
		return rows.get(0);
	}

	/** Removes a file added by mistake. Reports are never removed. */
	public void remove(UUID orgId, UUID referralId, UUID documentId) {
		int gone = jdbc.update("DELETE FROM crm_referral_documents WHERE organization_id = ? AND referral_id = ? AND id = ? AND kind = 'DOCUMENT' AND share_id IS NULL",
				orgId, referralId, documentId);
		if (gone == 0) {
			throw ApiException.badRequest("Reports, replies and files from the other office can't be removed.");
		}
	}

	public void copy(UUID orgId, UUID fromReferral, UUID toReferral) {
		jdbc.update("INSERT INTO crm_referral_documents (id, organization_id, referral_id, kind, document_type, file_name, content_type, "
				+ "file_size, file_data, uploaded_by_name) SELECT gen_random_uuid(), organization_id, ?, kind, document_type, file_name, "
				+ "content_type, file_size, file_data, uploaded_by_name FROM crm_referral_documents "
				+ "WHERE organization_id = ? AND referral_id = ? AND kind = 'DOCUMENT'", toReferral, orgId, fromReferral);
	}

	/**
	 * Gives the other practice its own copy, still encrypted. {@code only}: one document, or null for all of this kind.
	 * Only files that belong to this referral are copied.
	 */
	void give(UUID fromOrg, UUID fromReferral, UUID toOrg, UUID toReferral, UUID shareId, String kind, UUID only) {
		jdbc.update("INSERT INTO crm_referral_documents (id, organization_id, referral_id, kind, document_type, file_name, content_type, "
				+ "file_size, file_data, uploaded_by_name, share_id) SELECT gen_random_uuid(), ?, ?, kind, document_type, file_name, "
				+ "content_type, file_size, file_data, uploaded_by_name, ? FROM crm_referral_documents "
				+ "WHERE organization_id = ? AND referral_id = ? AND kind = ? AND (?::uuid IS NULL OR id = ?)", toOrg, toReferral, shareId, fromOrg,
				fromReferral, kind, only, only);
	}

	/** Every file of one kind as PDF pages, oldest first. */
	public List<byte[]> pdfs(UUID orgId, UUID referralId, String kind) {
		return jdbc.query("SELECT file_data, content_type FROM crm_referral_documents WHERE organization_id = ? AND referral_id = ? "
				+ "AND kind = ? ORDER BY created_at", (rs, i) -> pdf.toPdf(cipher.decrypt(rs.getBytes(1)), rs.getString(2)), orgId, referralId, kind);
	}

	/** Documents specialists usually ask for. Guidance only: a referral can always be sent without them. */
	public static List<String> requiredFor(String specialty, String service) {
		String s = ((specialty == null ? "" : specialty) + " " + (service == null ? "" : service)).toLowerCase(Locale.ROOT);
		if (s.contains("cardio") || s.contains("heart")) {
			return List.of("Last visit note", "ECG", "Medication list", "Insurance card");
		}
		if (s.contains("ortho") || s.contains("spine")) {
			return List.of("Last visit note", "X-ray or MRI report", "Insurance card");
		}
		if (s.contains("derma") || s.contains("skin")) {
			return List.of("Last visit note", "Photos", "Insurance card");
		}
		if (s.contains("gastro") || s.contains("endocrin") || s.contains("nephro") || s.contains("rheum")) {
			return List.of("Last visit note", "Lab results", "Medication list", "Insurance card");
		}
		return List.of("Last visit note", "Medication list", "Insurance card");
	}
}
