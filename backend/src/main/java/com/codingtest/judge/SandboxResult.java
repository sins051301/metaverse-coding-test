package com.codingtest.judge;

import java.time.Duration;
import java.util.List;

// compileCpu: 컴파일까지 컨테이너가 쓴 CPU 시간, totalCpu: 컨테이너 전체가 쓴 CPU 시간 (compileCpu 포함)
public record SandboxResult(int compileExitCode, String compileLog, List<TestRunResult> testResults, Duration compileCpu, Duration totalCpu) {

	public boolean compiled() {
		return compileExitCode == 0;
	}

}
