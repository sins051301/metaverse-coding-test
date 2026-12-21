package com.codingtest.submission;

import com.codingtest.judge.JudgeStatus;
import com.codingtest.judge.Verdict;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SubmissionRepository extends JpaRepository<Submission, Long> {

	// 본인 제출만 찾는다. 남의 제출 번호로 조회하면 비어 있어서 404 가 된다.
	Optional<Submission> findByIdAndUserId(long id, long userId);

	// 채점을 시작한다. PENDING 일 때만 바꾸므로 같은 건이 두 작업 스레드에 넘어가도 한쪽만 1 을 받는다.
	@Modifying
	@Query("update Submission submission set submission.status = com.codingtest.judge.JudgeStatus.JUDGING, submission.judgingStartedAt = :now, "
			+ "submission.judgeAttempts = submission.judgeAttempts + 1 where submission.id = :id and submission.status = com.codingtest.judge.JudgeStatus.PENDING")
	int claim(long id, Instant now);

	// 결과 저장용. 행을 잠가 시도 번호를 확인한 뒤 저장할 때까지 다른 시도가 끼어들지 못하게 한다.
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select submission from Submission submission where submission.id = :id")
	Optional<Submission> findByIdForUpdate(long id);

	@Modifying
	@Query("update Submission submission set submission.status = com.codingtest.judge.JudgeStatus.FAILED "
			+ "where submission.status = com.codingtest.judge.JudgeStatus.JUDGING and coalesce(submission.judgingStartedAt, submission.createdAt) < :before "
			+ "and submission.judgeAttempts >= :maxAttempts")
	int failExhausted(Instant before, int maxAttempts);

	@Modifying
	@Query("update Submission submission set submission.status = com.codingtest.judge.JudgeStatus.PENDING "
			+ "where submission.status = com.codingtest.judge.JudgeStatus.JUDGING and coalesce(submission.judgingStartedAt, submission.createdAt) < :before "
			+ "and submission.judgeAttempts < :maxAttempts")
	int returnStaleToPending(Instant before, int maxAttempts);

	@Query("select submission.id from Submission submission where submission.status = com.codingtest.judge.JudgeStatus.PENDING "
			+ "and submission.createdAt < :before order by submission.id")
	List<Long> findPendingIdsCreatedBefore(Instant before);

	@Query("select min(submission.createdAt) from Submission submission where submission.status in :statuses")
	Optional<Instant> findOldestCreatedAt(Collection<JudgeStatus> statuses);

	// 라운지 칠판의 "오늘 N명이 풀었어요". 서버가 켜진 뒤 하루에 한 번만 부르고, 그다음은 AC 알림으로 센다 (TodaySolvers)
	@Query("select distinct submission.userId from Submission submission where submission.verdict = :verdict and submission.judgedAt >= :since")
	List<Long> findUserIdsByVerdictJudgedSince(Verdict verdict, Instant since);

	// 접수 제한(JudgeAdmission)용. status 인덱스로 센다.
	long countByStatusIn(Collection<JudgeStatus> statuses);

	// (user_id, problem_id) 인덱스의 앞 칼럼 user_id 로 그 유저 행만 찾은 뒤 status 를 거른다.
	long countByUserIdAndStatusIn(long userId, Collection<JudgeStatus> statuses);

	/**
	 * 한 유저가 한 문제에 낸 제출 목록, 최신순.
	 *
	 * <p>인덱스: ix_submissions_user_problem (user_id, problem_id) 하나로 정렬 없이 끝난다.
	 * InnoDB 의 보조 인덱스는 각 항목 끝에 기본키(id)를 붙여 저장하므로, 이 인덱스는 실제로 (user_id, problem_id, id) 순서로 정렬돼 있다.
	 * 그래서 "이 유저·이 문제를 id 내림차순으로"는 인덱스를 뒤에서부터 읽기만 하면 된다 (README 7장 "제출 내역").
	 * created_at 대신 id 로 정렬하는 것도 이 때문이다. id 는 AUTO_INCREMENT 라 늦게 낸 제출일수록 크다.
	 *
	 * <p>Slice: 요청한 개수보다 1개 더 읽어 "다음 페이지가 있는지"만 안다. Page 와 달리 전체 개수를 세는 COUNT 쿼리를 따로 날리지 않는다.
	 */
	@Query("select new com.codingtest.submission.SubmissionSummary(submission.id, submission.language, submission.status, "
			+ "submission.verdict, submission.score, submission.createdAt, submission.judgedAt) "
			+ "from Submission submission where submission.userId = :userId and submission.problemId = :problemId "
			+ "order by submission.id desc")
	Slice<SubmissionSummary> findSummaries(long userId, long problemId, Pageable pageable);

	/**
	 * 제출 내역 머리줄의 "N개의 제출". 같은 (user_id, problem_id) 인덱스 안에서 개수만 세므로 테이블 행은 읽지 않는다 (EXPLAIN: Using index).
	 */
	long countByUserIdAndProblemId(long userId, long problemId);

}
