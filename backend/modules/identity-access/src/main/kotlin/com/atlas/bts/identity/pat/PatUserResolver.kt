// pat_ raw token 을 BTS 사용자 id 로 바꾸는 단일 진입점 — BTS DB 먼저, 없으면 Auth_platform (FR-API-04)

package com.atlas.bts.identity.pat

import java.util.UUID

/**
 * PAT 인증 필터와 header 를 직접 읽는 컨트롤러들이 모두 이 함수 하나로 PAT 주인을 찾는다.
 *
 * 기존 BTS PAT(`personal_access_tokens`)는 만료까지 살아 있으므로 먼저 본다. 없으면 Auth_platform PAT 로 본다.
 * 만료 · 폐기된 BTS PAT 는 틀린 것이 확실해서 Auth 에 묻지 않고 거절한다.
 * 빈 등록은 [com.atlas.bts.identity.config.SecurityConfig] 가 한다 — Auth 확인기 빈이 없는 컨텍스트(WebMvcTest
 * 슬라이스)에서는 BTS DB 만 본다.
 */
class PatUserResolver(
    private val personalAccessTokenService: PersonalAccessTokenService,
    private val authPlatformPatVerifier: AuthPlatformPatVerifier?,
) {
    // ponytail: 컨트롤러는 필터가 통과시킨 PAT 를 한 번 더 확인한다. 그 몇 ms 사이에 5분 기억이 끝나고 Auth 에도 닿지 않으면
    //   예외가 컨트롤러 밖으로 나가 `/error` 를 거쳐 401 이 된다. 눈에 띄면 컨트롤러가 필터가 세운 principal 을 읽게 바꾼다

    /**
     * @param raw `pat_` 로 시작하는 raw token
     * @return PAT 주인인 BTS 사용자 id. 어느 쪽에서도 확인되지 않으면 null
     * @throws AuthPlatformUnavailableException Auth 에 물어보지 못해 맞는지 모르면
     */
    fun resolvePatUserId(raw: String): UUID? =
        personalAccessTokenService.verify(raw).fold(
            onSuccess = { it.userId },
            onFailure = { if (it is PatInactiveException) null else authPlatformPatVerifier?.resolveUserId(raw) },
        )
}
