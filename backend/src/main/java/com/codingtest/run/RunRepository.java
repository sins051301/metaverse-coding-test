package com.codingtest.run;

import com.codingtest.judge.JudgeStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RunRepository extends JpaRepository<Run, Long> {

	Optional<Run> findByIdAndUserId(long id, long userId);

	// 채점을 시작한다. PENDING 일 때만 바꾸므로 같은 건이 두 작업 스레드에 넘어가도 한쪽만 1 을 받는다.
	@Modifying
	@Query("update Run run set run.status = com.codingtest.judge.JudgeStatus.JUDGING, run.judgingStartedAt = :now, "
			+ "run.judgeAttempts = run.judgeAttempts + 1 where run.id = :id and run.status = com.codingtest.judge.JudgeStatus.PENDING")
	int claim(long id, Instant now);

	// 결과 저장용. 행을 잠가 시도 번호를 확인한 뒤 저장할 때까지 다른 시도가 끼어들지 못하게 한다.
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select run from Run run where run.id = :id")
	Optional<Run> findByIdForUpdate(long id);

	@Modifying
	@Query("update Run run set run.status = com.codingtest.judge.JudgeStatus.FAILED "
			+ "where run.status = com.codingtest.judge.JudgeStatus.JUDGING and coalesce(run.judgingStartedAt, run.createdAt) < :before "
			+ "and run.judgeAttempts >= :maxAttempts")
	int failExhausted(Instant before, int maxAttempts);

	@Modifying
	@Query("update Run run set run.status = com.codingtest.judge.JudgeStatus.PENDING "
			+ "where run.status = com.codingtest.judge.JudgeStatus.JUDGING and coalesce(run.judgingStartedAt, run.createdAt) < :before "
			+ "and run.judgeAttempts < :maxAttempts")
	int returnStaleToPending(Instant before, int maxAttempts);

	@Query("select run.id from Run run where run.status = com.codingtest.judge.JudgeStatus.PENDING "
			+ "and run.createdAt < :before order by run.id")
	List<Long> findPendingIdsCreatedBefore(Instant before);

	@Query("select min(run.createdAt) from Run run where run.status in :statuses")
	Optional<Instant> findOldestCreatedAt(Collection<JudgeStatus> statuses);

	long countByStatusIn(Collection<JudgeStatus> statuses);

	long countByUserIdAndStatusIn(long userId, Collection<JudgeStatus> statuses);

}
