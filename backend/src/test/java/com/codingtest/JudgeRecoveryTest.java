package com.codingtest;

import com.codingtest.auth.TokenService;
import com.codingtest.judge.JudgeRecovery;
import com.codingtest.submission.SubmissionCreatedEvent;
import com.codingtest.user.UserService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * "채점 도중 서버가 꺼졌다"와 "다른 서버가 채점 중이다"(블루그린 전환)를 흉내 낸다.
 * DB 에 PENDING·JUDGING 행을 직접 넣어 두고(작업 스레드에는 아무것도 넘기지 않음) 복구(JudgeRecovery#resumeUnfinished)를 부른다.
 */
@Tag("docker")
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class JudgeRecoveryTest {

	private static final String SOURCE_CODE = "function solution(numbers) { return numbers.filter((number) => number % 2 === 0).length; }";

	@Autowired
	private MockMvcTester mockMvc;

	@Autowired
	private UserService userService;

	@Autowired
	private TokenService tokenService;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private JudgeRecovery judgeRecovery;

	@Autowired
	private ApplicationEventPublisher eventPublisher;

	@Autowired
	private MeterRegistry meterRegistry;

	@Test
	@DisplayName("남아 있던 PENDING 과 맡은 지 오래된 JUDGING(채점하던 서버가 죽음)을 다시 채점해 DONE 으로 만든다")
	void resumesUnfinishedJudging() {
		JudgeApiClient user = new JudgeApiClient(mockMvc, userService, tokenService, "recovery-test");
		long userId = user.me().path("id").asLong();
		long pendingSubmissionId = insert("submissions", userId, "PENDING", "NULL");
		long abandonedSubmissionId = insert("submissions", userId, "JUDGING", "UTC_TIMESTAMP() - INTERVAL 10 MINUTE");
		long abandonedRunId = insert("runs", userId, "JUDGING", "UTC_TIMESTAMP() - INTERVAL 10 MINUTE");

		judgeRecovery.resumeUnfinished();

		assertThat(user.awaitDone("submissions", pendingSubmissionId).path("verdict").asString()).isEqualTo("AC");
		assertThat(user.awaitDone("submissions", abandonedSubmissionId).path("verdict").asString()).isEqualTo("AC");
		assertThat(user.awaitDone("runs", abandonedRunId).path("verdict").asString()).isEqualTo("AC");
	}

	@Test
	@DisplayName("방금 맡은 JUDGING 은 다른 서버가 채점 중인 것이라 건드리지 않는다")
	void leavesJudgingOfAnotherServer() {
		JudgeApiClient user = new JudgeApiClient(mockMvc, userService, tokenService, "recovery-other-server");
		long userId = user.me().path("id").asLong();
		long judgingSubmissionId = insert("submissions", userId, "JUDGING", "UTC_TIMESTAMP()");

		judgeRecovery.resumeUnfinished();

		await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3))
				.until(() -> "JUDGING".equals(status(judgingSubmissionId)));
		jdbcTemplate.update("DELETE FROM submissions WHERE id = ?", judgingSubmissionId);
	}

	@Test
	@DisplayName("같은 PENDING 제출이 두 번 넘어와도(두 서버의 복구가 같은 행을 집음) 한 번만 채점한다")
	void judgesOnceWhenDispatchedTwice() {
		JudgeApiClient user = new JudgeApiClient(mockMvc, userService, tokenService, "recovery-twice");
		long userId = user.me().path("id").asLong();
		long submissionId = insert("submissions", userId, "PENDING", "NULL");
		double judgedBefore = judgedSubmissions();

		eventPublisher.publishEvent(new SubmissionCreatedEvent(submissionId));
		eventPublisher.publishEvent(new SubmissionCreatedEvent(submissionId));

		assertThat(user.awaitDone("submissions", submissionId).path("verdict").asString()).isEqualTo("AC");
		await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(4))
				.until(() -> judgedSubmissions() - judgedBefore == 1);
	}

	private long insert(String table, long userId, String status, String judgingStartedAt) {
		jdbcTemplate.update("INSERT INTO " + table + " (user_id, problem_id, language, source_code, status, created_at, judging_started_at) "
				+ "VALUES (?, 1, 'JAVASCRIPT', ?, ?, UTC_TIMESTAMP() - INTERVAL 10 MINUTE, " + judgingStartedAt + ")", userId, SOURCE_CODE, status);
		return jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
	}

	private String status(long submissionId) {
		return jdbcTemplate.queryForObject("SELECT status FROM submissions WHERE id = ?", String.class, submissionId);
	}

	private double judgedSubmissions() {
		return meterRegistry.find("judge.results").tag("mode", "SUBMIT").counters().stream().mapToDouble(Counter::count).sum();
	}

}
