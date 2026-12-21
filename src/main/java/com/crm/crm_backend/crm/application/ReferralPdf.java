package com.crm.crm_backend.crm.application;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.application.PracticeLetterhead.Letterhead;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.shared.exception.ApiException;
import com.lowagie.text.Document;
import com.lowagie.text.DocumentException;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Image;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfCopy;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.PdfWriter;

/** Builds the pages Utessa faxes: cover, referral form, reply form and short letters, black on white for fax machines. */
@Component
public class ReferralPdf {

	public static final int MAX_FAX_PAGES = 200;
	public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
	private static final long MAX_PIXELS = 60_000_000L;
	public static final Set<String> FILE_TYPES = Set.of("application/pdf", "image/tiff", "image/jpeg", "image/png");
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

	private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 20);
	private static final Font HEAD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 13);
	private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 11);
	private static final Font TEXT = FontFactory.getFont(FontFactory.HELVETICA, 11);

	private static final String CONFIDENTIAL = "CONFIDENTIAL. This fax contains protected health information meant only for the office named above. "
			+ "If you received it by mistake, please call the sender right away, do not read, copy or share it, and destroy all pages.";

	/** A cover page. It never names the patient, because it may sit on a shared fax machine. */
	public byte[] cover(Letterhead from, String toName, String toFax, String toPerson, Integer pages, String note) {
		return build(doc -> {
			doc.add(p(from.name(), TITLE, 4));
			doc.add(p("FAX", HEAD, 14));
			PdfPTable t = table();
			row(t, "To", toName);
			row(t, "Attention", toPerson);
			row(t, "Fax", toFax == null ? null : RingCentralService.formatPhone(toFax));
			row(t, "From", from.name());
			row(t, "Phone", from.phone());
			row(t, "Reply fax", from.fax());
			row(t, "Date", DAY.format(LocalDate.now()));
			row(t, "Pages", pages == null ? null : String.valueOf(pages));
			doc.add(t);
			if (CrmSupport.clean(note) != null) {
				doc.add(p("Note", BOLD, 2));
				doc.add(p(note, TEXT, 12));
			}
			doc.add(p(CONFIDENTIAL, BOLD, 0));
		});
	}

	/** The whole referral: cover, form, reply form, then the attached documents. */
	public byte[] referral(Letterhead from, Referral r, Patient patient, String officeName, String officeFax, String note,
			List<byte[]> documents, String webAddress) {
		byte[] form = form(from, r, patient, officeName);
		byte[] reply = reply(from, r, patient, webAddress);
		int pages = 1 + pages(form) + pages(reply) + documents.stream().mapToInt(this::pages).sum();
		if (pages > MAX_FAX_PAGES) {
			throw ApiException.badRequest("This fax would be " + pages + " pages. The limit is " + MAX_FAX_PAGES + ". Remove some documents.");
		}
		List<byte[]> all = new java.util.ArrayList<>(List.of(cover(from, officeName, officeFax, r.getReferredToProvider(), pages, note), form, reply));
		all.addAll(documents);
		return merge(all);
	}

	/** The referral form and its documents as one file, for an office that opens it online. */
	public byte[] download(Letterhead from, Referral r, Patient patient, String officeName, List<byte[]> documents) {
		List<byte[]> all = new java.util.ArrayList<>(List.of(form(from, r, patient, officeName)));
		all.addAll(documents);
		return merge(all);
	}

	/** A referral typed into the practice's web form, then the files the sender added. */
	public byte[] webForm(String practiceName, String senderEmail, com.crm.crm_backend.crm.api.dto.OutsideDtos.WebReferral f, List<byte[]> files) {
		List<byte[]> all = new java.util.ArrayList<>(List.of(build(doc -> {
			doc.add(p("Referral from the web form", TITLE, 2));
			doc.add(p(f.officeName() + " to " + practiceName + ", " + DAY.format(LocalDate.now()), TEXT, 10));
			if (f.urgent()) {
				doc.add(p("URGENT", TITLE, 8));
			}
			doc.add(p("Patient", HEAD, 4));
			PdfPTable t = table();
			row(t, "Name", f.patientFirstName().trim() + " " + f.patientLastName().trim());
			row(t, "Date of birth", DAY.format(f.patientDateOfBirth()));
			row(t, "Phone", RingCentralService.formatPhone(f.patientPhone()));
			row(t, "Insurance", f.insurancePayer());
			row(t, "Member ID", f.memberId());
			row(t, "Authorization", f.authorizationNumber());
			doc.add(t);
			doc.add(p("Referral", HEAD, 4));
			t = table();
			row(t, "Service needed", f.serviceRequested());
			row(t, "Reason", f.reason());
			row(t, "Diagnosis (ICD-10)", f.diagnosisCodes());
			doc.add(t);
			doc.add(p("From", HEAD, 4));
			t = table();
			row(t, "Office", f.officeName());
			row(t, "Referring doctor", f.referringProviderName());
			row(t, "NPI", f.referringProviderNpi());
			row(t, "Phone", RingCentralService.formatPhone(f.officePhone()));
			row(t, "Fax", CrmSupport.clean(f.officeFax()) == null ? null : RingCentralService.formatPhone(f.officeFax()));
			row(t, "Email (confirmed by code)", senderEmail);
			doc.add(t);
		})));
		all.addAll(files);
		return merge(all);
	}

	private static byte[] form(Letterhead from, Referral r, Patient patient, String officeName) {
		return build(doc -> {
			doc.add(p("Patient referral", TITLE, 2));
			doc.add(p(from.name() + " to " + officeName + "     Reference " + reference(r), TEXT, 10));
			if (r.getPriority() != null && "URGENT".equals(r.getPriority().name())) {
				doc.add(p("URGENT", TITLE, 8));
			}
			doc.add(p("Patient", HEAD, 4));
			PdfPTable t = table();
			row(t, "Name", patient.getFullName());
			row(t, "Date of birth", patient.getDateOfBirth() == null ? "Not on file" : DAY.format(patient.getDateOfBirth()));
			row(t, "Phone", patient.getPhone() == null ? null : RingCentralService.formatPhone(patient.getPhone()));
			row(t, "Insurance", r.getInsurancePayer());
			row(t, "Member ID", r.getMemberId());
			row(t, "Authorization", r.getAuthorizationNumber());
			doc.add(t);
			doc.add(p("Referral", HEAD, 4));
			t = table();
			row(t, "Service needed", r.getServiceRequested());
			row(t, "Reason", r.getReason());
			row(t, "Diagnosis (ICD-10)", r.getDiagnosisCodes());
			row(t, "Priority", CrmSupport.humanize(r.getPriority()));
			row(t, "Specialist", r.getReferredToProvider());
			doc.add(t);
			doc.add(p("From", HEAD, 4));
			t = table();
			row(t, "Referring doctor", r.getReferringProviderName());
			row(t, "NPI", r.getReferringProviderNpi());
			row(t, "Practice", from.name());
			row(t, "Phone", from.phone());
			row(t, "Fax", from.fax());
			doc.add(t);
		});
	}

	private static byte[] reply(Letterhead from, Referral r, Patient patient, String webAddress) {
		return build(doc -> {
			doc.add(p("Please reply to this referral", TITLE, 4));
			doc.add(p(from.fax() == null ? "Please call or fax " + from.name() + " with your answer."
					: "Mark one box and fax this page to " + from.fax() + ".", BOLD, 10));
			PdfPTable t = table();
			row(t, "Patient", patient.getFullName());
			row(t, "Date of birth", patient.getDateOfBirth() == null ? null : DAY.format(patient.getDateOfBirth()));
			row(t, "Service", r.getServiceRequested());
			row(t, "Reference", reference(r));
			doc.add(t);
			for (String line : List.of("[   ]  Accepted. We will call the patient.",
					"[   ]  Scheduled.  Date: ____________________   Time: ______________",
					"[   ]  We need more information: ______________________________________",
					"[   ]  Not accepted.  Reason: __________________________________________",
					"[   ]  We could not reach the patient.")) {
				doc.add(p(line, TEXT, 18));
			}
			doc.add(p("After the visit, please fax us your report.", BOLD, webAddress == null ? 18 : 10));
			if (webAddress != null) {
				// The number alone opens nothing: a link goes to the email we have on file for the office
				doc.add(p("Or answer online: go to " + webAddress + " and enter reference " + reference(r) + ".", TEXT, 18));
			}
			doc.add(p("Name: ______________________________     Date: ____________________", TEXT, 0));
		});
	}

	/** A cover page and one page of plain text about one patient (status, request for a report or information). */
	public byte[] letter(Letterhead from, Referral r, Patient patient, String officeName, String officeFax, String title, List<String> lines) {
		byte[] page = build(doc -> {
			doc.add(p(title, TITLE, 10));
			PdfPTable t = table();
			row(t, "Patient", patient.getFullName());
			row(t, "Date of birth", patient.getDateOfBirth() == null ? null : DAY.format(patient.getDateOfBirth()));
			row(t, "Service", r.getServiceRequested());
			row(t, "Reference", reference(r));
			doc.add(t);
			for (String line : lines) {
				doc.add(p(line, TEXT, 10));
			}
			doc.add(p(from.name() + (from.phone() == null ? "" : "\nPhone " + from.phone()) + (from.fax() == null ? "" : "\nFax " + from.fax()), BOLD, 0));
		});
		return merge(List.of(cover(from, officeName, officeFax, null, 1 + pages(page), null), page));
	}

	public byte[] withCover(Letterhead from, String officeName, String officeFax, String person, byte[] document, String note) {
		return merge(List.of(cover(from, officeName, officeFax, person, 1 + pages(document), note), document));
	}

	/** A one-page letter about no patient in particular, such as "you sent this to the wrong number". */
	public byte[] notice(Letterhead from, String officeName, String officeFax, String title, List<String> lines) {
		byte[] page = build(doc -> {
			doc.add(p(title, TITLE, 10));
			for (String line : lines) {
				doc.add(p(line, TEXT, 10));
			}
			doc.add(p(from.name() + (from.phone() == null ? "" : "\nPhone " + from.phone()) + (from.fax() == null ? "" : "\nFax " + from.fax()), BOLD, 0));
		});
		return merge(List.of(cover(from, officeName, officeFax, null, 1 + pages(page), null), page));
	}

	/** What a file really is, from its first bytes. The type a browser or sender claims is not trusted. Null = not supported. */
	public static String typeOf(byte[] d) {
		if (d == null || d.length < 8) {
			return null;
		}
		String head = new String(d, 0, Math.min(d.length, 1024), java.nio.charset.StandardCharsets.ISO_8859_1);
		if (head.contains("%PDF-")) {
			return "application/pdf";
		}
		if (head.startsWith("II*\0") || head.startsWith("MM\0*")) {
			return "image/tiff";
		}
		if (head.startsWith("\u00FF\u00D8\u00FF")) {
			return "image/jpeg";
		}
		return head.startsWith("\u0089PNG\r\n") ? "image/png" : null;
	}

	/** Pages {@code from} to {@code to} (both included, first page is 1) as their own PDF. */
	public byte[] pick(byte[] pdf, int from, int to) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			PdfReader reader = new PdfReader(pdf);
			Document doc = new Document();
			PdfCopy copy = new PdfCopy(doc, out);
			doc.open();
			for (int i = from; i <= to; i++) {
				copy.addPage(copy.getImportedPage(reader, i));
			}
			copy.freeReader(reader);
			reader.close();
			doc.close();
		} catch (Exception ex) {
			throw ApiException.badRequest("This fax could not be split. Open it and create the referrals one by one.");
		}
		return out.toByteArray();
	}

	/** Turns an uploaded file into PDF pages. Says plainly what is wrong when the file can't be read. */
	public byte[] toPdf(byte[] data, String contentType) {
		try {
			if ("application/pdf".equals(contentType)) {
				PdfReader reader = new PdfReader(data);
				boolean locked = reader.isEncrypted();
				int n = reader.getNumberOfPages();
				reader.close();
				if (locked) {
					throw ApiException.badRequest("This PDF is protected. Save it again without a password, then add it.");
				}
				if (n < 1) {
					throw new IllegalArgumentException("no pages");
				}
				return data;
			}
			return build(doc -> {
				if ("image/tiff".equals(contentType)) {
					addTiff(doc, data);
				} else {
					addImage(doc, Image.getInstance(data));
				}
			});
		} catch (ApiException ex) {
			throw ex;
		} catch (Exception ex) {
			throw ApiException.badRequest("This file could not be read. Try saving it as a PDF.");
		}
	}

	public int pages(byte[] pdf) {
		try {
			PdfReader reader = new PdfReader(pdf);
			int n = reader.getNumberOfPages();
			reader.close();
			return n;
		} catch (Exception ex) {
			throw new IllegalStateException("Could not read a PDF", ex);
		}
	}

	/** Short code printed on the fax, so a returned page can be matched to its referral. */
	public static String reference(Referral r) {
		return r.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT);
	}

	public static String when(Instant at, ZoneId zone) {
		return DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy 'at' h:mm a z", Locale.US).withZone(zone).format(at);
	}

	// ── internals ───────────────────────────────────────────────────────

	private interface Body {
		void write(Document doc) throws Exception;
	}

	private static byte[] build(Body body) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Document doc = new Document(PageSize.LETTER, 54, 54, 54, 54);
		try {
			PdfWriter.getInstance(doc, out);
			doc.open();
			body.write(doc);
			doc.close();
		} catch (RuntimeException ex) {
			throw ex;
		} catch (Exception ex) {
			throw new IllegalStateException("Could not build the document", ex);
		}
		return out.toByteArray();
	}

	private static byte[] merge(List<byte[]> parts) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			Document doc = new Document();
			PdfCopy copy = new PdfCopy(doc, out);
			doc.open();
			for (byte[] part : parts) {
				PdfReader reader = new PdfReader(part);
				for (int i = 1; i <= reader.getNumberOfPages(); i++) {
					copy.addPage(copy.getImportedPage(reader, i));
				}
				copy.freeReader(reader);
				reader.close();
			}
			doc.close();
		} catch (Exception ex) {
			throw new IllegalStateException("Could not put the fax together", ex);
		}
		return out.toByteArray();
	}

	/** Every page of a TIFF (the usual format of e-fax services). */
	private static void addTiff(Document doc, byte[] data) throws Exception {
		ImageReader reader = ImageIO.getImageReadersByFormatName("tiff").next();
		try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
			reader.setInput(in);
			int n = reader.getNumImages(true);
			if (n < 1 || n > MAX_FAX_PAGES) {
				throw new IllegalArgumentException("pages: " + n);
			}
			for (int i = 0; i < n; i++) {
				if ((long) reader.getWidth(i) * reader.getHeight(i) > MAX_PIXELS) {
					throw new IllegalArgumentException("page too large");
				}
				Image img = Image.getInstance(reader.read(i), null);
				// Standard fax pages have half the lines of their width resolution, so stretch them back
				img.scaleAbsolute(img.getWidth() * pixelAspect(reader.getImageMetadata(i)), img.getHeight());
				addImage(doc, img);
			}
		} finally {
			reader.dispose();
		}
	}

	private static float pixelAspect(IIOMetadata meta) {
		var found = ((org.w3c.dom.Element) meta.getAsTree("javax_imageio_1.0")).getElementsByTagName("PixelAspectRatio");
		if (found.getLength() > 0) {
			float v = Float.parseFloat(((org.w3c.dom.Element) found.item(0)).getAttribute("value"));
			if (v > 0.2f && v < 5f) {
				return v;
			}
		}
		return 1f;
	}

	private static void addImage(Document doc, Image img) throws DocumentException {
		Rectangle size = doc.getPageSize();
		doc.newPage();
		img.scaleToFit(size.getWidth() - doc.leftMargin() - doc.rightMargin(), size.getHeight() - doc.topMargin() - doc.bottomMargin() - 4);
		img.setAlignment(Element.ALIGN_CENTER);
		doc.add(img);
	}

	private static Paragraph p(String text, Font font, float after) {
		Paragraph p = new Paragraph(safe(text), font);
		p.setSpacingAfter(after);
		return p;
	}

	private static PdfPTable table() throws DocumentException {
		PdfPTable t = new PdfPTable(2);
		t.setWidthPercentage(100);
		t.setWidths(new float[] { 30, 70 });
		t.setSpacingAfter(12);
		return t;
	}

	private static void row(PdfPTable t, String label, String value) {
		if (CrmSupport.clean(value) == null) {
			return;
		}
		for (Phrase ph : List.of(new Phrase(label, BOLD), new Phrase(safe(value), TEXT))) {
			PdfPCell c = new PdfPCell(ph);
			c.setPadding(5);
			c.setBorderColor(Color.BLACK);
			c.setBorderWidth(0.5f);
			t.addCell(c);
		}
	}

	/** The built-in PDF font has Western European letters only; others lose their accent instead of disappearing. */
	static String safe(String text) {
		if (text == null) {
			return "";
		}
		var latin = java.nio.charset.Charset.forName("windows-1252").newEncoder();
		StringBuilder out = new StringBuilder();
		text.codePoints().forEach(cp -> {
			String ch = new String(Character.toChars(cp));
			if (ch.equals("\n") || latin.canEncode(ch)) {
				out.append(ch);
				return;
			}
			String plain = switch (ch) {
				case "Ł" -> "L";
				case "ł" -> "l";
				case "Đ" -> "D";
				case "đ" -> "d";
				case "ı" -> "i";
				default -> Normalizer.normalize(ch, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
			};
			out.append(latin.canEncode(plain) ? plain : "?");
		});
		return out.toString();
	}
}
