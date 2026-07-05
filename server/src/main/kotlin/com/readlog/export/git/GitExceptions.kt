package com.readlog.export.git

/**
 * git 원시 계층 예외.
 *
 * 두 예외는 **의도적으로 형제 관계**다(상속 아님) — 폴러가 divergence 를 재시도 가능 실패와
 * 반드시 구분해야 하기 때문(C-6). [GitDivergedException] 이 [GitCommandException] 의 하위였다면
 * `catch (GitCommandException)` 이 divergence 까지 삼켜 재시도 루프로 오분류된다.
 */

/**
 * 재시도 가능한 git 실패 — 타임아웃, 원격 소실(네트워크·rename), 인증 실패, 일반 non-zero exit 등.
 * 폴러는 이 예외를 백오프 재시도로 다룬다.
 */
open class GitCommandException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * non-fast-forward(divergence) — 누군가 원격 refs/heads/main 을 전진시켜 로컬과 갈라진 상태(C-6).
 * 단일 라이터 불변식 위반 신호이므로 **자동 rebase·force push 금지**, 폴러가 FAILED 로 매핑한다.
 *
 * [GitCommandException] 을 상속하지 않는다 — 재시도 가능 실패와 구분돼야 한다.
 */
class GitDivergedException(
    message: String,
) : RuntimeException(message)
