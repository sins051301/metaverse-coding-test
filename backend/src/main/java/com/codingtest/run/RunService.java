package com.codingtest.run;

import com.codingtest.judge.JudgeAdmission;
import com.codingtest.judge.JudgeStatus;
import com.codingtest.judge.SourceCodeRequest;
import com.codingtest.judge.TestResultResponse;
import com.codingtest.problem.ProblemService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;

/**
 * 흐름과 이유는 SubmissionService 의 주석과 같다: 접수 제한 검사 → PENDING 저장 → 커밋 → 작업 스레드(RunJudgeWorker)가 채점.
 */
@Service
public class RunService {

	private final RunRepository runRepository;
	private final RunTestResultRepository runTestResultRepository;
	private final ProblemService problemService;
	private final JudgeAdmission judgeAdmission;
	private final ApplicationEventPublisher eventPublisher;

	public RunService(RunRepository runRepository, RunTestResultRepository runTestResultRepository,
			ProblemService problemService, JudgeAdmission judgeAdmission, ApplicationEventPublisher eventPublisher) {
		this.runRepository = runRepository;
		this.runTestResultRepository = runTestResultRepository;
		this.problemService = problemService;
		this.judgeAdmission = judgeAdmission;
		this.eventPublisher = eventPublisher;
	}

	@Transactional
	public Run run(long userId, long problemId, SourceCodeRequest request) {
		problemService.getProblem(problemId);
		judgeAdmission.checkAcceptable(userId);
		Run run = runRepository.save(new Run(userId, problemId, request.language(), request.sourceCode(), Instant.now()));
		eventPublisher.publishEvent(new RunCreatedEvent(run.getId()));
		return run;
	}

	@Transactional(readOnly = true)
	public RunResponse get(long userId, long runId) {
		Run run = runRepository.findByIdAndUserId(runId, userId)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "실행 기록이 없습니다: " + runId));
		if (run.getStatus() != JudgeStatus.DONE) {
			return RunResponse.of(run, List.of());
		}
		List<TestResultResponse> tests = TestResultResponse.inDisplayOrder(
				runTestResultRepository.findByIdRunId(runId),
				problemService.getTestCaseOrder(run.getProblemId()),
				problemService.getExamples(run.getProblemId()));
		return RunResponse.of(run, tests);
	}

	// 복구(JudgeRecovery)용. 맡은 지 judgingStartedBefore 보다 오래된 JUDGING 을 PENDING 으로 되돌린 뒤, createdBefore 전에 접수된 PENDING 을 찾는다
	@Transactional
	public List<Long> takeOverUnfinished(Instant judgingStartedBefore, Instant createdBefore) {
		runRepository.releaseJudgingStartedBefore(judgingStartedBefore);
		return runRepository.findPendingIdsCreatedBefore(createdBefore);
	}

}
