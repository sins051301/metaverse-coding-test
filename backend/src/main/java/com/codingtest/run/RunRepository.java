package com.codingtest.run;

import com.codingtest.judge.JudgeStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RunRepository extends JpaRepository<Run, Long> {

	Optional<Run> findByIdAndUserId(long id, long userId);

	// 채점 시작 선점. PENDING 일 때만 JUDGING 으로 바꾼다. 같은 건을 두 작업자가 집어도(블루그린 전환 중 두 서버, 복구가 다시 넘긴 건) 1 을 받는 쪽은 하나다
	@Modifying
	@Query("update Run run set run.status = com.codingtest.judge.JudgeStatus.JUDGING, run.judgingStartedAt = :now "
			+ "where run.id = :id and run.status = com.codingtest.judge.JudgeStatus.PENDING")
	int claim(long id, Instant now);

	// 맡은 지 오래된 JUDGING 을 PENDING 으로 되돌린다 (채점하던 서버가 죽은 것). V7 이전 서버가 맡은 건 judgingStartedAt 이 없어 접수 시각으로 본다
	@Modifying
	@Query("update Run run set run.status = com.codingtest.judge.JudgeStatus.PENDING, run.judgingStartedAt = null "
			+ "where run.status = com.codingtest.judge.JudgeStatus.JUDGING and coalesce(run.judgingStartedAt, run.createdAt) < :before")
	int releaseJudgingStartedBefore(Instant before);

	// 복구용. status 인덱스로 찾는다.
	@Query("select run.id from Run run where run.status = com.codingtest.judge.JudgeStatus.PENDING and run.createdAt < :before order by run.id")
	List<Long> findPendingIdsCreatedBefore(Instant before);

	long countByStatusIn(Collection<JudgeStatus> statuses);

	long countByUserIdAndStatusIn(long userId, Collection<JudgeStatus> statuses);

}
