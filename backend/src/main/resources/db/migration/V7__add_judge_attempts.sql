-- 멈춘 채점을 다시 채점하기 위한 칼럼 (JudgeRecovery).
-- judging_started_at: 이번 시도를 시작한 시각. 오래 지났는데 아직 JUDGING 이면 멈춘 것으로 본다.
-- judge_attempts: 채점을 시작한 횟수. 재채점 횟수를 제한하고, 늦게 끝난 이전 시도의 결과를 가려낸다.
-- 기본값이 있는 칼럼 추가라 이전 버전 서버도 그대로 동작한다 (블루그린 전환 중 두 버전이 함께 돈다).
ALTER TABLE submissions
    ADD COLUMN judging_started_at DATETIME NULL,
    ADD COLUMN judge_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE runs
    ADD COLUMN judging_started_at DATETIME NULL,
    ADD COLUMN judge_attempts INT NOT NULL DEFAULT 0;
