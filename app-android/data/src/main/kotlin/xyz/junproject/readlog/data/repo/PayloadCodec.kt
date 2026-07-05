package xyz.junproject.readlog.data.repo

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.junproject.readlog.data.net.ReadlogJson
import xyz.junproject.readlog.domain.BookPayload
import xyz.junproject.readlog.domain.ChapterPayload
import xyz.junproject.readlog.domain.EntryPayload
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.domain.FragmentPayload
import xyz.junproject.readlog.domain.SyncPayload
import java.time.Instant

/**
 * outbox payloadJson ↔ SyncPayload 코덱.
 *
 * :domain 의 SyncPayload 계층은 (모듈 순수성 유지를 위해) @Serializable 이 아니므로, :data 에서
 * "type" 판별자 + 필드로 자체 직렬화한다(도메인 무수정). 이 JSON 은 **로컬 outbox 저장 전용**이며
 * 전송 wire shape(SyncDtoMapper.toRequest)와 별개다.
 *
 * 버전(`v`) 필드(R6): 이 코덱 포맷의 스키마 버전. 저장된 outbox 를 후속 앱 버전이 읽을 때 포맷이
 * 바뀌었으면 조용히 오독하지 않고 명시 예외로 실패한다(마이그레이션 신호). v 부재 = 버전 도입 이전
 * 레코드로 보고 CURRENT(1)로 관대 해석한다(하위호환 — 배포 전이라 실제 부재 레코드는 없지만 계약 명시).
 */
object PayloadCodec {

    /** 현재 outbox payload 코덱 포맷 버전. */
    const val VERSION = 1

    fun encode(payload: SyncPayload): String {
        val obj = buildJsonObject {
            put("v", JsonPrimitive(VERSION))
            put("type", JsonPrimitive(payload.entityType.name))
            when (payload) {
                is BookPayload -> {
                    put("title", JsonPrimitive(payload.title))
                    put("author", payload.author.orNull())
                }
                is ChapterPayload -> {
                    put("bookClientUuid", JsonPrimitive(payload.bookClientUuid))
                    put("parentClientUuid", payload.parentClientUuid.orNull())
                    put("position", JsonPrimitive(payload.position))
                    put("title", JsonPrimitive(payload.title))
                }
                is FragmentPayload -> {
                    put("chapterClientUuid", JsonPrimitive(payload.chapterClientUuid))
                    put("location", payload.location.orNull())
                    put("kind", JsonPrimitive(payload.kind.name))
                    put("memo", JsonPrimitive(payload.memo))
                    put("deletedAt", payload.deletedAt?.toString().orNull())
                }
                is EntryPayload -> {
                    put("chapterClientUuid", JsonPrimitive(payload.chapterClientUuid))
                    put("summary", payload.summary.orNull())
                    put("refined", payload.refined.orNull())
                    put("oneLine", payload.oneLine.orNull())
                    put("completedAt", payload.completedAt?.toString().orNull())
                }
            }
        }
        return obj.toString()
    }

    fun decode(json: String): SyncPayload {
        val obj = ReadlogJson.json.parseToJsonElement(json).jsonObject
        // 버전 게이트(R6): 부재(=버전 도입 전)면 CURRENT 로 관대 해석, 미지 버전이면 명시 실패.
        val version = obj["v"]?.jsonPrimitive?.int ?: VERSION
        require(version == VERSION) {
            "unsupported outbox payload version: $version (expected $VERSION) — 앱 업데이트/마이그레이션 필요"
        }
        return when (val type = obj.str("type")) {
            "BOOK" -> BookPayload(title = obj.str("title")!!, author = obj.str("author"))
            "CHAPTER" -> ChapterPayload(
                bookClientUuid = obj.str("bookClientUuid")!!,
                parentClientUuid = obj.str("parentClientUuid"),
                position = obj["position"]!!.jsonPrimitive.int,
                title = obj.str("title")!!,
            )
            "FRAGMENT" -> FragmentPayload(
                chapterClientUuid = obj.str("chapterClientUuid")!!,
                location = obj.str("location"),
                kind = FragmentKind.valueOf(obj.str("kind")!!),
                memo = obj.str("memo") ?: "",
                deletedAt = obj.str("deletedAt")?.let { Instant.parse(it) },
            )
            "ENTRY" -> EntryPayload(
                chapterClientUuid = obj.str("chapterClientUuid")!!,
                summary = obj.str("summary"),
                refined = obj.str("refined"),
                oneLine = obj.str("oneLine"),
                completedAt = obj.str("completedAt")?.let { Instant.parse(it) },
            )
            else -> error("unknown outbox payload type: $type")
        }
    }

    private fun String?.orNull() = if (this == null) JsonNull else JsonPrimitive(this)

    private fun kotlinx.serialization.json.JsonObject.str(key: String): String? = this[key]?.let {
        if (it is JsonNull) null else it.jsonPrimitive.contentOrNull
    }
}
