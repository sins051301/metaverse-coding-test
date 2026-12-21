package com.codingtest.judge;

import com.codingtest.run.RunCreatedEvent;
import com.codingtest.run.RunService;
import com.codingtest.submission.SubmissionCreatedEvent;
import com.codingtest.submission.SubmissionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 끝나지 않은 제출·실행을 다시 채점한다.
 *
 * <p>왜 필요한가: "이 제출을 채점해 줘"라는 전달은 서버 메모리(작업 스레드)에만 있고 진행 상태는 DB 에 있다.
 * 서버가 꺼지거나, DB 가 끊겨 결과도 FAILED 도 저장하지 못하면 작업은 사라졌는데 DB 에는 PENDING·JUDGING 이 남는다.
 * 그대로 두면 화면은 계속 "채점 중"이고, 유저별 진행 중 개수 제한에 걸려 다음 제출도 할 수 없다.
 *
 * <p>언제:
 * <ul>
 *   <li>서버가 켜질 때: PENDING·JUDGING 전부. 이 서버가 맡은 채점은 아직 없기 때문이다.</li>
 *   <li>그 뒤 judge.recovery-interval 마다: judge.stale-after 가 지난 것만. 정상 채점은 컨테이너 시간 제한 때문에 그보다 길어지지 않는다.</li>
 * </ul>
 *
 * <p>두 번 넘겨도 안전한 이유: 작업자는 PENDING 일 때만 채점을 시작하고(claim), 결과는 자기 시도 번호가 DB 의 번호와 같을 때만 저장한다.
 * judge.max-attempts 번 시작하고도 끝나지 않은 채점은 FAILED 로 끝낸다.
 */
@Component
public class JudgeRecovery {

	private static final Logger log = LoggerFactory.getLogger(JudgeRecovery.class);

	// DATETIME 은 초 단위로 반올림해 저장되므로, 방금 저장된 행의 시각이 지금보다 조금 뒤일 수 있다
	private static final Duration ROUNDING_MARGIN = Duration.ofMinutes(1);

	private final SubmissionService submissionService;
	private final RunService runService;
	private final ApplicationEventPublisher eventPublisher;
	private final TaskScheduler scheduler;
	private final Duration staleAfter;
	private final Duration interval;
	private final int maxAttempts;
	private final Counter rejudgedCounter;
	private final Counter failedCounter;

	public JudgeRecovery(SubmissionService submissionService, RunService runService, ApplicationEventPublisher eventPublisher,
			@Qualifier("judgeRecoveryScheduler") TaskScheduler scheduler, @Value("${judge.stale-after}") Duration staleAfter,
			@Value("${judge.recovery-interval}") Duration interval, @Value("${judge.max-attempts}") int maxAttempts,
			MeterRegistry meterRegistry) {
		this.submissionService = submissionService;
		this.runService = runService;
		this.eventPublisher = eventPublisher;
		this.scheduler = scheduler;
		this.staleAfter = staleAfter;
		this.interval = interval;
		this.maxAttempts = maxAttempts;
		this.rejudgedCounter = recoveryCounter("rejudged", meterRegistry);
		this.failedCounter = recoveryCounter("failed", meterRegistry);
	}

	private static Counter recoveryCounter(String result, MeterRegistry meterRegistry) {
		return Counter.builder("judge.recoveries")
				.description("JUDGING 에 멈춘 제출·실행을 처리한 수. rejudged 는 다시 채점, failed 는 최대 횟수를 넘겨 FAILED")
				.tag("result", result)
				.register(meterRegistry);
	}

	@EventListener(ApplicationReadyEvent.class)
	void start() {
		scheduler.scheduleWithFixedDelay(this::resumeStale, Instant.now().plus(interval), interval);
		resumeUnfinished();
	}

	public void resumeUnfinished() {
		resume(Instant.now().plus(ROUNDING_MARGIN));
	}

	public void resumeStale() {
		resume(Instant.now().minus(staleAfter));
	}

	private void resume(Instant before) {
		JudgeTakeover submissions = submissionService.takeOverUnfinished(before, maxAttempts);
		JudgeTakeover runs = runService.takeOverUnfinished(before, maxAttempts);
		rejudgedCounter.increment(submissions.rejudged() + runs.rejudged());
		failedCounter.increment(submissions.failed() + runs.failed());
		if (submissions.failed() + runs.failed() > 0) {
			log.error("{}번 채점해도 끝나지 않아 FAILED 로 끝냈습니다: 제출 {}건, 실행 {}건", maxAttempts, submissions.failed(), runs.failed());
		}
		List<Long> submissionIds = submissions.pendingIds();
		List<Long> runIds = runs.pendingIds();
		if (!submissionIds.isEmpty() || !runIds.isEmpty()) {
			log.info("끝나지 않은 채점을 다시 시작합니다: 제출 {}, 실행 {}", submissionIds, runIds);
		}
		submissionIds.forEach(id -> eventPublisher.publishEvent(new SubmissionCreatedEvent(id)));
		runIds.forEach(id -> eventPublisher.publishEvent(new RunCreatedEvent(id)));
	}

}
