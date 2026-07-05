package xyz.junproject.readlog.domain

/**
 * 동기화 도메인 명시 예외 — 조용한 폴백 대신 실패를 드러낸다 (R1·R3·R4).
 *
 * p03 소비 계약(루프2 F2-2): 4종 전부 **non-retryable**(동일 입력에 결정론적) —
 * bare retry 금지. flush/pull 을 중단하고 커서·outbox 를 **변경하지 않은 채** 사용자 표면 오류로
 * 올린다(수동 개입·데이터 수리 신호). Orphan/CursorRegression 은 서버 정합 위반 신호이기도 하다
 * (pull 은 무페이지 전체 델타 — T2 구현상 부모 누락은 정상 흐름에서 불가능).
 */
sealed class SyncDomainException(message: String) : IllegalStateException(message) {
    /** 항상 false — 동일 입력 재시도는 동일 실패(계약 문서화용). */
    val retryable: Boolean get() = false
}

/** flush batch: 같은-책 챕터 그룹이 요청 상한을 초과 — 원자 그룹은 쪼갤 수 없어 명시적으로 실패(R1). */
class OversizedChapterGroupException(
    val bookClientUuid: String,
    val groupSize: Int,
    val maxItems: Int,
) : SyncDomainException(
    "chapter group for book=$bookClientUuid has $groupSize items, exceeds maxItems=$maxItems",
)

/** 챕터 위상 정렬: 부모가 (배치 ∪ 로컬 ∪ null) 어디에도 없는 고아 자식 — 조용한 방출 폴백 제거(R4). */
class OrphanChapterException(
    val clientUuid: String,
    val parentClientUuid: String,
) : SyncDomainException(
    "chapter=$clientUuid references parent=$parentClientUuid absent from batch and local",
)

/** 챕터 위상 정렬: ready 고갈(부모-자식 참조 사이클) — 정렬 불가, 조용한 방출 폴백 제거(R4). */
class CyclicChapterException(
    val remainingUuids: List<String>,
) : SyncDomainException(
    "cyclic parent references among chapters: $remainingUuids",
)

/** 증분 pull: 응답 maxSeq 가 요청 afterSeq 보다 작음 — 커서 역행(단조 커서 계약 위반)(R3). */
class CursorRegressionException(
    val afterSeq: Long,
    val maxSeq: Long,
) : SyncDomainException(
    "pull maxSeq=$maxSeq regressed below requested afterSeq=$afterSeq",
)
