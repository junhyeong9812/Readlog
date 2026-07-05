package xyz.junproject.readlog.data.net

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import xyz.junproject.readlog.domain.BookPayload
import xyz.junproject.readlog.domain.BookRow
import xyz.junproject.readlog.domain.ChapterPayload
import xyz.junproject.readlog.domain.ChapterRow
import xyz.junproject.readlog.domain.EntryPayload
import xyz.junproject.readlog.domain.EntryRow
import kotlinx.serialization.json.longOrNull
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.domain.FragmentPayload
import xyz.junproject.readlog.domain.FragmentRow
import xyz.junproject.readlog.domain.ItemResult
import xyz.junproject.readlog.domain.ItemResultCode
import xyz.junproject.readlog.domain.OutboxItem
import xyz.junproject.readlog.domain.PullResponse
import xyz.junproject.readlog.domain.ServerSnapshot
import xyz.junproject.readlog.domain.SyncEntityType
import xyz.junproject.readlog.domain.SyncPayload
import java.time.Instant
import java.time.OffsetDateTime

/**
 * 응답 파싱 실패(비재시도 표면) — flush/pull 을 중단하고 커서·outbox 를 변경하지 않은 채 사용자 표면
 * 오류로 올린다(R4·R5). 미지 FragmentKind 등 "앱이 해석할 수 없는 서버 데이터"가 전형(앱 업데이트 신호).
 */
