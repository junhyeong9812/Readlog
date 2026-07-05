package com.readlog.export.render

import java.text.Normalizer

/**
 * 제목 → 경로 안전 slug (순수 함수, 결정론).
 *
 * 규칙(definition §2 slug 행 / design §10):
 *   NFC 정규화 → 화이트리스트(한글 음절·자모·영숫자·'-'·'_' 외 전부 — 제어문자·개행 포함 → '-' 치환)
 *   → 연속 '-' 압축 → 앞뒤 '-' 제거 → 빈 결과면 "제목없음".
 *
 * NFC 를 먼저 적용하므로 NFD 로 분해된 한글 입력도 합성형(가-힣)으로 정규화되어 화이트리스트에 걸린다.
 * 다만 NFC 로도 완전 합성되지 않는 옛한글/조합 자모는 Jamo 블록으로 그대로 남을 수 있어(P1R5) 함께 허용한다.
 */
object Slug {
    // 화이트리스트: 한글 음절(가-힣)·호환 자모(ㄱ-ㅣ)·한글 자모 블록(U+1100–11FF)·
    // 자모 확장 A(U+A960–A97F)·확장 B(U+D7B0–D7FF)·영숫자·언더스코어·하이픈. 그 외 전부 치환.
    private val NON_WHITELIST = Regex("[^가-힣ㄱ-ㅣᄀ-ᇿꥠ-꥿ힰ-퟿0-9A-Za-z_-]")
    private val DASHES = Regex("-+")

    fun slugify(title: String): String {
        val nfc = Normalizer.normalize(title, Normalizer.Form.NFC)
        val replaced = NON_WHITELIST.replace(nfc, "-")
        val compressed = DASHES.replace(replaced, "-")
        val trimmed = compressed.trim('-')
        return trimmed.ifEmpty { "제목없음" }
    }
}
