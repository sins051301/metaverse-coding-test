package com.codingtest;

import com.codingtest.auth.TokenService;
import com.codingtest.judge.Judge;
import com.codingtest.judge.JudgeResult;
import com.codingtest.judge.Verdict;
import com.codingtest.user.UserService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.testcontainers.mysql.MySQLContainer;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

/**
 * DB 가 끊겼다는 말 없이 사라졌을 때(Multi-AZ 장애 전환) 채점 자리가 풀리고 채점이 스스로 끝까지 가는지 본다.
 * 시간 제한은 운영 값(application.properties)을 그대로 쓴다.
 */
@SpringBootTest(properties = "judge.recovery-interval=1h")
@AutoConfigureMockMvc
class SilentDatabaseFailoverTest {

	private static final JudgeResult ACCEPTED = new JudgeResult(Verdict.AC, "", List.of());
	private static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
	private static SilentProxy proxy;

	@Autowired
	private MockMvcTester mockMvc;

	@Autowired
	private UserService userService;

	@Autowired
	private TokenService tokenService;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private MeterRegistry meterRegistry;

	@Value("${judge.concurrency}")
	private int concurrency;

	@MockitoBean
	private Judge judge;

	@DynamicPropertySource
	static void connectThroughProxy(DynamicPropertyRegistry registry) throws IOException {
		MYSQL.start();
		proxy = new SilentProxy(MYSQL.getHost(), MYSQL.getMappedPort(3306));
		registry.add("spring.datasource.url", () -> "jdbc:mysql://localhost:" + proxy.port() + "/" + MYSQL.getDatabaseName());
		registry.add("spring.datasource.username", MYSQL::getUsername);
		registry.add("spring.datasource.password", MYSQL::getPassword);
	}

	@AfterAll
	static void stop() throws IOException {
		proxy.close();
		MYSQL.stop();
	}

	@ParameterizedTest
	@ValueSource(strings = {"submissions", "runs"})
	@DisplayName("모든 채점 자리가 말없이 사라진 DB 를 기다려도, 시간 제한 뒤 자리가 풀리고 새 연결로 다시 채점해 DONE 이 된다")
	void recoversWhenDatabaseDisappearsSilently(String kind) throws InterruptedException {
		CountDownLatch allSlotsJudging = new CountDownLatch(concurrency);
		CountDownLatch databaseDisappeared = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		given(judge.judge(any(), any(), any(), any(), any())).willAnswer(invocation -> {
			if (calls.incrementAndGet() <= concurrency) {
				allSlotsJudging.countDown();
				databaseDisappeared.await();
			}
			return ACCEPTED;
		});
		List<Long> ids = IntStream.rangeClosed(0, concurrency)
				.mapToObj(number -> new JudgeApiClient(mockMvc, userService, tokenService, "failover-" + kind + number)
						.accept(kind, 1, "JAVASCRIPT", "code"))
				.toList();

		allSlotsJudging.await();
		proxy.silenceCurrentConnections();
		databaseDisappeared.countDown();
		long startedAt = System.nanoTime();
		await().ignoreExceptions().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).until(() ->
				jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + kind + " WHERE status = 'DONE'", Integer.class) == ids.size());
		System.out.println("회복 시간(" + kind + "): " + Duration.ofNanos(System.nanoTime() - startedAt).toSeconds() + "초");

		assertThat(jdbcTemplate.queryForObject("SELECT MAX(judge_attempts) FROM " + kind, Integer.class)).isEqualTo(2);
		await().atMost(Duration.ofSeconds(5)).until(() -> meterRegistry.get("judge.slots.in.use").gauge().value() == 0);
	}

}