class MalformedResponseException(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

/**
 * 도메인 ↔ 전송 DTO 변환 (net/ 계약 N4·N5).
 *
 * · toRequest    : OutboxItem → SyncItemDto(entity·payload JsonObject). payload 는 fixture shape 와 필드 동등.
 * · toItemResults: 응답 DTO → 도메인 ItemResult. UNKNOWN result → FAILED(유지·재시도, N6).
 *                  current → ServerSnapshot(엔티티 종류는 claim 의 uuid→EntityType 매핑으로 판별, R3).
 * · toPullResponse: pull DTO → 도메인 PullResponse. 미지 kind → MalformedResponseException(전체 실패, R5·A-3).
 *
 * 시각: 요청 = Instant.toString()(UTC 'Z'). 응답/pull = OffsetDateTime 파싱(서버가 오프셋 표기로 보낼 수 있음).
 */
object SyncDtoMapper {

    private const val TAG = "SyncDtoMapper"

    // ── 요청 ──

    fun toRequest(items: List<OutboxItem>): SyncBatchRequestDto =
        SyncBatchRequestDto(items.map { it.toItemDto() })

    private fun OutboxItem.toItemDto(): SyncItemDto =
        SyncItemDto(
            entity = payload.entityType.name,
            clientUuid = clientUuid,
            clientUpdatedAt = clientUpdatedAt.toString(),
            payload = payload.toPayloadJson(),
        )

    private fun SyncPayload.toPayloadJson(): JsonObject = when (val p = this) {
        is BookPayload -> buildJsonObject {
            put("title", JsonPrimitive(p.title))
            put("author", p.author.orJsonNull())
        }
        is ChapterPayload -> buildJsonObject {
            put("bookClientUuid", JsonPrimitive(p.bookClientUuid))
            put("parentClientUuid", p.parentClientUuid.orJsonNull())
            put("position", JsonPrimitive(p.position))
            put("title", JsonPrimitive(p.title))
        }
        is FragmentPayload -> buildJsonObject {
            put("chapterClientUuid", JsonPrimitive(p.chapterClientUuid))
            put("location", p.location.orJsonNull())
            put("kind", JsonPrimitive(p.kind.name))
            put("memo", JsonPrimitive(p.memo))
            put("deletedAt", p.deletedAt?.toString().orJsonNull())
        }
        is EntryPayload -> buildJsonObject {
            put("chapterClientUuid", JsonPrimitive(p.chapterClientUuid))
            put("summary", p.summary.orJsonNull())
            put("refined", p.refined.orJsonNull())
            put("oneLine", p.oneLine.orJsonNull())
            put("completedAt", p.completedAt?.toString().orJsonNull())
        }
    }

    private fun String?.orJsonNull() = if (this == null) JsonNull else JsonPrimitive(this)

    // ── 응답 ──

    /**
     * @param typeByUuid claim 의 uuid→EntityType 매핑(R3). current 의 엔티티 종류를 필드 휴리스틱이 아니라
     *        "우리가 보낸 항목이 무엇이었나"로 확정한다. 매핑에 없거나 current 파싱 실패 시 current=null 로
     *        두어(경고 로그) 도메인이 해당 항목을 안전측 유지하게 한다(적용·제거 금지 — A-3, R2·R7 연계).
     */
    fun toItemResults(
        dto: SyncBatchResponseDto,
        typeByUuid: Map<String, SyncEntityType>,
    ): List<ItemResult> =
        dto.results.map { r ->
            ItemResult(
                clientUuid = r.clientUuid,
                result = r.result.toDomain(),
                code = r.code,
                current = r.current?.toServerSnapshot(r.clientUuid, typeByUuid[r.clientUuid]),
            )
        }

    /**
     * SKIPPED_STALE current 들의 서버 syncSeq(uuid→syncSeq). 미러 반영 시 로컬 syncSeq 를 서버 값으로
     * 갱신하는 데 쓴다(R3). current 에 syncSeq 가 없으면 그 uuid 는 맵에서 빠진다(호출부에서 기존 보존).
     */
    fun currentSyncSeqByUuid(dto: SyncBatchResponseDto): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for (r in dto.results) {
            // 루프2: 비수치·null syncSeq 는 skip(누락과 동일 경로 — resolveSyncSeq 가 기존 값 보존). 크래시 금지 계약(A-3).
            val seq = runCatching { r.current?.get("syncSeq")?.jsonPrimitive?.longOrNull }.getOrNull() ?: continue
            out[r.clientUuid] = seq
        }
        return out
    }

    private fun SyncResultDto.toDomain(): ItemResultCode = when (this) {
        SyncResultDto.OK -> ItemResultCode.OK
        SyncResultDto.SKIPPED_STALE -> ItemResultCode.SKIPPED_STALE
        SyncResultDto.GROUP_FAILED -> ItemResultCode.GROUP_FAILED
        SyncResultDto.FAILED -> ItemResultCode.FAILED
        SyncResultDto.UNKNOWN -> ItemResultCode.FAILED // 미지 result = 안전측 유지(N6)
    }

    /**
     * SKIPPED_STALE current(서버 pull row shape) → 도메인 ServerSnapshot. 엔티티 종류는 [entityType]
     * (claim 유래)으로 확정한다(R3). 종류 미상 또는 current 파싱 실패(미지 kind·필드 누락·시각 오류)면
     * null 반환 + 경고 — 도메인은 current==null 을 "미적용·항목 유지"로 처리한다(A-3, 유실 0).
     */
    private fun JsonObject.toServerSnapshot(clientUuid: String, entityType: SyncEntityType?): ServerSnapshot? {
        if (entityType == null) {
            android.util.Log.w(TAG, "STALE current 의 엔티티 종류 미상(claim 밖) — 미적용·유지: $clientUuid")
            return null
        }
        return try {
            val uuid = str("clientUuid")!!
            val clientUpdatedAt = parseInstantOrThrow(str("clientUpdatedAt")!!)
            val payload: SyncPayload = when (entityType) {
                SyncEntityType.BOOK -> BookPayload(title = str("title")!!, author = str("author"))
                SyncEntityType.CHAPTER -> ChapterPayload(
                    bookClientUuid = str("bookClientUuid")!!,
                    parentClientUuid = str("parentClientUuid"),
                    position = this["position"]!!.jsonPrimitive.int,
                    title = str("title")!!,
                )
                SyncEntityType.FRAGMENT -> FragmentPayload(
                    chapterClientUuid = str("chapterClientUuid")!!,
                    location = str("location"),
                    kind = FragmentKind.valueOf(str("kind")!!), // 미지 kind → IllegalArgumentException → null(유지)
                    memo = str("memo") ?: "",
                    deletedAt = str("deletedAt")?.let { parseInstantOrThrow(it) },
                )
                SyncEntityType.ENTRY -> EntryPayload(
                    chapterClientUuid = str("chapterClientUuid")!!,
                    summary = str("summary"),
                    refined = str("refined"),
                    oneLine = str("oneLine"),
                    completedAt = str("completedAt")?.let { parseInstantOrThrow(it) },
                )
            }
            ServerSnapshot(clientUuid = uuid, clientUpdatedAt = clientUpdatedAt, payload = payload)
        } catch (e: RuntimeException) {
            // 미지 kind·필드 누락·시각 파싱 오류 — 조용히 삭제/적용하지 않고 항목 유지(A-3). DateTimeParseException 포함.
            android.util.Log.w(TAG, "STALE current 파싱 실패 — 미적용·유지: $clientUuid (${e.message})")
            null
        }
    }

    // ── pull ──

    fun toPullResponse(dto: SyncPullResponseDto): PullResponse = PullResponse(
        books = dto.books.map {
            BookRow(it.clientUuid, it.syncSeq, parseInstantOrThrow(it.clientUpdatedAt), it.title, it.author)
        },
        chapters = dto.chapters.map {
            ChapterRow(
                it.clientUuid, it.syncSeq, parseInstantOrThrow(it.clientUpdatedAt),
                it.bookClientUuid, it.parentClientUuid, it.position, it.title,
            )
        },
        fragments = dto.fragments.map {
            FragmentRow(
                it.clientUuid, it.syncSeq, parseInstantOrThrow(it.clientUpdatedAt),
                it.chapterClientUuid, it.location, parsePullKind(it.kind, it.clientUuid), it.memo,
                it.deletedAt?.let { d -> parseInstantOrThrow(d) },
            )
        },
        entries = dto.entries.map {
            EntryRow(
                it.clientUuid, it.syncSeq, parseInstantOrThrow(it.clientUpdatedAt),
                it.chapterClientUuid, it.summary, it.refined, it.oneLine,
                it.completedAt?.let { c -> parseInstantOrThrow(c) },
            )
        },
        maxSeq = dto.maxSeq,
    )

    // ── helpers ──

    /**
     * pull row 의 FragmentKind 파싱(R5·A-3). 미지 kind 를 row skip 하면 커서가 그 변경을 지나쳐 **영구 유실**
     * 되므로, pull 전체를 MalformedResponseException 으로 실패시킨다(커서 불변 — 재시도해도 같은 실패).
     * 유실 0 이며 poison 은 단일 사용자(서버·앱 배포 주체 동일)의 앱 업데이트로 해소된다.
     */
    private fun parsePullKind(raw: String, clientUuid: String): FragmentKind =
        try {
            FragmentKind.valueOf(raw)
        } catch (e: IllegalArgumentException) {
            throw MalformedResponseException(
                "알 수 없는 fragment kind '$raw' (uuid=$clientUuid) — 앱 업데이트 필요",
                e,
            )
        }

    /** 오프셋 표기('+09:00')·UTC('Z') 모두 허용 → Instant. */
    /** 타임스탬프 파싱 실패 = 응답 형식 위반 — outcome 계약(MalformedResponse)으로 수렴(루프2 F2-1). */
    private fun parseInstantOrThrow(raw: String) = try {
        parseInstantRaw(raw)
    } catch (e: RuntimeException) {
        throw MalformedResponseException("잘못된 타임스탬프: $raw", e)
    }

    private fun parseInstantRaw(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private fun JsonObject.str(key: String): String? = this[key]?.let {
        if (it is JsonNull) null else it.jsonPrimitive.contentOrNull
    }
}
