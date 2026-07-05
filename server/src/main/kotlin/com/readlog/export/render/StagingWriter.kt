package com.readlog.export.render

import java.nio.file.Files
import java.nio.file.Path

/**
 * RenderedTree → staging 디렉토리 기록 (D-1).
 *
 * targetDir 아래에 각 상대경로대로 파일을 UTF-8 로 기록하며, 필요한 중간 디렉토리를 생성한다.
 * staging 기록만 담당한다 — repo 로의 원자 교체(rename)는 phase-03 폴러가 소유한다.
 *
 * 전제(F2-5 판정): targetDir 는 워커가 매번 새로 만드는 빈 staging 디렉토리(단일 소유)다 —
 * 심볼릭 링크가 존재할 수 없어 어휘적(normalize+startsWith) 방어로 충분하다. 외부 공유 디렉토리에 쓰지 말 것.
 */
class StagingWriter {
    fun write(tree: RenderedTree, targetDir: Path) {
        val base = targetDir.normalize()
        for ((path, content) in tree.entries) {
            // RenderedTree 가 이미 절대·'..' 경로를 막지만, 기록 직전 정규화 후 targetDir 이탈을
            // 재확인한다(심링크·예상 밖 입력에 대한 방어선, P1R2).
            val file = base.resolve(path).normalize()
            require(file.startsWith(base)) { "targetDir 밖으로 이탈하는 경로 거부: $path" }
            file.parent?.let { Files.createDirectories(it) }
            Files.writeString(file, content) // 기본 UTF-8
        }
    }
}
