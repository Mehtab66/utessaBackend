package com.crm.crm_backend.jobs.application;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

/** Finds every {@link ScheduledJob} at startup. */
@Component
public class JobRegistry implements SmartInitializingSingleton {

	/** {@code every} is null for a job with a {@code cron} line, and the other way around. */
	public record Job(String key, String name, String group, String about, Duration every, CronExpression cron, Object bean, Method method) {

		/** Often enough that a quiet run is not worth a line in the history. */
		boolean frequent() {
			return every != null && every.compareTo(Duration.ofMinutes(15)) < 0;
		}

		Instant next(Instant after) {
			if (every != null) {
				return after.plus(every);
			}
			ZonedDateTime next = cron.next(after.atZone(ZoneId.systemDefault()));
			// "-" or a date that never comes
			return next == null ? after.plus(Duration.ofDays(3650)) : next.toInstant();
		}

		public Instant nextAfterPause(Instant now) {
			return every != null ? now : next(now);
		}

		void call() throws Throwable {
			try {
				method.invoke(bean);
			} catch (InvocationTargetException ex) {
				throw ex.getTargetException();
			}
		}
	}

	private final ConfigurableListableBeanFactory beans;
	private final Map<String, Job> jobs = new TreeMap<>();

	public JobRegistry(ConfigurableListableBeanFactory beans) {
		this.beans = beans;
	}

	@Override
	public void afterSingletonsInstantiated() {
		for (String name : beans.getBeanDefinitionNames()) {
			Class<?> type = beans.getType(name, false);
			if (type == null || !type.getName().startsWith("com.crm.crm_backend.")) {
				continue;
			}
			Map<Method, ScheduledJob> found = MethodIntrospector.selectMethods(ClassUtils.getUserClass(type),
					(MethodIntrospector.MetadataLookup<ScheduledJob>) m -> AnnotatedElementUtils.findMergedAnnotation(m, ScheduledJob.class));
			found.forEach((method, a) -> add(beans.getBean(name), method, a));
		}
	}

	private void add(Object bean, Method method, ScheduledJob a) {
		String every = beans.resolveEmbeddedValue(a.every());
		String cron = beans.resolveEmbeddedValue(a.cron());
		if (every.isBlank() == cron.isBlank()) {
			throw new IllegalStateException("The job " + a.key() + " needs either every or cron");
		}
		Job job = new Job(a.key(), a.name(), a.group(), a.about(),
				every.isBlank() ? null : Duration.ofMillis(Math.max(1000, Long.parseLong(every.trim()))),
				cron.isBlank() ? null : CronExpression.parse(cron.trim()), bean, AopUtils.selectInvocableMethod(method, bean.getClass()));
		if (jobs.put(a.key(), job) != null) {
			throw new IllegalStateException("Two jobs have the key " + a.key());
		}
	}

	public Collection<Job> all() {
		return jobs.values();
	}

	public Job get(String key) {
		return jobs.get(key);
	}
}
