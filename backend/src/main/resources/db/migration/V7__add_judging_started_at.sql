-- 채점을 맡은 시각. 블루그린 배포처럼 서버 두 대가 같은 DB 를 볼 때, JUDGING 이 "다른 서버가 채점 중"인지
-- "채점하던 서버가 죽어 버려진 것"인지 가르는 데 쓴다 (JudgeRecovery). 맡은 지 judge.stale-after 가 지나도 JUDGING 이면 버려진 것으로 본다.
-- NULL 을 허용하는 칼럼 추가라 이 파일이 적용된 뒤에도 이전 버전 서버가 그대로 동작한다 (전환 중 두 버전이 함께 돈다).
ALTER TABLE submissions ADD COLUMN judging_started_at DATETIME NULL AFTER created_at;
ALTER TABLE runs ADD COLUMN judging_started_at DATETIME NULL AFTER created_at;
