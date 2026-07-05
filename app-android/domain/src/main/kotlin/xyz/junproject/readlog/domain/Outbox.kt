package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * outbox 대기 항목 — (엔티티, clientUuid) 당 최신 스냅샷 1건 + 단조 revision.
 *
 * revision 은 편집마다 +1(신규 1). flush 클레임(id+revision 동결) 후 재편집 시 revision 이 올라
 * 클레임과 불일치 → 응답 적용에서 "재편집 발생"을 감지해 삭제/덮어쓰기를 막는 근거가 된다(design §5, C-1·C-9).
 */
data class OutboxItem(
    val clientUuid: String,
    val revision: Long,
    val clientUpdatedAt: Instant,
    val payload: SyncPayload,
)

/** flush 시 동결한 스냅샷 + clientUuid→revision 색인. 응답 적용 시 revision 일치 판정에 사용. */
data class FlushClaim(
    val items: List<OutboxItem>,
) {
    private val revisions: Map<String, Long> = items.associate { it.clientUuid to it.revision }

    /** 클레임 당시 revision. 클레임에 없던 uuid 는 null. */
    fun revisionOf(clientUuid: String): Long? = revisions[clientUuid]
}

/** SKIPPED_STALE 응답이 실어 보내는 서버 현재 상태(로컬 갱신용, R9). */
data class ServerSnapshot(
    val clientUuid: String,
    val clientUpdatedAt: Instant,
    val payload: SyncPayload,
)

/** 서버 sync 응답 코드 — 서버 SyncResult 와 정합. */
enum class ItemResultCode { OK, SKIPPED_STALE, GROUP_FAILED, FAILED }

/** 항목별 응답. current 는 SKIPPED_STALE 시 서버 현재 상태, code 는 실패 상세(예: SYNC_REF_NOT_FOUND). */
data class ItemResult(
    val clientUuid: String,
    val result: ItemResultCode,
    val code: String? = null,
    val current: ServerSnapshot? = null,
)

/** 응답 적용 결과 — 새 pending / 제거된 uuid / 로컬에 덮어쓸 서버 스냅샷(원자 적용은 p03 Room 트랜잭션). */
data class ResponseOutcome(
    val newPending: List<OutboxItem>,
    val removed: List<String>,
    val applyToLocal: List<ServerSnapshot>,
)

/**
 * outbox 순수 상태 전이 — Room 영속은 p03(:data)가 담당하고, 여기서는 규칙만 정한다.
 */
object Outbox {

    /**
     * 편집 적재(coalesce). 같은 clientUuid 가 이미 있으면 op 를 나열하지 않고 최신 스냅샷으로 교체(제자리)하며
     * revision 을 +1 한다. 없으면 revision=1 신규로 뒤에 붙인다.
     */
    fun stage(
        pending: List<OutboxItem>,
        clientUuid: String,
        clientUpdatedAt: Instant,
        payload: SyncPayload,
    ): List<OutboxItem> {
        val idx = pending.indexOfFirst { it.clientUuid == clientUuid }
        if (idx < 0) {
            return pending + OutboxItem(clientUuid, revision = 1L, clientUpdatedAt = clientUpdatedAt, payload = payload)
        }
        val existing = pending[idx]
        val updated = existing.copy(
            revision = existing.revision + 1,
            clientUpdatedAt = clientUpdatedAt,
            payload = payload,
        )
        return pending.toMutableList().also { it[idx] = updated }
    }

    /** 현재 pending 을 전송용 스냅샷으로 동결. 이후 재편집은 pending 만 바꾸고 이 클레임은 불변. */
    fun claim(pending: List<OutboxItem>): FlushClaim = FlushClaim(pending.toList())

    /**
     * 응답 항목별 처리(revision 게이트). 매칭은 clientUuid 로만 — 응답 순서·미지 uuid·누락 응답에 견고.
     *
     *  - OK           : 클레임 revision 일치 → 제거 / 불일치(재편집) → 유지
     *  - SKIPPED_STALE: 일치 + current 유효 → current 를 로컬 적용 + 제거 / 그 외 → 미적용·유지
     *  - FAILED·GROUP_FAILED: 항상 유지(재시도)
     *
     * 안전측 유지(어느 쪽도 적용 금지):
     *  - SKIPPED_STALE 인데 current==null 또는 current.clientUuid 가 항목 uuid 와 불일치(R2·R7).
     *  - 응답에 같은 clientUuid 가 2번 이상 등장(모호 — 어느 응답이 진실인지 알 수 없음)(R7).
     */
    fun applyResults(
        currentPending: List<OutboxItem>,
        claim: FlushClaim,
        results: List<ItemResult>,
    ): ResponseOutcome {
        val byUuid = results.associateBy { it.clientUuid }
        val duplicatedUuids = results.groupingBy { it.clientUuid }.eachCount()
            .filterValues { it > 1 }.keys // 중복 응답 uuid — 해당 항목은 무조건 유지(R7)
        val newPending = ArrayList<OutboxItem>()
        val removed = ArrayList<String>()
        val applyToLocal = ArrayList<ServerSnapshot>()

        for (item in currentPending) {
            if (item.clientUuid in duplicatedUuids) {
                newPending.add(item) // 중복 응답 → 안전측 유지(적용·제거 금지, R7)
                continue
            }
            val res = byUuid[item.clientUuid]
            if (res == null) {
                newPending.add(item) // 응답에 없는 클레임 항목은 유지(부분 응답 안전)
                continue
            }
            val claimRev = claim.revisionOf(item.clientUuid)
            val revisionMatches = claimRev != null && claimRev == item.revision

            when (res.result) {
                ItemResultCode.OK ->
                    if (revisionMatches) removed.add(item.clientUuid) else newPending.add(item)

                ItemResultCode.SKIPPED_STALE -> {
                    val current = res.current
                    // 일치 + current 존재 + current 가 이 항목을 가리킬 때만 적용·제거. 아니면 유지(R2·R7).
                    if (revisionMatches && current != null && current.clientUuid == item.clientUuid) {
                        removed.add(item.clientUuid)
                        applyToLocal.add(current)
                    } else {
                        newPending.add(item)
                    }
                }

                ItemResultCode.FAILED, ItemResultCode.GROUP_FAILED ->
                    newPending.add(item)
            }
        }
        return ResponseOutcome(newPending = newPending, removed = removed, applyToLocal = applyToLocal)
    }
}
