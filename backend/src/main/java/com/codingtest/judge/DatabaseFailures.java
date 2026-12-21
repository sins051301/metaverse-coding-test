package com.codingtest.judge;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionException;

/**
 * 채점 중 난 예외가 다시 하면 풀릴 수 있는 DB 문제(연결 끊김, 응답 없음 등)인지 가른다.
 * 제약 조건 위반은 같은 결과를 다시 저장해도 똑같이 실패하므로 제외한다.
 */
public final class DatabaseFailures {

	private DatabaseFailures() {
	}

	public static boolean isRetryable(RuntimeException exception) {
		return (exception instanceof DataAccessException || exception instanceof TransactionException)
				&& !(exception instanceof DataIntegrityViolationException);
	}

}
