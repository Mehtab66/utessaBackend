package com.crm.crm_backend.jobs.application;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * What happened in the job that runs on this thread. Jobs go on after a problem with one practice, so they report it here.
 * Outside a job (tests, "sync now" buttons) every call does nothing.
 */
public final class JobRun {

	private static final ThreadLocal<JobRun> CURRENT = new ThreadLocal<>();

	private int items;
	private int problems;
	private boolean failed;
	private String error;
	private final Set<UUID> practices = new HashSet<>();

	private JobRun() {
	}

	static JobRun begin() {
		JobRun r = new JobRun();
		CURRENT.set(r);
		return r;
	}

	static void end() {
		CURRENT.remove();
	}

	/** Work that went well. */
	public static void ok(int count) {
		JobRun r = CURRENT.get();
		if (r != null) {
			r.items += count;
		}
	}

	/** One item or practice went wrong and the job goes on. */
	public static void problem(UUID organizationId, Throwable ex) {
		JobRun r = CURRENT.get();
		if (r != null) {
			r.problems++;
			r.error = describe(ex);
			if (organizationId != null) {
				r.practices.add(organizationId);
			}
		}
	}

	/** A whole step of the job did not work. */
	public static void failed(Throwable ex) {
		JobRun r = CURRENT.get();
		if (r != null) {
			r.problems++;
			r.failed = true;
			r.error = describe(ex);
		}
	}

	/** Also failed when nothing worked for several items: then it is hardly the fault of one practice. */
	String status() {
		return failed || problems > 1 && items == 0 ? "FAILED" : problems > 0 ? "PROBLEMS" : "OK";
	}

	int items() {
		return items;
	}

	int problems() {
		return problems;
	}

	int practices() {
		return practices.size();
	}

	String error() {
		return error;
	}

	/** The type and the place only. Messages of errors can hold names, phone numbers or emails. */
	static String describe(Throwable ex) {
		Throwable root = ex;
		for (int i = 0; root.getCause() != null && root.getCause() != root && i < 20; i++) {
			root = root.getCause();
		}
		String where = "";
		for (Throwable t = root; where.isEmpty(); t = ex) {
			for (StackTraceElement e : t.getStackTrace()) {
				if (e.getClassName().startsWith("com.crm.crm_backend.") && !e.getClassName().contains("$$")) {
					where = " in " + e.getClassName().substring(e.getClassName().lastIndexOf('.') + 1) + ", line " + e.getLineNumber();
					break;
				}
			}
			if (t == ex) {
				break;
			}
		}
		String text = root.getClass().getSimpleName() + where;
		return text.length() > 500 ? text.substring(0, 500) : text;
	}
}
