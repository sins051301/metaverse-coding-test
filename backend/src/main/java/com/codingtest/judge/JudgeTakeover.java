package com.codingtest.judge;

import java.util.List;

/**
 * 끝나지 않은 채점을 넘겨받은 결과.
 *
 * @param pendingIds 다시 채점할 id
 * @param rejudged   JUDGING 에 멈춰 있어 PENDING 으로 되돌린 수
 * @param failed     최대 횟수를 다 써서 FAILED 로 끝낸 수
 */
public record JudgeTakeover(List<Long> pendingIds, int rejudged, int failed) {
}
