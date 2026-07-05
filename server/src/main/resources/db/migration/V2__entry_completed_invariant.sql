-- V2 — entry 완성 불변식 (P2-R7 이관 + D3-8)
--  I3: one_line 존재 = 완성. 완성이면 completed_at 이 반드시 존재해야 한다.
--  V1 은 "빈/공백 one_line 차단"까지만 강제했다 — V2 가 "완성인데 completed_at NULL" 을 DB 차원에서 봉쇄한다.

-- ① 백필 먼저 (R4) — V1 UPDATE 트리거가 updated_at 을 무조건 갱신하므로, one_line 정규화보다
--    **앞서** 원본 updated_at 으로 completed_at 을 채워야 백필 값이 보존된다. 정규화 후 완성으로 남을
--    행(NULLIF(trim(one_line)) IS NOT NULL)만 대상으로, completed_at 이 비어 있으면 백필한다.
UPDATE entry SET completed_at = updated_at
 WHERE NULLIF(trim(one_line), '') IS NOT NULL AND completed_at IS NULL;

-- ② 정규화 — 공백만 one_line 을 NULL(미완성)로(sync 경로 NULLIF(trim) 규칙). 실제 값이 바뀌는 행만 UPDATE
--    (불필요한 트리거 발동·sync_seq 재발급 회피). 이 단계의 updated_at 갱신은 ①에서 이미 백필을 마쳐 무해.
UPDATE entry SET one_line = NULLIF(trim(one_line), '')
 WHERE one_line IS DISTINCT FROM NULLIF(trim(one_line), '');

-- ③ 불변식 제약 (IMMEDIATE — 매 문장 검사)
ALTER TABLE entry ADD CONSTRAINT chk_entry_completed
    CHECK (one_line IS NULL OR completed_at IS NOT NULL);
