package com.crm.crm_backend.crm.application;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.shared.exception.ApiException;
import com.lowagie.text.Document;
import com.lowagie.text.pdf.PdfArray;
import com.lowagie.text.pdf.PdfCopy;
import com.lowagie.text.pdf.PdfDictionary;
import com.lowagie.text.pdf.PdfName;
import com.lowagie.text.pdf.PdfObject;
import com.lowagie.text.pdf.PdfReader;

/**
 * Checks files before they are kept. Every upload goes to the virus scanner (ClamAV) when one is connected.
 * A file from an outside office is never kept as it came: it is rebuilt as a new PDF with its pages only, so
 * scripts, attached files and actions that start programs are left behind.
 */
@Component
public class FileGuard {

	private static final Logger log = LoggerFactory.getLogger(FileGuard.class);
	private static final int CHUNK = 64 * 1024;

	private final ReferralPdf pdf;
	private final String host;
	private final int port;

	public FileGuard(ReferralPdf pdf, @Value("${files.scan-host:}") String host, @Value("${files.scan-port:3310}") int port) {
		this.pdf = pdf;
		this.host = host == null ? "" : host.trim();
		this.port = port;
	}

	public boolean scannerConnected() {
		return !host.isEmpty();
	}

	/** Refuses a file with a virus. When a scanner is set up but doesn't answer, the file is refused too. */
	public void scan(byte[] data) {
		if (!scannerConnected()) {
			return;
		}
		String answer;
		try {
			answer = clamav(data);
		} catch (IOException ex) {
			log.error("Virus scanner {}:{} did not answer: {}", host, port, ex.getMessage());
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Files can't be checked for viruses right now. Please try again later.");
		}
		if (answer.endsWith("FOUND")) {
			log.warn("Virus scanner refused an upload: {}", answer);
			throw ApiException.badRequest("This file was refused because it may contain a virus.");
		}
		if (!answer.endsWith("OK")) {
			log.error("Virus scanner answered: {}", answer);
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Files can't be checked for viruses right now. Please try again later.");
		}
	}

	/** A file from outside: scanned, then rebuilt as a plain PDF. */
	public byte[] fromOutside(byte[] data) {
		if (data == null || data.length == 0) {
			throw ApiException.badRequest("Choose a file.");
		}
		if (data.length > ReferralPdf.MAX_FILE_BYTES) {
			throw ApiException.badRequest("Files can be up to 10 MB.");
		}
		String type = ReferralPdf.typeOf(data);
		if (type == null) {
			throw ApiException.badRequest("Files must be PDF, TIFF, JPG or PNG.");
		}
		scan(data);
		return rebuild(pdf.toPdf(data, type));
	}

	private byte[] rebuild(byte[] source) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			PdfReader reader = new PdfReader(source);
			int n = reader.getNumberOfPages();
			if (n > ReferralPdf.MAX_FAX_PAGES) {
				throw ApiException.badRequest("Files can have up to " + ReferralPdf.MAX_FAX_PAGES + " pages.");
			}
			Document doc = new Document();
			PdfCopy copy = new PdfCopy(doc, out);
			doc.open();
			for (int i = 1; i <= n; i++) {
				clean(reader.getPageN(i));
				copy.addPage(copy.getImportedPage(reader, i));
			}
			copy.freeReader(reader);
			reader.close();
			doc.close();
		} catch (ApiException ex) {
			throw ex;
		} catch (Exception ex) {
			throw ApiException.badRequest("This file could not be read. Try saving it as a PDF.");
		}
		return out.toByteArray();
	}

	/** Keeps filled-in form fields visible, but removes everything a click or opening the page could start. */
	private static void clean(PdfDictionary page) {
		page.remove(PdfName.AA);
		PdfObject found = PdfReader.getPdfObject(page.get(PdfName.ANNOTS));
		if (!(found instanceof PdfArray annotations)) {
			return;
		}
		PdfArray kept = new PdfArray();
		for (int i = 0; i < annotations.size(); i++) {
			PdfObject ref = annotations.getPdfObject(i);
			if (!(PdfReader.getPdfObject(ref) instanceof PdfDictionary a)) {
				continue;
			}
			String kind = String.valueOf(PdfReader.getPdfObject(a.get(PdfName.SUBTYPE)));
			if (!kind.equals("/Widget") && !kind.equals("/FreeText") && !kind.equals("/Stamp") && !kind.equals("/Ink") && !kind.equals("/Highlight")) {
				continue;
			}
			a.remove(PdfName.A);
			a.remove(PdfName.AA);
			a.remove(PdfName.PARENT);
			kept.add(ref);
		}
		if (kept.size() == 0) {
			page.remove(PdfName.ANNOTS);
		} else {
			page.put(PdfName.ANNOTS, kept);
		}
	}

	/** ClamAV's INSTREAM command: the file in chunks, each with its length, then a zero length. */
	private String clamav(byte[] data) throws IOException {
		try (Socket s = new Socket()) {
			s.connect(new InetSocketAddress(host, port), 3000);
			s.setSoTimeout(30000);
			DataOutputStream out = new DataOutputStream(s.getOutputStream());
			out.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
			for (int at = 0; at < data.length; at += CHUNK) {
				int n = Math.min(CHUNK, data.length - at);
				out.writeInt(n);
				out.write(data, at, n);
			}
			out.writeInt(0);
			out.flush();
			return new String(s.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).replace("\0", "").trim();
		}
	}
}
