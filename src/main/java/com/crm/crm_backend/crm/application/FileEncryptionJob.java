package com.crm.crm_backend.crm.application;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.shared.security.FileCipher;

/** Once FILE_ENCRYPTION_KEY is set, encrypts the files that were saved before, a few at a time. */
@Component
public class FileEncryptionJob {

	private static final Logger log = LoggerFactory.getLogger(FileEncryptionJob.class);
	private static final int BATCH = 10;

	private final JdbcTemplate jdbc;
	private final FileCipher cipher;
	private final TransactionTemplate tx;
	private volatile boolean finished;

	public FileEncryptionJob(JdbcTemplate jdbc, FileCipher cipher, PlatformTransactionManager tm) {
		this.jdbc = jdbc;
		this.cipher = cipher;
		this.tx = new TransactionTemplate(tm);
	}

	@ScheduledJob(key = "file-encryption", name = "File encryption", group = "Patient Access", every = "${files.encrypt-interval-ms:15000}",
			about = "Encrypts older fax and referral files. Does nothing once all are done.")
	public void scheduled() {
		if (!finished && cipher.enabled()) {
			run();
		}
	}

	/** New files are always encrypted, so once nothing is left this never has to look again. */
	public int run() {
		int done = 0;
		for (String table : List.of("crm_faxes", "crm_referral_documents")) {
			Integer n = tx.execute(s -> batch(table));
			done += n == null ? 0 : n;
		}
		JobRun.ok(done);
		if (done == 0) {
			finished = true;
		} else {
			log.info("Encrypted {} older files", done);
		}
		return done;
	}

	private int batch(String table) {
		List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, file_data FROM " + table
				+ " WHERE file_data IS NOT NULL AND substring(file_data FROM 1 FOR 5) <> ? LIMIT " + BATCH + " FOR UPDATE SKIP LOCKED",
				(Object) FileCipher.MAGIC);
		for (Map<String, Object> r : rows) {
			jdbc.update("UPDATE " + table + " SET file_data = ? WHERE id = ?", cipher.encrypt((byte[]) r.get("file_data")), r.get("id"));
		}
		return rows.size();
	}
}
