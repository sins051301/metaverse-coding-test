package com.codingtest.judge;

import com.codingtest.run.RunCreatedEvent;
import com.codingtest.run.RunService;
import com.codingtest.submission.SubmissionCreatedEvent;
import com.codingtest.submission.SubmissionService;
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
 * <p>왜 필요한가: "이 제출을 채점해 줘"라는 전달은 서버 메모리(작업 스레드)에만 있다.
 * 채점 도중 서버가 꺼지면 그 전달은 사라지고, DB 에는 PENDING(아직 시작 전)이나 JUDGING(채점 중이었음)으로 남는다.
 * 그대로 두면 클라이언트는 영원히 결과를 받지 못한다.
 *
 * <p>서버가 두 대일 수 있다: 블루그린 배포에서는 새 서버가 켜질 때 이전 서버가 아직 채점 중이다. 그래서
 * <ul>
 *   <li>JUDGING 은 맡은 지 judge.stale-after 가 지난 것만 버려진 것으로 보고 PENDING 으로 되돌린다. 채점 1건은 Docker 시간 제한 때문에 그보다 길어질 수 없다.
 *   <li>PENDING 은 다시 넘겨도 안전하다. 작업자가 PENDING 일 때만 맡으므로(claim) 두 서버가 같은 건을 집어도 한쪽만 채점한다.
 * </ul>
 *
 * <p>언제: 서버 준비가 끝났을 때 한 번(PENDING 전부), 그 뒤 judge.recovery-interval 마다(접수된 지 stale-after 가 지난 PENDING 만.
 * 이 서버의 대기열에 정상으로 서 있는 건까지 매번 다시 넘기지 않으려고). 전환 중 이전 서버가 대기열을 다 비우지 못하고 내려가도 여기서 이어 받는다.
 */
@Component
public class JudgeRecovery {

	private static final Logger log = LoggerFactory.getLogger(JudgeRecovery.class);

	private final SubmissionService submissionService;
	private final RunService runService;
	private final ApplicationEventPublisher eventPublisher;
	private final TaskScheduler scheduler;
	private final Duration staleAfter;
	private final Duration interval;

	public JudgeRecovery(SubmissionService submissionService, RunService runService, ApplicationEventPublisher eventPublisher,
			@Qualifier("judgeRecoveryScheduler") TaskScheduler scheduler,
			@Value("${judge.stale-after}") Duration staleAfter, @Value("${judge.recovery-interval}") Duration interval) {
		this.submissionService = submissionService;
		this.runService = runService;
		this.eventPublisher = eventPublisher;
		this.scheduler = scheduler;
		this.staleAfter = staleAfter;
		this.interval = interval;
	}

	@EventListener(ApplicationReadyEvent.class)
	void start() {
		resumeUnfinished();
		scheduler.scheduleWithFixedDelay(this::resumeStale, Instant.now().plus(interval), interval);
	}

	// 서버 시작 때. 이 서버 대기열은 아직 비어 있으므로 PENDING 은 전부 넘긴다 (DATETIME 반올림으로 방금 접수된 건이 빠지지 않게 1분 여유)
	public void resumeUnfinished() {
		resume(Instant.now().plus(Duration.ofMinutes(1)));
	}

	void resumeStale() {
		resume(Instant.now().minus(staleAfter));
	}

	private void resume(Instant createdBefore) {
		Instant judgingStartedBefore = Instant.now().minus(staleAfter);
		List<Long> submissionIds = submissionService.takeOverUnfinished(judgingStartedBefore, createdBefore);
		List<Long> runIds = runService.takeOverUnfinished(judgingStartedBefore, createdBefore);
		if (!submissionIds.isEmpty() || !runIds.isEmpty()) {
			log.info("끝나지 않은 채점을 다시 넘깁니다: 제출 {}, 실행 {}", submissionIds, runIds);
		}
		submissionIds.forEach(id -> eventPublisher.publishEvent(new SubmissionCreatedEvent(id)));
		runIds.forEach(id -> eventPublisher.publishEvent(new RunCreatedEvent(id)));
	}

}
