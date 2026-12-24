package com.crm.crm_backend.jobs.application;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A method without arguments that {@link JobRunner} calls on a timer: once at a time over all servers, with a saved
 * result. Use this instead of Spring's {@code @Scheduled}. Report what happened with {@link JobRun}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ScheduledJob {

	/** Never change it: the saved state and history belong to it. */
	String key();

	String name();

	String group();

	/** One simple sentence for the Scheduled jobs page. */
	String about();

	/** Milliseconds between the end of one run and the next. A number or a ${property:default}. */
	String every() default "";

	/** Or a cron line, in the server's time zone. */
	String cron() default "";
}
