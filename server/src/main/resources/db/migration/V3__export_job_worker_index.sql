-- ─────────────────────────── V3: export_job 워커 실쿼리 인덱스 ───────────────────────────
-- 폴러 클레임 쿼리와 1:1(D-5). 그 외 스캔(기동 스윕 = RUNNING full scan)은 단일 인스턴스 규모라 인덱스 불요.

-- seed: SELECT book_id ... WHERE status='PENDING' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
CREATE INDEX idx_export_job_pending_seed ON export_job (id) WHERE status = 'PENDING';

-- 같은 책 묶음: SELECT id ... WHERE status='PENDING' AND book_id=? ORDER BY id FOR UPDATE SKIP LOCKED
CREATE INDEX idx_export_job_pending_book ON export_job (book_id, id) WHERE status = 'PENDING';
