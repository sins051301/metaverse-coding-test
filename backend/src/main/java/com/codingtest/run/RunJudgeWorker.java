package com.codingtest.run;

import com.codingtest.judge.DatabaseFailures;
import com.codingtest.judge.Judge;
import com.codingtest.judge.JudgeExecutorConfiguration;
import com.codingtest.judge.JudgeMode;
import com.codingtest.judge.JudgeResult;
import com.codingtest.judge.JudgeSlots;
import com.codingtest.problem.Problem;
import com.codingtest.problem.ProblemService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

/**
 * 작업 스레드에서 실행 하나를 채점한다. 각 어노테이션과 트랜잭션을 나누는 이유는 SubmissionJudgeWorker 의 주석에 자세히 적었다.
 * 제출과 다른 점: JudgeMode.RUN 이라 예제만 돌리고, 푼 문제를 기록하지 않는다. 채점 자리(JudgeSlots)는 제출과 함께 쓴다.
 */
@Component
public class RunJudgeWorker {

	private static final Logger log = LoggerFactory.getLogger(RunJudgeWorker.class);

	private final RunRepository runRepository;
	private final RunTestResultRepository runTestResultRepository;
	private final ProblemService problemService;
	private final Judge judge;
	private final JudgeSlots judgeSlots;
	private final TransactionTemplate transactionTemplate;
	private final ApplicationEventPublisher eventPublisher;
	private final Counter failures;
	private final int maxAttempts;

	public RunJudgeWorker(RunRepository runRepository, RunTestResultRepository runTestResultRepository,
			ProblemService problemService, Judge judge, JudgeSlots judgeSlots, TransactionTemplate transactionTemplate,
			ApplicationEventPublisher eventPublisher,
			MeterRegistry meterRegistry, @Value("${judge.max-attempts}") int maxAttempts) {
		this.runRepository = runRepository;
		this.runTestResultRepository = runTestResultRepository;
		this.problemService = problemService;
		this.judge = judge;
		this.judgeSlots = judgeSlots;
		this.transactionTemplate = transactionTemplate;
		this.eventPublisher = eventPublisher;
		this.maxAttempts = maxAttempts;
		this.failures = Counter.builder("judge.failures")
				.description("Docker 오류 등 시스템 문제로 FAILED 가 된 제출·실행 수 (오답·컴파일 에러는 포함하지 않음)")
				.tag("mode", JudgeMode.RUN.name())
				.register(meterRegistry);
	}

	@Async(JudgeExecutorConfiguration.JUDGE_EXECUTOR)
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onRunCreated(RunCreatedEvent event) {
		try {
			judgeSlots.runInSlot(() -> judge(event.runId()));
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			log.warn("실행 {} 채점 대기 중 중단됨 (JudgeRecovery 가 다시 채점)", event.runId());
		}
	}

	private void judge(long runId) {
		Run run = transactionTemplate.execute(status ->
				runRepository.claim(runId, Instant.now()) == 1 ? runRepository.findById(runId).orElseThrow() : null);
		if (run == null) {
			return;
		}
		int attempt = run.getJudgeAttempts();

		try {
			Problem problem = problemService.getProblem(run.getProblemId());
			JudgeResult result = judge.judge(problem, problemService.getExamples(problem.getId()),
					run.getLanguage(), run.getSourceCode(), JudgeMode.RUN);

			transactionTemplate.executeWithoutResult(status -> {
				Run judged = runRepository.findByIdForUpdate(runId).orElseThrow();
				if (!judged.isJudgingAttempt(attempt)) {
					log.warn("실행 {} 의 {}번째 채점 결과를 버림 (그사이 다른 시도가 이어받음)", runId, attempt);
					return;
				}
				judged.complete(result, Instant.now());
				runTestResultRepository.saveAll(result.tests().stream()
						.map(test -> RunTestResult.of(runId, test))
						.toList());
			});
		} catch (RuntimeException exception) {
			if (DatabaseFailures.isRetryable(exception) && attempt < maxAttempts) {
				log.warn("실행 {} 의 {}번째 채점 중 DB 문제가 생겨 다시 채점합니다", runId, attempt, exception);
				judgeAgain(runId, attempt);
				return;
			}
			log.error("실행 {} 채점 실패", runId, exception);
			failures.increment();
			transactionTemplate.executeWithoutResult(status -> {
				Run failed = runRepository.findByIdForUpdate(runId).orElseThrow();
				if (failed.isJudgingAttempt(attempt)) {
					failed.fail();
				}
			});
		}
	}

	// 이벤트를 트랜잭션 안에서 남기므로 PENDING 이 커밋된 뒤에 새 작업 스레드가 채점한다.
	// DB 가 아직 끊겨 있으면 여기서도 예외가 나 JUDGING 으로 남고, JudgeRecovery 가 나중에 다시 채점한다.
	private void judgeAgain(long runId, int attempt) {
		transactionTemplate.executeWithoutResult(status -> {
			Run interrupted = runRepository.findByIdForUpdate(runId).orElseThrow();
			if (interrupted.isJudgingAttempt(attempt)) {
				interrupted.returnToPending();
				eventPublisher.publishEvent(new RunCreatedEvent(runId));
			}
		});
	}

}
