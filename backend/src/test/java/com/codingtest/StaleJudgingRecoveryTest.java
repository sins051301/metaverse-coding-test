package com.codingtest;

import com.codingtest.auth.TokenService;
import com.codingtest.judge.Judge;
import com.codingtest.judge.JudgeRecovery;
import com.codingtest.judge.JudgeResult;
import com.codingtest.judge.Verdict;
import com.codingtest.user.UserService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 서버는 켜져 있는데 채점만 멈춘 경우의 복구. 채점기(Judge)는 가짜로 바꿔 멈추는 시점을 정확히 만든다.
 * 주기 실행은 꺼 두고(1시간) 복구를 직접 부른다.
 */
@SpringBootTest(properties = {"judge.recovery-interval=1h", "spring.datasource.hikari.connection-timeout=1000"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class StaleJudgingRecoveryTest {

	private static final JudgeResult ACCEPTED = new JudgeResult(Verdict.AC, "", List.of());
	private static final JudgeResult WRONG_ANSWER = new JudgeResult(Verdict.WA, "", List.of());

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
	private MySQLContainer mysqlContainer;

	@Autowired
	private MeterRegistry meterRegistry;

	@MockitoBean
	private Judge judge;

	@ParameterizedTest
	@ValueSource(strings = {"submissions", "runs"})
	@DisplayName("채점 중 DB 가 끊겨 FAILED 도 저장하지 못하면 JUDGING 으로 남고, 5분이 지난 뒤 다시 채점해 DONE 이 된다")
	void rejudgesAfterDatabaseOutage(String kind) throws Exception {
		CountDownLatch outageStarted = new CountDownLatch(1);
		given(judge.judge(any(), any(), any(), any(), any())).willAnswer(invocation -> {
			setDatabaseOffline(true);
			outageStarted.countDown();
			return ACCEPTED;
		}).willReturn(ACCEPTED);
		JudgeApiClient user = client("outage-" + kind);
		long id = user.accept(kind, 1, "JAVASCRIPT", "code");

		outageStarted.await();
		try {
			awaitJudgeThreadsFinished();
		} finally {
			setDatabaseOffline(false);
		}
		await().ignoreExceptions().atMost(Duration.ofSeconds(20)).until(() -> "JUDGING".equals(status(kind, id)));
		assertThat(user.post(kind, 1, "JAVASCRIPT", "code")).hasStatus(HttpStatus.CONFLICT);

		judgeRecovery.resumeStale();
		assertThat(status(kind, id)).isEqualTo("JUDGING");

		startedMinutesAgo(kind, id, 6);
		await().atMost(Duration.ofSeconds(20)).until(() -> oldestUnfinishedAge() >= 360);
		double rejudgedBefore = rejudgedCount();
		judgeRecovery.resumeStale();

		assertThat(rejudgedCount() - rejudgedBefore).isEqualTo(1);
		assertThat(user.awaitDone(kind, id).path("verdict").asString()).isEqualTo("AC");
		assertThat(attempts(kind, id)).isEqualTo(2);
		await().atMost(Duration.ofSeconds(20)).until(() -> oldestUnfinishedAge() == 0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"submissions", "runs"})
	@DisplayName("3번 시작하고도 멈춘 채점은 다시 채점하지 않고 FAILED 로 끝낸다")
	void failsAfterMaximumAttempts(String kind) {
		JudgeApiClient user = client("exhausted-" + kind);
		long id = insertJudging(kind, user.me().path("id").asLong(), 3);

		judgeRecovery.resumeStale();

		assertThat(status(kind, id)).isEqualTo("FAILED");
		verify(judge, never()).judge(any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("다시 채점한 뒤에 이전 시도가 늦게 끝나도 그 결과로 덮어쓰지 않는다")
	void discardsLateResultOfPreviousAttempt() throws Exception {
		CountDownLatch firstStarted = new CountDownLatch(1);
		CountDownLatch firstMayFinish = new CountDownLatch(1);
		given(judge.judge(any(), any(), any(), any(), any())).willAnswer(invocation -> {
			firstStarted.countDown();
			firstMayFinish.await();
			return ACCEPTED;
		}).willReturn(WRONG_ANSWER);
		JudgeApiClient user = client("late-result");
		long id = user.accept("submissions", 1, "JAVASCRIPT", "code");
		firstStarted.await();

		startedMinutesAgo("submissions", id, 6);
		judgeRecovery.resumeStale();
		assertThat(user.awaitDone("submissions", id).path("verdict").asString()).isEqualTo("WA");

		firstMayFinish.countDown();
		awaitJudgeThreadsFinished();
		assertThat(user.get("submissions", id).path("verdict").asString()).isEqualTo("WA");
		assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_solved_problems WHERE user_id = ?", Integer.class,
				user.me().path("id").asLong())).isZero();
	}

	private void awaitJudgeThreadsFinished() {
		await().atMost(Duration.ofSeconds(30)).until(() -> meterRegistry.get("judge.slots.in.use").gauge().value() == 0);
	}

	private double oldestUnfinishedAge() {
		return meterRegistry.get("judge.unfinished.oldest.age").gauge().value();
	}

	private double rejudgedCount() {
		return meterRegistry.get("judge.recoveries").tag("result", "rejudged").counter().count();
	}

	private JudgeApiClient client(String name) {
		return new JudgeApiClient(mockMvc, userService, tokenService, name);
	}

	private String status(String kind, long id) {
		return jdbcTemplate.queryForObject("SELECT status FROM " + kind + " WHERE id = ?", String.class, id);
	}

	private int attempts(String kind, long id) {
		return jdbcTemplate.queryForObject("SELECT judge_attempts FROM " + kind + " WHERE id = ?", Integer.class, id);
	}

	private void startedMinutesAgo(String kind, long id, int minutes) {
		jdbcTemplate.update("UPDATE " + kind + " SET created_at = UTC_TIMESTAMP() - INTERVAL ? MINUTE, "
				+ "judging_started_at = UTC_TIMESTAMP() - INTERVAL ? MINUTE WHERE id = ?", minutes, minutes, id);
	}

	private long insertJudging(String kind, long userId, int attempts) {
		jdbcTemplate.update("INSERT INTO " + kind + " (user_id, problem_id, language, source_code, status, created_at, judging_started_at, judge_attempts) "
				+ "VALUES (?, 1, 'JAVASCRIPT', 'code', 'JUDGING', UTC_TIMESTAMP() - INTERVAL 20 MINUTE, UTC_TIMESTAMP() - INTERVAL 6 MINUTE, ?)", userId, attempts);
		return jdbcTemplate.queryForObject("SELECT MAX(id) FROM " + kind + " WHERE user_id = ?", Long.class, userId);
	}

	// offline_mode: 관리자가 아닌 연결을 모두 끊고 새 연결도 거절한다. 컨테이너를 껐다 켜면 포트가 바뀌어 이 방법을 쓴다
	private void setDatabaseOffline(boolean offline) throws SQLException {
		try (Connection connection = DriverManager.getConnection(mysqlContainer.getJdbcUrl(), "root", mysqlContainer.getPassword());
				Statement statement = connection.createStatement()) {
			statement.execute("SET GLOBAL offline_mode = " + (offline ? "ON" : "OFF"));
		}
	}

}
