package com.codingtest.judge;

import com.codingtest.run.RunRepository;
import com.codingtest.submission.SubmissionRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 끝나지 않은 제출·실행 중 가장 오래된 것이 접수된 뒤 지난 시간. 채점이 멈추면 이 값이 시간과 똑같이 계속 오른다.
 *
 * <p>멈춘 채점은 에러율로는 보이지 않는다. 결과 조회는 "채점 중"이라는 200 응답으로 성공하기 때문이다.
 *
 * <p>지표를 가져갈 때 DB 를 조회하지 않고 미리 읽어 둔 시각으로 계산한다. DB 가 끊겼을 때 조회가 연결을 기다리느라 막히면
 * Prometheus 의 수집 시간 제한을 넘겨 다른 지표까지 모두 끊긴다. 이 방식이면 DB 가 끊긴 동안에도 값이 이어진다.
 */
@Component
public class UnfinishedJudgingMetrics {

	private static final List<JudgeStatus> UNFINISHED = List.of(JudgeStatus.PENDING, JudgeStatus.JUDGING);
	private static final Duration REFRESH_INTERVAL = Duration.ofSeconds(5);

	private final SubmissionRepository submissionRepository;
	private final RunRepository runRepository;
	private final TaskScheduler scheduler;
	private volatile Optional<Instant> oldestCreatedAt = Optional.empty();

	public UnfinishedJudgingMetrics(SubmissionRepository submissionRepository, RunRepository runRepository,
			@Qualifier("judgeRecoveryScheduler") TaskScheduler scheduler, MeterRegistry meterRegistry) {
		this.submissionRepository = submissionRepository;
		this.runRepository = runRepository;
		this.scheduler = scheduler;
		Gauge.builder("judge.unfinished.oldest.age", this, UnfinishedJudgingMetrics::oldestAgeSeconds)
				.description("끝나지 않은 제출·실행 중 가장 오래된 것이 접수된 뒤 지난 시간. 없으면 0")
				.baseUnit("seconds")
				.register(meterRegistry);
	}

	@EventListener(ApplicationReadyEvent.class)
	void start() {
		scheduler.scheduleWithFixedDelay(this::refresh, REFRESH_INTERVAL);
	}

	private void refresh() {
		oldestCreatedAt = Stream.of(submissionRepository.findOldestCreatedAt(UNFINISHED), runRepository.findOldestCreatedAt(UNFINISHED))
				.flatMap(Optional::stream)
				.min(Instant::compareTo);
	}

	private double oldestAgeSeconds() {
		return oldestCreatedAt
				.map(createdAt -> Math.max(0, Duration.between(createdAt, Instant.now()).toMillis() / 1000.0))
				.orElse(0.0);
	}

}
