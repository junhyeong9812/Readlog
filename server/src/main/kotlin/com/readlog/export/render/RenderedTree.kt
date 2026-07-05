package com.readlog.export.render

import java.nio.file.InvalidPathException
import java.nio.file.Paths
import java.util.Collections

/**
 * 렌더 산출 값 객체 — 상대경로 → 내용 맵.
 *
 * 계약:
 *   - 경로 검증: 상대경로만 허용. 절대경로('/' 시작 또는 플랫폼 절대경로)·'..' 세그먼트 → IllegalArgumentException.
 *   - 중복 경로 즉시 예외(D-2): 이미 존재하는 경로 재추가 → IllegalStateException.
 *   - 순회(entries): 경로(key) 오름차순 — 삽입 순서 무관(정렬 맵). 결정론 diff 비교 용이.
 */
class RenderedTree {
    private val map = sortedMapOf<String, String>()

    /**
     * 경로 오름차순으로 순회되는 **불변 뷰**(정렬 유지). MutableMap 으로 캐스팅해도 변조 불가
     * (unmodifiableSortedMap 은 쓰기 시 UnsupportedOperationException). 결정론 산출물을 외부 변조로부터 보호(P1R1).
     */
    val entries: Map<String, String> get() = Collections.unmodifiableSortedMap(map)

    fun add(path: String, content: String) {
        require(path.isNotBlank()) { "빈 경로는 허용되지 않는다" }
        require(!path.startsWith("/")) { "절대경로는 거부된다: $path" }
        // 문자열 '/' 검사에 더해 플랫폼 Path 로도 절대경로를 차단(예: Windows 드라이브 'C:\')(P1R2).
        // 파싱 불가한 경로는 여기선 절대 아님으로 통과시키고 '..'·중복 검사에 맡긴다.
        require(!isPlatformAbsolute(path)) { "절대경로는 거부된다: $path" }
        require(path.split("/").none { it == ".." }) { "상위참조('..') 경로는 거부된다: $path" }
        check(!map.containsKey(path)) { "중복 경로: $path" }
        map[path] = content
    }

    private fun isPlatformAbsolute(path: String): Boolean =
        try {
            Paths.get(path).isAbsolute
        } catch (_: InvalidPathException) {
            false
        }
}
